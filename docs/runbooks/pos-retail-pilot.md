# Retail POS pilot runbook

R-series (audit `docs/audits/2026-12-01-pos-retail-readiness.md`, contract `docs/spec/pos-retail.md`). Use this to
run a counter-shop pilot (supermarket, hardware, pharmacy) on tenant DEMO, or on a pilot customer once the owner
approves. ITs prove the rules; this drill proves the till on real scanners, printers and networks.

## 0. Preconditions

- The R-series branch merged and deployed. Migrations V766 (line capture, tax-exempt flag, no-sale approver), V767
  (POS fiscal outbox) and V768 (buy-X-get-Y, gift cards, no-receipt returns) are additive; rollback = the previous
  build, the new columns and tables can stay.
- Database backup taken.
- Deviations in `docs/spec/pos-retail.md` → "Deviations": approved by the owner 2026-12-01.
- `PATCH /pos/settings {"posMode": "retail"}` on the pilot organisation.
- Settings chosen (defaults are the recommended ones; change only what the shop needs):

| Setting | Default | Typical change |
|---|---|---|
| `retail.cashRounding.increment` | 0 (off) | 50 or 100 for UGX cash, `mode: nearest` |
| `retail.serialCapture` | `prompt` | `required` for phones / electronics shops |
| `retail.lotCapture` | `auto` (FEFO) | `prompt` only if the shop picks lots by hand |
| `retail.expiredStock` | `warn` | `block` for a pharmacy |
| `retail.scaleBarcode.enabled` | false | true for a shop with a label scale (check prefix / digits) |
| `retail.returnWindowDays` | none | e.g. 14 |
| `retail.refundToStoreCredit` | true | — |
| `retail.noSaleRequiresApproval` | false | true where cash control is weak |
| `retail.autoPrintReceipt` | false | true with a receipt printer on every till |
| `retail.taxExemptCustomers` | true | — (flag the customers: `Partner.taxExempt`) |
| `retail.noReceiptReturns` | `store_credit` | `off` where returns are not accepted; `any` to allow cash |
| `SalesSettings.fiscalProvider` | `none` | `efris` **only after** the URA sandbox certification below |

- Every till has a manager with a PIN (`POST /pos/override/pin`) for discounts, price changes, voids and no-sale.

## 1. Scanner and speed drill (web till, ~20 minutes)

1. Open shift. Scan 30 different barcodes as fast as the scanner allows (keyboard wedge). Every item appears once, in
   order; the search box never keeps stray digits.
2. Scan an unknown code: error toast + beep, nothing added.
3. Open and close each dialog (payment, discount, customer). After each, a scan lands in the cart without clicking.
4. Scan a case (pack) barcode: the line shows the pack quantity. Scan a variant barcode: the variant line. With
   `scaleBarcode` on, scan a scale label: the weight (or price) comes from the label.
5. Type a product name slowly: the list filters; nothing is added until a line is picked.

## 2. Money drill

1. 15 % discount on a 3,333 item: the bill shows 2,833 (rounding line −0.05), the receipt and Z report agree.
2. With cash rounding 50: the cash total is 2,850; a card payment pays 2,833.
3. Price change: cashier without `pos:price_override` → manager PIN asked; the receipt shows the new price, the
   order line keeps the original price, reason and approver.
4. Refund one of three units of a discounted bill: whole-currency amount. Refund to store credit for a named customer:
   the store credit balance rises, no cash leaves the drawer.
5. Refund on another cashier's drawer: refused unless `sharedDrawer` or the caller holds `cash_session:cash_out`.
6. Tax-exempt customer: the taxed item sells without VAT; the receipt shows no VAT line.
7. No sale with `noSaleRequiresApproval`: cashier is asked for a manager PIN; Loss Prevention shows the opening with
   its approver.

8. Gift card: sell one for 20,000 cash (drawer expected +20,000, no revenue); pay a 15,000 bill with it + cash;
   balance 5,000. Refund that bill: the card is back to 20,000. A wrong code / too high amount is refused.
9. No-receipt return: with `noReceiptReturns = store_credit` a cash refund is refused; to a named customer it asks a
   manager PIN, refunds the catalog price (or the lower price given) as store credit and restocks the item.
10. Promotions: a 10 % product promotion and a "buy 2 get 1" show on a walk-in bill; the receipt and Z agree.

## 3. Voids and offline drill

1. Scan 3 items, delete one with a reason before saving: `POST /pos/line-voids` (or the `pos.line_void` op offline)
   records it; Loss Prevention lists the void.
2. Pull the network cable mid-sale (cart already on a server order). Press Pay: the sale completes through the offline
   checkout. Reconnect: the sale syncs once; the old order shows cancelled "Sold as <invoice>".
3. Android till offline: line and order discount ask for a reason; the sale syncs as applied. A discount without
   approval shows "Offline discount without approval" on the invoice and in the audit log, not in the dead letters.

## 4. Serial / expiry drill (hardware, phones, pharmacy)

1. `serialCapture = required`: selling a phone without scanning its serial is refused before payment; a serial not in
   stock at the till is refused; the right serial sells and that unit leaves stock.
2. `expiredStock = block`: an item whose only stock at the till is expired is refused; `warn` shows a warning only.

## 5. EFRIS certification (before `fiscalProvider = efris`)

1. Install the URA EFRIS offline-mode enabler for the taxpayer and device; set `FISCAL_EFRIS_URL`,
   `FISCAL_EFRIS_TIN`, `FISCAL_EFRIS_DEVICE_NO`, `FISCAL_EFRIS_LEGAL_NAME`, `FISCAL_EFRIS_COMMODITY_CODE`.
2. On a **sandbox** taxpayer: sell a receipt (walk-in), an invoice (buyer with TIN), a 0 % / exempt item and a refund.
   Check in the EFRIS portal: FDN, verification code, tax lines and the credit note application.
3. Stop the enabler and sell: the invoice stays `pending`; restart it: the job signs it within a minute, once
   (lookup by reference before any resend). Stop it again until an issue `failed` (5 attempts): it shows on
   POS → Fiscal queue; Retry sends it under a new reference. An operation in `review` / `unknown`: check the EFRIS
   portal, then Resolve as `issued` (with the FDN) or `not_received` (sends again).
4. Only then switch the organisation to `efris`. Until then keep `none` (or `mock` for demos).

## 6. Android hardware drill (per device model)

1. Receipt printer on each transport the shop uses (More → Receipt printer: Network / Bluetooth / USB): Test print,
   Open drawer. A cash sale prints and kicks the drawer; a card sale prints without the kick; a reprint never kicks.
2. Keyboard-wedge scanner with no field focused: 30 fast scans land in the cart; typing in the search box still works.
3. Case barcode of a product sold in a unit other than its base unit: the line shows the pack in the sales unit.
4. Fresh install on a tenant with the full catalog: the first sync shows page progress and completes; barcode lookups
   are instant.

## 7. Go / no-go

Go when §1–§4 and §6 pass on the pilot hardware, §5 passed on the sandbox (if the shop is VAT-registered), the Z report of
the drill shift balances to the drawer count, and the owner has approved the deviations.
