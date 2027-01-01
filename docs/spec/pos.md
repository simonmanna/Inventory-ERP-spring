# POS (cafe vertical) — `pos`

| | |
|---|---|
| Phase | P5 |
| Nest source | `reference/nest-api/src/modules/pos` |
| Routes | 219 — full table: [generated/pos.md](generated/pos.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.pos` |

## Purpose

Terminal checkout, open tabs per table, orders with kitchen firing, split bills, table management (merge/transfer/split), reservations, menu (categories, items, variants, recipes, accompaniments), modifiers and combos, kitchen stations and KDS, holds, PIN login and manager overrides, shift handover, loyalty, store credit and customer tabs, stock posting jobs and monitor, receipts/bills/KOT printing (ESC/POS), POS reports (X/Z and 15 others), digital QR menu with public ordering.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| terminal | `/pos`: settings, operation-approval, payment accounts/methods, checkout (idem), sales/:id/void (idem), lookup |
| tabs | `/pos/tabs/:tableId`: get, items (append), save (version lock), fire-kitchen, settle (idem); `/pos/orders/:id/resume|settle` |
| orders | `/pos/orders`: list, by-table, open, get, milestones, quote, create, PUT/POST items, void item, fire-kitchen, move, merge, cancel, reopen, invoice |
| billing | `/pos/invoices/:id/payments|credit|refund|write-off` |
| split bills | `/pos/tabs/:tableId/split*`, `/pos/split-bills/:billId/*` (item/even/percent) |
| tables | `/pos/tables`: CRUD, stats, stream (SSE), status, assign-waiter, merge/unmerge, transfer, transfer-items, split-bill, attach-sale; zones CRUD + restore |
| reservations | `/pos/reservations`: CRUD, seat, cancel, no-show, complete (+ crons) |
| menu | `/pos/menu`: categories, items (availability, bundle, hard delete, restore), variants, accompaniment groups/options + sales report; QR sessions and online orders; `/menu/public/*` (public) |
| modifiers | `/pos/modifiers`: groups, modifiers, combos, product/menu-item bundles, sales report |
| kitchen | `/pos/kitchen-stations` CRUD/seed/reorder; `/pos/kds` tickets, stream (SSE), transitions, priority, assign, send-to-kitchen; `/pos/kds/reports` |
| staff on terminal | `/pos/auth` staff, pin-login, logoff, change-pin/password; `/pos/override` pin/verify; `/pos/shift/handover` (idem) |
| holds | `/pos/holds`: create, list, get, recall, delete, notes |
| loyalty & credit | `/pos/loyalty/*` program/balance/earn/redeem, store credit issue/redeem, customer tab open/charge/settle; `/pos/customers/:id/statement|credit`; `/pos/credit/open` |
| posting monitor | `/pos/posting-monitor`: counts, jobs, retry, exceptions assign/resolve |
| reports | `/pos/reports/*` (x-report, z-report, sales-by-hour, top-items, sales-summary, sold-items, sales-report, order-report, cashier-report, cashier-shift-summary, waiter-report, item-sales, items-by-server, items-by-group, filter-options), tables utilization/revenue, reservations |
| receipts | `/pos/receipts/*`: list, get, pdf, text, print, email, reprint, print-bill, print-additional-bill, reprint-bill, print-kot, print-closing-statement, receipt settings |

## Business rules to reproduce exactly

1. Every order/checkout requires an open cash session for the register (verbatim error).
2. Order mutation policy (`order/order-mutation-policy.ts`): removing lines already sent to the kitchen (void, cart edit, cancel, empty save, item transfer) requires `pos:void`, a meaningful reason (≥ 3 chars, not a placeholder like "n/a"), and a manager PIN override with `pos:override` (grant bound to the operation key).
3. Billed orders cannot be edited or reopened; only cancelled orders can be reopened.
4. Merge (tables or orders): both open and unbilled, no order-level discount on the merged order, no split bills in progress, same open session, not into itself, not onto an out-of-service table. Whole-order void lives in the "More" menu (commit a6444fa).
5. One open tab per table (DB constraint) — map violation to the Nest message. `PUT /orders/:id/items` uses `version` (409 on mismatch); offline replay uses append-only `POST items`.
6. Line signature (`order/line-signature.ts`): identity of a line = item + variant + modifiers + accompaniments + notes; used to merge quantities and compute KOT deltas.
7. Pricing policy (`pricing-policy.ts`): discount authority by permission/limits, price override needs `pos:price_override`; credit sales check `creditHold`/`creditLimit` and fail closed.
8. Stock policy per item/setting: `block` rejects when insufficient, `warn` returns warning, `silent` proceeds. Stock is posted asynchronously: `StockPostingJob` with recipe snapshot (`InvoiceItemRecipeIngredient`), drained every 30 s with claim token + SKIP LOCKED, retries, failures → `InventoryException` (posting monitor).
9. Refund/void: reverse GL, restock per recipe snapshot, take cash out of the drawer (cash movement), write `PosRefund`; partial line refunds online only.
10. Printing lifecycle (`pos-print-lifecycle.service.ts`): copy numbers, `kotPrintedQty`/`billPrintedQty` deltas, cancel-KOT on void after firing, closing statement asked inside shift-close dialog (commit fb03b13).
11. KDS ticket status machine: new → preparing → ready → served; cancelled. Bulk transitions validate each ticket.
12. Reservations: no-show job marks overdue reservations; seat links reservation to table/order.
13. Table status: available, occupied, reserved, out_of_service (cleaning removed by last migration — check).
14. Receipts settings and printer config are `Setting` keys (`pos.printerHost`, `pos.printerPort`, `pos.printerWindowsName`, ...).
15. System connection mode "offline (local-only)" skips connectivity checks (commit 4ad9735) — a setting the client reads.

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

`order.*`, `invoice.*`, `kitchen.ticket.*`, `table.*`; table and KDS SSE streams are fed from after-commit events.

## Scheduled jobs

reservation-no-show 1 min, reservation-refresh 5 min, stock-posting-drain 30 s, stock-posting-health 5 min.

## Notes and pitfalls

- Largest module (219 routes, 21k LOC). Split into PRs: settings/lookup → menu/modifiers → tables/zones/reservations → orders/tabs → checkout/billing → split bills → KDS → receipts/printing → loyalty/credit → reports → posting monitor → public menu.
- Read `docs/legacy/POS_TRANSACTION_FLOW.md` and `docs/legacy/POS_RUNBOOK.md` before starting.
- Port the 37 POS spec files; then run `reference/e2e/pos-sell-loop.spec.ts` against Spring.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — none needed: services are JdbcClient SQL
- [x] DTO records with Bean Validation mirroring class-validator rules (untyped Nest bodies stay unvalidated maps)
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported; integration tests; authz + tenant isolation tests (see Status for what is not ported)
- [ ] Parity scenarios `contract-tests/scenarios/pos-*.json` — written, not yet run against a live Nest
- [x] Web screens for this module work against Spring (no console errors) — walkthrough 2026-10-24, see
  "Exit-criteria runs"; QR ordering (`/menu/public/*`) still needs a JWT, see below
- [x] `docs/PORT_STATUS.md` updated

## Deviations

**Second currency on receipts** (owner request 2026-12-26; not in Nest). Company Settings → General → "Second Currency on
Receipts" (`PUT /settings/company` `receiptCurrencyCode`, `""` = none, absent = unchanged; setting
`receipt.secondCurrency`, off by default). Receipts (text, HTML, PDF), bills and additional bills then print one row under
the total: `In USD (at 4,500):   USD 22.22`. The rate is the one at which the tills take the currency (ADR-S106), else the
company's exchange rate for sales; without either no row is printed. A sale keeps the rate of its own time, also on a
reprint; an open order uses the rate of now. `GET /pos/settings` → `receipt.equivalent` gives a web till what it needs to
print the row itself. The figure is information only: nothing is stored or posted. The Android till
prints the same row: the `settings` pull carries `pos.receiptEquivalent` (`{currency, rate, decimals}`, `{}` = none), and a
sale keeps it on the phone (Room version 18, `local_sales.secondCurrencyJson`), so a reprint says the same. Tests:
`PosReceiptEquivalentIT`, `bill-text.test.ts`, `EscPosTest`, `ReceiptEquivalentSaleTest`.

- **Company time zone ([ADR-S105](../adr/ADR-S105-company-time-zone.md), awaiting owner approval).** Receipts, kitchen
  peak hours, reservations, table reports and order filters use the company's day. The trading day of till reports
  still starts at 06:00; since 2026-12-26 it covers refunds, orders and shifts too ("Retail day, end to end").

INV-prod (2026-12-19, approved with the plan): saving a menu recipe or a combo with a stocked product that has
variants, without naming the variant, is refused: 400 "Choose a variant for <product>" (before, the sale was paid and
its stock issue failed). A menu item that does not track stock may leave it open until tracking is switched on. The
same answer is given when a manufactured product with variants is turned into a menu item. The till no longer re-checks
stock when it bills order lines whose goods were already issued; a line added after the issue is still checked.

R-series — retail till (2026-12-01, audit `docs/audits/2026-12-01-pos-retail-readiness.md`, contract and the full
deviation list in `docs/spec/pos-retail.md`; **approved by the owner 2026-12-01**): whole-currency bills and refunds with a
`rounding` line, optional cash rounding, offline discounts / price changes flagged instead of dead-lettered, loyalty
earn restricted to `partner:update` and reversed on refund, refund cash only from the caller's drawer (or
`cash_session:cash_out`), price override / pricelists / tax-exempt customers, serial / lot / expiry capture at the till,
no-sale approval, return window, refund to store credit, POS invoices on the fiscal outbox (EFRIS adapter, default
`none`), receipt header from the organisation, invoice-number year in the org timezone, hardened `/pos/lookup`.

IIP stage J1 — POS ↔ stock (branch `phase/IIP-j1`, audit `docs/audits/2026-11-30-inventory-integration-audit.md`;
P1-B and the offline ATP rule **approved by the owner 2026-11-30**):

- **P1-B: a partial void wastes only the fired units it takes.** A partial void takes the unfired units first
  (`kitchenPrintedQty` drops to `min(fired, remaining)`, as before), so kitchen waste is now
  `max(0, asked − (quantity − fired))`, not Nest's `min(asked, fired)`, which wasted units that were never cooked. A
  cancel wastes the fired units still on the line. `KitchenWaste.Line` quantities are decimals (were doubles).
- **P1-A: a tab with a split bill (any status but `void`) is frozen.** Void, cancel, add / save items, move, merge
  (either side), table split, item transfer, table transfer and table merge answer 400 `Split in progress — settle or
  cancel the split before changing this order.` (the existing `saveTabItems` message; an absorbed table merge keeps its
  409). Nest allowed them, so the split's lines could be billed, issued or wasted twice.
  IIP R1 (P3-3): once no split bill is open (some settled, the split then cancelled), a line's units that no settled
  bill took may be voided; a void reaching settled units answers 400 `Those units were paid on a split bill and cannot
  be voided`, and when the settled bills then cover every line left the tab closes (as the last split settle closes
  it). Cancel, add / save, move, merge and the table operations stay refused while any split bill is open or settled.
- **R1 (P3-2) restock refund order of checks:** a `restock` refund checks the reason and the manager approval before
  it posts the sale's pending stock (X-6 drain), so a refused refund posts nothing. An `abandoned` stock-posting job
  is not pending for the offline refund either (it no longer holds the restock as `offline_held_posting`).
- **R1 (P3-1):** the `offline_atp_shortfall` flag carries the selling device, branch and order (`deviceId`,
  `branchId`, `documentType = pos_order`, `documentId`, `documentCode`), and `GET /sync/stock-discrepancies` accepts
  `kind=offline_atp_shortfall`.
- **P2-1: POS ATP and the invoice reservation use the till's location** (session register location, else register
  location; the default warehouse only without one), as the stock issue does. Under `inventory.atpMode = strict` an
  offline replay (`sale.checkout`, `tab.settle`) that is short is accepted and flagged (`InventoryException` kind
  `offline_atp_shortfall`, listed on the offline discrepancy report) instead of refused (owner decision 3, ADR-S083 S4).
- **P2-2: kitchen waste issues combo components and paid modifier / accompaniment components** from the same snapshot
  the sale's stock job freezes (`PosStockSnapshot`), and at the location the sale issues from (the register's location
  when the session has none on its own; a session-less tab: its branch's single till location, else the POS default).
- **X-6: an online restock refund drains the sale's pending stock jobs first**, then restocks what was issued. An
  `abandoned` job no longer blocks the restock: only the units actually issued (linked rows) come back.
- **P2-4: an offline `tab.settle` replays under `OfflineReplay`**, like `sale.checkout`.
- **X-10: a kitchen waste that can be neither issued nor recorded as an exception refuses the void / cancel** with
  503 `Kitchen waste could not be recorded — try again in a moment` (the change rolls back whole). Before, the failure
  was deferred to after commit and, if that failed too, only logged.

POS restaurant W8b — tips (ADR-S100, branch `phase/R-pos-w8-tips`, **approved by the owner 2026-11-30**; a new
feature, no Nest equivalent):

- **Tips on POS payments and their pay-out.** Optional `tip` on checkout / settle / split-bill settle / invoice payment
  (additive request field; the response gains `tip` only when one is taken); two new routes `GET /pos/tips`,
  `POST /pos/tips/payout`; new capability key `tips`; X/Z gain `tips*` totals only for a shift with tips. Tips are a
  liability (2190), never revenue. Cash tips and tip pay-outs are also counted in `payInsTotal` / `payOutsTotal`.

POS restaurant W8a — service charge (ADR-S099, branch `phase/R-pos-w8-service-charge`, **approved by the owner
2026-11-30**; a new feature, no Nest equivalent):

- **Optional service charge on POS bills.** Off by default (then nothing changes). When the `serviceCharge`
  capability and the `pos.serviceCharge` setting are on, POS billing adds one `InvoiceItem` (`lineKind =
  service_charge`) credited to Service Charge Income 4150, with VAT when taxable. Additive response fields only:
  `serviceCharge` on the quote and on the split state's `summary`, `totals.serviceChargeTotal` on X/Z, new optional
  quote inputs `tableId` / `orderType`, new settings key and capability key. A web till of an older build that quotes
  without the charge gets the existing 400 "The price changed…" until reloaded.

POS restaurant readiness W8 split rounding (branch `phase/R-pos-w8-split-rounding`, **owner decision 2026-11-30**):

- **Split bills are in whole currency units.** Nest's equal split (whose route always failed with a 500) priced each
  bill's share as fractional quantity × price, so 35,000 UGX split 3 ways was 11,666.662 / 11,666.662 / 11,666.676 and
  change and the drawer carried fractions. Each bill's share of a line is now rounded half-up to the organisation
  currency's decimals, and once the whole line is assigned the last bill takes the remainder, so the bills add up to
  the tab exactly (11,667 / 11,667 / 11,666). The share keeps its quantity; the amount is carried by a whole unit
  price and a fixed discount (reason "Split rounding" when the line had none), raised above the menu price only when a
  share was rounded up. Whole lines on one bill are unchanged. With tax-exclusive prices each bill rounds its own VAT,
  so the bills' VAT can differ from the whole tab's by the rounding.
- **A split takes the tab's Order lock.** `split/equal` and `bills` lock the Order row and re-read the tab, as the
  settle does, so a split and a full settle can no longer both succeed.
- **Kitchen tickets of a table order are labelled "T101 · ORD-…"** (Nest: the order number), so the waiter's "Ready"
  badge and the KDS name the table.

POS restaurant readiness W7 (PR #114, **approved by the owner 2026-11-30**):

- **Per-customer locking of loyalty, store credit and customer tabs.** Nest read and wrote these balances without a
  lock (lost updates, double redemption). Each points, credit and tab write now takes a transaction-scoped
  per-customer lock; points ledger rows are stamped strictly after the customer's newest row. Routes, messages and
  single-call results are unchanged; only concurrent calls for one customer now run one after the other.
- **Store credit and customer tabs are reused / reactivated instead of a second row** (W8, branch
  `phase/R-pos-w8-credit-tab`, approved by the owner 2026-11-30). `StoreCredit` and `CustomerTab` are unique per
  `(organizationId, partnerId)`; Nest inserts a second row once the first is spent / settled to 0 and gets 409. Under
  the W7 customer lock:
  - `issueCredit` finds the customer's row whatever `isActive` is; an inactive row is reactivated (`isActive = true`),
    its ledger history kept and the issue added to its balance. Its old `expiresAt` is cleared, because a new issue
    carries no expiry (as on a new row). An active row's expiry is not touched.
  - A refund to store credit (`PaymentService`, outbound `store_credit`) that leaves an inactive row with a positive
    balance reactivates it and clears its old expiry the same way. Inbound use is unchanged.
  - `tab/open` and `tab/charge` with no open tab reopen the customer's closed tab (`isOpen = true`, `closedAt = null`,
    `openedAt = now`), keeping its balance, ledger and credit limit (`tab/open` replaces the limit only when the request
    sends one, and sets `cashSessionId` from the request).
  - Routes, response shapes and messages are unchanged.

IPR Phase 2, stream C (branch `fix/ipr-2`, **pending owner sign-off**):

- **GL-3: closing an integrity finding.** `POST /pos/posting-monitor/exceptions/:id/resolve` on a finding of kind
  `integrity_*` also needs `inventory_valuation:manage` (403 "Closing an inventory integrity finding needs the
  inventory_valuation:manage permission"); for a value finding (`valuation_vs_subledger`, `valuation_vs_gl`,
  `valuation_vs_gl_by_product`) it re-runs the value checks and refuses while one fails (400 "The integrity check
  <key> still fails (<n> row(s); <note>). Correct the cause, then close the finding."). Other kinds unchanged.

Approved by the owner 2026-11-23 (inventory hardening R4, workflow integrity, release gate G1;
[review](../audits/2026-11-22-inventory-review.md) P1-11, P1-12):

- **`at_confirmation` and `at_fulfillment_complete` are deprecated.** `PUT /settings/inventory.stockPostingTiming` with
  either value → 400 `Setting 'inventory.stockPostingTiming' value '<v>' can no longer be selected: …` (the same
  registry mechanism as `at_fulfillment_start`, but a stored value still reads as itself: `SettingRegistry.coerceStored`).
  `GET /settings/effective` adds a `warning` field to the row when the effective value is deprecated. Data check (h2)
  lists the organisations still on one. Known limits that stay with these timings: a line added after the order's job
  posted, or a quantity raised on a posted line, is not issued; a merged / split order keeps its original issue (the
  orders that take its lines issue nothing for them).
- **One stock-posting job per sale.** Key `sale:<orderId>` (`sale:<invoiceId>` without an order) whatever the trigger.
  Before inserting, a job of the same sale in any status and keyed either way (also the old `<trigger>:<invoice|order>`
  keys, which are not migrated and keep running) prevents a second one; when the invoice arrives it is attached to the
  order's job instead. A timing change between the order and its bill can no longer issue twice.
- **Order cancel** (every path — `POST /pos/orders/:id/cancel`, `/orders/:id/cancel`, sync — through a side effect of the
  `order.cancel` workflow transition, in the cancel transaction, lock order order → job → stock):

  | state at cancel | behaviour |
  |---|---|
  | job pending | abandoned (`status = abandoned`, `lastError` `Order cancelled; nothing was issued`); no stock moves |
  | job processing | the cancel waits for the job row lock (`FOR UPDATE`), then applies the rule for what is posted; a runner still holding the old claim posts no further line (`postOnce` requires `processing`) and cannot complete the job |
  | posted | every issue row of the order (`pos_order` / `menu_recipe` under the order id, `pos_invoice_combo` / `pos_invoice_extra` under its line ids) comes back via `StockReversalService.returnFromSource` at its original cost, lot and serial, `reversal_in` rows under `pos_order_cancel` naming the row (`reversesLedgerId`), GL Dr stock / Cr COGS at that cost; the job is abandoned with the count |
  | partially fulfilled | only the lines the job issued come back; the failed lines never issue and their open exceptions are discarded |
  | partially returned | issued − already returned (the `reversesLedgerId` netting of `returnFromSource`) |

  The job worker re-checks under the job lock: a job whose order is cancelled (not superseded) is abandoned, never
  posted. Reopen revives the jobs a cancel abandoned (pending, from the start). A split / merge (`supersede`) does not
  reverse: its goods are still sold through the orders that took its lines.
- **Kitchen-voided line: issued once.** Voiding a line the order's job already issued returns the voided share of what
  the line still has issued (`pos_order_void`, original cost / lot / serial, needs the new `sourceLineId` = order line
  on POS issue rows, written from R4 on); the fired part then goes to kitchen waste as before. Net: a fired, voided unit
  is issued once (as waste), an unfired one is returned. A job running while a line is voided re-reads the line under
  the job lock and issues its current quantity (none when voided). Lines issued before R4 carry no `sourceLineId` and
  are not returned by a void (the order cancel still returns them).
- POS Z / GL reconciliation nets `pos_order_cancel` / `pos_order_void` returns like refund restocks.
- Tests: `OrderCancelStockIT` (one per row above, job key, deprecated timings), `SyncInventoryReplayIT` 7 (held
  refund), `KernelUnitTest.settingRegistry`.

Approved by the owner 2026-11-17 (accounting and costing review,
[audit](../audits/2026-11-17-accounting-costing-review.md)):

- **ACR-17: abandon a failed stock-posting job.** New route `POST /pos/posting-monitor/jobs/:id/abandon` with body
  `{note}` (`pos:override`). Nest had no way out: resolving the exceptions left the job failed, and that blocked the
  period close for ever.
  - Only a `failed` job can be abandoned (compare-and-set).
  - The note records how the sale's stock and cost of sales were corrected instead.
  - The job keeps its error and history and is never claimed again. Its open exceptions are discarded with the note.
  - Messages:
    - 400 `A note of at least 10 characters is required — record how the sale's stock and cost of sales were corrected`
    - 404 `Stock posting job not found`
    - 400 `Only failed jobs can be abandoned (this one is <status>)`
    - 409 `Stock posting job changed while abandoning (now <status>)`
  - Web: the Posting Monitor's Abandon dialog and an `abandoned` filter.

Approved by the owner 2026-11-20 (landed-cost report corrections, discrepancy 2):

- **POS refund journal in the receipt's currency.** `POST /pos/invoices/:id/refund` posts its journal (`pos_refund`)
  with the receipt's `currencyId` and `exchangeRate`, as the sale journal (`pos_invoice`) does. Nest posted it with no
  currency, so a foreign-currency receipt's refund reversed revenue, tax and AR at nominal = base. POS checkout only
  issues base-currency receipts (rate 1), so the change only affects legacy or imported receipts; the payout payments
  are unchanged. Test: `SalesReturnsIT.refundJournalAtReceiptRate`.

Owner-approved 2026-11-27:

1. **Invoice-item unit snapshot (ADR-S003, V5).** `InvoiceItem` gains `uomId` + `uomFactor` (the product's
   sales unit at billing); stock issue uses the snapshot. Order lines are unchanged. Quote/prepared-line
   payloads gain `uomId` / `uomFactor`.

Approved by the owner (`phase/inv-hardening`, [inventory deviation](inventory.md#deviations) 19):

2. **Stock-posting drain dates COGS at the sale.** Stock moves and COGS of a drained sale use the invoice `issueDate`
   (else the order's `createdAt`); a date in a closed / locked period posts today with a ledger note.

Approved by the owner (decision D4, 2026-11-15, [ADR-S072](../adr/ADR-S072-pos-variant-and-posting-integrity.md)):

3. **POS product variants (V-1, V-2).**
   - A product line's `variantId` (a `ProductVariant`, ADR-S058) is issued and restocked as that variant. Nest
     issued the parent product.
   - Its price is the variant's fixed price, else the product price plus the attribute extras. Nest used the fixed
     price only.
4. **Per-line stock posting (S-1 / R-B).**
   - Nest ran one transaction per job with a savepoint per line. A line failing inside `StockService.issue` rolled
     back the whole sale.
   - Each line, and each paid modifier or accompaniment, now commits on its own together with its key in
     `postedLineKeys`.
   - A failed line is an open `InventoryException`, and the job stays retryable.
5. **Kitchen waste (V-3).**
   - A plain product is wasted in the line's sales unit and with its variant.
   - Each line runs in its own transaction.
   - A failure is recorded as an `InventoryException` (kind `kitchen_waste`). Nest only logged it.
6. **POS posting timing and refund (T-1).** Built in Phase I5 (ADR-S072 addendum): an order-timed job takes its
   order's invoice when there is one, else posts against the order (`pos_order`); refunds restock from either.
7. **Retry a pending posting job (owner request, 2026-11-15).**
   - `POST /pos/posting-monitor/jobs/{id}/retry` also accepts a `pending` job: it runs on the next drain with a fresh
     attempt budget. Lines already posted stay posted once (`postedLineKeys`).
   - Nest accepted failed jobs only. The refusal message is now "Only failed or pending jobs can be retried (this one
     is <status>)".
   - The retry is a compare-and-set: a job that changed in between gets 409 "Stock posting job changed while retrying
     (now <status>); refresh and try again" (review R3).
8. **Availability check and reservations per variant, in base units (review R2).** The `strict` / `pre_invoice` check
   and invoice reservations use the line's product-variant quant and base-unit quantities; the "need N" in "Low stock
   for …" is in base units. Nest read the parent product and compared sale units with base units.
9. **Every posting runner claims the job (review R3).** The shift-close and sync close drains claim a job before
   running it, like the worker; a job held by another runner is skipped.
10. **A retried line closes its exception (review R4).** The line's open `InventoryException` is resolved
    automatically (note "Posted automatically when the stock posting job retried this line") when the retry posts it.
11. **A counter checkout fires the kitchen after its invoice (review N7).** A checkout refused at invoicing leaves an
    unfired order; cancelling it records no kitchen waste. ADR-S072 item 10.
12. **Offline sale with an unconvertible unit is kept (owner decision 1).** A `sale.checkout` replayed from the
    device keeps the line's unit with no frozen factor; the availability check and reservations skip it and its stock
    line fails at posting (retry, then quarantine with an `InventoryException`) until the unit converts. Online POS
    still refuses such a sale. ADR-S072 addendum (decision 1).
13. **An online sale of a product with variants names the variant (review M-9).** 400 "Choose a variant for
    <product name>" unless the till's location still holds no-variant stock. Offline replays, rental and repair lines
    are not checked.
14. **A refund restocks the variant the sale issued (review M-10).** A pre-ADR-S072 sale that issued no variant
    restocks the no-variant stock.
15. **Offline sale priced differently by the device is kept (owner decision 1, Phase I6).** On a `sale.checkout`
    replay (`OfflineReplay`), a non-credit sale whose `expectedTotal` or tender sum differs from the server total is
    applied at the server's catalog price instead of failing on every retry: the stale `expectedTotal` is dropped; an
    overpay is trimmed off the cash legs (then other legs, last first) and `amountTendered` kept for change; a shortfall
    is settled partially (`allowPartial`, replay only) and the invoice is created with `paymentMode = credit`, so the
    residual stays on account and does not block the shift close. Order and invoice notes get "Offline price
    difference: device charged X, catalog price Y", an `AuditLog` row (`Invoice update`, `kind:
    offline_price_variance`) records the variance, and the push result carries `priceVariance`. Online checkout still
    refuses with "The price changed. Refresh the quote before payment." Test `SyncDeviceIntegrityIT`.
    Since 2026-12-24 a sale on account is kept too, at the server's price and also beyond the credit limit, and put up
    for review (`docs/spec/pos-retail.md`, "Wholesale and sales on account without a connection").

16. **A refund restocks against the sale's own issue rows (IPR 1d SW-1 / X-5; awaiting owner approval).** A restock
    refund returns the refunded share of what the line still has out (its issue rows by order line / invoice item,
    net of earlier returns such as a line void), through the engine's linked return: each product and recipe, combo or
    extra component comes back to the location, lot and serial it left, at its issue cost, with `reversesLedgerId`.
    Before, the restock was the gross issued quantity × refunded / sold, to the sale location, into a new lot: a void
    followed by a refund restocked the voided units twice. A part refund of a plain serial-tracked line is 400 "Tracked
    returns require an identified stock return; …". Lines sold before R4 (issue rows without a source line) keep the
    old proportional restock.

17. **Refund restock shares (IPR review blocker + 1d pre-R4 cap; awaiting owner approval).** A linked refund restock
    returns `issued × refunded / line quantity` of each product, capped by what is still returnable; it returns
    everything still returnable only when every earlier refund of the line was a restock. Before, a `waste` /
    `no_return` refund counted in `refundedQty` but restocked nothing, so a later restock refund brought back phantom
    units. The proportional path for lines sold before R4 is capped by what the sale still has out (issue rows net of
    linked returns and of unlinked refunds, voids and cancels of the sale).

18. **Stock timing change no longer loses a sale (IPR X-8).** When an order closes billed and has no stock-posting job
    (billed under `at_payment` or an order-level timing, closed under `at_invoice`), the close enqueues its one job
    (`postingTrigger = timing_catch_up`). Not for `manual` or the fulfilment timings.

Post-parity additions (no Nest counterpart, explicitly labelled):

- **Rental POS mode** (owner-approved): `PATCH /pos/settings` accepts `posMode` = `rental` in addition to Nest's
  `cafe | retail`, so the web Rental terminal can be selected. The 400 message for other values lists all three
  (`posMode must be one of the following values: cafe, retail, rental`).

- **Sales returns register** (`SalesReturnsController`, `/returns`): read-only routes over the immutable `PosRefund`
  events — `GET /returns` (paged, filters `search`, `channel` = `retail|restaurant`, `stockDisposition`, `dateFrom`,
  `dateTo`; extra `summary` {count, amount}), `GET /returns/:id` (lines, payouts, journal entry),
  `GET /returns/invoices?search=` and `GET /returns/invoices/:invoiceId` (returnable sales with remaining qty per line),
  `GET /returns/registers` (open cash sessions for a cash payout). Reads need `pos:read`; preparation routes need
  `pos:refund`. Creating a return still goes through `POST /pos/invoices/:id/refund` — no new write path, no schema
  change. Channel is derived: a sale with any menu-item line is `restaurant`, otherwise `retail`. `returnNumber` is
  `<invoiceNumber>-R<n>` (n = order of the refund on that invoice). Web: POS Returns in the Point of Sale menu.
  The 5 routes live in the `pos` package, so the `PosSaleIT` authorization matrix covers 224 routes
  (219 ported + 5 returns).

- **Cash-drawer openings** (LP2b, owner decision 2026-11-19; ADR-S077). `POST /pos/cash-drawer/openings`,
  `cash_session:open` (the permission of `POST /cash-sessions/movement`), `Idempotency-Key` required, answers 200 with
  the stored row. Body `{ reason, sessionId?, cashRegisterId?, note?, referenceType?, referenceId?, occurredAt? }`:
  `reason` is one of `sale`, `refund`, `cash_movement`, `no_sale`, `float`, `other`; `note` at most 500 characters;
  `referenceType` (`invoice`, `refund`, `cash_movement`) and `referenceId` name the sale, refund or movement the opening
  belongs to and come together ("referenceType and referenceId are given together"; an unknown one answers 404 "The
  referenced invoice was not found"). The till is the session's register, else `cashRegisterId`, else the caller's one
  open shift ("No open cash session" 404; "You have shifts open on more than one register; choose the shift" 400).
  A `no_sale` needs the caller's own open shift on that till: "No open cash session" (404), "Session is not open"
  (400), "This cash session belongs to a different cashier" (403), "No open session on this register" (404). Any other
  reason is linked to the shift open on the till when there is one, and may be recorded with none when
  `cashRegisterId` is given ("Cash register not found" 404 for another organization's till). Each opening is one
  append-only `CashDrawerOpening` row (V578, tenant policy), audited (`CashDrawerOpening create`), and announced on
  commit as `pos.cash_drawer.opened` (`organizationId`, `openingId`, `cashRegisterId`, `cashSessionId`, `userId`,
  `reason`). Offline tills push the same thing as the sync op `cash_drawer.open` (`docs/spec/sync.md`). Loss
  prevention projects every row as `cash_drawer.opened` (`docs/spec/loss-prevention.md`). Web: "No sale" on the cash
  register page while a shift is open; Android: "No sale (open drawer)" on the More screen. Test `PosCashDrawerIT`.
  The `PosSaleIT` authorization matrix counts 226 routes.
  AI-0 (ADR-S102): the Android till also pulses the drawer (`EscPos.openDrawer`, ESC p) on its receipt printer after a
  no-sale is recorded and with the receipt of a sale that has a cash leg. The record comes first; a printer that does
  not answer never undoes it.
- **Cart line removals** (AI-0, ADR-S102; no Nest counterpart, no route). An Android till keeps its cart on the device
  until checkout, so a line taken off before it reached the kitchen left no record. Removing a line, lowering its
  quantity and clearing the cart now queue the sync op `sale.line_removed` (one op per action; a cleared cart carries
  every line) on the open shift; with no open shift nothing is queued. Payload `{ sessionId?, cashRegisterId?, cartRef?,
  billPrinted?, lines: [{ action, previousQuantity, newQuantity, unitPrice?, menuItemId?, productId?, description? }] }`
  (at most 200 lines; `action` `removed`, `reduced` or `cleared`; a reduced line keeps a quantity above 0, the others
  keep 0). Refusals: "sale.line_removed requires lines", "Each line's action must be removed, reduced or cleared",
  "Each line needs a positive previousQuantity", "newQuantity must be at least 0 and below previousQuantity", "A reduced
  line keeps a quantity above 0; a removed or cleared line keeps 0", "unitPrice must not be negative", "Cash session
  not found" (404, also another organization's shift), "Cash register not found" (404). The till is the session's
  register (a shift closed since is still linked: the op may arrive late), else `cashRegisterId` with the shift open on
  it, else the caller's one open shift. Each line is one append-only `PosCartLineRemoval` row (V810, tenant policy),
  unique per device op and line number, so a resent op records nothing new; `amount` is (previous − new) × unit price.
  Announced on commit as `pos.cart.line_removed`. Lines already sent to the kitchen still go through `kitchen.void`.
  Loss prevention projects each row as `sale.line_removed`. Tests `PosCartLineRemovalIT`, Android `CartRemovalTest`.

Post-parity fixes (found in the 2026-10-24 web walkthrough, explicitly labelled):

- `POST /pos/tabs/:tableId/split/equal` works: the bills are written with split type `even` (Nest wrote `'equal'`,
  which the `SplitType` enum rejects, so the route always answered 500). Allocation is Nest's
  (`total / n` to 6 dp, the last bill takes the remainder). `PosSaleIT#tabsAndSplit` covers it.
- `GET /pos/reports/sales-summary` without `groupBy` answers 400 `Unknown groupBy "undefined"` like Nest (was a 500
  NPE). The same null guard was added where a missing request value reached `List.of(..).contains` (items-by-server,
  cash movement type, tender method, stock-posting movement type, sync pull account roles).
- The company's time zone (ADR-S105) replaces the host zone wherever Nest reads local time (receipt / bill / KOT date
  and time, report days, date-only filters). Nest follows the host `TZ`; Spring pins the JVM to UTC for Prisma parity.
- SSE clients that disconnect (`/pos/tables/stream`, `/pos/kds/stream`) no longer log an ERROR with a stack trace and
  a failed JSON error write per disconnect.
- Web: `SplitBillDialog` refetches the split state when it opens (the terminal caches the same query when the table
  opens, so a freshly filled tab showed "No open tab on this table" for 30 s). Same client bug in POS-CAFE.

Post-parity hardening (owner-approved 2026-11-10, after the end-to-end POS review on the DEMO data; explicitly
labelled, each a deliberate change from Nest):

- **PIN lockout that holds.** Every PIN check (PIN login, change-PIN, own-PIN verify, manager override / operation
  approval, void / refund / cancel with a manager PIN, cash-session approvals, shift handover) counts the attempt
  with one atomic upsert on the new `CredentialThrottle` table (V442, RLS) **before** the hash compare, in its own
  transaction (`kernel/auth/CredentialGuard`). Nest read-modify-wrote `User.failedLoginCount`, so parallel guesses
  overwrote each other's increments (60 parallel wrong PINs never locked), and the void/refund routes rolled the
  increment back with the business transaction (the manager-PIN lockout never engaged). Limits: own PIN 10 attempts /
  15 min → 15 min lock (same message `Account locked. Try again in N min`); approver PIN 5 / 10 min → 10 min lock
  (same `Manager overrides are temporarily locked…` message; cash-session approvals answer `Manager approvals are
  temporarily locked after repeated failed attempts. Try again in N min`). Wrong PINs no longer lock the user's
  back-office password login (`User.lockedUntil` is only for passwords). `POST /users/:id/unlock` also clears the PIN
  counters. `@Throttle` added on `pin-login` (30/min), `change-pin` and `change-password` (10/min), override
  `verify-pin` (30/min).
- **Shift handover verifies PINs only** (incoming PIN + approver PIN through the same guard); it no longer issues a
  POS token or touches the incoming user's login counters. Open orders and holds of the outgoing session move to the
  incoming session (`carriedOpenOrders` in the audit row).
- **Expired or invalid POS token → 401.** An `X-Pos-User` token that does not verify for the bearer's organization
  (expired after `JWT_POS_TTL`, forged, other org) answers 401 with `X-Pos-Session: revoked` and
  `Your POS sign-in has expired. Sign in again with your PIN.` Nest silently fell back to the bearer identity, so the
  till kept selling as the back-office user who opened it (often a manager). The PIN screens
  (`/pos/auth/pin-login`, `/pos/auth/staff`) still fall back. The web already handles the header (PIN screen).
- **Opening below the drawer ledger.** `POST /cash-sessions/open` with `autoAdjust` and a count below the drawer's
  ledger (cash removed between shifts) now needs `adjustmentReason` (400 `OPENING_SHORTAGE_REASON_REQUIRED`) and a
  `cash_session:approve_variance` holder: the opener, or a manager via `approvedById` / `approverEmail` + `managerPin`
  (400 `MANAGER_APPROVAL_REQUIRED` `Removing cash from the drawer at opening requires manager approval`). The reason
  and approver are written to the audit row and the posting description. New optional body fields:
  `adjustmentReason`, `approvedById`, `approverEmail`, `managerPin`. Nest let any opener move the shortage to the
  clearing account silently (the DEMO review moved 107,500 that way with a 0 float).
- **Auto-adjusted close keeps the variance review.** `autoAdjustCash` at close still books the difference as a drawer
  movement but no longer skips the reason / approval threshold or clears `varianceStatus`.
  The route never handed `autoAdjustCash` on, so the web's tick box for it did nothing. Since 2026-12-31 (owner request)
  the web close has no such box: it marks each drawer that is off as a **Shortage** or an **Overage**, asks for the reason
  before it sends the close, and shows both on the result and on the closing summary. The difference is posted to Cash
  Short/Over as before. The body field stays accepted (a till with the old page open may still send it).
- **Variance threshold per organization.** Setting `cash.varianceApprovalThreshold` overrides the
  `CASH_VARIANCE_APPROVAL_THRESHOLD` env value (default 20000).
  Since 2026-12-30 (owner request) it is listed in `GET /settings/effective?group=accounting` and has a card on the POS
  Settings page ("Cash difference that needs a manager"). It is one amount in the company's own currency, compared with
  the differences of all currencies together. An amount of 0 or less is refused: 400 `The cash difference that needs a
  manager must be an amount above 0`; `DELETE /settings/cash.varianceApprovalThreshold` brings the default back.
- **Ambiguous shift.** Close / cash movement without a session id, for a user with open shifts on more than one
  register, answers 400 `You have shifts open on more than one register; choose the shift` (Nest picked one).
  The close advisory lock is per organization + branch; the open-orders check is scoped to the session's branch.
- **Selling.** Settling an order re-checks under the order lock that no split is in progress (`This order has a split
  in progress — settle each split bill instead.`). Tender sums and change use `BigDecimal` (Nest used JS numbers). A
  refund of the last remaining units refunds the exact remaining value (no rounding residue). Credit settlement needs
  `pos:credit` and an existing customer of the organization (`Customer not found`). The catalog tax's
  `isInclusive` wins over a client `taxInclusive` flag. Moving an order to a table that already has an open order is
  refused (`Table already has an open order (…)`).
- **Split routes have permissions.** `GET /pos/tabs/:tableId/split` needs `pos:read`; every other `/split*` route needs
  `pos:checkout` (Nest had none, so any signed-in user could split or settle a tab).
- **Receipts.** The original receipt is claimed with a conditional update (`receiptPrintCount = 0`), so two
  simultaneous prints cannot both print an unmarked original; the loser gets the existing 403 reprint message.
- **Reports.** A report range over 366 days answers 400 `Report range cannot exceed 366 days`. Sales summary and
  items-by-server bucket a sale on its `businessDate` (the column the range filter already used) instead of
  `issueDate`, so a late-shift sale after midnight is counted in the day it was filtered into.
- **Posting monitor.** `GET /pos/posting-monitor/counts` adds `unpaidSales {count, oldestInvoice}` (POS invoices left
  unsettled for over 5 minutes, credit sales excluded) and reports health `attention` when any exist. The session
  drain handles at most 200 jobs / 15 s per call.
- **Live streams.** `/pos/tables/stream` and `/pos/kds/stream`: changes are debounced (250 ms) and rendered once per
  organization + channel, writes run per client on virtual threads, streams end after 30 min (the browser
  reconnects and re-authenticates). KDS active tickets are limited to the last 24 h (500 max).
- **Sync dead letters** store the payload with PINs, passwords and approval tokens replaced by `[redacted]`.
- **Outbox claim** sets `status = 'claimed'` (it stayed `pending`, so a second API instance could dispatch the same
  event again).
- **Web** (`web/`): the open-shift dialog pre-fills the drawer's ledger balance instead of 50,000, leaves
  auto-adjust off, and asks for the reason and manager login when cash is removed; the close dialog leaves
  auto-adjust off and prints the closing statement from the frozen Z-report; a 401 on a PIN request is no longer
  refreshed and re-sent (that counted a second failed attempt).

Tests: `PosHardeningIT` (parallel PIN guesses lock after exactly 10 compares, void-PIN lockout survives the rollback,
opening shortage approval, one original receipt under a race, range cap and business-day bucketing),
`SyncDeadLetterRedactionTest`, `KernelIT#posRevocation` (expired / forged / foreign POS token → 401).

Same as Nest, kept on purpose:

- `/menu/public/*` ("public" digital menu) is **not** `@Public()` in Nest: the global JWT guard applies, so a bearer
  token is required (no permission). Unauthenticated callers get 401.
- `PATCH /pos/menu/orders/:id/status`: `UpdateOrderStatusDto.status` has no class-validator decorator, so the global
  whitelist rejects it (`property status should not exist`); an empty body bumps `updatedAt` only (unknown id → 500).
- `POST /pos/tables/:id/split-bill` always answers 409 (`This operation conflicts with one that was just completed…`):
  the child orders are raised while the source tab still holds the table, which the
  `Order_one_open_dine_in_tab_per_table` index rejects. Split bills work through `/pos/tabs/:tableId/split*`.
- `CreateReservationBody` has no `id`, so the offline client-minted reservation id is rejected by the whitelist.
- `POST /pos/tables/:id/transfer/:targetId` checks the target's status before the source's open orders.
- Reports read "local" days in the company's time zone (ADR-S105; Nest: the host's); `toLocaleTimeString()` /
  `toLocaleDateString()` columns use the en-US ICU format of Node 22 (`3:04:05 PM` with U+202F).
- `GET /pos/posting-monitor/jobs?status=` / `/exceptions?status=` with an unknown status → 500 (Prisma enum/where error).
- Business timestamps Nest sets with `new Date()` use the database clock (`clock_timestamp()`), as in every module.


### IPR review 1 (2026-11-27, awaiting owner approval)

- **Device-time flags are recorded on the online routes (finding 1, ADR-S088 / P15-1).** The POS sale, settle,
  invoice, payment and cash-drawer routes accept an `occurredAt` that is too old or too far ahead as before, and now
  record the flag as the sync path does: an `InventoryException` of kind `offline_late_sync` (kept as sent) or
  `offline_clock_skew` (stored at the receive time) with `payload.channel = online`, once per request and time.
  Report-only: these two kinds no longer hold a period close (they never were unposted sale lines).

### Restaurant readiness W1 (2026-11-29, branch `phase/R-pos-w1-correctness`, PR #108; deviations owner-approved 2026-11-30)

Audit: `docs/audits/2026-11-29-pos-restaurant-readiness.md`. Lifecycle: `docs/spec/pos-restaurant-lifecycle.md`.
Tests: `PosW1CorrectnessIT`, `PosVoidWasteStockIT`, `PosW1UnitTest`.

- **`POST /pos/tables/:id/split-bill` needs `pos:checkout`** (Nest: any signed-in user). Matches every other
  split-bill route. Neither the web nor Android calls this route.
- **`POST /pos/orders/:id/fire-kitchen` on a cancelled (or merged-away) order → 409 `Order is cancelled`**, and no
  KDS ticket is raised. Checked under the order lock. A billed order still fires, because counter checkout fires
  after the invoice.
- **`POST /pos/orders/:id/reopen` keeps one open dine-in tab per table.** Reopening a dine-in order is refused with
  409 `Table already has an open order (<number>)` while another dine-in tab is open on that table. This is the same
  rule `createOrder` applies. Locks follow every other order change (session, order, then table), so a reopen cannot
  deadlock against a void or save.
- **`POST /pos/orders/:id/merge` locks both orders in id order**, so opposite merges queue rather than deadlock.
  The loser gets 409 `Order is cancelled`.
- **KDS transitions are compare-and-set on the status.** When two screens bump the same ticket, the loser gets the
  same 400 `Cannot <action> a <status> ticket` as a stale bump. When the winner's new status would still allow the
  loser's action, the loser gets 400 `This ticket was just changed on another screen; refresh and try again`
  instead. Nest updated by id only.
- **KDS status is mirrored onto the order line.** Start, ready, recall and serve now set `OrderItem.kitchenStatus`
  (`sent` → `preparing` → `ready` → `served`) from the least advanced live ticket that carries the line. Nest left it
  at `sent`. This is a read-model addition; nothing reads it for money.
- **Kitchen waste is part of the void/cancel transaction, and a failure is durable, visible and recoverable.**
  - Waste is written with the void or cancel, all under savepoints. Nest wrote it after the void, un-awaited, so a
    crash could commit the void and lose the waste.
  - A waste failure never rolls back the void. Every line that is not issued leaves an open `kitchen_waste`
    `InventoryException` on the Posting Monitor. Its payload holds the order, line, quantity, units gone, reason and
    approver. This covers a stock error, a missing stock location (previously only logged), and a failure of the
    whole waste block.
  - If even that row cannot be written inside the void, it is written in its own transaction right after the void
    commits.
  - **New route (addition): `POST /pos/posting-monitor/exceptions/:id/retry`** (`pos:override`, 201).
    - It issues the line's waste again.
    - On success it resolves the exception ("Waste issued on retry"). On failure it keeps the exception open with
      the new reason.
    - It is idempotent on the waste key, so stock never leaves twice.
    - The Posting Monitor shows a Retry button on kitchen-waste exceptions.
  - The waste key is `itemId:<cumulative units voided or cancelled after this event>`. It is unique per void or
    cancel. Nest's `itemId:voidedQty` repeated after a partial void and skipped real waste.
- **`OrderItem.voidedQty` is the running total (deviation).** A whole void after a partial void now records
  previous + remaining (e.g. 2 + 2 = 4). Nest overwrote it with the remaining quantity (2), which under-reported
  voided units in the audit, waste and loss-prevention reads. An order cancel leaves the line's void history
  unchanged.
- **POS facts are published on commit.** Order, invoice, sale, table, reservation, hold, KDS and fulfilment events
  use `publishOnCommit` and are dropped if the write rolls back. Nest published them even on rollback. PIN login and
  override signals still publish either way.
- **No doubles on money or quantity paths.** The order-discount allocation, the refund share per tender, the recipe
  snapshot cost and the void quantities use exact decimals. Results are the same at normal magnitudes; the change
  stops precision loss above about 15 significant digits.
- **Proven, not changed:** two terminals settling the same order at once (different keys, or the same key in
  parallel) give exactly one invoice and one payment. Invoice creation under the order lock and payment under the
  invoice row lock decide the winner; the other request is refused, or gets the idempotent replay. The
  void/waste/stock matrix consumes each unit exactly once. It covers:
  - void before and after fire, and two partial voids;
  - a partial void followed by a whole void, and a partial void followed by an order cancel;
  - waste and restock refunds;
  - stock posting timed at invoice and at payment.
- **Known limitation found in review, not changed in W1 — FIXED in W8 (see Deviations): store credit cannot be
  reissued after its balance reaches 0.**
  - When a customer's credit is spent to 0, `StoreCredit.isActive` becomes false.
  - `issueCredit` looks only for an active row. It then tries to insert a second row and hits the unique key
    `StoreCredit (organizationId, partnerId)`, so the customer gets 409 "conflicts with one that was just
    completed".
  - A refund to store credit (`PaymentService`, outbound) adds to the inactive row's balance but leaves it inactive.
    Paying with that credit is then refused with "Customer store credit is unavailable or expired", although the
    balance is positive.
  - Nest has the same defects. No money is lost (requests roll back whole, and the refunded balance stays in the
    ledger), but a returning customer cannot get or use credit again.
  - **Proposed fix** (own small PR, deviation, no migration):
    - look up the customer's row whatever `isActive` is (under the W7 customer lock), and reactivate it on issue;
    - keep `balance` and the ledger continuous, and write an audit entry;
    - a refund to store credit reactivates the row when its balance becomes positive;
    - tests: spend to 0, then reissue, giving 201 and one row; and parallel reissues.
  - Needs owner approval.

### Restaurant readiness W2 (2026-11-29, branch `phase/R-pos-w2-printing`, PR #109; deviations owner-approved 2026-11-30)

ADR-S096, migration V742 (`PosPrinter`, `PosPrintJob`). Post-parity extension; every Nest route keeps its contract.

1. **`POST /pos/receipts/:id/print-kot` (and every caller: fire-kitchen, tab save/fire/settle).** The claim
   (`kotPrintedQty`) and one `PosPrintJob` per routed printer commit in one transaction. The response keeps `ok`,
   `backend`, `kotNumber`, `text`, `printedCount` and adds `printJobIds` and `printStatus`
   (`printed | queued | failed | unrouted`). Differences from Nest:
   - A printer that is down now answers `ok:false` with a `queued` job that the worker retries (Nest: `ok:false`, the
     ticket was lost). The message reads "Kitchen ticket queued, not printed yet: …".
   - With no printer anywhere the answer is unchanged (`ok:true`, `backend:"console"`), plus a job recorded `unrouted`.
   - Lines routed to stations with different printers print on separate tickets, each headed `STATION: <printer>`.
   - The KOT copy number is now taken inside the claim transaction (was after it).
2. **New routes** (12): `GET/POST /pos/printers`, `PATCH/DELETE /pos/printers/:id`; `GET /pos/print-jobs`,
   `GET /pos/print-jobs/health`, `POST /pos/print-jobs/:id/retry|confirm-printed|reprint`; relay routes
   `GET /pos/print-jobs/relay`, `POST /pos/print-jobs/relay/:id/ack|fail` (device token, `@Public` + device check).
   The POS authorization matrix count moves 226 → 238.
3. **`KitchenStationResolver`**: the station logic moved unchanged out of `PosOrdersService` so the KDS fire and the
   paper KOT agree on the station.
4. **Lost acks (C1)**: an expired lease makes a job `uncertain`; it is never re-sent on its own. A person confirms it
   or reprints a COPY (`pos:override`, reason, audited). A revoked relay's leased jobs also end `uncertain`, not
   `queued` (the plan said "released"; C1 wins).
5. **Web**: print-health banner on the terminal and KDS (retry / it printed / reprint as COPY), Printers page
   (`/pos/printers`), printer picker on Kitchen Stations, KOT toast says "queued" instead of a silent success.
6. **Android**: a failed KOT print no longer marks the round fired; opt-in "Kitchen print relay" (More screen) pulls
   this branch's relay jobs every 5 s with a local journal so a lost ack never reprints.
7. **Not in W2**: the desktop relay (`tools/print-relay/`), browser delivery (refused when a printer is saved, see the
   #109 review below), receipt (bill) printing through jobs, validation that a station's `printerId` exists
   (an unknown id falls back to the legacy printer).

- **Review of #109 (2026-11-30).** `PosPrintJobIT` adds 5 tests, each red before its fix:
  - **No stuck tickets.**
    - A printer that nothing can deliver to is refused when saved: `browser` delivery ("Browser printing is not
      available yet; choose server or relay delivery"), and a relay printer with neither a branch nor a relay
      device ("A relay printer needs a branch or a relay device").
    - A job queued for a printer that was later removed or disabled, or whose relay device was revoked, shows at
      once in print health as `undeliverable`.
    - `POST /pos/print-jobs/:id/retry` now also takes such a waiting job.
  - **Retry and reprint re-route** to the station's current printer. The retried job keeps its id and ticket; the
    COPY names the printer it now goes to. A server job whose printer was removed or disabled fails with "retry to
    re-route" instead of using the old address.
  - **Print log when printed.** The KOT / CANCEL print-log row is written when a job reaches `printed`: on the
    request, on a worker retry, on a relay ack, or on confirm-printed. One row per printed job; console-only KOTs
    are logged as before. Before, relay and late prints were never logged.
  - **A KOT queued for its relay answers `ok: true`** ("Kitchen ticket sent to its relay printer",
    `printStatus: queued`), so older clients do not report an error. A failure stays `ok: false`.
  - **Smaller fixes:**
    - print health no longer flags a job on its first attempt that is still printing;
    - copies are numbered under the root job's lock;
    - every print-job and printer query is filtered by organisation;
    - fire-kitchen returns `printStatus` and `printJobIds`, as the ADR says.

### Restaurant readiness W3 (2026-11-29, branch `phase/R-pos-w3-realtime`, PR #110; deviations owner-approved 2026-11-30)

ADR-S097, migration V743 (`PosStreamTicket`). Post-parity extension; existing stream routes keep their contract.

1. **Signals across replicas.** POS changes are announced with Postgres `pg_notify('pos_realtime', …)`; each replica
   `LISTEN`s on one dedicated connection and relays to its own SSE clients. The payload is a signal only
   (`kind` order | table | kitchen | print | resync, `id`, `branchId`, `at`, small display fields); clients refetch.
   `NOTIFY` is transactional, so a rolled-back change announces nothing. The tables snapshot hub now refreshes on
   signals from any replica (before: only on the replica that ran the outbox worker).
2. **Sources.** KDS ticket create / transition / cancel / voided line / priority / chef assignment (inside the write
   transaction); order and table domain events
   (from the outbox handler); print jobs that fail, go uncertain or are retried by a relay.
3. **`POST /pos/stream-ticket`** (`pos:read` or `pos:kds`, 201 `{ticket, expiresInSeconds: 60}`): one-time ticket, only its
   SHA-256 stored; it opens any SSE path (`?ticket=`) and nothing else. It carries the cashier identity when a POS
   token was present; a cashier revoked meanwhile is refused. `?access_token=` stays accepted on the old three stream
   paths only, for older clients (C5) — never on `/pos/events/stream`; to be removed once every client uses tickets.
4. **`GET /pos/events/stream`** (`pos:read` or `pos:kds`, `?branchId=` optional): `hello` (with `listening`), then
   signals for this organisation; with `branchId`, other branches' signals are dropped (organisation-wide signals still
   arrive). When the replica loses its `LISTEN` connection it sends `{type: status, listening: false}`; after it
   reconnects, `resync` and `listening: true`. The listener keeps the pool's driver properties and init SQL, adds TCP
   keepalive and a 30 s socket timeout, and probes with `SELECT 1` every 30 s, so a half-open connection is noticed.
   Payloads over 7000 **bytes** drop their display fields.
5. **Web.** Terminal and KDS subscribe (`usePosSignals`); the tables stream uses tickets; every reconnect fetches a
   new ticket with 1–30 s backoff and resyncs; the waiter gets a "Ready: <label>" toast when the kitchen bumps a
   ticket; the KDS poll slows from 2 s to 15 s while the stream is healthy (`listening` true). A 404 or 403 on the
   ticket route falls back to the legacy URL on the old streams, without a toast (a tables-only role keeps its live
   floor plan); the events stream then stops retrying and polling continues.
6. **Routes:** 2 new (POS authorization matrix 239 → 241).
7. **Review of #110 (2026-11-30):** fixed with red→green ITs (`PosRealtimeIT` #110 cases) and web tests — KDS edits
   without a signal, kitchen-only users refused by the events stream, tables-only users stuck retrying a 403, a
   silently dead listener, listener driver settings, character-vs-byte payload cap, `?access_token=` on the new
   stream, tables hub missing `resync` (and refreshed twice on the outbox replica).

Not in W3: Android has no SSE (it keeps polling); the communication inbox stream still uses `?access_token=`; a
connection pooler in transaction mode (pgbouncer) cannot carry `LISTEN` — the listener uses a direct connection;
signals sent while a replica's listener reconnects are lost (clients receive `resync`, polling covers the gap).

### Restaurant readiness W4 (2026-11-29, branch `phase/R-pos-w4-workflow`, PR #111; deviations owner-approved 2026-11-30)

ADR-S098. No migration. Post-parity extension; existing routes keep their contract.

1. **Modes and capabilities (C4).** `posMode` also accepts `restaurant`, `takeaway`, `bar` (same cafe terminal shell).
   Since 2026-12-26 (owner) the web offers four modes: Retail POS (`retail`), ERP (`erp`: no till, the POS menu is hidden),
   Restaurant/Cafe POS (`cafe`) and Hotel ERP (`hotel`: the restaurant's capabilities). The API still accepts the earlier
   ones, and a company that saved one keeps it.
   `GET /pos/settings` adds `capabilities` (resolved: tables, courses, kds, autoFireOnSave, holdRecall, splitBySeat,
   blindClose) and `capabilityOverrides`; `PATCH /pos/settings` accepts `capabilities` (unknown key or non-boolean →
   400 "Unknown POS capability: x"). Existing modes keep today's behaviour (C5): only `restaurant` holds the kitchen.
   `PosModeGuardTest` forbids mode-name comparisons outside the resolver.
2. **Courses.** Auto-send on save is skipped when `autoFireOnSave` is off; with `courses` on it sends only the order's first
   (lowest-numbered) course and uncoursed lines. `POST /pos/orders/{id}/fire-kitchen {course}` now also limits the
   paper KOT to that course (it printed every unprinted line before); `{uncoursedOnly: true}` (additive field) sends
   only lines without a course ("Send items"). The table tab save carries `course` (the DTO accepted it but the service dropped it).
3. **Web.** Course chip on the selected line, "Send course n / Send all" row, Hold / Held for walk-ins, equal split 2–12
   ways, settle "order/price changed" → reload + close payment, capability overrides on POS Settings, blind close via
   the capability.
4. **Device sync** keeps `setting.set pos.mode` limited to cafe / retail (Android knows only those).
5. **Review of #111 (2026-11-30):** fixed with red→green tests (`PosRestaurantWorkflowIT` #111 cases,
   `PosModeGuardTest`, web `capabilities.test.ts`) — "Send items" fired every held course; auto-fire needed a course 1;
   Menu / Modifiers / Tables / Zones vanished from the sidebar in restaurant, takeaway and bar (nav `posModes` now name
   terminal shells, and the guard also catches `.includes(posMode)`); walk-in orders were not re-read after a stale
   settle or a course send; "order version is required" was mistaken for "order moved"; capabilities on every order
   save no longer read the whole settings payload.

Not in W4: service charge and tips (owner GL decision), split by seat (needs a seat on order lines).

### Restaurant readiness W5 (2026-11-29, branch `phase/R-pos-w5-offline`, PR #112; deviations owner-approved 2026-11-30)

No migration. Additive fields only; older clients ignore them.

1. **Server-issued receipt prefix.** `GET /sync/pull` adds `devicePrefix` (the device's `PosDevice.prefix`, unique per
   organisation, already returned by register). Web stores it at registration and on every pull; provisional numbers are
   `OFF-<prefix>-<seq>`, and without a prefix (an install registered before W5, until its next pull) 12 hex of the
   device id instead of its first 4 (which collided). Android adopts it on pull; manual enrolment no longer defaults to
   `D1` (blank → `D` + 6 characters of the device id until the first pull replaces it). A pull through an ADR-S083 O7
   branch server carries `devicePrefix` too. The web writes the prefix in the pull's own IndexedDB transaction, only
   onto the device it pulled for. Android shows the prefix read-only on a connected till (standalone tills set their
   own).
2. **No mid-sale build swap.** The service worker no longer calls `skipWaiting` on install while an update-aware page
   is open (pages stamp `erp-sw-meta` in Cache Storage; a stamp older than 10 minutes, or none, means only pre-W5
   pages are open, and the worker takes over as before so those tills are not stranded on an old build). A page posts
   `SKIP_WAITING` only when it is safe — off the POS, or on the POS with an empty cart and no payment pending — **and**
   no other tab vetoes over a `BroadcastChannel` (`lib/sw-coordination.ts`); otherwise it shows "An update is ready — it
   installs after this sale" with "Update now". A tab switched to the new worker anyway reloads only once its own sale
   is over.
3. **Offline drills (verification).** Already covered by existing ITs and re-run green on W5: offline sale → reconnect
   and replay (`SyncIT`, `SyncCrossBatchIT`), replay after the idempotency record is gone and concurrent same-opId
   (`SyncO0IT`), clock skew and revoked device / supervisor recovery (`SyncRevocationIT`), device integrity
   (`SyncDeviceIntegrityIT`). `PARTIAL_COMMIT` is covered at the ledger level (`SyncLedgerIT`: anchoring on the first
   commit) and, since W8 (branch `phase/R-pos-w8-partial-save`), end to end by `SyncPartialCommitIT`: the test-only
   hook `kernel/common/FaultPoints` (point `POS_CHECKOUT_AFTER_INVOICE`, armed per opId from test code only; disarmed it
   is a no-op, arming needs JUnit on the classpath, and `ArchitectureTests` forbids production callers) makes an
   offline `sale.checkout` fail after its invoice committed, before its payment. Proven through `POST /sync/push`: the
   op is `PARTIAL_COMMIT` (not retryable), the ledger row stays `committed`, a re-push with the fault still armed or
   disarmed answers `OPERATION_INCOMPLETE` and writes nothing (one order, one invoice, no payment), dead-letter retry
   and revocation recovery refuse it, and the supervisor recovery — investigate, collect the payment once against the
   existing invoice (`POST /pos/invoices/{id}/payments`, idempotent), resolve the dead letter — leaves exactly the
   footprint of an uninterrupted sale of the same cart (one invoice, one payment, the same journal entries, all
   balanced, one stock posting). Fix found by the IT: the reconciliation's `committedOps` check kept reporting such an
   op forever after the supervisor closed its dead letter; it now skips ops whose dead letter is `resolved` or
   `discarded`. Branch isolation of relays and print jobs was proven in W2 (C3).
4. **Review of #112 (2026-11-30):** fixed with red→green tests (`SyncBranchRelayIT` devicePrefix, web
   `sw-coordination.test.ts`, `store.test.ts`, `provisional-prefix.test.ts`) — one tab's update reloaded a till in
   another tab mid-sale; pre-W5 tills never took the new worker; no `devicePrefix` behind a branch server; a pull could
   overwrite a re-registered device; 43-character fallback receipt numbers; the Android prefix field was silently
   reverted.

### Restaurant readiness W6 (2026-11-29, branch `phase/R-pos-w6-pilot`, PR #113; deviations owner-approved 2026-11-30)

No migration.

1. **Order create is retry-safe.** `POST /pos/orders` accepts an optional `Idempotency-Key`. The key names the sale:
   any later create with it replays the first order (the body is not compared — the next attempt usually carries more
   lines, and the client then saves them with `PUT items`), so a create whose response was lost no longer opens a
   second open order. Only the create runs under the key; a refused or failed create committed nothing and releases
   the key, so a retry runs again and gets the real answer (never `OPERATION_PENDING`). Kitchen auto-send runs after,
   best effort. The status stays 201 and the key stays optional (Android and older web builds send none);
   `@Idempotent` is not used because it rewrites the status to 200. The web sends `order-create-<cart sale key>`;
   the cart gets a new sale key when it is cleared or detached from its order.
2. **Resilience ITs** (`PosResilienceW6IT`):
   - create retry
   - two waiters saving one table (one wins, no mixed lines)
   - split racing the tab settle (never both, never over-collected)
   - kitchen printer down at dispatch (KOT queued and visible, sale still settles)
   - API dying mid-send (job becomes `uncertain`, never auto-resent)
   - disabled station (the ticket still reaches a board)

   Two-cashier settle, same-key settle, KDS double transition and merge deadlock were proven in W1
   (`PosW1CorrectnessIT`).
3. **Web unit tests:** tender and change math (extracted to `pages/pos/tender-math.ts`, behaviour unchanged), and the cart
   idempotency key (stable during a sale, rotates after clear, frozen while a payment is pending). 409 recovery
   (`capabilities.test.ts`) and the print-failure wording (`print-jobs-api.test.ts`) are covered by W2 and W4.
4. **Restaurant demo seed:** `tools/demo-data/restaurant/run.py` (API only, localhost only, `--confirm DEMO`,
   re-runnable; adopts existing zones and tables with the same key or number, skips numbers held by deleted tables).
   Not run against any environment.
5. **Pilot runbook:** `docs/runbooks/pos-restaurant-pilot.md`, with drills per deployment mode, reconciliation and
   go/no-go.
6. **Review of #113 (2026-11-30):** fixed with red→green tests (`PosResilienceW6IT` #113 cases, web
   `cart-key.test.ts`) — a failed keyed create kept its key pending for good; the key followed the payload, so a lost
   response plus one more item still opened a second order; kitchen routing ran inside the keyed create; the split
   race test passed when both sides failed (now one must win and the loser get a 4xx); `create` lost its OpenAPI
   response type; the demo seed stopped on an existing table number. The race helper uses a thread per caller.

### Restaurant readiness W8 — split rounding (2026-11-30, branch `phase/R-pos-w8-split-rounding`)

Found by the scripted pilot drill (§2.8) and by CI (`PosResilienceW6IT.splitRacesTabSettle`). No migration.

1. **Whole-currency split bills** (see Deviations). `PosSplitService.resolvedBillLines` → `roundShare`; bills are listed
   and the remainder goes to the last one in a stable order (created, then label, then id). Edge: with item-assigned
   fractional shares settled before the line is fully assigned, the remainder lands on the last bill only if it is
   still open, so the bills can then differ from the line by the rounding (at most half a unit per bill).
2. **Split vs settle race** fixed by the Order lock above.
3. **Ticket label** names the table.
4. `PosSplitRoundingIT` (5 tests, all red before the fix): 35,000 / 3 → 11,667 / 11,667 / 11,666 with whole change and
   invoices = bills = tab; several lines split 3 and 7 ways stay whole and add up; whole-item splits keep the menu
   price; a split waits for a settle holding the order and then refuses; the table name on tickets.

### Restaurant readiness W7 (2026-11-29, branch `phase/R-pos-w7-later`, PR #114; deviations owner-approved 2026-11-30)

No migration. W7 builds only what needs no owner decision.

1. **Loyalty, store credit and customer tabs are concurrency-safe.**
   - Points earn/redeem, store-credit issue/redeem and tab open/charge/settle take a per-customer transaction lock
     (`pg_advisory_xact_lock`, one key per customer and ledger kind: points, credit, tab). `issueCredit` and
     `redeemCredit` also lock the `StoreCredit` row.
   - The lock covers a customer's first balance, where no row exists yet to lock.
   - `PosLoyaltyLockingIT` (8 tests) failed before each fix:
     - same customer: 8 parallel tab charges of 1,000 left a balance of 1,000; 4 redemptions of 50 went through on 100
       points;
     - first balance: 3 of 4 parallel first store-credit issues for a new customer got 409 (the unique
       `StoreCredit (organizationId, partnerId)` row raced). Nothing half-committed, but valid issues were refused;
     - also covered: first tab charges with no tab open, parallel tab opens, first earns, store-credit redemptions, and
       4 customers in parallel (each balance right, no cross-customer waiting).
   - Routes, messages and the single-call behaviour are unchanged.
   - Review of #114 (2026-11-30), red→green: the points balance (newest row by `createdAt`, milliseconds) could read
     a stale row when two rows shared a millisecond or a row was stamped ahead — each new row is now stamped after the
     customer's newest; points earn/redeem inside a caller's transaction (a sale's settle, an offline replay) now run
     in a savepoint, so a failed earn no longer rolls back the sale; the race helper uses a thread per caller, and the
     redemption test requires exactly two successes. The new private helpers still take `double` (AGENTS.md §8): the
     exact-decimal switch is the planned separate PR in point 4.
2. **Owner decisions (2026-11-30).**

   | Item | Decision | State |
   |---|---|---|
   | Service charge | A separate, configurable bill line. Tax treatment is configurable and must be confirmed before production. | Built in W8a (ADR-S099): account 4150, default taxable; see below. |
   | Tips | Credit a `tips_payable` liability, kept out of revenue and out of the sales and Z sales totals. Pay out from the shift's cash. | Built in W8b (ADR-S100): Tips Payable 2190; see below. |
   | Loyalty / customer-tab GL | Keep the Nest behaviour: no GL postings. | Kept for points. Replaced for tab payments and store-credit adjustments by the owner decision of 2026-12-08: see "Terminals readiness W1". |
   | Split by seat | Deferred to separate work. | Not built. |
   | Shared Android table tabs | Deferred to separate work. | Not built. |
   | EFRIS fiscal | Stays deferred. | Not built. |
   | Loyalty balances | Convert from floating point to exact values, planned independently of the GL decision. | Planned below. |

3. **Limitation kept from Nest: loyalty points, store-credit redemption and customer tabs post no GL.**
   - A tab charge or settle moves no receivable.
   - Points earned or redeemed create no liability or discount entry.
   - Store-credit *issue* does post: funding account Dr, store-credit liability Cr.
   - The trial balance therefore does not show open tab balances or the points liability. Read them from
     `CustomerTab` / `LoyaltyLedger` until a GL decision is taken.
4. **Plan: exact loyalty balances** (separate PR, not built).
   - Today: `PosLoyaltyService` does points, store-credit and tab arithmetic in `double` and writes through
     `PosSql.decOf`.
   - The columns are already `numeric`, so **no migration** is needed.
   - Steps:
     1. A read-only data assessment (SQL in `docs/audits/`) for rows whose stored value has more decimals than the
        currency allows, or a ledger whose running `balanceAfter` does not match `sum(delta)`.
     2. A failing unit test with values that `double` rounds wrongly, e.g. 0.1 + 0.2 and large UGX amounts.
     3. Switch the service to `BigDecimal`, keeping Nest's rounding: points use `floor`; money uses the currency scale
        with HALF_UP.
     4. Keep the response JSON identical (`PosSql.js`).
   - Existing rows are not rewritten. A mismatch found in step 1 goes to the owner.
5. **Pre-existing bug found (Nest has it too) — FIXED in W8.** When a customer's store credit is spent to 0, the row
   becomes `isActive = false`. A later `issueCredit` looked only for an active row, tried to insert a second row, and
   hit the unique key, so the customer got 409; a refund to store credit topped up the inactive row, which stayed
   unusable. W8 (branch `phase/R-pos-w8-credit-tab`, deviation approved by the owner 2026-11-30) reactivates the row on
   issue and on a refund that leaves a positive balance (see Deviations). Tests: `PosLoyaltyReopenIT` "store credit
   spent to zero is reissued on the same row and is usable again", "a refund to store credit after the balance reached
   zero leaves the credit usable", and "parallel re-issue and re-open for one customer" (red before, green after).
6. **Pre-existing bug found in the #114 review (Nest has it too) — FIXED in W8: a settled tab can be reopened.**
   `settleTab` closes the tab (`isOpen = false`) when it is paid to 0, but `CustomerTab (organizationId, partnerId)` is
   unique for all rows. `getTab` looked only for an open tab, so the next `tab/open` or `tab/charge` inserted a second
   row and got 409. W8 reopens the closed row under the customer lock (see Deviations). Tests: `PosLoyaltyReopenIT`
   "a tab settled to zero reopens on the same row for open and for charge" and "parallel re-issue and re-open for one
   customer" (red before, green after).

### Restaurant readiness W8a — service charge (2026-11-30, branch `phase/R-pos-w8-service-charge`; owner-approved 2026-11-30)

ADR-S099, migration V744 (`InvoiceItem."lineKind"`, nullable). A new, owner-approved feature (no Nest equivalent);
off by default, so every existing route and test behaves as before.

1. **Setting** `serviceCharge` in the `pos` module config (`PATCH /pos/settings`, partial objects merge; `GET` serves it
   resolved with `active`): `enabled` (false), `percent` (0, 0–100), `taxable` (true), `label` ("Service charge", ≤ 60),
   `appliesTo` (`dine_in` | `all`, default `dine_in`), `taxId` (null = `accounting.defaultSalesTaxId`).
2. **Capability** `serviceCharge` (on only in the `restaurant` profile; overridable). Taken only when capability, enabled
   and percent > 0 all hold.
3. **Bill line.** One extra `InvoiceItem` (`lineKind = service_charge`): quantity 1, price = percent of the net bill
   (after discounts, before tax), HALF_UP to the organisation currency's decimals (UGX 0;
   2 if unknown; the proportional refund share and each split bill's charge too), tax-exclusive, revenue to **Service Charge Income 4150**
   (mapping `pos_service_charge_income`, auto-created). Only POS billing (`generatePosInvoice`) adds it; rental, repair
   and back-office billing never do.
4. **Consistency.** Quote (`POST /pos/orders/quote` accepts optional `tableId`, `orderType`; returns `serviceCharge` only
   when charged), checkout stale check, saved-order preflight, invoice, split bills (each bill on its own share; split
   state `summary.serviceCharge`), pre-bill and receipts ("Service charge 10%:" row), refunds (proportional share on a
   partial refund; the last item takes what is left), X/Z report (`totals.serviceChargeTotal`, a "Service charge"
   `byCategory` bucket), top items (excluded).
5. **Offline / Android:** never applied to a replayed offline sale (`sale.checkout`), so devices keep their own prices.
6. **Web:** POS Settings "Service charge" card, capability toggle, service-charge row on the order panel and the bill
   preview; the quote sends what the cart is sold as (`features/pos/service-charge.ts`).

Tests: `PosServiceChargeIT` (9, red before the change, green after), web `service-charge.test.ts`.

### Restaurant readiness W8b — tips (2026-11-30, branch `phase/R-pos-w8-tips`; owner-approved 2026-11-30)

ADR-S100, migration V745 (new table `PosTip`, RLS). A new, owner-approved feature (no Nest equivalent); a request
without `tip` behaves exactly as before.

1. **Input** `tip {amount, method: cash|card|mobile_money|bank, accountId?, staffUserId?}` on checkout, tab / order
   settle, split-bill settle and invoice payment. Needs the `tips` capability (restaurant profile) and an open register;
   refused on credit. Checked before invoicing.
2. **Same transaction and idempotency as the payment**; one tip per invoice; the response gains `tip`.
3. **GL:** cash tip = drawer `pay_in` (Dr drawer / Cr **Tips Payable 2190**, mapping `pos_tips_payable`, auto-created);
   card / mobile-money / bank tip = journal `pos_tip` (Dr tender account / Cr 2190). Never on the invoice, AR, revenue
   or VAT. Change = handed − tenders − cash tip.
4. **Pay-out** `POST /pos/tips/payout` (`cash_session:cash_out`, Idempotency-Key, 200): drawer `pay_out` Dr 2190 / Cr
   drawer, capped at the shift's outstanding tips (all methods) and the drawer's cash. `GET /pos/tips?cashSessionId=`
   (`cash_session:read`) = the shift's tips.
5. **Reports:** X/Z `totals.tipsCollected`, `tipsByMethod`, `tipsPaidOut`, `tipsOutstanding` (only when the shift has
   tips); sales totals exclude tips; expected cash = previous + cash tips − tips paid out.
6. **Offline / Android:** Android sends no tip; a queued web sale keeps its tip and records it on replay.
7. **Web:** payment-dialog tip input (also per split bill), shift-close "Tips" panel with "Pay out tips", capability
   toggle.

Tests: `PosTipsIT` (8, red before the change, green after), `PosSaleIT` matrix 243, web `tips.test.ts`.

### Untracked recipe ingredients are not issued (2026-12-08, inventory readiness check; awaiting owner approval)

Nest issues, and reserves, every ingredient in the recipe of a stock-tracked menu item. That includes ingredients
whose product has `trackInventory = false`, so each sale drove those quants negative at cost 0. Live DEMO showed it
on five pastry products: `menu_recipe` issues on 2026-11-08, 12-01 and 12-04.

- `issueMenuItemRecipe` and the menu-item branch of `reserveForInvoice` now skip such ingredients. They get no ledger
  row, no `StockItem` change, no `InvoiceItemRecipeIngredient` row and no reservation. This is the rule plain product
  lines and kitchen waste already follow.
- Tracked ingredients are unchanged.
- A refund or void restocks only what the sale issued (`stillOut`), so nothing comes back for a skipped ingredient.
- Loss prevention's bottle-count "sold ml" sums `InvoiceItemRecipeIngredient`, so it now counts tracked ingredients
  only. A bottle-counted product needs tracking anyway: its count is compared with system stock. Live has no
  digital-weight products.
- Negative quants that already exist are not repaired. A data repair needs its own approval.
- Test: `PosStockPostingIT.untrackedRecipeIngredientIsNotIssued`.

### Terminals readiness W1 (2026-12-08, branch `phase/R-pos-ready-w1`; audit `docs/audits/2026-12-08-pos-terminals-readiness.md`)

Deviations from Nest. Items 5 and 6 follow the owner decision of 2026-12-08 ("tab payments become real payments; the
loyalty money routes become retry-safe"). Items 1–4 and the two ⚑ points were approved by the owner on 2026-12-19 (all flagged points of W1 to W5).

1. **An invoice line knows its order line** (`InvoiceItem.orderItemId`, V850, nullable, additive).
   - Before: the stock job and a restock refund matched an order line to its invoice line by `lineNumber`. A whole-line
     void keeps its number on the order; the invoice numbers the lines that are left 1..n. After a void the cost
     snapshot, the frozen sales unit and the refund landed on a neighbouring line.
   - Now: `PosInvoiceService` writes `orderItemId` on every invoice line it builds from an order line and matches on it.
   - Invoices from before V850 have no `orderItemId`. They are matched by position, and only when the invoice and the
     order have the same number of live lines with the same products. Otherwise no line is matched (as when no invoice
     line was found before).
2. **A PIN login on the cafe / restaurant till keeps a cart whose payment is still being confirmed** (`Terminal.tsx`,
   `keepCartOnLogin`). Before, the login emptied the cart while the payment still replayed in the background.
3. **A browser till cannot close its shift silently over unconfirmed payments.**
   - The web till now sends the real `pendingSyncCount` (it sent 0).
   - `POST /cash-sessions/close` with `pendingSyncCount > 0` on a shift that has no sync device answers 409
     `{code: "SYNC_PENDING_OPS", pendingSyncCount}`. With `syncOverrideReason` and the `pos:override` permission it
     closes and writes an audit row (`kind: sync_pending_override`, the reason, the count). Without the permission: 403.
   - ⚑ Shifts opened from a registered sync device keep the ADR-S083 rule (pending operations only warn). The approved
     plan said "every shift"; `SyncCashCloseIT.normalClose` fixes the device behaviour, so it is unchanged.
4. **The cafe / restaurant till scans like the retail till**: one scan at a time, in order, ended by Enter (scanner
   suffix or the Enter key in the search box). Typed search text is no longer treated as a scan. A scanned stock
   product is added as a product line; a product with variants is refused with a message.
5. **A tab payment is a real payment** (`POST /pos/loyalty/tab/settle`, `PosTabPaymentService`).
   - Needs an `Idempotency-Key` (400 without one) and an open shift: `cashSessionId`, else the caller's only open shift
     ("Open a register shift before taking a tab payment").
   - New optional inputs: `method` (`cash` default, `card`, `mobile_money`, `bank`), `accountId`, `reference`,
     `cashSessionId`.
   - The money pays the customer's unpaid on-account POS sales first, oldest first, through the same code as a payment
     at the till (Dr tender / Cr receivable, receipt, drawer movement for cash). What is left is a receipt on the
     customer's account (Dr tender / Cr receivable, unallocated).
   - More than the tab balance is refused ("Payment … is more than the tab balance …"). Nest let the balance go below 0.
   - The response keeps `balance` and gains `paymentIds`, `cashSessionId`, `applied`, `onAccount`.
   - Tab amounts are exact decimals (`BigDecimal`), on charge and on payment.
   - ⚑ A tab **charge** still posts nothing: it is a note of what the customer owes, with no sale lines to post revenue
     from. The approved plan said "a tab charge posts the matching receivable". No client calls `tab/charge`; the
     receivable of an on-account sale comes from its invoice. A payment against a charge that has no invoice shows as
     an unallocated customer receipt.
6. **Loyalty money routes are retry-safe; a store-credit adjustment posts.**
   - `earn`, `redeem`, `credit/issue`, `credit/redeem` and `tab/charge` honour an `Idempotency-Key` when one is sent
     (optional, so existing callers keep working); `tab/settle` requires one.
   - `POST /pos/loyalty/credit/redeem` (manager adjustment, `pos:override`) now posts Dr store-credit liability / Cr
     **Store Credit Written Off 4298** (other income, mapping `store_credit_write_off`, created on first use). Before,
     it lowered the balance with no journal, so the liability account stopped matching the customers' balances.
     The approved plan said "refuse unless it carries a POS payment"; posting keeps the route and the existing callers.

Tests: `PosLineMatchingIT` (2, red before the fix), `PosCloseUnsyncedIT` (2), `PosTabPaymentIT` (4), web
`cart-guard.test.ts` (3). Adapted: `PosFlows4IT`, `PosLoyaltyReopenIT` (a tab payment needs a shift).

### Accounting Wave D4: store credit and points redemption cannot post twice (2026-12-14, branch `phase/D-acct-d4`)

Deviation from Nest (Nest has no idempotency on these routes). Approved by the owner with the Wave D plan on
2026-12-14 (step D4, "retry safety"). It tightens item 6 of the section above, where the key was optional.

1. **Three routes now require an `Idempotency-Key`**: `POST /pos/loyalty/redeem`, `POST /pos/loyalty/credit/issue`,
   `POST /pos/loyalty/credit/redeem`.
   - Without the header: 400 "An Idempotency-Key header is required for this operation so a retry can never charge
     twice." (the same answer as every other money route).
   - The same key with the same body replays the first answer. The same key with another body is refused (409).
   - Why: each of them posts a journal. The web sent no key, so a double click or a retry after a lost answer issued
     the credit, wrote it off or redeemed the points a second time.
   - `earn` and `tab/charge` keep the optional key (they post nothing).
2. **The journals carry a posting key taken from the row they belong to.** They had none.
   - Manual issue: `store_credit_issue:<StoreCreditLedger row>`.
   - Manual write-off: `store_credit_write_off:<StoreCreditLedger row>`.
   - Points redemption: `store_credit:loyalty_redemption:<LoyaltyLedger row>`.
   - Credit from a refund or a no-receipt return keeps its key (`store_credit:refund:<document>`).
3. **Store-credit amounts are exact decimals** (`BigDecimal`) on issue and write-off. They were added up in doubles.
   The JSON is unchanged: `amount` is still a number, `balance` is still returned as a number.
4. **Web**: `CustomerProfileDialog` sends both calls through `idempotentPost`, which keeps one key until the server
   answers. No other client calls these routes (the Android app does not).

Tests: `StoreCreditRetryIT` (3: issue, write-off, points redemption; red before the fix). The test client
(`ApiTestSupport`) keys these routes automatically, so `PosMoneyIT`, `PosLoyaltyReopenIT`, `PosLoyaltyLockingIT`,
`PosTabPaymentIT` and `PosFlows4IT` are unchanged. Parity scenario `pos-backoffice.json` sends a key on its
store-credit step.

### Accounting Wave D5: tips on a full refund, no-receipt return tax (2026-12-15, branch `phase/D-acct-d5`)

Approved by the owner with the Wave D plan on 2026-12-14 (step D5, decision S3). Tips and no-receipt returns are our
own additions (ADR-S100, R-series), so NestJS has no behaviour to compare with.

1. **A bill refunded in full or voided gives its tip back.** When `POST /pos/invoices/{id}/refund` or
   `POST /pos/sales/{id}/void` (a refund of the whole bill) leaves the invoice `refunded`, every tip of that invoice
   is reversed in the same transaction, exactly as `POST /pos/tips/{id}/reverse` does: a card or mobile tip reverses its journal entry; a cash tip leaves the drawer of the tip's shift as a
   `pay_out` (Dr Tips Payable 2190 / Cr drawer). Before, the tip stayed owed to staff until someone reversed it by
   hand.
   - A partial refund does not touch the tip (manual decision, as before). When later refunds complete the bill,
     the tip is reversed then.
   - A tip that cannot be reversed never blocks the refund. It stays as it is when its shift is closed, when the
     shift's outstanding tips are lower than the tip (staff were already paid) or when the drawer holds less cash
     than the tip.
   - The answer gains `tips: {reversed: [{tipId, amount, method, reversalId}], notReversed: [{tipId, amount, method,
     reason}]}` only when the bill had a tip. A bill without a tip answers as before.
   - The cash of a reversed cash tip comes out of the tip's shift, which can be another open shift than the one the
     refund is paid from.
   - The refund pay-out (`amountReturned`) is the bill, not the tip. The web tells the cashier what to do with the
     tip: hand a cash tip back from the drawer; return a card or mobile-money tip by that payment method (its
     journal is reversed, so the tender account shows it as owed back until that is done).
   - Locks: a refund locks its own shift and the shifts holding the bill's tips in id order, then the invoice.
   - An offline refund replayed by sync follows the same rule at replay time.
2. **No-receipt return tax.** `POST /pos/returns/no-receipt` prices each line through the tax engine a sale uses.
   With a group tax the return now carries the tax its child taxes charge (it used the group's own rate, usually 0).
   `taxRate` on a line of a group tax is the sum of its charged child rates. Single taxes are unchanged.
3. **Refund line quantity** is read as an exact decimal (`RefundLineDto.quantity`; the JSON is unchanged).

Tests: `PosTipsIT.fullRefundReversesTheTip`, `PosRetailExtrasIT` (group-tax return equals the sale's quote; red before
the fix).

### Accounting Wave D6: POS write-offs need a second person (2026-12-15, branch `phase/D-acct-d6`)

Approved by the owner with the Wave D plan on 2026-12-14 (step D6, decision S5). NestJS checks only the permission
(`pos:write_off`, `pos:override`); gift-card write-off is our own addition.

1. **Pair `pos_write_off` ("POS bill write-off").** With the pair on, `POST /pos/invoices/{id}/write-off` answers 403
   "Separation of duties: the person who made this document cannot also clear it (POS bill write-off)" when the
   caller created or posted the invoice, or created an order on it. Nothing is posted and the balance stays.
   Another user with `pos:write_off` writes it off as before.
2. **Pair `stored_value_write_off` ("Gift card and store credit write-off").** With the pair on:
   - `POST /pos/gift-cards/{id}/write-off` is refused for whoever sold the card (`issuedById`, the `issue` ledger
     row) or refunded to it (`refund` ledger rows).
   - `POST /pos/loyalty/credit/redeem` (the manager's store-credit write-off) is refused for whoever put credit on
     that customer: a manual issue or a refund to store credit. `StoreCreditLedger.createdBy` is now written on
     every row; credit put on before D6 names nobody, so it bars nobody.
   - Undoing a gift-card write-off (`…/write-off/reverse`) is not part of the pair.
3. **Defaults.** Both pairs are on for a company created from now on and off for an existing one; either can be
   switched under Approval controls (`PUT /approval-controls/sod-rules/{pairKey}`). A shop run by one person
   switches them off, as with the stock pairs.
4. **The acting user** is the POS cashier when the request carries an `X-Pos-User` token, as everywhere else in POS.

### Terminals readiness W2a — backend integration (2026-12-14, branch `phase/R-pos-ready-w2a`; audit `docs/audits/2026-12-08-pos-terminals-readiness.md`)

Deviations from Nest, all additions. ⚑ = deviation the owner approved on 2026-12-19 (all flagged points of W1 to W5).

1. **Block-policy items are refused at the till** (`PosInvoiceService.assertBlockedItemsInStock`). Nest sold the item
   and the stock job failed after payment. Before the bill is written, the quantities of each stock-tracked product on
   the order (product lines, recipe ingredients of tracked menu items, combo components) are summed in the base unit.
   A product with stock policy `block` that the stock engine would refuse (negative stock off for it, or lot-tracked)
   is refused with the engine's own message, `Insufficient stock for <name>: on hand <a>, requested <b>.`, when the
   till's location holds less than that, not counting stock reserved for other documents. Whatever
   `inventory.atpMode` says. An offline replay is never refused (owner decision 1 of the offline work).
2. **A till without a stock location refuses a sale of stock** (same pass): `This till has no active stock location,
   so the stock of <name> cannot be issued. Set the register's location or the POS stock location first`. Nest wrote
   the sale and every stock job failed with "No active warehouse configured". A sale without stock-tracked lines is
   not affected.
3. **Register location rules.** `POST /cash-sessions/open` refuses a register whose named stock location is inactive
   or deleted (`The stock location of register <code> is no longer active. …`). `POST` / `PATCH /cash-registers`
   refuse a location that belongs to another branch than the register (`The register's stock location belongs to
   another branch`); a location without a branch is accepted.
4. **Till capture check in the base unit and per variant** (`assertTillCapture`): the serial count and the unexpired
   stock are compared with the line quantity converted to the base unit, and the lot sums are read for the line's
   variant. Nest compared the sales-unit quantity and summed every variant. ⚑ No test of its own (see the audit).
5. **Sold vs issued** (`InventoryIntegrityService`): two report-only checks. `pos_sold_not_issued` fails for a product
   line of a POS sale whose stock posting is done and that issued less than it sold (bills since V850, last 90 days;
   recipe and combo lines are not compared). `pos_stock_abandoned` (informational, always ok) lists the sales whose
   stock posting was abandoned. `GET /pos/posting-monitor/counts` adds `soldNotIssued.count`, and `health` is
   `attention` while it is above zero. Abandoning a job already needed `pos:override` and a note.
6. **Closed period (owner decision 2026-12-08).** A sale, or its payment, whose `occurredAt` is in a period that cannot
   be posted to (books lock, closed fiscal period, or a settled VAT period: `PostingService.saleDateOpen`) is dated
   now instead of being refused: `Invoice.issueDate`, its business date, the revenue entry and the payment. One open
   `InventoryException` of kind `offline_closed_period` per bill records the device time; it is listed by
   `GET /sync/stock-discrepancies` and never holds a period close. ⚑ The stock movement of such a sale is then also
   effective today (it follows the bill's date). ⚑ Offline refunds and cash movements dated in a closed period are
   still refused.
7. **Blind close on the server.** With the `blindClose` capability on, a caller without
   `cash_session:approve_variance` gets `null` for the cash figures of an **open** shift: `GET /pos/reports/x-report`
   (`totals.expectedCash`, `cashCollected`, `cashRefunds`, the cash row of `byMethod`), `GET
   /cash-sessions/{id}/reconciliation` (the same, plus `ledgerCash`, the drawer account's row, and `blind: true`) and
   `GET /cash-sessions/{id}/expected` (`expectedCash`). Nest returned the figures and only the screen hid them.
   A refused close follows the same rule (2026-12-22): the `reconciliation` in `OPEN_ORDERS` and
   `RECONCILIATION_ISSUES` is blanked, and `PROVIDER_BALANCE_VARIANCE` names the account with `expected` and
   `difference` = `null`.
8. **POS-vs-ledger report** (`GET /reports/accounting/pos-gl-reconciliation`): compares the POS with the journal
   entries the POS posted, not with the whole ledger (`scope: "pos"`). POS side: bills with an order, their refunds and
   the no-receipt returns. Ledger side: entries of the POS sale and stock sources and their reversals; the cash-rounding
   account counts as revenue. New `tenders` section: till payments per tender against their own journal entries.
   ⚑ Back-office sales invoices (`Document`) are no longer part of this report.
   Corrected 2026-12-23, two differences the report showed although the books were right: the stock side now nets goods
   taken back without a receipt (`pos_no_receipt_return`), whose cost entry it already counted; and the tax side reads
   the account mapped for `tax_payable` when a tax has no account of its own, because that is where its sales are posted.
   Tests: `PosRetailExtrasIT` "restocks", `AccountingSpecsTest`.
9. `GET /cash-sessions/tender-settlements/sources`: each source carries `directToBank` (a card or wallet method mapped
   straight to a bank account, which has nothing to sweep and cannot match the processor's net deposits).

Not done in W2a: a recipe ingredient or combo part as a product variant (`MenuProduct.variantId`). It also needs the
recipe editor, so it moved to Wave 3.

### Terminals readiness W2b — till screens (2026-12-16, branch `phase/R-pos-ready-w2b`, on top of W2a; web only)

No route, DTO or server rule changed. ⚑ = deviation the owner approved on 2026-12-19 (all flagged points of W1 to W5).

1. **Retail till, order changed elsewhere.** A settle refused because the order or its price moved
   (`isStaleOrderError`) frees the payment, closes the dialog, reads the order again and asks the cashier to check
   the total, as the restaurant till already did. An order settled or cancelled on another till is handled by the
   existing `recoverClosedOrder`. A stale refusal of the save before the settle keeps the cart (it holds unsaved edits).
2. **Receipt after a reload mid-payment.** `PendingSaleRecovery` hands the confirmed sale to the till, which opens
   its receipt (retail: prints it when auto-print is on). It only showed a toast.
3. **Cafe / restaurant payment dialog**: cash-rounded total (`rounding.cashTotal` of the quote; the server already
   invoiced cash bills at it), the gift-card tender, and `expectedTotal` = the amount billed.
4. ⚑ **Payment reference.** A method with `requiresReference` needs its transaction id before the tender is added.
   The switch was labelled "prompts only — never blocks a sale"; the label now says the till does not add the
   payment without it. Off by default per method. Enforced by the web till only (no server rule, Android unchanged).
5. **Override button** in the payment dialog follows `discountApproval.tier1`, not a fixed 10 %.
6. **Currency.** The POS screens print the organisation's currency code, or a plain number when it is not known; the
   `'IDR'` fallback is gone (`features/pos/currency.ts`). The note-by-note count at shift close lists the notes and
   coins of the organisation's currency. ⚑ The lists are a table in the web app (UGX, KES, TZS, RWF, SSP, ETB, IDR,
   USD, EUR, GBP, AED, SAR, EGP; other currencies get 1-2-5 steps), not a server setting.
7. A refund or a no-receipt return re-reads the shift's expected cash. Kitchen-screen bump, bulk and priority
   failures are shown. A failed payment shows the server's reason before the transport's "Request failed…".
8. **Blind close on the screens** (the server blanks the figures since W2a): shift close works out no difference
   before the count, the handover count shows none, the X report and the payment accounts panel print "Hidden until
   the count" instead of a zero.
   **The switch (2026-12-22):** POS Settings → "Blind session closing" (`setting:update`). It stores the override
   `capabilities.blindClose` (and keeps `showClosingAmounts` in step), so it works both ways in every mode; the old
   checkbox wrote only `showClosingAmounts`, which could not switch blind closing off in retail, where the mode has it
   on by default. Until it is used, the mode's default holds. On a blind close the dialog also hides the shift's sales
   total and the received, refunds and variance columns of the wallet and bank accounts.
   **Everywhere (2026-12-23):** the rule holds for every view of an open shift, not only for the closing screen. For a
   caller who closes blind (`CashSessionService.blindFor`):
   - `GET /cash-sessions/open` and `/{id}/movements`: the `amount` of sales, refunds and change and every `runningTotal`
     are `null` (cash in and out, banking and adjustments stay);
   - `GET /cash-sessions/report/daily`: `salesTotal`, `refundsTotal` and `expectedCash` of an open shift and of the day;
   - `GET /cash-registers/{id}/drawer-balance`: `ledger`, while a shift is open on the register;
   - a refused bank deposit does not name the cash on hand;
   - the money pages (`/accounts/cash-flow`, 2026-12-26): for someone who closes a till (`cash_session:close`) blind,
     while a shift is open. The list of accounts keeps the drawers of open shifts without `balance`, `todayIn` and
     `todayOut`; `/overview`, `/activity`, `/report`, `/transactions` and `/{id}/transactions` add up the drawers in many
     ways and are refused with 403 `This page shows what the open tills hold. …` until every till is closed. The till's
     own roles do not hold `account:read`; a role that got it as well could read there what the count should be. An
     accountant, who closes no till, reads the pages as before.
   **Sales totals:** the second switch, "Also hide the sales totals of the open shift" (`capabilities.blindSales`, on by
   default in every mode, no effect without `blindClose`), blanks `grossSales`, `netRevenue`, `taxTotal`, their
   after-refund variants, `salesTotal`, `serviceChargeTotal` and the totals by category in the reconciliation and the X
   report. The number of sales stays.
   Not covered, by design: wallet and bank figures in the reconciliation (the close needs them), the single receipts, and
   the sales reports for a cashier who was given `pos:reports`.
   **Android till:** reads both switches from the `pos.capabilities` setting it syncs (`BlindClose.kt`) and applies them
   offline as well. The close dialog shows no expected figure and no live difference and asks for the reason only after
   a try; the More screen, the shift history and the dashboard say "Hidden"; the POS report and the Summary open once
   the shift is closed. A standalone till (no server) has no such setting and is not blind. The same holds for the drawers of
   other currencies: every one of them has to be counted, also one that should be empty.
9. **Card and mobile money not yet in the bank**: the daily reconciliation shows the total with a link to Money →
   Settlements (`UnsettledTenderNotice`, only for `cash_session:reconcile`); the shift close links there; a method
   posted straight to a bank account (`directToBank`) is warned about there and on the settlement page.
10. Posting monitor shows the `soldNotIssued` count with a link to the integrity report; `offline_closed_period` has
    a label on the offline discrepancies page and the posting monitor.
11. **Customer dialog on the till: sales on account.** It lists the customer's unpaid credit sales
    (`GET /pos/credit/open?partnerId=`) and takes a payment for each through `POST /pos/invoices/:id/payments`, the
    route the Receivables page uses. ⚑ The plan said to route this through `PosTabPaymentService` with a higher
    limit; that would have changed what a tab balance means, so the existing per-invoice route is used and the
    server is untouched. A tab payment is still limited to the tab balance.

### Terminals readiness W3 — enhancements and evidence (2026-12-17, branch `phase/R-pos-ready-w3`, on top of W2b)

Deviations from Nest, all additions. ⚑ = deviation the owner approved on 2026-12-19 (all flagged points of W1 to W5).
Migration
`V863__pos_recipe_combo_variant.sql`.

1. **Recipe ingredient or combo component as a product variant** (`MenuProduct.variantId`, `ComboItem.variantId`).
   Both named the product only, so a product kept per variant could not be issued by a recipe or a combo (the stock
   engine refuses a variant product without its variant).
   - `POST|PATCH /pos/menu/items` ingredients and `POST|PATCH /pos/modifiers/combos` items accept an optional
     `variantId`. It must be a live, active variant of that product, else 400
     `Recipe ingredient variant does not belong to its product` / `Combo component variant does not belong to its
     product`. The same product may appear once per variant (unique index on product + variant).
   - Responses add `variantId` and `variant {id, name, sku}` per ingredient; the combo list adds `variantId` and
     `variantName` per item.
   - The variant is used by the stock check at the till, the strict-stock need, the bill's reservation, the frozen
     recipe snapshot, the stock issue and kitchen waste. `InvoiceItemRecipeIngredient.variantId` keeps it, so a
     restock refund of a recipe line returns the units to the variant they left (the linked-row restock already read
     the variant from the ledger; the older proportional path now does too).
   - Unchanged: a combo line is never restocked by a refund (`Cannot restock this line type`); a recipe saved through
     the menu API still stores no unit per ingredient.
2. **`GET /pos/stock-levels?cashSessionId=`** (`pos:read`, new route, 256 POS routes). What the till can still sell
   at its stock location, for the badge on the tiles: `products[] {productId, variantId, available}` = on hand minus
   active reservations of every active stock-tracked product, in its sales unit; `menuItems[] {menuItemId, servings}`
   = whole servings the recipe of an inventory-tracked menu item can still make (its scarcest tracked ingredient). A
   product or recipe whose unit does not convert is left out. Read-only and informative: checkout still applies the
   stock rules. Without a stock location the lists are empty. The figures follow the stock ledger: a sale shows once
   its stock is posted (at once for a direct checkout, up to about 30 seconds for a settled order).
3. **`GET /cash-sessions/{id}/drop-targets`** (`cash_session:open`, new route). The safe accounts (categories `cash`
   and `petty_cash` that are no register's drawer) and the bank accounts a cashier may send drawer cash to, without
   balances. Only the shift's cashier or a holder of `cash_session:reconcile`; a cashier holds no `account:read`, so
   the till could not list accounts.
4. **Safe drop and bank deposit on both tills** (More dialog). A safe drop is the existing pay-out
   (`POST /cash-sessions/movement`, reason `Safe drop[: note]`) to a safe, so it needs a manager's e-mail and PIN as
   every cash-out does. A bank deposit is the existing `POST /cash-sessions/{id}/banking` from the open shift, which
   the shift's cashier may do alone. ⚑ That difference is the server's existing rule, kept as it is. Both need a
   connection. The cafe / restaurant till also gets Cash In, Cash Out and No sale, which only the retail till had.
   The More window (`pages/pos/MoreActions.tsx`, 2026-12-26) has one row per subject: the picked item with its name, the
   sale (cafe: order), the cash drawer, returns, the till. It is up to 58 rem wide and never taller than the screen; what
   does not fit scrolls inside. A card names its row in `MoreAction.row`; without one it stands in the till's row.
5. **Stock badge on the tiles** of both tills: the quantity left, amber at 5 or fewer, red "Out of stock" at zero;
   no badge for an item that is not stock-tracked. Refreshed every minute and after each sale. ⚑ The low level (5) is
   one constant in the web app (`LOW_STOCK_AT`), not a setting per product.
6. **Alerts** (alerts module, both hourly, in-app + e-mail, recipients default to holders of `pos:override`):
   - `pos_print_failed` (`PosPrintAlertSource`): kitchen tickets that failed (critical), may not have printed, or
     are still queued after the threshold hours (a queued ticket always gets 10 minutes); one alert per printer or
     station and state.
   - `pos_fiscal_failed` (`PosFiscalAlertSource`): POS fiscal operations that failed (critical) or are unanswered
     after the threshold hours (default 1). No rows, no alert, for a shop without a fiscal provider.
   - Gauges `erp_pos_print_jobs_failed`, `erp_pos_print_jobs_stuck`, `erp_pos_fiscal_failed`, `erp_pos_fiscal_stuck`
     with four rules in `infra/monitoring/alerts.yml`.
7. **Recipe and combo editors** (web) show a variant picker next to a product that has variants.
8. **Found by the browser pass, web only** (no route or rule changed):
   - Cash In / Cash Out on the till asked for the whole chart of accounts as soon as a shift opened; a cashier holds
     no `account:read`, so every shift start showed "Missing required permission(s): account:read". The list is now
     loaded when the dialog opens, and a till user without `account:read` gets the safes and banks of
     `GET /cash-sessions/{id}/drop-targets` instead (no request to `/accounts`).
   - The closing statement asks for the frozen Z report only when the till user holds `pos:reports`; a cashier
     without it got a refused request at every close (the statement already fell back to the last polled figures).
   - The PIN screen comes back whenever the till has no PIN cashier. When the cashier's sign-in ended while the till
     was on screen (the 12-hour token ran out, the cashier was taken off the tills, or the POS mode was changed), the
     till showed no PIN screen and carried on as the signed-in office user: sales were refused with "This register is
     open under another cashier", or, with a shared drawer, recorded under the office user.

Tests: `PosRecipeVariantIT` (3), `PosTillW3IT` (4), `AlertsIT` (catalog 15), `PosSaleIT` route matrix 256; web
`w3-till.test.ts` (7).
Evidence: the scripted drills and the browser pass, in
`docs/audits/2026-12-08-pos-terminals-readiness.md` ("Wave 3 — what was changed").

### Terminals readiness W4 — till read routes (2026-12-18, branch `phase/R-pos-ready-w4`, on top of W3)

Deviations from Nest, all additions. ⚑ = deviation the owner approved on 2026-12-19 (all flagged points of W1 to W5). No migration; no seeded role
changed.

**Why.** At the till the server makes the PIN cashier the acting user, permission checks included. The seeded
Cashier and Waiter roles (as in the Nest seed) hold the POS permissions and none of the back-office reads
`cash_register:read`, `product:read`, `product_category:read`, `user:read`. The web till read its registers,
products, categories, variants and staff from the back-office lists, so a cashier who signed in herself could not
pick a register to open a shift (both tills) and the retail till showed no products. It only worked while the lists
had been loaded by an office user in the same browser. Owner decision 2026-12-18: the till gets its own read routes;
a cashier needs no back-office permission and sees no cost price.

1. ⚑ **New read routes** (six; 260 POS routes):

   | Route | Permission | The till used before |
   |---|---|---|
   | `GET /cash-registers/for-till` | `cash_session:open` | `GET /cash-registers` (`cash_register:read`) |
   | `GET /cash-sessions/open-for-till` | `pos:read` | `GET /cash-sessions/open` (`cash_session:read`), for staff without that permission |
   | `GET /pos/catalog/products` | `pos:read` | `GET /products` (`product:read`) |
   | `GET /pos/catalog/categories` | `pos:read` | `GET /product-categories` (`product_category:read`) |
   | `GET /pos/catalog/resolve-barcode` | `pos:read` | `GET /products/resolve-barcode` (`product:read`) |
   | `GET /pos/catalog/variants` | `pos:read` | `GET /product-variants` (`product:read`) |

   - `/cash-registers/for-till`: a plain array of the organisation's active registers, `id`, `code`, `name`,
     `branchId`, `locationId`, by code. No drawer account. `cash_session:open` is what opening a shift already needs
     (and what `GET /cash-registers/{id}/drawer-balance` asks), so a waiter, who does not open shifts, is refused.
   - `/cash-sessions/open-for-till?registerId=`: the open shift on the named register, else the caller's own; an
     empty 200 when there is none (as `GET /cash-sessions/open`). Only `id`, `cashRegisterId`, `userId`, `status`,
     `openedAt` and `cashRegister` (`id`, `code`, `name`, `branchId`, `locationId`): no float, no counted or expected
     amount, no movements. The seeded Waiter role holds no `cash_session:*` permission, so a waiter who signed in by
     PIN on a till whose shift a cashier had opened was shown "Open your shift" and could not take an order.
   - `/pos/catalog/products`: the list envelope, paging, `search` and `categoryId` of `GET /products` (active products
     only, same order, same `meta`), each row cut down to an allow-list (`PosCatalogService.PRODUCT_FIELDS`): identity,
     barcode, name, image, category (`id`, `name`), selling units, tax, sales price, tracking flags, packagings. Left
     out: `costPrice`, `costingMethod`, supplier, purchase unit, the ledger-account overrides, stock re-order levels,
     rental figures, custom fields. `units[]` keeps only the units the product is sold in, without `purchasePrice`
     and `isPurchase`.
   - `/pos/catalog/categories`: a plain array of `id`, `name`, `parentId`, by name (no ledger accounts).
   - `/pos/catalog/resolve-barcode?code=`: as `GET /products/resolve-barcode` (product, variant or packaging
     barcode; an empty 200 when nothing matches), with `product` cut down as above.
   - `/pos/catalog/variants?productId=`: the product's active variants as `GET /product-variants?productId=` lists
     them, without `costPrice`. No product named: an empty array.
   - Every route is filtered by the caller's organisation. The back-office routes are unchanged.
2. **Staff names.** The shift handover dialog read `GET /users` (`user:read`). It now reads the existing
   `GET /pos/auth/staff` (`pos:read`), the list the PIN screen already uses, and only while the dialog is open.
   ⚑ The incoming cashier and the approving manager are therefore picked from the staff who may work a till, not from
   every active user.
3. **Web.** `ShiftOpenDialog` reads `/cash-registers/for-till` (only for a till user who holds `cash_session:open`);
   the retail till (`RetailTerminal`, the no-receipt return picker in `RetailExtrasDialogs`, `ProductVariantDialog`)
   reads the catalogue routes through `useTillProducts`, `useTillCategories`, `useTillVariantOptions`. Back-office
   screens that share the product picker (orders, rental) keep `GET /products`. The offline catalogue (pulled
   `products` scope and the last good answer) works as before; the new query keys are classified in
   `web/src/lib/offline/cache-policy.ts`.
4. **Waiter on a shared till (web).** The till asks `/cash-sessions/open` when the signed-in staff member holds
   `cash_session:read` and `/cash-sessions/open-for-till` otherwise. A till that finds a shift remembers its register
   (as it already did when the shift was opened on it), so staff who sign in by PIN afterwards find the same shift.
   Staff who cannot open a shift see "No shift is open on this till. Ask a cashier to open the shift…" instead of the
   open-shift form, and the top bar's shift button is shown only to staff who may open (when closed) or close (when
   open) a shift. Not changed: whether a waiter may take a payment on the cashier's drawer. That is the existing rule
   ("This register is open under another cashier…" unless the shared-drawer setting is on).
5. **Home page.** The dashboard asked `GET /products` for its product count whatever the user's permissions, a
   refused request on every cashier sign-in. It now asks, and shows the tile, only with `product:read`.
6. Not changed: the Android till (it reads the catalogue through `/sync/pull`), the cafe / restaurant menu (already
   POS routes), and what a till role may do. A cashier adding a new customer still needs `partner:create`.
7. ⚑ **Products the till may not sell (live test 2026-12-18).** `GET /pos/catalog/products` and the `product` of
   `GET /pos/catalog/resolve-barcode` carry `saleBlocked: true` on a product the lifecycle policy blocks for the till
   (ADR-S086 §6: not released yet, obsolete). The key is absent on every other product. The retail grid gives such a
   product no tile, no search hit and no place in the category counts (`features/pos/sale-blocked.ts`; the first
   version filtered the mapped tile objects, which do not carry the flag, and hid nothing on live). The order routes
   are unchanged: they still refuse it (`LIFECYCLE_BLOCKED`), so a scan or an
   older till gets the same message as before. Before, the tile was shown and the sale refused on the first tap.
8. **Open shift and close shift (web, live test 2026-12-18).** The open-shift dialog starts on the register this
   device used last (it started on the first register by code). The wallet and bank table of the shift close shows
   cash banked from the drawer, settlements and transfers in a "Banked / moved" column when there are any; on a
   blind close the Expected column is hidden and banked cash looked like an unexplained bank variance.

Tests: `PosTillCatalogIT` (7), web `live-test-fixes.test.ts` (4): the seeded Cashier and Waiter roles read every till route and are still refused on
the back-office lists; no cost in any row; the open shift for a waiter without any amount; refusal without the
permission; nothing of another organisation.
`PosSaleIT` route matrix 260.
Evidence: `docs/audits/2026-12-08-pos-terminals-readiness.md` ("Wave 4").

### Terminals readiness W5 — a waiter's own device, customer form, receipt header (2026-12-19)

Deviations from Nest, all additions. ⚑ = deviation the owner approved on 2026-12-19 (all flagged points of W1 to W5). No migration; no seeded role
changed.

1. ⚑ **A device joins an open till.** New read route `GET /cash-sessions/open-tills` (`pos:read`): the shifts that
   are open now, each with its register (`id`, `code`, `name`, `branchId`, `locationId`, `branchName`), the cashier's
   name and `openedAt`; no float, no counted or expected amount, no movement (the same rule as
   `/cash-sessions/open-for-till`). The locked till screen of both tills lists them. Tapping one makes the device
   remember that register (`pos-register:<orgId>`, as when a shift is opened or found on it), and the till works on
   that shift. Before, a waiter's own tablet (no cashier had signed in on it) showed "No shift is open on this till"
   and could not be used. What the waiter may do on the shift is unchanged: the server's rules for another cashier's
   drawer (shared-drawer setting) apply as before. Staff who may open a shift see the list under the "Open shift"
   button; the list refreshes every 15 s while the till is locked.
2. **Adding a customer at the till.** The customer dialog offers the "Create new" form only to staff who hold
   `partner:create`; others read "Not in the list? Ask a manager to add the customer." Before, the form was shown and
   the server refused it. Whether cashiers get `partner:create` stays a role setting.
3. ⚑ **Receipt header.** Receipts (text, HTML, PDF, 48-column ticket) print the address lines and the phone only when
   they hold something. Nest printed both address lines and "Tel:" / "Telephone:" always, so a company without an
   address or phone got empty lines and a bare "Tel:" under its name (seen on live DEMO).

Tests: `PosTillCatalogIT` (7, open tills: what a waiter sees, refusal without `pos:read`, nothing of another
organisation, a closed shift is not offered), `PosReceiptHeaderTest` (2), web `w5-join-till.test.ts` (7).
Evidence: `docs/audits/2026-12-08-pos-terminals-readiness.md` ("Wave 5").

### Multi-currency tender (ADR-S106; design accepted 2026-12-21, MC-1 to MC-4 built)

A till will take payment in several currencies in one sale and give change in any currency its drawer holds
([ADR](../adr/ADR-S106-pos-multi-currency-tender.md): rules, three numeric proofs, phases MC-0 to MC-5). Nest has no
counterpart, so every rule there is a deviation; they are listed in the ADR ("Deviations from Nest") and wait for the
owner's approval. All are additions: a client that sends none of the new fields is served as before, and a company
with no till currency sees nothing of the feature.

A request that names no till currency keeps the present rule: a tender into an account held in another currency is
refused with "POS tenders must use the organization currency; convert foreign currency through treasury first". Each
phase adds its own entry here with its routes, messages and tests.

Rates that change several times a day (planned 2026-12-28, **not built**): ADR-S106, sections 22 to 28, phases FR-1 to FR-8, with
their acceptance. Each phase adds its routes, settings, messages and tests here when it is built.

Books in one currency and shelf prices in another (planned 2026-12-29, **not built**): [ADR-S112](../adr/ADR-S112-selling-currency.md),
steps UB-1 to UB-9. Until then a till bill is in the currency of the books.

#### MC-1: set-up (V870–V871). No sale, shift or receipt reads it yet

Off on an installation until `POS_MULTI_CURRENCY_ENABLED=true` (`TillCurrencySwitch`). While off, the three set-up
writes marked ⏻ answer 409 "Taking payment in other currencies is not switched on for this installation" and
`GET /pos/till-currencies` answers `enabled: false` with no currency.

| Route | Permission | What it does |
|---|---|---|
| `GET /pos/till-currencies[?cashRegisterId=]` | `pos:checkout` | What a till needs: `enabled`, `baseCurrency` (code, name, symbol, decimals, active face values) and each **active till currency that has a rate in force**: `rateMode`, `allowChange`, `buy` and `sell` (`rateId`, `rate`, `inForceSince`), face values, and `hasDrawer` when a register is named |
| `GET /pos/till-currencies/setup` | `pos:read` | Every till currency, active or not: the same fields plus `isActive`, `sortOrder`, `pendingRates`, `drawerAccounts`, `ready`; and `requireRateApproval`, `largeChangePct` |
| `PUT /pos/till-currencies/{code}` ⏻ | `setting:update` | Add a currency or change `isActive`, `sortOrder`, `rateMode` (`single` \| `buy_sell`, default `buy_sell`), `allowChange`; a field left out keeps its value. The first save stores the starter notes of the currency and of the company's own currency |
| `GET /pos/till-currencies/drawers[?cashRegisterId=]` | `cash_register:read` | The drawer account of each register per till currency |
| `PUT /pos/till-currencies/{code}/drawers/{cashRegisterId}` ⏻ | `cash_register:update` | Name the drawer account (`accountId`): an active cash or petty-cash account held in that currency (ADR-S076) |
| `POST /pos/till-rates` ⏻ (201) | `currency:update` | Enter a rate: `currencyCode`, `buyRate`, `sellRate` (left out with one rate), `effectiveAt` (left out = now), `reason`, `confirmLargeChange`. Always new rows; the rate entered last is the active one, and every rate entered before it is out of use, also one that was to start later; `pending` when the policy asks for a second person |
| `GET /pos/till-rates/history[?currencyCode=&limit=]` | `currency:read` | Every till rate, newest first: side, rate, the rate it replaced, effective time, in force since, status, `use` of an approved one (`active`, `planned`, `inactive`), reason, who entered and who approved it, when |
| `GET /pos/till-rates/policy` | `currency:read` | `requireApproval` (default `true`), `largeChangePct` (default 10) |
| `PUT /pos/till-rates/policy` | `currency:policy` | Switch the second person on or off; `largeChangePct` (0 to 1000, left out: as it is) |
| `GET /pos/denominations/{code}` | `pos:read` | Notes and coins of a currency, largest first; `starter: true` while the company has stored none |
| `PUT /pos/denominations/{code}` | `setting:update` | Replace the list (`denominations[]`: `faceValue`, `kind` `note` \| `coin` or empty, `isActive`) |
| `PATCH /pos/settings` → `multiCurrency` | `setting:update` | `refundPolicies` (subset of `base_original`, `tender_original`, `tender_current`; default `[base_original]`) and `defaultRefundPolicy` (one of the allowed); `rateOldAfterHours` (0 to 720, default 24, 0 = never). `GET /pos/settings` returns it with its defaults |

On the web the rates are entered on POS Settings (`setting:update`) or on the Currency page (`currency:read` with
`currency:update`, 2026-12-25): the rate of the day is a manager's task and needs no right to change every setting.

A pending till rate is decided through the existing `POST /currencies/rates/{id}/approve|reject` (`currency:approve`);
either row of an entry decides both. `POST /currencies/rates` keeps refusing the types `till_buy` and `till_sell`, and
`GET /fx-rate-policies` keeps its ten contexts.

Rules and their messages:

- Rates: "Give the reason for the new rate" · "buyRate must be greater than zero" · "buyRate takes at most 8 decimals" ·
  "The rate for giving change (X) cannot be lower than the rate for taking payment (Y)" · "Give the rate for giving
  change (sellRate), or switch CCY to one rate" · "CCY uses one rate for both directions; leave sellRate out, or switch
  CCY to two rates" · "A till rate cannot start in the past" (more than 60 seconds back) · "effectiveAt must be a valid
  ISO 8601 date string" · "CCY is not one of the company's till currencies; add it first".
- Approval: "You cannot approve or reject an exchange rate you entered" (403, existing) · "A newer rate for CCY is
  already approved; reject this one" (409).
- A till rate row cannot be changed or deleted in the database (trigger `CurrencyRate_till_rate_guard`): the one change
  allowed is pending to approved or rejected. "CurrencyRate <id> is a till rate and cannot be updated; enter a new
  rate instead".
- A rate is in force from the later of its stated time and its approval. The sell rate in force is the one entered with
  the buy rate in force; with one rate, or when that entry has no sell rate, the buy rate serves both directions.
- Till currencies: "CCY is the company's own currency; a till currency is another currency" · "Currency CCY is not in
  the currency list" (404) · "Currency CCY is not active".
- Drawers: "Cash register not found" (404) · "Account not found" (404) · "Account 1234 is not active" · "A drawer
  account must be a cash account; 1234 is not" · "Account 1234 is not held in CCY; a CCY drawer needs a cash account
  held in CCY" · "Drawer account 1234 still holds CCY 25; bank it before changing the account".
- Notes and coins: "faceValue must be greater than zero" · "CCY amounts take at most N decimals" · "Face value 5 is
  listed twice" · "Keep at least one note or coin of CCY active".
- Refund setting: "multiCurrency.refundPolicies should not be empty" · "multiCurrency.defaultRefundPolicy must be one of
  the allowed refund policies: …".

Tests: `TillRateIT` (two rates and their ids, one rate, second person and paired decision, older pending rate, history
and the database guard, effective time, refusals, company isolation) and `TillCurrencySetupIT` (add and change a
currency, drawers, notes and coins, refund setting, company isolation, permissions, release switch). The new routes are
covered by `AuthorizationMatrixIT` and `GetRouteSweepIT`, and the three new tables by `TenantRowSecurityIT`.

#### MC-2: taking payment, change and refunds (V872–V873). No new route

Optional fields on `POST /pos/checkout`, `POST /pos/tabs/{tableId}/settle`, `POST /pos/orders/{id}/settle`,
`POST /pos/invoices/{id}/payments` and `POST /pos/split-bills/{billId}/settle`; a request without them runs the code it
ran before.

| Field | Meaning |
|---|---|
| `tenders[].amount` | Unchanged: what the tender pays of the bill, in the company's currency. Tenders still add up to the amount due |
| `tenders[].tenderCurrency`, `tenderAmount`, `rateId` | A tender in a till currency: the currency, how much of it was handed over, and the **buy** rate row the till showed (`buy.rateId` of `GET /pos/till-currencies`). Methods `cash`, `mobile_money`, `bank` |
| `tenders[].tenderAmount` alone | Cash in the company's currency that is more than `amount`: what was handed over. `amountTendered` is not read when any tender carries one of these fields |
| `change[]` (`currency`, `amount`, `rateId`) | How the change is given. A leg in a till currency names the **sell** rate row. Left out: all of it in the company's currency |
| `refundPolicy` on `POST /pos/invoices/{id}/refund` | `base_original`, `tender_original` or `tender_current`; left out: the company's default (`multiCurrency.defaultRefundPolicy`) |

Responses: `change` stays one number, the value of the change in the company's currency. `changeLines[]` (`currency`,
`amount`, `value`, and `rate`, `rateId` for another currency) is added when a tender or a leg was in another currency.
A refund paid out in another currency adds `refundPolicy` and `payoutLines[]` (`currency`, `amount`, `value`).

What the server does:

- Value of a tender = `round(tenderAmount × buy rate)` to the company currency's decimals, half up; value of a change
  leg = `round(amount × sell rate)`. One tender may be worth more than it pays, and it must be cash. The legs add up
  exactly to the change due; where the company rounds its cash, the leg in its own currency may also be the rest in
  whole steps ("Cash rounding next to another currency" below).
- Cash goes to the drawer account the register keeps for that currency; a mobile-money or bank tender to the named
  account, which must be held in the tender currency.
- One journal entry per payment: the tender in at the buy rate, the receivable for `amount`, each leg in another
  currency out at the drawer's carrying value (after this payment's own inflow), the difference to the value given on
  `fx_gain` / `fx_loss`, a functional leg on the functional drawer. The entry keeps a rate snapshot per currency
  (`JournalEntryFxRate`, context `pos`, type `till_buy` / `till_sell`).
- Records: `Payment.tenderCurrencyId`, `tenderAmount`, `tenderRate`, `tenderRateId` (written with the row),
  `PosCashOutLine` per leg (kind `change` or `refund`, value given and carrying value relieved), `CashCurrencyMovement`
  per drawer of another currency. The functional drawer's `CashMovement` is a `sale` of what it took in, or, for a
  tender in another currency, a `change` of what it gave out.
- Refund. The value refunded is always the functional amount the invoice received. Cash that came in another currency
  goes back as the policy says: `base_original` in the company's currency; `tender_original` in the tender currency at
  the rate stored on the payment; `tender_current` at the sell rate in force. The amount in the currency is whole
  notes (smallest active face value), at most what was received in it and what the drawer holds; the rest is paid in
  the company's currency. A mobile-money or bank tender in another currency goes back to its own account at the
  original rate, whatever the policy.
- Offline replay: the rate row the till named is kept; `Payment.tenderRateReview` is set and the invoice gets the audit
  entry `offline_till_rate_variance` when it was not the rate in force at that time. Drawer balances do not refuse a
  replay; change the till did not state is completed in the company's currency. The same holds for a payment a web till
  sends again over its own route (`X-Offline-Recorded-At`, `KeptPayment.moneyMoved`): checkout, table, order and split
  bill, credit bill. Only the first attempt is refused with 409 `TILL_RATE_CHANGED`. `occurredAt` decides which rate was
  in force for these payments only; it did for every payment, so a till whose clock was behind a new rate had its sale
  refused after the bill was written.
- Receipts name the company's currency code (the Nest receipt printed `UGX` for every company), add a line per tender
  in another currency (`USD 100 @ 4,500:` and its value) and the change per currency.

Messages: "The CCY rate has changed. Check the amount with the customer again" (409, `code: TILL_RATE_CHANGED`,
`currency`) · "rateId is required for CCY: the rate the till showed" · "CCY is not one of the company's till
currencies" · "CCY has no approved till rate" · "tenderAmount is required for a CCY tender" · "CCY amounts take at most
N decimals" · "A card payment is taken in BASE only" · "CCY 10 is worth BASE 45000; it cannot pay BASE 100000" · "Only
one tender may be more than what is owed, and it must be cash" · "A cash tip is taken in BASE. Take it from BASE cash,
or record the tip on its own" · "No change is due for these tenders" · "Change names CCY twice" · "Change cannot be
given in CCY" · "The change adds up to BASE X; the change due is BASE Y" · "The CCY drawer holds only N; give the rest
of the change in BASE" · "The drawer does not hold enough BASE for this change" · "Register R has no CCY drawer. Name
its CCY drawer account under till currencies" · "Select the CCY mobile money account for this payment" · "Account A is
not held in CCY; a CCY payment needs an account held in CCY" · "Refund policy P is not allowed for this company" ·
"CCY has no approved till rate; refund in BASE". With the release switch off a tender or leg in another currency
answers 409.

Tests: `PosTillCurrencySaleIT` — example A (three currencies in), example B (change at the sell rate, and with one
rate), change in another currency from functional cash, the refusals above, a changed rate, a mobile-money tender in
another currency and its refund, example C (the three refund policies after the rate moved), the cap at what was
received, the unchanged journal of a functional sale, the release switch, an offline sale that keeps its rate. Each
ends with the shift's reconciliation free of issues.

#### MC-3: the shift per currency (V874). No new route

A shift has one row (`CashSessionCurrency`) per drawer it counts: every drawer of its register whose currency is
offered to tills, or that holds money. The functional drawer keeps its columns on `CashSession`. A drawer named after
the shift opened gets its row with its first movement (its float is what the ledger held before the shift's entries).
A drawer account belongs to one register: "Account A is already the drawer of register R; each register needs its own
drawer account". Treasury moves, expense payments and petty cash refuse a till-currency drawer account as they refuse
a register's functional drawer.

Optional fields (a request without them is served as before):

| Route | Field | Meaning |
|---|---|---|
| `POST /cash-sessions/open` | `openingCurrencies[]`: `currency`, `amount`, `sourceAccountId?`, `denomination?` | What a drawer holds. Left out, the drawer opens with its ledger balance and nothing is posted |
| `POST /cash-sessions/close`, `POST /cash-sessions/{id}/force-close`, `POST /pos/shift/handover` | `closingCurrencies[]`: `currency`, `counted`, `denomination?` | The count of a drawer |
| `POST /cash-sessions/movement` | `currency` | The drawer the pay-in, pay-out or adjustment is of |
| `POST /cash-sessions/{id}/banking` | `currency`, `receivedAmount` | Bank a drawer of another currency; `receivedAmount` is what a bank in the functional currency credited |
| `GET /pos/till-currencies` | query `cashSessionId` | Adds `drawerHolds` to each currency (the functional one too) and `blind` |
| sync ops `cash_session.open`, `cash_session.close`, `cash_session.movement` | the same fields in the payload | |

Rules:

- **Open.** A count above the ledger needs `sourceAccountId` (a cash or bank account held in the same currency; the
  money moves at that account's carrying value) or `autoAdjust` (in against the cash clearing account at the buy rate
  in force). A count below the ledger needs `autoAdjust`, a reason and an approver, as for the functional drawer (out
  to the clearing account at the drawer's carrying value); the refusals `OPENING_SHORTAGE_REASON_REQUIRED` and
  `MANAGER_APPROVAL_REQUIRED` then list the short drawers under `currencies`.
- **What a drawer should hold** = its float + cash in − change − refunds + pay-ins − pay-outs ± adjustments, from
  `CashCurrencyMovement`. While the shift is open this must equal the drawer's ledger balance in the currency;
  otherwise the reconciliation carries the issue "The CCY drawer movements differ from its ledger balance", which
  blocks the close like the same check on the functional drawer.
- **Close, force-close, handover.** A drawer that should hold money must be counted: 400 `code: CURRENCY_NOT_COUNTED`
  with `currencies`. A drawer that should be empty counts as zero when left out. Any difference needs the variance
  reason. The approval threshold compares the functional difference plus each other difference at its carrying value,
  all as absolute amounts, so an over in one currency does not hide a short in another. Each difference is posted to
  `cash_short_over` (source `cash_session_variance`, key `cash_session_variance:<session>:<CCY>`): a short leaves at
  the drawer's carrying value, an over comes in at its carrying rate (the buy rate in force when the drawer is empty).
  A count is frozen by a database guard. A handover gives each drawer to the incoming shift with what was counted.
- **A close made offline** that names no count for a drawer is not refused when it is replayed: that drawer stays
  uncounted, its money stays on the ledger, and the next shift opens with it.
- **Pay-in, pay-out, adjustment.** The counterpart is a cash or bank account held in the same currency (the money moves
  at carrying value) or an account that is not cash or bank (equity, liability, expense; a pay-in then comes in at the
  buy rate, a pay-out leaves at carrying value). A cash or bank account of another currency is refused: that is an
  exchange. Approval, reason and ownership rules are those of the functional drawer. Rows go to
  `CashCurrencyMovement` (journal source `cash_currency_movement`).
- **Banking.** Into a bank held in the same currency: a plain move at carrying value. Into a bank in the functional
  currency: an exchange, `receivedAmount` required, the difference to the carrying value on `fx_gain` / `fx_loss`. A
  bank of a third currency is refused. From an open shift it is a `pay_out` movement; after the close it is a journal
  entry with source `cash_session_banking`, as for the functional drawer.
- **Reports.** `GET /cash-sessions/{id}/reconciliation`, the X report and the Z snapshot gain `currencies[]` (per
  drawer: `openingFloat`, `cashCollected`, `changeGiven`, `cashRefunds`, `payInsTotal`, `payOutsTotal`, `adjustments`,
  `expectedCash`, `ledgerBalance`, `carryingValue`, and after the close `closingCounted`, `closingExpected`,
  `closingDifference`, `closingDifferenceBase`). `GET /cash-sessions/{id}` gains the same list,
  `GET /cash-sessions/{id}/movements` gains `currencyMovements[]` with a running total per currency (within one
  sale the money that came in is listed before its change), and
  `GET /cash-sessions/{id}/expected` gains `currencies` (code → amount). All are absent for a shift without such a
  drawer. A cashier who closes blind gets the amounts as `null`, `totals.changeForOtherCurrencies` too.

Messages: "Count the CCY drawer before closing" (`CURRENCY_NOT_COUNTED`) · "This shift has no CCY drawer" · "The
closing count names CCY twice" · "The opening float names CCY twice" · "Register R has no CCY drawer. Name its CCY
drawer account under till currencies" · "The CCY count is above the drawer ledger (N). Choose the account the added
CCY came from" · "The CCY count is below the drawer ledger (N). Reconcile the prior count or record the removal before
opening" · "Choose a cash safe or bank account held in CCY as the source of the CCY float" · "The CCY drawer does not
contain enough cash for this movement" · "Account A is not held in CCY; a CCY drawer movement goes to or comes from a
cash or bank account held in CCY" · "A correction to a closed shift is recorded in the company's currency" · "Deposit
CCY N exceeds the CCY on hand M" · "Bank CCY into an account held in CCY or in the company's currency; account A is
held in OTHER" · "State what the bank credited in BASE for the CCY N (receivedAmount)" · "CCY has no approved till
rate to value this cash at" · "The CCY drawer of this shift is already counted".

Tests: `PosTillShiftCurrencyIT` — a close with three counts (refusals, over and short posted at carrying value, the Z
snapshot, the frozen count), the threshold over all currencies, the next shift opening with what the drawers hold and
with counts that differ, pay-in / pay-out / adjustment / banking (same currency, exchange, third currency, after the
close) and the treasury guard, a handover, a drawer named after the shift opened, an offline close without counts.

#### MC-3.5: the reconciliation gate. One read-only route, one integrity check

Record with the figures: [`docs/audits/2026-12-22-pos-multi-currency-reconciliation.md`](../audits/2026-12-22-pos-multi-currency-reconciliation.md).
The same checks as SQL: `docs/audits/2026-12-22-pos-multi-currency-checks.sql`.

| Route | Permission | What it does |
|---|---|---|
| `GET /pos/reports/currency-reconciliation[?cashRegisterId=&days=]` | `pos:reports` | Compares the cash of other currencies with the ledger. `days` is how far back shifts are looked at (default 35, at most 400). Writes nothing |

To a caller who closes blind it gives no amounts of a till with an open shift (`blind: true` on its drawers and on that
shift, amounts `null`, and an issue without figures); see "The report of other currencies, and old credit bills".

Answer: `asOf`, `baseCurrency`, `days`, `ok`, `issues[]` (one sentence per failure) and five sections. Each section
that lists rows gives `checked`, `failed`, `truncated` (more than 500 failing rows) and only the failing `rows`.

| Section | Compares | Fails when |
|---|---|---|
| `drawers[]` | Per register, currency and drawer account: `ledger` (`amount`, `value`), `ledgerBySource` (`movements`, `opening`, `variance`, `banking`, `other`), `movementsRecorded`, `movementsTie`, `negative`, `ok` | the balance is below zero, or the shift movements do not add up to what their entries put on the account |
| `shifts` | Per shift and drawer: `openingFloat`, `movements`, `expected`; an open shift adds `ledger`; a counted one adds `counted`, `difference`, `differenceValue`, `postedDifference`, `postedDifferenceValue` | an open shift's drawer should hold another amount than the ledger holds (when it is the only open shift on the account), or the posted over / short is not counted − expected. A drawer left uncounted carries a `note` and does not fail |
| `payments` | Each cash tender in another currency has its `sale` movement; each cash-out leg has its `change` or `refund` movement | one is missing or of another amount |
| `refunds` | `tenderRefundedAmount` of an original payment = the refund payments linked to it; each refund payment has `refundOfId` and a journal entry | they differ or a link is missing |
| `exchangeDifferences` | `expected` (Σ value given − carrying value over cash-out legs), `recordedOnPayments` (Σ `fxAmount`), `postedToExchangeAccounts`, `ok` | the three differ by more than 0.01 |

With `cashRegisterId` only that register's drawers and shifts are read; an unknown id gives empty sections. Another
company's rows are never read (row security and the organization filter).

Integrity check **I29 `currency_drawers`** (`LedgerIntegrityService`, in `GET /reports/accounting/integrity[/live]` and
the nightly ledger monitor; see `docs/spec/accounting.md`): no drawer of another currency holds less than nothing; each
drawer movement of a shift is what its journal entry put on the drawer account, in the currency and in value; a counted
shift's own journals moved each drawer by its count less its opening float. Skipped when no till of the company holds
another currency.

Tests: `PosTillCurrencyReconciliationIT` — one shift with sales, change, a refund, pay-in, pay-out, banking and a count
that is one note short (every section ties; 47 USD at a carrying value of 211,500; exchange difference 7,600 three
ways; posted difference −1 / −4,500); a movement without its entry is found by the report, by I29 and by the shift
reconciliation; eight sales at once on a drawer that holds change for three; a sale sent twice and an offline sale
pushed twice after the rate moved; 401 without a token and another company sees nothing.

#### MC-4: the web tills. No new route; six answers gain an optional key

Nothing shows on a till whose company has no till currency, or on an installation with the release switch off: the
screens below read `GET /pos/till-currencies` and draw their currency parts only when it answers `enabled` with at
least one currency.

Answers that gained a key (absent for a company without an account or drawer in another currency, so the answer of
every other company is the one it was):

| Route | Key | Meaning |
|---|---|---|
| `GET /pos/payment-methods`, `GET /accounts/pos-payment-methods`, sync pull `paymentMethods` | `accountCurrency` | The currency the mode's account is held in, when it is not the company's. The till takes that currency with this mode, at the till rate |
| `GET /cash-registers/{id}/drawer-balance` | `currencies[]`: `currencyCode`, `decimals`, `accountId`, `ledger` | The register's drawers of other currencies a shift would open with (offered at the tills, or still holding cash) and what the ledger says each holds |
| `GET /cash-sessions/{id}/drop-targets` | `currencies[]`: `currency`, `decimals`; `currencyId` on a safe | The currencies the shift keeps a drawer in; a safe held in another currency names it (a bank always did) |
| `GET /pos/payment-accounts` | `currencyId` | On an account held in another currency. The open-shift screen offers only accounts in the company's currency as the source of its float |
| `POST /cash-sessions/close`, `POST /cash-sessions/{id}/force-close` | `currencies[]`: `currency`, `expected`, `counted`, `difference`, `differenceBase` | What each drawer of another currency was counted at, in the shape a handover answers. The till states the result of the whole count on its closing screen and closing statement |
| `GET /returns/invoices/{id}` | `tenderCurrencies[]` | The other currencies the sale was paid in. The returns screen asks how such money goes back only then |

**A refusal that can be sent again.** A sale that names another currency is checked before anything of it is locked
or written (`PosInvoiceService.preflightTill`, a read-only transaction at the start of checkout, tab settle and order
settle): the rate the till showed, the drawers, the legs of the change, what the drawers can give. Such a refusal
(400, or 409 `TILL_RATE_CHANGED`) therefore answers `safeToRetry: true`, and the till sends the sale again under a new
key once the cashier has looked at the amounts. The payment runs the same checks again under its locks. The till also
checks the change against what the drawers hold before it sends the sale ("The CCY drawer does not hold that much"),
unless a blind count hides the amounts.

**A blind count stays blind.** The server's refusal of change a drawer cannot give names the amount the drawer
holds ("The CCY drawer holds only N; give the rest of the change in BASE") only to a caller who may see it. A
cashier who closes blind (`blindClose` on, no `cash_session:approve_variance`) is told "The CCY drawer does not hold
that much; give the rest of the change in BASE", so a refused sale cannot be used to read a drawer.

Screens (`web/src`):

| Screen | What it does with other currencies |
|---|---|
| Payment (`pages/pos/PaymentDialog.tsx`; maths in `features/pos/till-currency.ts`) | Currency chips for cash (the company's first), the rate in one line, amount received with its value (it starts with whole notes: 3 for 2.98 dollars), quick amounts from the currency's notes, what is still owed (under it the same in each other currency, to the cent), change due, the change the till suggests (all in the company's currency first; then the over-paid currency in whole notes with the rest in the company's; then each other currency allowed as change) and "Other" to type the legs. Only one tender may be more than what is owed and it must be cash. After a refused payment with other money the window reads again what the till takes: what was worked out at a rate that moved (409 `TILL_RATE_CHANGED`), or is in a currency no longer offered, comes off the list, and an amount typed in such a currency goes back to the company's (12 dollars are not read as 12 shillings). Mobile money and bank take the currency of the mode's account. Shown only on a till with an open shift: a payment on a customer tab stays in the company's currency |
| Old credit bill (`pages/pos/RecordCreditPaymentDialog.tsx`; maths in `features/pos/credit-payment.ts`, the parts it shares with the payment window in `pages/pos/TillCurrencyParts.tsx`) | The same currency buttons, rate lines, quick notes and ways to give change; "The report of other currencies, and old credit bills" below |
| Terminals (`Terminal.tsx`, `RetailTerminal.tsx`, `SplitBillDialog.tsx`, `DisplayPage.tsx`) | Send the tender currency, amount and rate id and the change legs; the message after the sale and the customer display name the change per currency ("USD 76 + SSP 400") |
| Return (`pages/returns/NewReturnPage.tsx`; the same choice in `CancelOrderDialog.tsx`) | "Cash paid in another currency goes back", on a sale that was paid in one: the pay-out policies the company allows, its default chosen; the message names what to hand back |
| Open shift (`ShiftOpenDialog.tsx`) | One row per drawer, the company's own last, filled with what it holds; none may be left empty (since 2026-12-27; before, the other currencies were optional). A count that differs is shown as a difference to accept (a shortage with reason and approver, as for the company's drawer) |
| Close shift, handover, forced close, offline close (`ShiftCloseDialog.tsx`, `HandoverDialog.tsx`, `cash/ShiftCustodyPanels.tsx`, `OfflineShiftCloseDialog.tsx`; rows in `CurrencyDrawerCounts.tsx`, rules in `features/pos/currency-drawers.ts`) | A count per drawer, as a total or note by note, never added to the company's cash. A drawer that should hold money must be counted; with a blind count every drawer must be: the count does not go on to the review before that. The confirmation and the result name each currency. The closing statement prints every drawer in the same lines (opening float, received, change given, refunds, cash in, cash out, expected, counted, difference), the company's own too when the shift took other money; without other money it is the paper it was. The handover slip names every currency handed over |
| Cash in and out, safe drop, banking (`cash/TillCashDialogs.tsx`, `cash/CashRegistersPage.tsx`) | A "Drawer" choice per currency. A safe is offered only for the currency it holds; a bank held in the currency takes the cash as it is, a bank in the company's currency asks what it credited. The register page lists each drawer's movements and totals; change given has its own label. Cash in and out of such a drawer offers as counterpart the cash and bank accounts held in that currency and the accounts that hold no money (an expense) |
| X and Z report (`ReportsPage.tsx`) | A row per drawer of another currency, in that currency: float, cash collected, change given, refunds, cash in, cash out, expected (and counted and difference on the Z report). The card "Change for other currencies" says what the company's own drawer gave out for them (`totals.changeForOtherCurrencies`) |
| Shift handovers (`ReportsPage.tsx`) | A column "Other currencies" with the count and the difference of each, when a handover had any; "short" and "over" count every drawer |
| Register page (`cash/PaymentAccountsPanel.tsx`, `cash/CashRegistersPage.tsx`) | A drawer of another currency is stated in its own currency in the accounts table. Since 2026-12-27 each drawer has a card, and one list has every transaction with in, out and balance per currency (see "The cash book of a till" below) |
| POS > Configuration > POS Settings > Exchange Rates (`ExchangeRatesPage.tsx`, `/pos/settings/exchange-rates`; a page of its own since 2026-12-31, for whoever may change settings) | "Till currencies": add a currency, offered at the tills or not, one rate or two, change allowed, new rate (rate for taking payment, rate for giving change, reason; active as soon as it is saved), the rate in force as "Exchange Rate: 1 USD = 7,600 SSP", every rate change in a table with pages (one is Active, the others Inactive), with approve and reject (`RateChangesCard.tsx`), notes and coins per currency (the company's too), whether a new rate needs a second person, whether it is the exchange rate of the whole system ("Use this rate in the whole system", `applyToBooks` of `PUT /pos/till-rates/policy`, off by default; ADR-S106 section 25), the refund policies. Saves on its own, by the permissions of each route |
| Every web screen that names a till rate, and "Rate in use" in Company Settings | Written per 1 unit of the stronger currency: "1 USD = 3,750 UGX" with books in UGX, "1 USD = 7,600 SSP" with books in USD (`quotedRate`). It is typed the same way round, and a link in the form turns it round. The API and the table keep the value of 1 unit of the other currency with 8 decimals (7,600 is sent as 0.00013158); of two typed rates the one for change is then the lower one. The approval notice, the server's refusals and the Android till still say "1 SSP = 0.00013158 USD" |
| Registers (`pages/settings/RegistersSettingsPage.tsx`) | "Other currencies": the drawer account of the register per till currency, among the cash accounts held in that currency and not in use |
| Payment modes (`components/money/PosPaymentMethodsPanel.tsx`) | A badge with the account's currency |

Offline (`lib/offline/cache-policy.ts`): `pos-till-currencies`, `pos-till-currency-setup`, `pos-till-drawers` and
`pos-denominations` are kept for offline use; `pos-till-rates` (the history) never is. A sale queued offline keeps the
tender with the rate id the till showed (MC-2 decides what the server does with it).

Languages: every new phrase has an Amharic and an Arabic text (`lib/i18n/phrases/am.json`, `ar.json`); amounts, rates
and currency codes are drawn left to right inside a right-to-left page.

Choices made in this phase (for the owner):

- A wallet or bank account held in another currency is not counted at the close of a shift (nor at a handover):
  what its provider shows is in that currency, while a shift keeps its expectation in the company's. The close asks
  for the accounts in the company's currency as before (`SessionReconciliation.trackedTenderAccountIds`); the other
  ones are reconciled in their own currency in Cash and Banks. Counting them in the shift, in their currency, is a
  later step.
- Other currencies are offered only on a till with an open shift. Payments taken elsewhere (customer tab, sales
  screens) stay in the company's currency, as the ADR's rule 4 says; a bill sold on credit can be paid in them since
  2026-12-24.
- An amount in another currency is written as "USD 76" or "SSP 400", code first, without grouping by locale, so
  that a cashier reads the same text in every language.
- The notes of the company's own currency come from the server once till currencies are in use; a company that does
  not use them keeps the lists built into the web client.

Tests: `till-currency.test.ts` (value at a rate, amount covering a value, quick amounts, change suggestions for ADR
examples A and B, change legs typed by hand), `currency-drawers.test.ts` (drawers of a shift, of a register and
offline, counts, hidden amounts, opening floats, change text, closing statement), the offline cache-policy test;
`PosTillShiftCurrencyIT.dialogsAreToldOfEachCurrency` for the answers, `PosTillCurrencySaleIT.refusedSaleMayBeSentAgain`
for the early check.

#### Cash rounding next to another currency, wrong and old rates (2026-12-23, branch `fix/pos-till-currency-rounding`; awaiting owner approval)

ADR-S106, sections 15 and 16. No migration, no new route; every answer only gains keys.

**Rounding.** `retail.cashRounding` ([pos-retail.md](pos-retail.md), "Cash rounding") met money in another currency badly:
the whole bill was rounded as soon as any cash was in it. At a rate that does not end in 00, a sale paid with some dollars
and the rest by mobile money stayed open for an amount no payment covers, and change could be due in coins that do not
exist. Now:

- Money in another currency counts at its value (`amount` of the tender), like mobile money. Only cash in the company's
  currency is rounded: next to it, as change, and in a refund. A rest too small for any coin is dropped.
- The change in the company's currency may be sent exact or rounded; left out, the server gives the rounded rest. Any
  other amount is refused as before ("The change adds up to BASE X; the change due is BASE Y").
- The difference of change and refunds is one line of the payment's entry on "Rounding Differences", described as
  `Cash rounding · till`; the difference of the bill is the bill's rounding line, as before. The shift reconciliation, the
  currency reconciliation and the till-to-ledger reconciliation know both.
- `change` in the answers and `changeLines[]` are what is handed out. `GET /pos/receipts/{invoiceId}` adds `changeGiven` and
  `changeRounding`; receipts print a "Rounding" row above the change.
- **Split bills** follow the setting too, in the company's currency as well: `POST /pos/split-bills/{id}/settle` rounds what
  is paid in cash, and an open bill carries `rounding` as a quote does. `expectedTotal` stays the exact total of the bill.
- The cash of one refund is rounded once over all payments it goes back on (it was rounded payment by payment, which
  could be up to one step more or less than the return screen said for a bill paid in cash more than once).
- A sale in the company's currency alone runs the code it ran before, line for line.

**A rate far from the one in force** answers 409 `code: TILL_RATE_LARGE_CHANGE` with `limitPct` and `changes[]` (`side`,
`rate`, `comparedWith` `inForce` | `buyRate`, `other`, `changePct`): "The new USD rate 37500 is 900 % above the one in force
(3750). Check it, and confirm it if it is right". Sent again with `confirmLargeChange: true` it is entered.

**A rate that waits** sends a notice to everybody who may approve it (`currency:approve`, without the person who entered
it): category `accounting`, `payload` `{kind: till_rate_pending, rateId, currencyCode, href: /currency}`. `GET
/currencies/rates` adds `fromCode`, `toCode`, `previousRate`, `reason` and `createdByName` to each row. The header of the web
app shows "Rates to approve: n" (every minute anew) to whoever has `currency:read` and `currency:approve`, for the rates
somebody else entered: the app shows its notices on no page yet.

**An old rate.** `multiCurrency.rateOldAfterHours`: from this age on the payment window marks the rate. It stops nothing.
A till reads the rates with each payment window, when a shift opens, and every five minutes in between: a sale without a
connection is made at the rates read last, which were those of the payment before, and on a new shift yesterday's.

**What a device did is booked** (`OfflineReplay` now covers these sync operations): `cash_session.close` without counts of
other currencies was refused with `CURRENCY_NOT_COUNTED`, although this file said it is not; `sale.refund` and `sale.void`
without `refundPolicy` took the company's default and could book notes of another currency that never left the drawer: they
go back in the company's currency; `cash_drawer.open` without approval was refused, although
[pos-retail.md](pos-retail.md) said it is not. A refund whose goods wait for the stock keeps the policy the device named.

Screens: the payment window shows what is left for each way to pay (exact for other currencies and mobile money, rounded
for cash), the change that is given with what it was rounded by, and since when the rate holds; "Till currencies" shows how
far a typed rate is from the one in force, asks once more when it is far, and has the two limits; the Currency page lists
the rates that wait with both sides, the change in percent, the reason and the person; the receipt a till prints without
the server names the notes and the rounding, and a discount of 3.3 % as 3.3 % (it said 3 %); the receipt page of the
office names what was paid and given in another currency, with the rate. The receipt of the last split bill opens when it
is paid (it was missing, and opened with the next table). `itemCount` of `GET /pos/receipts` counts what was sold, without
the rows of a service charge and of a rounding.

Tests: `PosTillCurrencyRoundingIT` (the examples of the ADR, change in two currencies, a tip, the direction, the three
refund rules, part refunds, offline sales, split bills, a sale in the company's currency unchanged; each ends with the
drawer, the shift and the ledger in agreement), `PosTillCurrencySyncIT`, `RefundPayoutTest`, `TillRateIT`,
`TillCurrencySetupIT`, `PosCashDrawerIT`; web: `till-rounding.test.ts` (every sale of a sweep over rates, notes and bills can
be settled, in coins that exist), `bill-text.test.ts`, `pending-rates.test.ts`.

#### The report of other currencies, and old credit bills (2026-12-24, branch `feat/pos-currency-takings`; awaiting owner approval)

ADR-S106, sections 17 and 18. No migration; one route.

| Route | Permission | What it does |
|---|---|---|
| `GET /pos/reports/currency-takings[?fromDate=&toDate=&registerId=]` | `pos:reports` | The money the tills took in other currencies, one row per day of the company, till and currency. Writes nothing |

Answer (amounts are text, in the row's currency; keys that end in `Value` are in the company's):

| Key | Meaning |
|---|---|
| `rows[]` | `date`, `registerId`, `registerName`, `currency`, `decimals`, `opening`, `taken`, `takenValue`, `changeGiven`, `refunded`, `cashIn`, `cashOut`, `banked`, `countDifference`, `other`, `closing`, `closingValue`, `otherwise`, `otherwiseValue`, `matches`, `problems[]`; the newest day first. A day without movement has no row |
| `drawers[]` | `registerId`, `registerName`, `currency`, `decimals`, `holds`, `value`: what each drawer holds now, whatever days were asked for |
| `oldRates[]` | Payments a till took without a connection at a rate that was no longer in force: `paymentId`, `invoiceId`, `invoiceNumber`, `registerName`, `paidAt`, `currency`, `decimals`, `amount`, `rate`, `rateInForce`, `difference` (what the money was worth more, or less, at that rate) |

- `opening` + `taken` − `changeGiven` − `refunded` + `cashIn` − `cashOut` − `banked` + `countDifference` + `other` =
  `closing`, and `closing` is the balance of the drawer's account in the ledger after everything up to that day. Money
  of the old books on that account (ADR-S108) is in `opening` of the day it is posted on, never in `other`.
- The day is the one of the shift (`CashSession.businessDate`), whatever day its entries are dated: a sale after midnight
  is dated on the new day, the count and the deposits of the same shift on the old one. A deposit after the close counts on
  the day it is made. What has no shift counts on the day that starts at 06:00 on the company's clock
  (`OrgDates.tradingDate`), like the other reports of the POS.
- `matches` is false with a reason in `problems`: `movements_differ` (the drawer movements are not what their entries put
  on the account), `entry_without_till` (an entry no till made; its amount is in `other`), `below_zero`.
- `otherwise` is what a mobile-money or bank account held in the currency received, less refunds. It never was in the
  drawer.
- A shift that puts the float in from a safe shows it as `cashIn`; a drawer that opens with more or less than the ledger
  has shows it as `countDifference`, as the close does.
- **A blind count stays blind.** For a till with an open shift, a caller who closes blind (`CashSessionService.blindFor`)
  gets `blind: true` and `null` for `taken`, `changeGiven`, `refunded`, `closing` and their values from the day of that
  shift on (and for `opening` of the days after it), and for `holds` and `value`. The rest of a row (cash in and out,
  banking, a count difference) stays. `GET /pos/reports/currency-reconciliation` does the same.

**A bill sold on credit** (`POST /pos/invoices/{id}/payments`, `PosInvoiceService.collect`):

- `tenders[]` and `change[]` in other currencies were taken here since MC-2, without a test. They are now checked before
  anything is written (`preflightTill`), so a refusal (409 `TILL_RATE_CHANGED`, a drawer without the change) answers
  `safeToRetry: true`.
- Cash closes the bill in the steps of `retail.cashRounding`, whatever `appliesTo` says: 39,285 is closed by 39,300, and
  120,040 by 32 USD at 3,750. The payment is booked for what was open, the drawer for what was handed over, and the
  difference on "Rounding Differences" in the entry of the payment (`PosRounding.settling`, `Side.roundedBy`). The exact
  amount closes the bill as before; any other amount above it is refused as before.
- The receipt of such a bill has "Cash tendered", "Rounding" and "Change"; `GET /pos/receipts/{invoiceId}` has
  `changeRounding` and `changeGiven`. For a bill paid in several parts "Cash tendered" is what was handed over in all of
  them, when any of it was rounded or in another currency.
- A refund of such a bill hands out its cash in whole steps, also when everything comes back (39,300, not 39,285), and
  answers `payoutLines[]`; nothing stays on "Rounding Differences".
- Payments the server makes itself through `receivePayment` (tab, split bill, repair) run the code they ran before.

**A tip on a receipt.** The receipt counted a cash tip as change: 26,000 paid out of 40,000 with a tip of 5,000 printed
"Change 14,000", and 9,000 were given. It has a row "Tip" now and the change that was given; `GET /pos/receipts/{invoiceId}`
has `tip {amount, method}` (absent without one). The receipt a café till prints without the server has the row too.

Screens: POS Reports → "Other Currencies" (`ReportsPage.tsx`): what the drawers hold now, whether everything matches the
books and what does not, the rows (a kind of movement that never happened in these days has no column), and the sales
made at an old rate; CSV and PDF like the other tabs. The window for an old credit bill (receivables, customer, partner,
and *Register Payment* on the invoice page of a sale from a till) offers the currencies of the open shift's till, fills in
what closes the bill (rounded in the company's cash), says what stays open, and gives change as the payment window does.
The invoice page had a second window for such a bill: the exact amount in cash only, no account to choose, and the next
part answered with the result of the one before. It opens the same window now; there, what reached a bank or mobile-money
account is recorded without an open shift too, as before.

Tests: `PosCurrencyTakingsIT` (every kind of movement, day after day, a shift past midnight, money that is not in the drawer,
what does not match, a blind cashier, 401 and 403), `PosCreditBillCurrencyIT` (odd bills in cash, in parts, dollars in part, next to
shillings and with change, a rest no coin can pay, a changed rate, the receipt, a return; each ends with the drawer, the
shift and the ledger in agreement), `PosKeptPaymentIT` (a payment the till sends again: the rate changed, the drawers hold
less, the currency is off, on every payment route; a till whose clock is behind); web: `credit-payment.test.ts` (every old
bill of a sweep over rates and notes can be closed), `kept-payments.test.ts` (what is sent again and when, what comes to
the review, what the close names, the parts of a credit bill).

#### Other currencies and cash rounding on the Android till (2026-12-24, branch `feat/android-till-currencies`; awaiting owner approval)

ADR-S106, section 19. No migration and no route: the server sends the phones two more settings rows and names the currency of
accounts held in another one ([sync.md](sync.md), "Other currencies and cash rounding on the Android till"). Before, a phone
took the company's currency only and did not round cash: in a company that rounds, its bills had to be corrected at sync.

| Screen of the app | What it does |
|---|---|
| Payment (`TerminalCheckout.kt`; rules in `PaymentDesk.kt`, `TillPayment.kt`, sums in `TillCurrencyEngine.kt`) | Cash of the company in whole steps, with a line that says what the bill was before. Currency buttons for cash, the value and the rate with since when it holds (an old one stands out), quick amounts from the notes, the change in the ways the web till offers or typed. An account held in another currency is paid in that currency, never more than is owed |
| Open shift (`CashDialogs.kt`) | A count per drawer of another currency; more than the books hold names the safe or bank of that currency it came from |
| Cash in and out | The currency first, then the accounts that belong to it |
| Close shift | A count per currency. Every drawer that holds or moved money has to be counted; a difference in any of them needs the reason and, from the limit on, a manager |
| Receipt and reprint (`ReceiptPrinter.kt`) | `USD 10 @ 3,900` with its value, "Rounding", and the change per currency |
| Orders, POS report, shift history, X and Z figures | Each currency in its own column of figures; the shillings drawer without them. The CSV too |

- **Other currencies are taken only while the last sync is at most 24 hours old,** and only in a shift that opened with a
  drawer of that currency. The payment window says why a currency is missing. While it is open the till reads the rates
  again when they are more than five minutes old; a payment counted at a rate that has changed is taken off again. A last
  check stands before the sale is booked.
- **A refund on the phone is paid out in the company's currency,** at the rate of the sale, in whole steps, and says so. The
  choice of a currency stays with the return screen of the office. Once it is recorded the till says what to hand back:
  "Hand back UGX 35,000 and the tip of UGX 2,000", "Return UGX 14,132 by Airtel" (the name on the payment button).
- **The phone works a refund out as the server does** (`RefundEngine.kt`, after `PosInvoiceService.refund`, `RefundPayout` and
  `TillTenderService.refund`). Goods go back at what they were sold for, with their add-ons, the tax and their share of an
  order discount; a service charge goes with them in proportion, the rounding of the bill with the last of them. The amount
  goes over the payments by what is left of each, in the order they were taken, and only its cash is rounded. The phone
  went by the list prices of the lines before, and told the cashier another amount than the books took. It now keeps with a
  sale what each line was sold for (`subtotal`, `taxAmount` in its own copy of the lines), and with a refund what went back
  on which payment. A sale or refund from before the update is worked out by the prices; of a sale with add-ons or a tax on
  top the prices do not say what a part is worth, so it goes back whole or in the back office.
- **One refund after the other.** While the server has refused an earlier refund of the sale, the next one is refused at the
  phone until that one is sent again or given up on the Sync screen. After it was given up, the tip does not go back twice.
- **Refunds made elsewhere are not known at the phone.** When goods of the same sale were taken back on the web or at another
  till, the phone still offers them. The server then books what is left of the bill, or refuses the refund when nothing is.
  The money is missing at the count of that shift.
- **Refused at the till instead of at the sync** (`RefundRepository.kt`): cash back without an open shift, more of it than
  the drawer holds, and a refund of nothing but free goods. The server refuses them, and a refused operation keeps the
  shift from closing. The message names no figure, for the cashier who counts blind.
- **The tip goes back with the last of the goods,** out of the drawer or on the account it came in on, as the server books it
  (`PosTipsService.reverseForRefund`). It stayed in the phone's drawer before, and the count was short by it.
- **A tip on mobile money, a card or a bank transfer names the account its payment came in on,** as on the web till. The phone
  left it out: the server booked the tip on the default account of the method, or refused the whole sale when there is none.
- **The expected balance of a wallet** at the close takes off what refunds sent back on it and adds the cash paid into it
  from the drawer. It was the takings alone.
- **What a manager gave up on in the sync list** (a refused refund, cash movement, or the tip of a refused sale) no longer
  counts in the drawer. Only the sale did not.
- **A second tap** on a refund, on the opening or the close of a shift, on cash in or out and on "No sale" records nothing:
  the button waits, and the check and the record are one transaction.
- **Mobile money of more than what is left** after cash in the company's currency sends that cash back as change, as it did
  before the app rounded.
- **A cashier who closes blind** sees no figure of a drawer of another currency either, and the payment window does not say
  that a drawer holds too little for a change; the till lets such a change through, and the count shows it.
- Not on the phone: banking and exchange of other currencies, the handover, payments on old credit bills.
- **The next shift starts from the last count, also without a connection.** The server books the count of a close as what the
  drawers hold. Until that close has been sent and a sync has brought the new balances, the till opens the next shift on the
  same register with the counted amounts, shillings and other currencies alike. It went by the balances of the last sync
  before, and asked the next cashier where the money came from that the last one had left in the drawer.
- **A reprint** carries the tax, the total and the rounding of the sale itself and names a tip on a card payment; it summed up
  the lines before and showed the difference as change. A service charge or an order discount has no line of its own on it.
- A sale from before the update counts as it did (Room version 17, `MIGRATION_16_17`, only adds columns).

On the server, for the web till and the return screen as well (ADR-S106, sections 8, 11 and 12):

- **A refund goes over the payments of its bill in the order they were taken** (`PosInvoiceService.refund`). The order was not
  stated, so the last shilling of a division could land on another payment than at the till.
- **Things that were free do not keep a bill open.** When all that was paid for is back, the refund takes what is left of the
  bill, and the tip goes back, whether a free item comes back or not.
- **Goods worth more than what is left of a rounded bill are refunded with what is left.** On a bill of 9,650 + 9,650 + 10,
  rounded to 19,300, the second bottle gives back 9,600 after the first gave 9,700. It was refused with "Refund exceeds
  remaining invoice value" while the bag of 10 stayed out.
- **A bank or mobile payment in another currency given back in parts** goes back to the cent: each part is at least the
  smallest unit, and the last one takes what is left of the payment. Nine parts of USD 20 left cents on the account, and an
  item worth less than a cent could not be refunded.
- **A shift closed on a phone without a connection** with a difference the phone could not see (`CashSessionService`: a price
  changed while its sales waited, an account to count that it did not know) is closed, with the difference for the manager to
  review. The close was refused before, and the shift stayed open. A wrong PIN is still refused. The phone says what it
  expected (`tillExpected`, [sync.md](sync.md)): a difference somebody approved there that is another one in the books is
  listed for review as well. A counted wallet that the office has removed since no longer refuses the close.
- **Refunds of a bill paid in another currency hand out no more than its cash, rounded once** (`TillTenderService.ownCash`;
  ADR-S106, section 15). Each refund was rounded on its own: with rounding up, many small ones gave out 4,200 for 3,750.
  When nothing is left to hand out the return screens say so.
- **A difference in another currency alone can be reviewed** (`PATCH /cash-sessions/{id}/variance`), as the list of shifts
  asked for; it was refused because the shillings were right.

Tests: `TillCurrencyEngineTest` (the shared cases), `TillPaymentTest` (every bill of a sweep over rates, steps and mixes can be
paid), `PaymentDeskTest`, `CheckoutSheetTest` (what the cashier sees, taps and sends), `TillCurrencyGoldenTest` with
`PosTillCurrencyPhoneIT` on the server (a whole day in three currencies, both ways over the wire), `RefundEngineTest` (cases with
a figure to check, and a sweep of bills taken back in parts) and `RefundDayTest` with the same server test (a café's day of
refunds: what the cashier was told is what is booked on each payment), `ShiftCurrencyTest` (float, cash in and out and count
under the rules of the own drawer, and the next shift without a connection) with `CashDialogsTest` for its three windows,
`RefundTest` (what is refused, the tip, the wallet, a second tap, a refund the server did not take, sales from before the
update), `EscPosTest`, `PosReportTest`, `RoomMigration17Test`; server:
`PosTillCurrencySyncIT` (the rule, the switch and a price changed before a phone's sales arrive, a difference approved at the
phone that is another one in the books), `PosCashRoundingIT`, `PosTillCurrencyRoundingIT` (many small refunds),
`PosTillCurrencySaleIT` (parts of a transfer), `PosTillShiftCurrencyIT`.

#### The cash book of a till with several currencies (2026-12-27, branch `feat/till-cash-by-currency`; approved by the owner that day)

ADR-S106, section 20. No migration, no new route. Every key below is new and only there for a shift, a register or a bill
of a till that keeps more than one currency (`tillBanking` is in every answer of the settings). Amounts are texts; null is
hidden (a blind count). The other currencies come first, the company's own last.

| Answer | New keys |
|---|---|
| `GET /cash-sessions/{id}/movements` | `drawers[]`: `currency`, `decimals`, `own`, `accountId`, `accountCode`, `accountName`, `opening`, `received`, `changeGiven`, `refunded`, `cashIn`, `cashOut`, `in`, `out`, `expected`, `counted`, `difference`. `transactions[]`: `id`, `at`, `kind` (`sale`, `refund`, `supplier_payment`, `pay_in`, `pay_out`, `adjustment`), `invoiceId`, `number`, `reason`, `amounts[]` (`currency`, `in`, `out`, `balance`), `other[]` (`label`, `currency`, `amount`, `out`: money that is in no drawer) |
| `GET /cash-sessions/history` | per shift `currencies[]`: `currency`, `decimals`, `openingFloat`, `closingExpected`, `closingCounted`, `closingDifference` |
| `GET /cash-sessions/report/daily` | per shift `currencies[]`: `currency`, `decimals`, `openingFloat`, `salesTotal`, `payInsTotal`, `payOutsTotal`, `refundsTotal`, `expectedCash`, `actualCash`, `variance`, `bankedAmount` |
| `GET /cash-registers/{id}/drawer-balance` | `drawers[]`: `currency`, `decimals`, `own`, `accountId`, `accountCode`, `accountName`, `ledger` |
| `GET /pos/receipts/{invoiceId}` | `cashLines[]`: `at`, `kind` (`received`, `change`, `refund`, `cash_in`, `cash_out`), `currency`, `amount`, `rate` and `value` (another currency only), `drawer`, `label` (when `drawer` is false). `cashTotals[]`: `currency`, `decimals`, `in`, `out`, `net` |
| `GET /pos/settings`, `PATCH /pos/settings` | `tillBanking` (default true). False: `GET /cash-sessions/{id}/drop-targets` answers `banks: []` |
| `GET /pos/settings`, `PATCH /pos/settings` | `handoverNeedsManager` (default true), `handoverCashierMayApprove` (default false): `docs/spec/pos-retail.md` "Shift handovers" |

One answer changes: the `currencies[].openingFloat` of an open shift (`GET /cash-sessions/{id}`, `/{id}/reconciliation` and the
X report) is no longer hidden from a cashier who closes blind. The opening of the company's own drawer never was, and the
cashier counted both in.

`in` less `out` of a drawer plus its opening is its `expected`, which is the figure the shift is closed against. The change of
a sale in the company's own cash is `Invoice.amountTendered` less what the payments of that settlement put in the drawer or
on another account (`accounting/application/TillCashBook.java`); a bill paid in parts has its change on the part it was given
with. Cash rounded at the till counts as it was handed over.

Screens (`web/src/pages/pos`): the register page (`cash/CashRegistersPage.tsx`, `cash/TillCashBook.tsx`) has a card per drawer
and the list with in, out and balance per currency; a past shift opens the same with "View transactions"; the shift list and
the day have a line per currency. The opening (`ShiftOpenDialog.tsx`) asks for every currency, each box filled with what the
ledger holds; none may be left empty. The closing form (`ShiftCloseDialog.tsx`) names what each drawer opened with. The receipt
(`ReceiptCash.tsx`) lists what was received and given back. The payment windows say when no notes make the amount typed in
another currency. An amount with cents is written with two decimals (0.80), and so is every figure of a drawer that has some. Cash
in and out of the company's own drawer no longer offers an account held in another currency (`counterpartsOf`): the server
refuses that movement, because it would be an exchange.

"Register & drawer" in the POS settings has the switch "The cash of the tills goes to a bank". Off (a shop without a bank): the
register page shows the drawers of the till and not the accounts of the company; a closed shift is not offered for banking;
the tills have no "Bank deposit"; no bank is offered for cash in and out or as the source of an opening float; the payment
windows have no "Bank" unless a payment method of that kind is set up (the back office keeps it); the day has no "Banked"
column unless something was banked, and does not ask to settle card and mobile money to a bank; and the counts of mobile
money and card are not called bank balances. Those counts stay: a close still asks for every account the tills are paid into
(`trackInShift` of the payment method).

Tests: `PosTillCashBookIT`; web: `till-cash-book.test.ts`, `till-cash-book-page.test.ts`, `till-banking.test.ts`.

#### MC-5: the check in the browser

The screens above were used as a cashier, a manager and an administrator on the production bundle, on a cafe and a
retail till, in English, Amharic and Arabic: [record](../audits/2026-12-22-pos-multi-currency-browser-check.md)
(19 flows, the taps counted, 14 faults found and fixed, the points left for the owner). What the check changed is
written into the MC-4 section above: the early check of a sale, the keys on `GET /pos/payment-accounts`,
`GET /returns/invoices/{id}` and on the close of a shift, the accounts a shift counts, the blind refusal. Tests
added by the check: `PosTillCurrencySaleIT.refusedSaleMayBeSentAgain` and
`.blindCashierIsNotToldWhatTheDrawerHolds`, the close answer in `PosTillShiftCurrencyIT`, and
`shift-tracked-accounts.test.ts`.

### Till rehearsal in a shop (2026-12-22, branch `fix/retail-till-rehearsal`; awaiting owner approval)

A shop day on the retail till, checked against the ledger; the list of changes is in
[pos-retail.md](pos-retail.md) ("Till rehearsal"). What a café or rental till gets from it: receipt names that continue
on the next row with amount columns that grow, the service charge and rounding in rows of their own, the payments of a
mixed sale, the credit rule on `GET /pos/customers/{id}/credit`, the approval kinds `no_sale` and `cash_out`, product
pictures that stay, returns without a receipt in the X/Z and period reports. The rule that the open orders of a floor
stop a shift from closing is unchanged there.

### Sales on account: one limit for the till and the office (2026-12-23, branch `fix/till-credit-limit`; awaiting owner approval)

Deviations from Nest. No migration; no route or field changed (one optional parameter); the refusals keep their Nest
wording. This closes a gap in ADR-S022, which names the central credit management the only credit authority for every
channel.

1. **The limit counts everything the customer owes.** Nest compared the limit with the unpaid credit sales of the till
   only, so a customer whose limit was used up by office invoices could still buy on account at the till. The till now
   asks `CreditService.standing`: receivables, unpaid till sales on account, confirmed orders not yet invoiced, less
   deposits and credits. `outstanding` and `available` on `GET /pos/customers/{id}/credit` are that figure (never below
   0). The order being charged is left out, so it does not count twice; `?orderId=` does the same for the payment window.
   The limit on the customer's tab still applies when the customer has none.
2. **An open cart is no debt.** The central figure counted every saved cart of a till as an order on account, also in the
   office (`OrdersCreditContributor`; ADR-S022 means credit orders only). It is checked when it is charged.
3. **What the office granted works at the till.** Extra room and a waived hold (`PartnerCreditOverride`) count for
   everybody but the person who granted them, as in the office. A customer whose credit risk is `blocked` is refused
   like one on hold.
4. **A sale on account has a due date.** It takes the payment term of the customer when the invoice has none, and the
   due date that term gives. Without one, every statement and ageing report counted it as overdue from the day of the
   sale. A customer without a payment term still gets no due date. Invoices from before this change stay as they are.
5. **No connection.** The till showed "No limit" and "owing 0" for a customer it had not read before the connection was
   lost. It now shows a dash and says that the limit is checked when the sale is sent.
6. **Customer page.** Where the tile "Outstanding" is more than the till's own sales, it says so.

Not asked at the till, as before: the limit of a customer group, the overdue rule, the credit period and the review date
of the central policy. The central overdue figure does not include till invoices.

Tests: `PosCreditLimitIT` (7), `CentralCreditIT`, `CreditControlIT`, `PosMoneyIT`, `PosTabPaymentIT`.

### Side menu: one Reporting block (2026-12-24, web only)

Point of Sale showed the sub-heading Reporting twice, because Fiscal queue stood apart from the other reports. It now
shows one block in the owner's order: POS Reports, Kitchen Reports (food service only), Posting monitor, Fiscal queue,
POS Returns, Receivables, Kitchen Display. Addresses and permissions are unchanged. `menu-guard.test.ts` checks that no
parent repeats a sub-heading; Expenses, which still does, is listed there as open.

### An item given away (2026-12-24, branch `fix/pos-free-items`; awaiting owner approval)

Nest posts a journal line per income account of a bill, also one of 0, which the ledger refuses ("A line must have
either a debit or a credit"). With income accounts on the product categories, a sale at the till with an item without a
price or with 100 % off could therefore not be made when nothing else of the bill went to the account of that item, and
no bill with such an item could be refunded as a whole. Such an account now gets no line, in the sale, the refund and
the credit note of an invoice (the invoice of the office has done so since ADR-S094). Everything else about the item
stays: its line on the bill, its stock and its cost. A bill on which everything is free is still refused.

Tests: `PosFreeItemIT`.

### Retail day, end to end (2026-12-26, branch `fix/retail-pos-e2e`; awaiting owner approval)

A shop's day followed from the purchase to the financial statements, each step checked against the ledger and the
stock. No route changed; the new fields are additive. The one migration, V887_6, gives the standard finance roles two
read rights (`accounting.md`). Deviations from Nest:

1. **Everything a till does belongs to its trading day.** A sale's day starts at 06:00 (`OrgDates.tradingDate`), but
   refunds, returns without a receipt, orders, handovers and shifts were taken by the calendar. After midnight the
   evening showed too much, and the next day a loss without a sale. The sales summary, order report, cashier shift
   summary and shift handovers now take what happened from 06:00 to 06:00, a shift by its `businessDate`
   (`PosReportsService.tradingRange`). `GET /cash-sessions/report/daily` and the reconciliation of a day pick shifts the
   same way. On the web, "Today" in the till reports and on the daily cash page is the day the tills are in, and a shift
   is called old only once that day is over (`tillDay` in `web/src/lib/dates.ts`).
2. **The daily cash report counts bank deposits.** Expected cash left out what went to the bank while the shift was
   open, so every deposit looked like missing cash. The figures of the shift itself (X and Z report, close) were right.
3. **A handed-over shift has its own day.** Nest gives it the day of the shift before (`cash-session.service.ts:474`).
   A till handed over every day kept the date of the first shift for ever, and its cash was posted on that day.
4. **Top items after a return.** The item's average price was taken off for a returned unit. It is now what is left of
   the line that was sold, so the tab agrees with the Sales Report.
5. **Till against ledger.** A return without a receipt counts on the day its entry is posted (the day of its shift).
   After midnight both days showed a difference that was none.
6. **A void in the second its stock is booked** waits for the job, at most 5 seconds, instead of being refused with
   "Resolve pending stock posting before restocking this return". A job that failed is still refused at once.

7. **The sign-in list says when it could not be loaded.** A till opened while the server started said "No active staff
   found. Ask a manager to create staff accounts" and stayed that way. It now says that the list could not be loaded, has
   *Try again*, and asks by itself when the connection is back.

8. **The receipt of a payment in several ways says what was cash.** `amountTendered` is everything handed over,
   mobile money included, so 50,000 by MTN and 50,000 in cash printed "Cash tendered: UGX 100,000". `GET
   /pos/receipts/{id}` has `cashTendered` (only when a payment was not cash), and the printed line shows that figure.
   A posted sale that is not (fully) paid prints *Balance due*; the paper of a credit sale made without a connection
   said nothing about it and read like a proof of payment, it now says *On credit, not paid yet*.
9. **A parked sale of the other till says so before money is taken.** `GET /pos/orders/open` rows have `cashSessionId`
   and `registerName`. The list of parked sales marks the ones of another till, and a tap on one tells where to open it
   instead of loading it: the payment was refused only at the end ("This order belongs to a different register
   session"). Who may be paid where is unchanged.
10. **The shift report adds up.** `totals.unpaidTotal` is what the sales of the shift still owe (sold on credit) and
    `totals.olderDebtsPaid` the money taken in it for sales of earlier shifts; each is absent when it is zero, and null
    for a cashier who counts blind. Payment modes + unpaid - paid on older sales = net sales after refunds. The X and Z
    report and the printed closing summary show both.
11. **The closing and the handover window show their message.** A refusal ("give a reason for the difference", "enter
    what the provider shows") stood below the visible part of the window, so the button seemed to do nothing. The closing
    window scrolls to it; at the handover it stands above the buttons, outside the part that scrolls.
12. **The day's cash page names the cashiers and counts each till once.** `GET /cash-sessions/history` rows have
    `cashierName`, the shifts of `GET /cash-sessions/report/daily` `cashRegisterId`. The page adds up the opening cash
    of each till's first shift and the expected cash of its last one (`dayCash`); the sum over all shifts, which
    `totals` still is, counts the same notes again after every handover.
13. **The dashboard uses the day of the tills too.** Its point-of-sale tiles stood at zero after midnight, and "Month"
    compared with one day too many in the afternoon.
14. **An item with sizes sells without a connection.** The window to choose the size said "No variants". A registered
    till now offers the sizes and prices it has synced (`variantsFromRows`); another browser says that they could not be
    loaded.
15. **The cash register page of a cashier** shows the figures of their own shift. It asked for the money accounts, which a
    cashier may not read, and answered with an error and "No cash accounts yet".
16. **Typing an item's name brings the items back** while the list of parked sales is open. The list covered them, so the
    search seemed to find nothing.
17. **Who reviews a difference reads the cashier's reason** below the review mark of the shift. It stood only in the
    question that follows *Approve*, not when rejecting and not in the list.
18. **The list of parked sales is asked for when it is opened.** It came from the till's counter, up to ten seconds old, so
    a sale parked a moment ago stood there with the amount of its first item.
19. **"Prices changed while this sale was parked"** is said only when the shop changed them. A price the cashier set by
    hand, or the own prices of a customer added after calling the sale back, brought the same message.

A page that is loaded again asks the server again (`web/src/boot.tsx`). What the device keeps for 30 seconds
(`staleTime`) outlives a reload, so somebody who reloaded a bill to see whether it was posted still read *draft*.

The reports of sold lines (Items Report, Item Sales, by group, by cashier) still count goods that were brought back;
they say so now. The Sales Report says that returns without a receipt are in Daily Sales.

Not changed: the sales reports of the office and the ledger go by the calendar day of each sale and refund. A shop that
sells after midnight therefore sees another figure for a single day there than in the till reports; the reports page
says when a day at the till begins.

Tests: `PosShopEveningIT` (6), `PosRetailShopDayIT` (receipt, parked sales, shift report), `PosBlindCloseAndLedgerReportIT`
(money pages); web `dates`, `bill-text`, `currency-drawers`, `day-cash`, `pos-ops`, `payment-accounts-panel`.

### Rehearsal on a phone beside the web (2026-12-28; awaiting owner approval)

No route and no field changed. What behaves differently:

1. **"Back to stock" for a line that took nothing out of stock** goes through without a stock movement: a dish without
   stock tracking or made of ingredients nobody counts, a service, a product that is not counted. It was refused with
   "Original stock issue location is missing or ambiguous". The phone proposes "Back to stock" and tells the cashier to
   hand the money back before the server answers. A counted product without an issue row is still refused.
2. **A refused operation with a correct manager PIN is refused, not half recorded.** The counted PIN attempt committed
   on its own, so the sync ledger marked every such refusal `PARTIAL_COMMIT` ("Do not re-ring"). It is `BUSINESS_RULE`
   now and can be sent again (`BusinessOutcome.RETRY_SAFE_TX` on `CredentialGuard`).
3. **A voided sale leaves the kitchen screen.** Its tickets are cancelled ("Sale voided") unless another bill of the
   order stands. A refunded sale was cooked and keeps them.
4. **Android: *Fire* without a kitchen printer says that nothing was sent** and marks nothing as fired. It marked the
   lines, and the server made no ticket for them at payment either.
5. **Web: the cash register page of a cashier** lists the registers without the office right `cash_register:read` and
   offers *Handover* only with `pos:close_session`.

Tests: `PosRestaurantWorkflowIT`, `SyncDeviceIntegrityIT`, `SyncLedgerIT`; Android `KitchenFireTest`; web
`cash-registers-page`.

### A credit sale paid in the back office leaves the receivables (2026-12-30, owner's request)

Deviation from Nest, where only the till moves `settlementStatus`. No route or field changed.

- A payment recorded in the back office on a till sale on credit (`paymentMode = credit`) now moves its
  `settlementStatus` with what is owed: `settled` or `partially_settled`. Before, a paid bill stayed on *Receivables*
  (`GET /pos/credit/open`) with 0. Written-off, refunded and cancelled sales keep their status; other sales are settled
  by the till only. Such a payment is still not voided: the sale is refunded.
- A bill paid in part whose rest is brought back is `settled` too.
- `V887_11` brings earlier bills in step. It changes this status only, no amount and no entry.

Code: `CreditBillStatus`. Tests: `PosCreditBillCurrencyIT`.

### Payments on credit among the receipts, and small faults of the till (2026-12-30, owner's request)

Deviations from Nest, additions only. No migration.

- **`GET /pos/receipts` takes `kind`.** Without it the answer is the list of sales, unchanged (the Android till and older
  pages do not send it). `kind=all` adds the payments customers make later on a credit sale, newest first by the time
  they were recorded; `kind=payment` lists those alone. Such a row has `kind: "payment"`, its own `id` (of the
  allocation), `documentNumber` = the payment number, `invoiceId` / `invoiceNumber` of the sale, `issueDate` = the day of
  the payment, `totalAmount` = what went to that sale, `paymentMode` = how it came in, no `itemCount`; `tenderCurrency` /
  `tenderAmount` when it was paid in another currency. Payments recorded in the back office are listed too; cancelled ones
  are not. `settlementStatus` of a payment row says where the bill stands by what is still open on it. Filters work on
  both kinds; `credit` and `mixed` match sales only. The export adds up sales only, or payments only when those are
  chosen: together a credit sale would count twice. Test: `PosCreditBillCurrencyIT`.
- **PIN and password fields of the till** carry `autocomplete="one-time-code"` / `"new-password"`. A browser that had kept
  the login of the website filled it into the window that asks for a PIN, and the e-mail into the search box behind it.
  Test: `secret-fields.test.ts`.
- **The page header came back hidden** when the till was left in full screen: the class that hid it stayed on the page. It
  is gone; the till page has no header of its own to hide.

## Status

P5: 219/219 routes in 30 controllers (`pos.web`). Services (`pos.application`): settings/lookup, kitchen stations,
menu / variants / accompaniments / modifiers / combos, PIN auth + overrides, orders (F10 line signature, mutation
policy, kitchen waste), tabs / checkout / settle (`PosService`), billing (`PosInvoiceService`: invoice, payments,
credit, write-off, refund, stock-posting jobs), split bills, tables / zones (SSE), reservations (+ no-show and
refresh crons in `PosReservationWorker`), KDS (SSE, reports), print lifecycle + receipts (text / HTML / PDF / ESC/POS
over TCP 9100 or the Windows spooler), loyalty / store credit / customer tabs, holds, shift handover, customer
statement + open credit, posting monitor (`PosStockPostingService`) and the 30 s drain / 5 min health worker
(`StockPostingWorker`, ShedLock), stock-posting timing subscribers, POS reports (X/Z, 13 range reports), table
reports, digital menu. `PosCashSessionHooks` plugs the shift-close drain and the Z-report lookup into accounting.

Kernel / cross-module changes made in P5: `kernel.web.EmptyBodyAdvice` (a bodiless request reads as `{}` like
Express), `kernel.common.Savepoints` (Prisma nested writes as JDBC savepoints — `PROPAGATION_NESTED` is not supported
by the Hibernate JpaDialect; also used by `CreditNoteService`).

Tests:
- `PosUnitTest` — `order-mutation-policy.spec.ts`, `pricing-policy.spec.ts`, `order/line-signature.spec.ts`.
- `PosMenuIT` — settings, lookup, stations, menu lifecycle, variants, accompaniments, modifiers, combos.
- `PosSaleIT` — `pos-sale-pipeline.spec.ts` (checkout → Order/Invoice/Receipt, balanced GL, over-tender change,
  tableless order resume/settle, discounts through save/resume, tab version guard, split settle atomicity +
  replay), checkout idempotency (key required, replay = one sale), KDS lifecycle, posting monitor, holds, loyalty,
  statements, reservations, all reports, digital menu, shift close + Z snapshot, tenant isolation,
  authorization matrix (219 routes).
- `PosStockPostingIT` — `stock-posting-job.spec.ts` (F-COGS exception, exactly-once under the reclaim race,
  period-close guard, recipe snapshot) + the shift drain.
- `PosTablesIT` — `pos-table-zones.spec.ts`, `pos-tables.spec.ts`, `pos-table-tab-uniqueness.spec.ts` (incl. the
  concurrent-open race), merge / unmerge / transfer / transfer-items / split-bill / table revenue.
- `PosMoneyIT` — refund cases of `pos-money-foundations.spec.ts`, sale void, `pos-orders.void.spec.ts` (fired-line
  void + cancel), `pos-credit-settlement.spec.ts` (credit sale, collection, statement, write-off),
  `pos-store-credit-issuance.spec.ts`, `pos-kot-print-delta.spec.ts`, `test/unit/pos-tender-validation.spec.ts`,
  shift handover.
- `PosTablesIT#recomputeTableStatus` — `table-status.util.spec.ts` against real rows.
- `PosLakeviewSimIT` — reduced port of the Lakeview simulations: deterministic trading days (`mulberry32` +
  `planDay`) on two tills; every day the X/Z cash and net sales, drawer ledgers, trial balance, on-hand, stock
  valuation and recipe COGS must tie out to an independent oracle (`-Dsim.days`, `-Dsim.ops`).

Not ported / not done (owner decision or later phase):
- The procurement / transfer / landed-cost / release-preflight days of `lakeview-15day`, `lakeview-d0-d1`,
  `lakeview-m3` (P4 services + `scripts/pos-release-preflight.cjs`); the shadow-pilot comparison.
- `pos-offline-inventory-replay.spec.ts` and the audit `inv-audit-*` POS cases that drive the sync queue → P6.
- Mock-heavy unit specs of `pos-orders.service`, `pos-invoice.service`, `pos-kds.service`, `pos-receipts.service`
  (golden ESC/POS bytes), `pos-reports.service`, `pos-print-lifecycle.service`, `pos.workflows`,
  `pos-tables.split-lifecycle` are covered behaviourally by the ITs above, not line by line.
- k6 p95 < 150 ms at 50 terminals: **not met** (see "Exit-criteria runs" below).
- QR menu ordering: `/menu/public/*` needs a JWT (Nest bug kept), so a customer's phone cannot load or order. Opening
  it means running a checkout with no staff user, drawer or verified payment — owner decision, not done.
- Parity scenarios not run against a live Nest.

### Exit-criteria runs (2026-10-20, Windows 11 + Docker Desktop Postgres 16, fresh `seed` database)

- **Sell loop e2e**: `contract-tests/e2e/pos-sell-loop.spec.ts` (= `reference/e2e/` copy + Idempotency-Key on
  `/cash-sessions/open|close`, which Nest also requires — the reference copy fails against Nest too): 5/5 green, twice
  on the same database.
- **Offline kill-and-replay**: `tools/perf/kill-replay.mjs` — checkout in flight, API hard-killed after 20–300 ms,
  restarted, same request replayed twice with the same key: exactly one `Order` per key, both replays identical, 7/7
  timings. A replay answers 201 when the sale committed but the response was lost (record `business_completed`,
  statusCode 201 — same as Nest `business-outcome.ts`).
- **Emulated ESC/POS printer**: `tools/perf/escpos-capture.mjs` on TCP with `pos.printerHost/printerPort` set: a
  checkout prints the KOT and the customer receipt (CP437 text, feed, `GS V 0` cut, `ESC p` drawer kick on the
  receipt; no `ESC @`, like Nest); `print` on an already printed receipt → 403 like Nest.
- **Web screens** (Vite dev server proxied to Spring): dashboard, tables (zones, stats), KDS (tickets + a transition)
  work, every API call 2xx. The terminal page crashes client-side: `ShiftCloseDialog.tsx` calls `usePosSettings()`
  after `if (!session) return null;` ("Rendered more hooks than during the previous render") whenever an open shift
  exists. The file is identical in POS-CAFE (regression from its commit `17126b5`, 2026-10-18), so it fails against
  Nest too. Fixed later in commit b46233c.
- **Web walkthrough** (2026-10-24, fresh `seed` database, Vite → Spring, failed-request recorder in the page): PIN
  login, open shift, table tab → KOT → bill → cash settle with change, item split with mobile-money + cash bills,
  equal split, fired-line void with manager override, sales return with manager approval, close shift (cash and MoMo
  tie out), KDS start → ready → served, customer display, and 19 back-office POS pages (reports, stations, KDS
  reports, registers, tables / reservations / zones / table reports, menu / modifiers / combos / accompaniments,
  receipts, receivables, returns, posting monitor, GL reconciliation, staff, dashboard): no failed request and no
  console error after the fixes listed under "Post-parity fixes". GL balanced, every stock-posting job done, no
  inventory exception.
- **Load smoke** (`tools/perf/checkout-smoke.mjs`, one register + session per virtual till, `THROTTLE_ENABLED=false`
  because the throttle is per user and every till shares the admin): 1 till p50 ≈ 240 ms; 10 tills ≈ 13 checkouts/s,
  p95 ≈ 0.9 s; 50 tills ≈ 20/s, p95 ≈ 3 s. One checkout runs ~400 SQL statements in ~36 transactions (Order → KOT →
  Invoice → GL → Payment → receipt/print lifecycle → outbox, as in Nest); Postgres CPU is the limit on this host.
  The outbox worker drains 50 rows/s (Nest default `OUTBOX_BATCH`/`OUTBOX_POLL_MS`) while a checkout writes ~13
  events, so under sustained load the backlog grows — same as Nest.
- Fixed on the way (all found by the load smoke): pool-starvation deadlocks — `EventBus.publish` and
  `AuditService.record` opened a `REQUIRES_NEW` transaction (second pooled connection) while the caller held one, and
  `SequenceService` did the same on the first use of a sequence (`order:YYYYMMDD` is daily, `invoice:YYYY` yearly).
  Fire-and-forget writes now run after the caller's transaction completes (`kernel.common.DetachedWrites`; Nest does
  not await them either) and a missing sequence is created in the caller's transaction under a savepoint. The
  workflow engine cached column sets but queried `information_schema` for the status type on every update; now
  cached too.
- Same as Nest, kept: the first concurrent sales of a fresh organization can race on creating the `WALKIN` partner
  (find-then-create, `Partner_organizationId_code_key` → 409 for the loser).

### Checkout DB-work reduction (2026-10-20, no behaviour change)

Profiled with `ALTER DATABASE … SET log_min_duration_statement = 0` on a fresh `seed` database: 5 warm-up + 10
sequential `POST /pos/checkout` (1 cash line, 1 cash tender), statements grouped by text, per checkout (includes the
outbox worker's share):

| | before | after |
|---|---|---|
| SQL statements | 379 | 247 |
| transactions (`BEGIN`) | 33 | 14 |
| write commits on the request path | 24 | 12 (+1 detached batch) |
| outbox worker statements | ~23 (claim + per row `SELECT attempts` + `UPDATE shipped`) | ~2 per batch |

Changes (all internal; responses, rows written, GL, events, audit rows and error messages unchanged — verified by
diffing normalized checkout responses and per-table / per-event / per-audit-action row counts, before vs after):

- `kernel.common.ReadMemo`: a per-request, thread-confined memo opened around `checkout` / `settleTab` /
  `settleOrder`. Inside it, org currency / time zone, currency decimals, account mappings, org-level settings (receipt
  header/footer, printer keys), tax rows and `PosDb.first` of Product / Tax / ProductCategory / Partner are read once.
  Misses are never memoized; settings and account-mapping writes (and `PosDb` writes of those tables) clear it.
  Outside a scope every lookup hits the database as before.
- `DetachedWrites.batch`: the fire-and-forget outbox / audit writes of one sale (≈ 10 single-row transactions) run in
  one detached transaction when the sale returns; if that transaction fails, every write is retried on its own, so a
  failing write still cannot take the others down. `EventBus` / `AuditService` now open their transaction with
  `REQUIRED` (they never run inside a caller's transaction, so this equals the old `REQUIRES_NEW` outside a batch).
- `OutboxWorker`: `attempts` comes back from the claim's `RETURNING`; dispatched rows are marked shipped with one
  `UPDATE … WHERE id IN (…)` per batch instead of one per row (a crash before it leaves them claimed; the 30 s
  stale-claim rule re-ships them — at-least-once, as before).
- Receipts: one `resolveInvoice` for the customer + cashier copies in `printReceipt` (marking the receipt printed only
  bumps its print counters) and one for the text + HTML receipt in the sale response; print-target lookups
  (`Invoice` / `Order` / `Document`) memoized.

Not changed on purpose: the Order → kitchen → Invoice → Payment transaction boundaries, row locks (`FOR UPDATE` on
cash session / order / invoice, `FOR SHARE` on the fiscal period), the fiscal-period / books-lock reads, and the
print-counter / print-log autocommit writes — they follow Nest's call structure.

Load smoke, same host, fresh database per run, interleaved before / after (the host was shared with other heavy
processes; run-to-run variance is large):

| tills | before r1 | after r1 | before r2 | after r2 |
|---|---|---|---|---|
| 1 | p50 612 / p95 1068 ms | 526 / 849 ms | 575 / 993 ms | 245 / 339 ms |
| 10 | 7.3/s, p95 1.9 s | 10.2/s, p95 1.5 s | 6.9/s, p95 2.3 s | 17.1/s, p95 0.89 s |
| 50 | 9.7/s, p95 10.5 s | 16.7/s, p95 4.1 s | 7.0/s, p95 36 s | 21.0/s, p95 3.3 s |

The 150 ms p95 at 50 tills is still **not met** here. Postgres-side time per checkout dropped (commit fsyncs were
most of it: 137 ms → 10 ms of `COMMIT` in the profile), but on this Windows + Docker Desktop host most of the wall time
is between statements (JVM ↔ Postgres round trips through the Docker port forward, host CPU contention): ~245
round trips per sale remain, most of them Nest's per-step reads/writes.
