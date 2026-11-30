# ADR-S099 — Restaurant service charge on the shared invoice core

- Status: **accepted** (owner decisions 2026-11-30: own bill line; tax configurable, default taxable; new revenue
  account "Service charge income"; off by default; gated by the capability profile).
- Extension: post-parity (POS restaurant W8). Migration **V744** (additive, one nullable column). Existing routes keep
  their contract; responses gain fields only when a charge applies.
- Related: ADR-S098 (capability profiles), ADR-S094 (one invoice / tax / GL core), ADR-S100 (tips, stacked on this).

## Context

Restaurants add a service charge to table bills. Nest had none. W4 left it out pending the owner's GL and tax decision.

## Decision

1. **Setting.** `pos` module config `serviceCharge` = `{enabled, percent, taxable, label, appliesTo, taxId}`, written by
   `PATCH /pos/settings` (a partial object merges into the stored one; `taxId: ""` clears it) and served resolved on
   `GET /pos/settings` (`serviceCharge.active`). Defaults: `enabled false`, `percent 0`, `taxable true`,
   `label "Service charge"`, `appliesTo "dine_in"`, `taxId null`.
   Validation (400): `percent` 0–100, `label` ≤ 60 characters, `appliesTo` ∈ `dine_in | all`.
2. **Capability.** `PosCapabilities` gains `serviceCharge`: on only in the `restaurant` profile; an organisation can
   override it like any capability. The charge is taken only when the capability is on **and** `enabled` **and**
   `percent > 0`. Code reads the capability, never the mode name (`PosModeGuardTest`).
3. **Applies to.** `dine_in` (default): orders whose `orderType` is `dine_in` — table tabs, split bills, and counter
   checkouts sent as dine-in (or with a table). `all`: every POS order type. Rental, repair and back-office orders billed
   through the same `PosInvoiceService.generateInvoice` never get it: only `generatePosInvoice` (counter checkout,
   tab / order settle, split-bill settle, `POST /pos/orders/:id/invoice`) can add it.
4. **One line on the one invoice core.** `PosServiceCharge` appends one more `LineInput` and re-prices through
   `DocumentBuilderService.prepareLines`:
   - quantity 1, unit price = `percent × net subtotal / 100`, rounded HALF_UP to 2 decimals. The net subtotal is the
     items after line and bill discounts and before tax (so tax-inclusive prices count without their tax);
   - account = **Service Charge Income, code 4150, category `revenue`, mapping `pos_service_charge_income`**, created
     with its mapping on first use by `AccountResolverService.ensureByCode` (the pattern used by 4190 Sales Rebates,
     4250, 2176 …). 4150 is free in the COA template (4100 Sales Revenue, 4190, 4200, 4250 are taken);
   - tax = the setting's `taxId`, else the organisation's default sales tax (`accounting.defaultSalesTaxId`), when
     taxable; none when not taxable. The line is always tax-**exclusive** (VAT on top of the charge). With taxable on
     and no tax configured anywhere, the line is untaxed (we never refuse a sale for it);
   - stored as an `InvoiceItem` with `lineKind = 'service_charge'` (V744), no product, no menu item. Invoice
     `subtotal`, `taxAmount`, `totalAmount` include it, so AR, payments, change, credit and the shift's cash are
     unchanged code paths.
5. **Everything prices it the same way.** The quote (`POST /pos/orders/quote` takes optional `tableId` / `orderType`
   and returns `serviceCharge {label, percent, taxable, base, amount, taxAmount, total}` only when a charge applies),
   the checkout's stale-quote check, the saved-order payment preflight, the invoice, the split bills (each bill priced
   with its own charge; the split state shows `summary.serviceCharge`), the pre-bill text of an open order and the
   receipts (text, HTML, PDF, bill: a "Service charge 10%:" total row; Subtotal excludes it). A client that quotes
   without the charge gets the existing 400 "The price changed…" and reloads (W4 recovery).
6. **Refunds.** A full refund reverses every line, the charge included. A partial refund that names only items adds
   the charge's share = refunded items' net ÷ bill items' net (6 decimals, HALF_UP) as a fractional `refundedQty` of
   the service line, through the existing per-line refund arithmetic (tax split, "last units take what is left"). The
   refund that returns the last item takes exactly what is left of the charge. Restock skips the service line.
7. **Reports.** It is revenue: invoice totals and `netRevenue` include it. The X/Z report gains
   `totals.serviceChargeTotal` (net of tax, only when non-zero) and a `byCategory` bucket "Service charge" (was
   "Uncategorised"). Top items exclude the line. Stock posting never sees it (it is not an order line; the
   invoice-line lookup of the stock job skips it).
8. **Offline / Android.** Never applied while replaying an offline sale (`OfflineReplay`, i.e. every `sale.checkout`
   sync op, which is how Android sells): the device priced the sale without it. Old clients keep working; an online
   web till of an older build quotes without the charge and is told to refresh when the charge is on.

## Journal proofs (VAT 18 % exclusive, service 10 %)

Bill: 2 × Steak 50,000 = 100,000 net.

| Entry | Dr | Cr |
|---|---|---|
| Sale (taxable charge) | AR 129,800 | Sales revenue 100,000 · Service Charge Income (4150) 10,000 · VAT payable 19,800 (18,000 + 1,800) |
| Cash payment | Drawer cash 129,800 | AR 129,800 |
| Sale (not taxable) | AR 128,000 | Sales revenue 100,000 · 4150 10,000 · VAT payable 18,000 |
| Refund 1 of 2 steaks (no_return) | Sales revenue 50,000 · VAT 9,000 · 4150 5,000 · VAT 900 | AR 64,900 |
| Refund payout (cash) | AR 64,900 | Drawer cash 64,900 |

Split equally in 2: each bill 50,000 + VAT 9,000 + service 5,000 + VAT 900 = **64,900**; Dr AR 64,900 / Cr revenue
50,000, 4150 5,000, VAT 9,900. Rounding: each split is charged on its own net, so the parts can differ from the
whole-tab charge by up to 0.005 per bill (e.g. 100,000 in 3 → 3 × 3,333.33 = 9,999.99, not 10,000.00).

## Consequences and risks

- Loyalty points are earned on the invoice total, the charge included (unchanged earn rule).
- A web till of an older build in a restaurant with the charge enabled cannot settle table bills until reloaded.
- Taxable with no tax configured posts an untaxed charge; the settings page shows "Default sales tax".

## Rollback

Disable the setting (`serviceCharge.enabled false`) or turn the capability off: no new bill carries a charge. Issued
invoices keep their service line and GL (they are history). Rolling back the build leaves `InvoiceItem.lineKind` and
account 4150 in place; older code ignores the column, and refunds of charged bills still reverse the line through the
generic per-line refund (only the automatic proportional share is lost). Rollback is not recovery: wrong charges are
corrected by refund, never by editing rows.

## Tests

`PosServiceChargeIT` (8): disabled = unchanged; taxable line + VAT + 4150 + receipt; not taxable; capability / order
type / `appliesTo` / validation; table tab pre-bill + settle + X-report; split equally; proportional refund; idempotent
replay. Web: `service-charge.test.ts`, `capabilities.test.ts`.
