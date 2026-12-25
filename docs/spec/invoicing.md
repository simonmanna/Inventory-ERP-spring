# Invoicing, payments, AR/AP — `invoicing`

| | |
|---|---|
| Phase | P3b |
| Nest source | `reference/nest-api/src/modules/invoicing` |
| Routes | 30 — full table: [generated/invoicing.md](generated/invoicing.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.invoicing` |

> **ADR-S094 C4 (built, V737).** [ADR-S094](../adr/ADR-S094-centralized-sales.md) §8 lists the 27 creators of
> customer invoices and credit notes. Each one now creates its documents through `DocumentBuilderService` with a
> typed `SourceRef`, stored in `Document.sourceKind`. An organization setting can block manual customer invoices; it
> is off by default. Parity routes (`POST /invoices`, `POST /credit-notes`, `/recurring`) keep their contract. See
> Deviations.

## Purpose

Customer invoices, credit notes, vendor bills (+ receipt matching, supplier ledger), customer payments with allocations and withholding, supplier payments, tax calculation, AR/AP reports.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| invoices | CRUD, journal-preview, post, cancel |
| credit notes | CRUD, post |
| vendor bills | CRUD, post, cancel, supplier ledger |
| payments | list/get/create/void (idempotent), allocations; supplier payments |
| reports | AR aging, customer balances, outstanding, revenue by customer/period; AP aging |

## Business rules to reproduce exactly

1. Posting an invoice creates its journal entry (AR / revenue / tax) in the same tx; posted invoices are immutable except cancel (reversal).
2. `amountResidual` = total − paid − credited; `PaymentStatus` not_paid/partial/paid/overpaid derived exactly as Nest.
3. Payment allocation cannot exceed residual; void reverses allocations and GL.
4. Tax calc: inclusive/exclusive per tax, rounding per line then total as Nest (`tax` service).

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

`invoice.created/posted/paid/cancelled`, `creditnote.issued`, `payment.received/allocated`.

## Scheduled jobs

—

## Notes and pitfalls

- POS invoices are created by the pos module through these services (`pos/billing`).

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [x] DTO records with Bean Validation mirroring class-validator rules
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/invoicing-*.json` — zero unexplained diffs
- [ ] Web screens for this module work against Spring (no console errors)
- [x] `docs/PORT_STATUS.md` updated

## Deviations

- **Company time zone ([ADR-S105](../adr/ADR-S105-company-time-zone.md), awaiting owner approval).** Ageing,
  statements, due dates and document-number years use the company's day; a due date from a payment term is stored as a
  plain date; overdue starts the day after the due date.

### Unpaid supplier expenses in the AP aging and the supplier statement (accounting Wave D1, 2026-12-14)

Owner decision S1. `GET /reports/ap/aging` and the supplier statement's open items include the unpaid part of a
supplier's credit expense, because its accrual sits on the payable control account (ADR-S051). Response shapes are
unchanged. Details and tests: `docs/spec/accounting.md`, "Accounting readiness Wave D", D1.

### Credit notes on sales-order invoices cannot restock (IIP J2, 2026-11-30)

Spring-only documents (sales-order invoices, ADR-S094); Nest invoices are unaffected. `POST /credit-notes/:id/post`
with disposition `restock` (the default) is refused for a credit note against an invoice whose `sourceType` is
`sales_order` when a line names a stock-tracked product: 400 "Goods sold on a sales order come back on a sales return:
record the return on the sale, or post this credit note with disposition scrap if no goods come back". Such a restock
wrote no `SalesInvoiceLink` and no return, so stock came back behind the order (returned and credited quantities,
returnable quantity, revenue deferral). With `?disposition=scrap` it posts as a value credit (ADR-S094 §7.3: no stock
move, `qtyCredited` unchanged). The sales module's own credits (return close, credit-undelivered, credit flow) post
with disposition `none` and are unaffected. Test: `SalesReturnStockIT`.

### Receipt details on Register Payment (owner request, 2026-11-29)

Improvement beyond Nest parity, web plus one DMS record type; no route, posting or payment rule changes.

- **Register Payment** on an invoice shows **Reference** for every method (it was POS non-cash only); `POST /payments`
  already stored it.
- Back-office invoices offer an optional **Received into** account. The list comes from `GET /accounts/cash-flow` and
  is shown only with `account:read`. It is filtered to the categories `TenderAccount` accepts for the method (cash and
  petty cash; bank for bank and cheque; mobile money). Card, foreign-currency accounts and register drawers are never
  offered. No choice keeps the method's account mapping, and the server still validates `accountId`.
- **Proof of payment:** `payment` is a DMS record type (`DmsResourceRegistry`). Reading needs `payment:read`, filing
  needs `payment:create`, plus the DMS document rights. The dialog uploads the chosen files after the payment is saved;
  a failed upload leaves the payment booked and points to the payment page. The receipt page
  (`/payments/:id`) has an attachments card and shows the tender account. POS invoices file proof on the invoice.

### Receive payment form (owner request, 2026-12-14)

Improvement beyond Nest parity, web only: `POST /payments` already took several allocations.

- **`/payments/new`** (`payment:create`; `?partnerId=` preselects the customer). It opens from Customer Receipts, the
  dashboard's "Record payment", the customer's Payments tab and a name in the Collections worklist.
- It lists the customer's posted invoices with a balance, oldest due first. All pages of `GET /invoices` are read, so
  old debts are not cut off. Typing the amount fills the oldest first; each line can be changed for a part payment.
  Until an amount is typed, it follows the ticked invoices.
- Money above the invoices stays unapplied on the receipt, only after the user ticks that it should. It is allocated
  later from the receipt (`POST /payments/:id/allocations`). An advance for an order is still a customer deposit.
- One receipt holds one currency. A customer owing in several picks the currency; a blank exchange rate uses the rate
  table.
- POS invoices are shown as links, not lines: they are settled on the sale, which also closes the till order.
- Not included: several methods in one receipt, and tax withheld by the customer (`withholdingAmount` on the route).
- Tests: `ReceivePaymentIT`, `receipt-allocation.test.ts`.

### Customer deposits: receipt details, approval gates, release on invoice cancel (owner request, 2026-11-29)

Improvement beyond Nest parity. There is no new route or migration, and the P2, P9 and P10 postings do not change.

- **Receipt details.** "Record advance" (`/sales/deposits`) and the sales order's "Record deposit" now offer:
  - **Reference** (the order dialog had no reference field before);
  - an optional **Received into** account for a functional-currency deposit, filtered the same way as Register
    Payment (`tenderAccountsFor`). A foreign deposit already picks its account. With no choice, the method's
    account mapping applies;
  - **proof files**. `customer_deposit` is a DMS record type: reading needs `payment:read`, filing needs
    `sales:deposit:record`, plus the DMS document rights. The deposit detail shows the account and an attachments
    card, and `/sales/deposits?deposit=<id>` opens a deposit.
- **Approval gates `deposit_refund` and `deposit_void`** (`DepositApprovalGate`). Neither is active until the tenant
  configures a workflow for the type, so organizations without one behave as before.
  - **Refund:** checked once the refund is valid. The first call opens a request and is refused with 403 "Deposit
    refund requires approval. Request ID: …". The approval covers **one** refund of up to the approved functional
    amount, and the refund consumes it in its own transaction (the supplier-payment H6 pattern).
  - **Void:** uses the `DocumentReversalService.requireApproval` pattern ("Reversing deposit DEP-x requires
    approval …"). The `document_reversal` separation-of-duties pair keeps the user who recorded the deposit from
    voiding it.
  - The web shows such a refusal as "Sent for approval".
- **Invoice cancel releases deposit applications.** This replaces the rule from the 2026-11-17 document-reversal
  decision that refused the cancel while a deposit was applied.
  - `POST /invoices/:id/cancel` reverses every live deposit application on the invoice through
    `CustomerDepositService.reverseApplication`: the application payment is voided (Dr AR / Cr customer deposits)
    and the amount is available on the deposit again.
  - This happens in the cancel transaction, after the `invoice_cancel` approval and the separation-of-duties check.
    The deposits are locked before the invoice, in id order.
  - The `DocumentReversal` row lists each release in `unwound` (`kind: deposit_application`).
  - Real payments and posted debit notes still block the cancel. That refusal rolls the releases back too.

### Cash-sale invoices retired (ADR-S095, 2026-11-29, V741)

Source type / kind `cash_sale` is gone (invoices, deposits, gate passes, stock and journal labels): no invoice is
created from a cash sale any more. Fiscal registration of order invoices and credit notes is unchanged, with the
provider taken from `SalesSettings.fiscalProvider`.

- **A posted credit note calls a module hook; a sale invoice's cancel can be refused for fiscal reasons** (ADR-S094
  C4b, V738; AD-5, owner instruction 2026-11-28). Details in ADR-S094 §5.5, under "As built (C4b)".
  - New `InvoicePostGuard.afterCreditNotePost(creditNoteId)`, called inside `CreditNoteService.post` after the journal
    entry, settlement and restock, before `creditnote.issued`. Sales queues the fiscal credit note of a credit note on
    a registered sale invoice. Throwing rolls the post back.
  - `POST /invoices/:id/cancel` of a posted sale invoice is refused by the sales guard while its fiscal registration is
    open (409) and once an outside authority registered it (400). Other invoices are unchanged.
- **Customer documents name their source; manual invoices can be blocked** (ADR-S094 C4, V737; AD-13 and OD-3, owner
  instruction 2026-11-28). Details in ADR-S094 §8, under "As built (C4)".
  - New column `Document.sourceKind`, written by `DocumentBuilderService`, the only class that inserts a `Document`
    row (a code-scan test enforces this). A database check requires it on sales invoices and credit notes. It is not
    serialized.
  - `POST /invoices` is `manual`. `POST /credit-notes` is `credit` when it names `reversedDocumentId`, otherwise
    `manual`.
  - The recurring job and the documents engine write their rows through ports implemented by the builder. The rows
    are unchanged.
  - Organization setting `invoicing.manualCustomerInvoices`: `allowed` (default, the Nest behaviour) or `blocked`.
    With `blocked`:
    - `POST /invoices` → 400 "Manual customer invoices are turned off for this organization: create the invoice
      from a sale";
    - `POST /credit-notes` without `reversedDocumentId` → 400 "Manual credit notes are turned off for this
      organization: a credit note must name the invoice it credits".
- **Taxed down payments are deducted, not applied** (ADR-S094 C1b, V731; accountant decisions AD-14, AD-15, AD-17
  recorded 2026-11-28 under the owner's recommended-option instruction). Nest has no down-payment invoices; these rules
  extend the Spring-only billing of sales orders. Details in `sales-postings.md` §5a.
  - An invoice line may have a negative quantity (the deduction of a down payment). Posting is sign-aware: negative
    revenue and tax lines post as debits, zero lines are skipped, a zero-total invoice posts without an AR line and is
    `paid` at once; a negative total is refused ("An invoice total cannot be negative").
  - `POST /customer-deposits/:id/apply` and `/refund` refuse a deposit registered from a down-payment invoice with VAT
    (it is deducted on the final invoice, or credited on its own invoice).
  - A credit note on a down-payment invoice credits the customer-deposit account only, with the down payment's tax,
    and consumes the deposit (refused when less is left); reversing it, or cancelling a final invoice that deducted a down payment, releases
    the deposit.
  - New post-guard hook `InvoicePostGuard.afterPost`, run in the posting transaction after the transition.
- **IPR wave 3 (stream E3; owner sign-off required).**
  - **Bill cancel issues back its receipt** (`issueBackReceipt`, linked rows, journal at the receipt's cost); refused
    when the goods are no longer on hand (inventory.md deviation 72).
  - **Undelivered lines never overstate base units.** An undelivered quantity that the line unit cannot state exactly at
    3 decimals (2 base units in packs of 3) is given in base units (no unit, factor 1, unit price per base unit); an
    exact one keeps its unit, rounded down. Base quantities use the engine's `returnBaseQuantity`.

- **IPR Phase 1a (2026-11-27, owner decision D4; owner sign-off required).**
  - **Awaiting delivery.** When the delivery order that carried a sales invoice's goods is cancelled or closed short
    with goods undelivered, the invoice's `data.stockIssuedBy` mark is replaced by `data.stockAwaitingDelivery`.
    Posting still issues nothing. The behaviour table (delivery order state × invoice state → stock effect) is in
    `fleet.md`, "IPR Phase 1a".
  - **New route `POST /invoices/:id/issue-undelivered`** (no Nest counterpart). It needs `invoice:post` and an
    `Idempotency-Key` (`@Idempotent(required = true)`), and answers 200 with the invoice, like `/post` and
    `/cancel`. The optional body is `{ "locationId" }`; without it the stock comes from the invoice's last delivery
    order's location, else the branch warehouse. It issues the undelivered quantity per line as `sales_invoice` rows.
    The undelivered quantity is invoiced − posted credit notes − net issued (all issue rows of the invoice, net of
    linked returns, plus legacy unlinked put-backs).
  - **Refusals of the new route** (plain English):
    - 400 when the invoice is not posted/paid ("... only a posted invoice can issue its undelivered goods");
    - 400 when it is not awaiting ("Invoice X is not awaiting delivery; ...");
    - 409 while a delivery order of the invoice is open;
    - 400 when nothing is undelivered.
    Lock order: invoice row (L1) → stock cells (L3–L6) → journal (L7).
  - **Credit-note restock source.** The restock now returns against every issue of the credited invoice at once:
    `sales_invoice`, `cash_sale`, and the `fleet_trip` rows of its delivery orders. Before, it used only one kind,
    chosen from the mark. The issue loop of the invoice post moved to `InvoiceGoodsService.issueStock` unchanged; F5
    adds a refusal when the stock is reserved for sales orders.
  - **F11 (IPR residual, stream H).** The vendor-bill auto-receipt values each line at `subtotal / quantity` as a
    decimal (decimal.js precision, HALF_UP), end to end. Nest (and the port until now) passed the unit cost through a
    JS number (`toNumber()`), which loses digits above about 10^10: 3 × 33,333,333,333.333333 less 10 % =
    89,999,999,999.999999 was received at 90,000,000,000.000000. The receipt's value is now the line's subtotal to the
    ledger's 6 dp, so the GRNI credit of the receipt matches the bill's GRNI debit.
  - **M-29.** Vendor bill cancel takes the supplier lock and locks the bill's `VendorBillAutoReceipt` rows before it
    reads whether a goods receipt absorbed them. A cancel racing an absorbing receipt waits for it and is then
    refused with the existing "cannot be cancelled ... matched by goods receipt" message.

- **Sales invoices and credit notes are numbered when posted** (sales readiness INV-11, owner decision 2026-11-26).
  Nest numbers a document when the draft is created (`INV-<year>-` / `CN-<year>-` from a PostgreSQL sequence, which
  leaves gaps when drafts are deleted or a post rolls back). Drafts now carry a temporary reference
  `DRAFT-INV-xxxxxxxx` / `DRAFT-CN-xxxxxxxx`; the legal number is taken in the posting transaction from a gap-free
  counter (`GaplessCounter`, V681, seeded from the highest number already issued), with the year of the issue date.
  The generic document engine uses the same counter for these two types. Vendor bills and proformas are unchanged.
- **Other INV fixes of the R6/R7 round:** a cash-sale invoice cancel goes through the invoice cancel (approval and
  separation of duties apply, INV-17); posting locks the invoice and then the customer before the credit check (INV-9);
  the invoice stock issue and vendor-bill receipt prefer the warehouse of the document's branch (INV-10); a credit note
  posts to the sales journal of the invoice it credits (INV-13) and locks both documents in id order (INV-14). The
  invoice list merges back-office and POS rows on (id, createdAt) and loads only the page (X-7, index V682).

- **Money routes require an Idempotency-Key; settlement is validated** (sales readiness R2/R2b, 2026-11-26, owner to
  approve).
  - Invoice post/cancel, credit-note create/post/allocate/reverse, customer-deposit apply/refund/void, payment
    allocations and mobile money answer 400 "An Idempotency-Key header is required for this operation so a retry can
    never charge twice." without the header (Nest accepted the call). The web always sends one.
  - Each of those routes stamps its idempotency record before commit, so a key whose response was lost replays the
    committed outcome instead of running again.
  - A payment allocation locks the document and must match direction, partner and status: inbound settles a posted
    customer invoice or debit note of the same partner, outbound-receivable a credit note, outbound a vendor bill.
    Otherwise 400 "Document X is not an open invoice of this partner" (credit note / bill for the other directions). Nest allocated to any id.
  - A credit note must credit a posted customer invoice of the same customer (checked on create and again on post, under
    the invoice lock): "The credited document must be a customer invoice", "Invoice X belongs to another customer",
    "Invoice X is S; only a posted invoice can be credited".
  - Cancelling a down-payment invoice voids its open down-payment deposit, and is refused while that deposit is applied
    or refunded.
  - The mock mobile-money gateway is off unless `app.payments.allow-test-gateway=true` (tests, demo).
  - Invoicing events (posted, cancelled, paid, credit note) are published after commit only.

- **Generated invoices are not editable; drafts can be discarded** (sales readiness R1, 2026-11-24, owner-approved 2026-11-27).
  - `PATCH /invoices/:id` locks the document first and answers 400 "This invoice was generated from sales order X;
    cancel the draft and invoice it again" for a draft whose `sourceType` is `sales_order` or `cash_sale`. The UPDATE
    only applies to a draft (`status = 'draft'`).
  - `POST /invoices/:id/cancel` on a **draft** discards it (`draft → cancelled`, permission `invoice:cancel`): no
    approval gate, no reversal record, no ledger or stock effect. Nest had no draft cancel, so a generated draft could
    never be removed and kept its order lines "linked".
  - Every draft with a commercial source runs the post guards, goods or not (previously only drafts whose stock a
    delivery issues). The sales guard compares each line with the order line it is linked to (product, variant, unit,
    quantity, price, discount, tax, amount ±0.01), refuses unlinked lines, checks down-payment invoices against their
    recorded amount, and checks a cash-sale invoice line by line against the sale.

- **Foreign-currency payments through a foreign account** (R-8, ADR-S076, owner-approved 2026-11-16). A payment in
  currency C may use a designated bank, cash or mobile-money account held in C, outside a register shift:
  - the cash line carries C;
  - an outflow is relieved at the account's carrying value;
  - the realised FX nets the document side and the cash side.

  A payment in another currency, or in functional currency, through such an account is refused. PO pay still refuses
  foreign accounts.

- **Review 2026-11-17** (owner-approved 2026-11-17;
  [audit](../audits/2026-11-17-accounting-costing-review.md)):
  - **ACR-2, V530: PO payments follow the receipt to its bill.** A PO receipt raises AP (receipt voucher), and the bill
    matched to that receipt becomes its open item. Unapplied payments made on the purchase order are applied to the
    bill, up to the receipt-priced share it takes over (`PurchaseOrderBillApplication`). Voiding the bill releases them
    back to the PO. AP ageing, open items and the AP snapshot count a billed receipt once, on the bill. Nest counted it
    on both, so the supplier could be paid twice.
  - **ACR-3: bill price and tax true-up.** A bill priced or taxed differently from the receipt posts the difference
    either way (PPV, input VAT, AP), so the ledger's AP equals the bill's residual. Before, a lower bill price posted
    nothing, and a higher one posted only the net difference.
  - **ACR-4: three-way match option.** Setting `procurement.billWithoutReceipt`. `block` is the default since the
    purchase readiness fixes of 2026-11-27 (see procurement.md); `auto_receive` (opt-in) keeps the Nest behaviour:
    the bill receives unreceived stock itself. `block` refuses the bill with 400
    `Bill line <product>: <qty> not received yet — post the goods receipt first (Purchasing settings: a supplier bill
    needs a goods receipt)`.

Owner-approved 2026-11-27:

1. **Line units (ADR-S003, V5).** Invoice, vendor-bill and credit-note lines accept `uomId` and snapshot
   `uomId` + `uomFactor` (default: the sales unit; bills: the purchase unit). Posting an invoice issues
   `quantity x uomFactor` base units (Nest issued `quantity` base units); bills receive with the line
   snapshot; credit-note restock uses it too. Bill-to-receipt matching compares base units when both lines
   carry a snapshot (`billedQuantity` is stamped in receipt-line units). An omitted `unitPrice` on a
   non-default unit defaults to its `ProductUom` price or the scaled default price. New 400:
   `Unit <code> is not enabled for sales on product <name>`.

Same as Nest, kept on purpose:

- `GET /invoices` merges manual `Document` rows and POS `Invoice` rows; manual rows always report
  `paymentStatus: "unpaid"` and `settlementStatus: "unsettled"` (Nest overwrites them in the merge), so the
  `paymentStatus` / `settlementStatus` filters only ever match POS rows or those literals.
- `GET /vendor-bills/suppliers/:partnerId/ledger` only lists bills in `draft | posted | cancelled`: a fully
  paid bill (status `paid`) drops out while its payment stays, so the closing balance goes negative.
- Invoicing writes `Document` / `DocumentLine` (documents module tables) through JDBC exactly where the Nest
  services write them through Prisma; approval gates that Nest runs outside `$transaction` run in
  `REQUIRES_NEW` so a refused request survives.

SG-0 stabilization (2026-11-06), owner-approved 2026-11-27:

- **Failed restock fails the credit note.** Nest logged a failed restock and posted anyway, so the books could credit
  goods that never came back. `POST /credit-notes/{id}/post` now answers 400 and posts nothing. Goods that are not
  coming back use `disposition=scrap`. A missing stock location fails the same way.
- **Invoice list payment status.** Nest derived `paid` or `unpaid` from the residual; the port had hard-coded `unpaid`.
  Back-office rows now also report `partially_paid` / `partially_settled`, and the filters run in SQL.
- **`GET /invoices/{id}` also opens a proforma**, read-only, so a quotation converted to a proforma can be viewed. List
  and write routes still only accept `sales_invoice`.
- **Credit note currency.** A credit note against an invoice takes that invoice's currency and rate unless it names one.

- **Credit-note restock against the invoice's own issue (R1, P1-2, owner-approved 2026-11-23).** The restock returns the
  goods against the credited invoice's issue rows — its `sales_invoice` rows; a cash-sale invoice
  (`stockIssuedBy`, source `cash_sale`) → the cash sale's `cash_sale` rows; a Fleet-delivered invoice → the
  `fleet_trip` rows of the loads of the delivery orders that carried its goods — with their lot, serial, location and
  cost (`StockReversalService.returnFromSource`). With no issue to return against (no credited invoice, or none of its
  goods issued) the post is refused (`Cannot restock <name>: … Post with disposition scrap if the goods are not coming
  back.`) instead of restocking at the POS location at today's cost. Fleet trip returns (`fleet_trip_return`) are not yet linked to the trip rows, so they are
  not netted. Tests `InventoryReturnsIdentityIT`, `CashSaleIT.creditNoteOnCashSaleInvoiceRestocksAtTheSaleIssue`.

- **`GET /customer-deposits` is server-paged** (sales re-review X-7b, 2026-11-26, owner-approved 2026-11-27). The list
  returned every deposit oldest first; every cash-sale payment adds one. It now takes `limit` (default 500, max 1000) and
  `offset`, sorts newest first (oldest first when filtered by `salesOrderId`) and sends the total in `X-Total-Count`.
  The response is still a plain array.
- **`POST /sales/rebates/accruals/{id}/settle` requires an `Idempotency-Key`** (X-1b, owner-approved 2026-11-27): it
  issues a credit note, like the other money routes of R2.

- **IIP N8: a lot-tracked invoice line ships from its branch** (branch `phase/IIP-j4`; evidence [J4](../audits/iip-evidence/J4.md)). The
  warehouse holding the lot is chosen among the warehouses of the default warehouse's branch only (the invoice's branch
  when it has one), for the line's variant; when none of them covers the line the default warehouse is kept and the
  issue reports the shortage, as a line without lots does. It searched every warehouse of the organisation and ignored
  the variant.


## Extensions beyond Nest (ADR-S005)

These are additive routes the owner asked for. Nest has no counterpart.
- `GET/POST /opening-balances`. Permissions are `opening_balance:read` and `opening_balance:post`, and the POST
  requires an `Idempotency-Key`. GL lines post as one `GEN` entry, and any difference goes to `retained_earnings`.
  Customer and supplier balances become posted invoices and bills, tagged `sourceType = opening_balance`.
- `/opening-balances/migration`, `/preview` and `/entries` ([ADR-S108](../adr/ADR-S108-opening-balances-and-migration.md),
  step 1): a company that moves from its old books sets a cut-off date, enters old customer debts and advances, and has
  them approved. Routes, permissions and rules are in the ADR. Off until `OPENING_BALANCE_MIGRATION_ENABLED=true`.
  - Once a cut-off date is set, `POST /opening-balances` answers 409.
  - An old invoice is a document with `sourceType = opening_balance`, `sourceId` = its entry and the number
    `OB-<year>-<n>-<line>`. It moves through the transitions `post_opening` and `cancel_opening`, which need no permission
    of their own and refuse every other document. No `invoice.created` or `invoice.posted` is published for it.
  - Cancelled on its own as an invoice, it takes its line along. `InvoicePostGuard.beforeCancelLocks` locks the entry before
    the invoice is locked, the order in which the entry's own reversal takes them.
  - An old advance is a customer deposit with `source = opening_balance`. It cannot be used or refunded while the VAT
    status of its line is `unknown` or `declared`, and it is reversed in its entry, not with `/void`.
  - `GET /opening-balances/summary` counts what was brought over and what waits. `GET /opening-balances/customers/{id}`
    returns one customer's old balances: `debt` and `advance` (total, how it went down, left; `added`, `other` and
    `overdue` only when there is something), `lines`, `entries` and `history`, oldest step first. 404 "Customer not found"
    for a customer of another company. `GET /opening-balances/suppliers/{id}` does the same for a supplier.
    `GET /opening-balances/entries/{id}` returns the entry's own `history`, from the audit trail (ADR, section 13).
  - An old bill is a document with `sourceType = opening_balance` as well, and moves through the transitions of the same
    names on `vendor_bill`. An old advance to a supplier is a payment with `paymentMethod = opening_balance`, without money:
    `/payments/{id}/allocations` uses it on a bill, and payment reports leave it out (ADR, section 14).
  - Bank, cash, tax and other accounts: one journal per line, with `sourceType = opening_balance` and the line's id as
    `sourceId`. It is reversed in its entry only; `POST /opening-balances/{id}/reverse` answers 409 for it. The cash of a
    till is posted and reversed only while no shift is open on it, otherwise 409 "... Close that shift first."
- **Old invoices and bills in figures (ADR-S108, step 2a),** whichever of the two ways they were entered:
  - `shared.persistence.OpeningDocument` holds the condition, the old number and the old date. Sales, tax and purchase
    figures leave such documents out: `/reports/ar/sales-analysis`, `/revenue-by-*`, `/reports/tax/*`, the sales, supplier
    and procurement dashboards, Sales → Reporting, the report centre. Their credit notes stay in.
  - Figures of open amounts keep them. `GET /invoices`, `/invoices/{id}`, `/reports/ar/aging`, `/reports/ar/outstanding`,
    the ageing CSV and the customer portal return `oldNumber` and `oldDate` for them, and only for them.
  - Without a due date they are not overdue and not in "due" of any day; the payment schedule lists such a bill last, with
    `paymentDate` null in the bucket `later`. In the report centre it is not among the upcoming payments, and the supplier
    payment and cash forecasts show it in a row "No due date" after their weeks. Aged by document date, an old balance
    counts from the old invoice, or not at all without that date. Other documents without a due date count from their own
    date, as before.
  - Sales → Reporting → Customer Receivables shows what paid off old balances in a column of its own (`collectedOld`), when
    there is any, and leaves it out of "Collected %".
  - The invoice PDF of an old invoice is titled "OPENING BALANCE", because the invoice itself is the old one.
- `GET /reports/tax/summary?from&to&branchId` (`report:accounting`) shows output tax and input tax by tax, the
  net amount payable, and a GL cross-check.
- `GET /reports/ar/customers/:id/statement[.pdf]`, `POST …/statement/email` and
  `GET /reports/ap/suppliers/:id/statement[.pdf]` (`report:ar`) build a GL-based statement with aging.
- Statements STMT-1 (2026-12-01):
  - `POST /reports/ap/suppliers/:id/statement/email` (`report:ar`) e-mails a supplier its statement. The default
    recipient is the supplier's e-mail; with neither that nor `to` it answers 400.
  - The JSON adds `partner.address` (the primary address, billing first for a customer), `currency` (the
    organization's base currency) and `statementDate`.
  - The supplier aging now uses the single AP measure (`ApOpenItemsSql`): open bills at their carrying rate, plus
    receipts not billed yet (`"PO-… (received, not billed)"`), less unapplied payments (`aging.unapplied`). Its
    `totalOpen` therefore equals the supplier's row in `/reports/ap/aging` and `payable` in
    `/procurement/suppliers/balances`. It used to count vendor bills only, in document currency.
  - The PDF is rebuilt (`StatementPdf`). It has:
    - a letterhead with logo, company contact lines and TIN;
    - a partner block (account, address, phone, e-mail, TIN);
    - a summary box with the amount due (a customer's net of deposits) and amounts formatted `#,##0.00`;
    - transactions with type and due date, plus period totals;
    - deposits, open items with days overdue, and the aging (with unapplied payments for suppliers);
    - a closing note and a page footer.
    The customer and supplier e-mails word the request to the recipient differently.
  - Web: a shared `StatementPanel` with these parts:
    - period presets (this month … all time) and a custom range;
    - Print, Download PDF, and Email (recipient and message);
    - summary tiles, transactions with balance brought forward, deposits, open items, and aging bars.
    It is used by the customer page's Statement tab (credit-exposure strip kept), a new Statement tab on the supplier
    page (`report:ar`), "Statement" row actions on both lists, and `/statements`. That page now loads partners by type
    and can e-mail suppliers too.
  - Tests: `VendorBillListIT.supplierStatement`, `StatementPdfTest`, `SalesBillingIT` (formatted PDF amounts) and
    the `InvoicingIT` route count (83).
- `GET /invoices/:id/pdf` (`invoice:read`) and `POST /invoices/:id/email` (`invoice:send`, posted invoices
  only). Sending stamps `Document.data.lastEmailedAt` and `Document.data.lastEmailedTo`.

## Status

P3b: 30/30 routes. Tests: `InvoicingIT` (invoice draft / preview / edit / post / cancel with JE reversal,
receipts with allocations + Idempotency-Key requirement + replay + void restoring the residual, credit notes,
vendor bills with stock-in + PURCH journal + supplier payment with withholding (2160) + supplier ledger + AP
aging, AR reports, tenant isolation, authorization matrix = 30 routes), `TaxCalculationServiceTest` (port of
`tax-calculation.service.spec.ts`). Parity scenario: `contract-tests/scenarios/invoicing-ar-ap.json`.

## Phase 4 additions (built, unverified)

FIN-2: `GET /vendor-bills` also takes `status` and `partnerId` (additive; other unknown parameters still answer 400).
Screens: `/vendor-bills`, `/vendor-bills/new`, `/vendor-bills/:id`, `/vendor-bills/:id/edit`, `/ap-aging`.
Test: `VendorBillListIT`. Nothing was compiled or run.

## Phase 4 supplier payment schedule (built, unverified)

PROC-4: `GET /vendor-bills/payment-schedule?partnerId&from&to` (`expense:read`), `PUT /vendor-bills/{id}/payment-schedule` (`expense:update`), table `SupplierPaymentSchedule` (V70). A plan moves no money.
Screen `/payment-schedule`. Test: `SupplierPaymentScheduleIT`. Nothing was compiled or run.

## Phase 4 tax pack (built, unverified)

FIN-3: `GET /reports/tax/pack?from&to&branchId` (`report:accounting`): 13 numbered boxes by VAT category plus a GL cross-check. Test: `TaxPackIT`. Nothing was compiled or run.
## INT-1 mobile money collections (Phase 4, built, unverified: nothing compiled or run)

Lives in `invoicing`, not `accounting`, because it creates receipts through `PaymentService` and `invoicing` already depends
on `accounting`. `MobileMoneyProvider` is the SPI, `MockMobileMoneyProvider` the only implementation (no money moves): the
last digit of the number picks the outcome (`9` refused, `8` stays pending, else successful on the first status check).
Migration `V81__mobile_money.sql` (`MobileMoneyCollection`). Permissions: existing `payment:read`, `payment:create`.

| Route | Purpose |
|---|---|
| `GET /mobile-money/settings` | provider, available, whether configured, whether a callback secret is set |
| `GET /mobile-money/collections` (`status, partnerId, page, pageSize`), `GET .../{id}` | list, detail |
| `POST /mobile-money/collections` (`Idempotency-Key`; `partnerId, amount, msisdn, accountId, invoiceId` or `documentId`, `description`) | start a collection |
| `POST /mobile-money/collections/{id}/refresh` (`Idempotency-Key`) | ask the provider now |
| `POST /mobile-money/callbacks/{provider}/{organizationId}` (public, `X-Signature` = hex HMAC-SHA256 of the raw body) | provider callback; 401 for a bad signature, 200 for an unknown reference |

The row commits before the provider is called. `pending → successful` creates one receipt (Dr mobile money account, Cr
receivable, method `mobile_money`, reference = our reference) under the row lock, so polls and callbacks cannot post twice.
`pending → failed` posts nothing. Reversal is the existing `POST /payments/{id}/void`. `MobileMoneyPollJob` polls pending
collections older than a minute (`MOBILE_MONEY_POLL_CRON`, ShedLock). The number is stored masked. Screen:
`/payments/mobile-money`. Config: `MOBILE_MONEY_PROVIDER`, `MOBILE_MONEY_URL`, `MOBILE_MONEY_API_KEY`,
`MOBILE_MONEY_CALLBACK_SECRET` (empty refuses every callback).
## Credit control (SALES-1)

Status: built, not compiled or run. `CreditControlService` (exposure, `assertCanSell`, `assertNotOnHold`, overrides),
`CreditControlController` at `/credit-control` (`credit_control:read|manage|override`), table `PartnerCreditOverride`
(V61). `POST /invoices/:id/post` calls `InvoiceService.postChecked`; `InvoiceService.post` is unchanged for opening
balances. Screen: `/credit-control`. Test: `CreditControlIT`.

## Sales analysis (SALES-5)

Status: built, not compiled or run. `GET /reports/ar/sales-analysis` (`report:ar`, `SalesAnalysisService`), screen
`/reports/sales-analysis`. Test: `SalesAnalysisIT`.

## Tax groups, several taxes per line, withholding and reverse charge (ADR-S071, built)

These are Spring-native extensions. Lines that use none of them behave exactly as before. See
[ADR-S071](../adr/ADR-S071-tax-groups-withholding-reverse-charge.md).

- **Line taxes:**
  - Invoice, vendor bill and credit-note lines accept `taxIds` (ordered).
  - A single `taxId` may now name a group or a reverse-charge tax.
  - Such lines store `DocumentLine.taxIds` and a `DocumentLineTax` breakdown, and render `taxIds` and `taxes` (taxId,
    name, code, kind, rate, base, amount, sequence).
  - GL posts one tax line per tax account.
- **Vendor bills:**
  - `withholdingTaxId` on create and update adds the withholding tax to every product line.
  - Posting credits AP net of withholding and credits `withholding_payable`.
  - `Document.withholdingAmount` (shown only when not zero) holds the withholding, and the residual is net of it.
  - An issued `WithholdingCertificate` is written per withholding tax and cancelled with the bill.
  - Reverse-charge taxes post Dr `tax_receivable` / Cr `tax_payable` and add nothing to the payable.
- **Payments:**
  - A customer receipt may carry `withholdingAmount` (+ `withholdingTaxId`, `withholdingCertificateNumber`): Dr cash
    net, Dr `withholding_receivable` (1455, created on first use), Cr AR gross, and a received certificate.
  - A supplier payment cannot withhold on a bill that already withheld.
  - Manual supplier-payment withholding writes an issued certificate.
  - Voiding a payment cancels its certificate.
- **Routes** (`withholding:read` / `withholding:update`):
  - `GET /withholding-certificates`;
  - `GET /withholding-certificates/report`;
  - `GET /withholding-certificates/:id`;
  - `PATCH /withholding-certificates/:id`.
- **Tax summary and pack:** read breakdown lines per tax. Reverse charge counts as output and input.
