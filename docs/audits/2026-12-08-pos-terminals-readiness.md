# POS terminals readiness review (retail + restaurant) — 2026-12-08

## Context

The owner asked whether the retail and restaurant POS terminals are production ready, what to fix or enhance, and
whether the POS is properly integrated with inventory, accounting, bank and cash.

Scope: a read-only code review of `origin/main` 6a38693d (= live), covering
- the web terminals (`web/src/pages/pos/RetailTerminal.tsx`, `Terminal.tsx`) and their dialogs, shift screens and
  offline queue;
- the backend `pos` module, the cash-session / tender code in `accounting`, and the stock posting it calls in
  `inventory`.

The Android till was reviewed on 2026-12-01 and is not re-reviewed here. This is a code review; it is not evidence of
production readiness. The drills in the pilot runbooks are that evidence.

Follows `2026-11-29-pos-restaurant-readiness.md` (W1–W8) and `2026-12-01-pos-retail-readiness.md` (R-series). Items
those audits record as fixed are not repeated unless the code contradicts them.

## Verdict

**Not production ready yet. The money core is sound.** Fit for a supervised pilot on one counter till. Six defects
(Wave 1) must be fixed before unsupervised use.

Already solid:
- A sale posts revenue, tax and the payment to the ledger in the same transaction. A missing tender account is an
  error before the sale, never a silent fallback (`accounting/application/TenderAccount.java`).
- Cash is forced to the shift's own drawer account. Shift close cross-checks payments, drawer movements and journals,
  and refuses when they differ (`SessionReconciliation`).
- Stock leaves through a durable job with retry, an exceptions monitor and alerts (`StockPostingWorker`,
  `infra/monitoring/alerts.yml`).
- Bank deposit from the drawer, safe drops, card / mobile-money settlement with fees, over/short, tips, service
  charge, gift cards and rounding all post to the ledger.
- Every money route is idempotent except the loyalty routes in finding 6. A double click on Pay is safe.

## Findings

Status: **V** = confirmed by reading the code; **S** = mechanism seen, effect not yet reproduced (a failing test comes
first).

### Wave 1 — wrong money or stock

| # | Finding | Where | Status |
|---|---|---|---|
| 1 | Stock and refunds match order lines to invoice lines by line number, and the numbers drift. A voided line keeps its number; invoice lines are numbered 1..n over the lines that are left. After a void or a table merge the stock job applies another line's unit factor, and a "restock" refund can put back a different product | `PosInvoiceService` `issueStockForItems`, `restockLinked`; `DocumentBuilderService.prepareLines`; `PosOrdersService.voidItem`, `mergeOrders` | V mechanism, S effect |
| 2 | A cafe / restaurant PIN login wipes a payment that is still being confirmed. The cart is cleared while the payment still replays in the background; the cashier sees an empty cart and may ring the sale again | `web/src/pages/pos/Terminal.tsx` `onLoggedIn` | V |
| 3 | Shift close always tells the server there are no unsynced sales (`pendingSyncCount: 0`); the server only logs a warning anyway. Cash from unsynced sales shows as "over", and the late sale is then refused against the closed shift | `web/src/pages/pos/api.ts` `useCloseSession`; `CashSessionService.close` | V |
| 4 | Cafe / restaurant scanning drops items. A second scan cancels the first one's lookup, so the first item is never added; typed search text of 3+ characters is treated as a scan | `Terminal.tsx` `onScan` + `useScannerDebounce` | V |
| 5 | "Tab payment received" takes money with no ledger entry: `/pos/loyalty/tab/settle` only lowers a balance (no payment, no journal, no drawer movement). Amounts are `double` | `PosLoyaltyService.settleTab`, `chargeTab`; `web/src/pages/pos/CustomerProfileDialog.tsx` | V |
| 6 | Loyalty / store-credit / tab routes are not idempotent, and `/pos/loyalty/credit/redeem` lowers store credit with no journal. No client calls `credit/redeem` or `tab/charge`, but the API accepts them | `PosLoyaltyController`; `PosLoyaltyService.redeemCredit` | V |

### Wave 2 — integration gaps

Inventory:
- Revenue can stay without its cost. A failed stock line keeps the sale; "abandon" posts no correction; no check
  compares quantity sold with quantity issued per line (`PosStockPostingService`, `InventoryIntegrityService`). V
- Items with stock policy `block` sell at the till and fail afterwards (`StockService.issue`). V
- A missing or inactive till location fails every sale's stock and silently skips the strict stock check; the
  register's location is not checked against its branch (`PosStockLocation`, `CashRegisterService.assertLocation`). V
- The till expiry / serial check compares sales units with base units and ignores the variant
  (`PosInvoiceService.assertTillCapture`). S
- Recipe ingredients and combo parts cannot be a product variant (`MenuProduct` has no `variantId`). V

Accounting, bank, cash:
- An offline sale dated in a closed period is refused; stock is re-dated but revenue and payment are not
  (`PostingService`, `PosInvoiceService`). V
- Card and mobile-money money reaches the bank only when someone runs the settlement by hand; nothing shows the
  unsettled clearing balance at shift or day end. Card may be mapped straight to a bank account, which then cannot
  match the processor's net deposits (`SessionReconciliation.settleTender`, `TenderAccount`). V
- The POS-vs-ledger report gives false differences (unfiltered ledger side, rounding, gift-card breakage, no-receipt
  returns) and has no tender-vs-payment section (`PosGlReconciliationService`). V / S
- Blind close is hidden only in the UI; the X-report still returns expected cash. S

Web terminals:
- Retail has no recovery when the order changed on the server (the cafe till has `isStaleOrderError`). V
- After a reload mid-payment the sale completes but no receipt shows or prints (`PendingSaleRecovery`). V
- The cafe / restaurant payment dialog gets no cash-rounding total and no gift cards, while the server rounds in every
  mode (`PosRounding`). V props, S refusal
- A payment reference is never required, even when the method says so (`PaymentDialog`). V
- The manager-override button uses a fixed 10 % instead of the configured tier. V
- Fallback currency `IDR` in about 30 POS files; cash-count notes fixed to UGX (`ShiftCloseDialog`). V
- A refund does not refresh expected cash; KDS bump errors are silent. V
- Payment errors show "Request failed with status code 409" instead of the server message. V
- No stock on hand is shown on either till (enhancement). V

### Wave 3 — enhancements
- Safe drop and bank deposit from the terminal (back office only today; the backend exists).
- Stock badge and low-stock warning on product tiles.
- Alerts for failed print jobs and a failed fiscal queue.
- Not built, from the earlier audits: split by seat, mix-and-match / happy-hour promotions, gift card reload.

### Outside the code
- **EFRIS**: adapter built, never certified against the URA sandbox. Not a blocker for the first shop (not
  VAT-registered, owner 2026-12-08); it blocks any later VAT-registered shop.
- **HTTPS**: live is plain http. Without it the till has no offline service worker and no single-tab guard
  (`TerminalWorkspace.tsx`).
- **On-site hardware drills**: real printers, scanners, drawer, KDS screen (`docs/runbooks/pos-*-pilot.md`).
- **Tests**: no component or browser test renders either terminal; only helper functions are tested.

## Owner decisions (2026-12-08)
1. Tab payments become real payments (payment in the open shift, ledger entry, drawer movement, on the Z report); the
   loyalty money routes become retry-safe. Replaces the 2026-11-30 "keep as Nest" decision for tabs. Deviation.
2. An offline sale dated in a closed period posts on the first open day and is flagged for review. Deviation.
3. EFRIS is not a go-live blocker for the first shop.
4. Read-only queries on live DEMO are allowed for the data check.

## Remediation waves

| Wave | Content |
|---|---|
| W1 | Findings 1–6 |
| W2 | Inventory, accounting / bank and web integration gaps |
| W3 | Enhancements, drills, runbooks |

One PR per wave, failing test first, owner review after each wave. No merge or deploy without the owner asking.

## Wave 1 — what was changed (branch `phase/R-pos-ready-w1`)

Detail and deviations: `docs/spec/pos.md`, "Terminals readiness W1".

| # | Fix | Proof |
|---|---|---|
| 1 | An invoice line names its order line (`InvoiceItem.orderItemId`, V850). The stock job and the restock refund match on it | `PosLineMatchingIT`: 2 tests, both fail without the fix (wrong line's cost snapshot) and pass with it |
| 2 | A PIN login keeps a cart whose payment is still being confirmed | `cart-guard.test.ts` (3) |
| 3 | The web till sends the real count of unconfirmed payments. A browser till's close answers 409 `SYNC_PENDING_OPS` until they are synced, or a supervisor (`pos:override`) gives a reason, which is audited | `PosCloseUnsyncedIT` (2) |
| 4 | The cafe / restaurant till uses the retail scan queue: scans in order, ended by Enter | existing `retail-scan` helper tests; no test renders the terminal |
| 5 | A tab payment is a real payment in the open shift: pays on-account sales first, posts to the ledger, counts in expected cash, needs an `Idempotency-Key` | `PosTabPaymentIT` (4): payments = ledger = drawer, the shift closes at its expected cash, a replay takes the money once |
| 6 | Loyalty money routes honour an `Idempotency-Key`; a store-credit adjustment posts Dr liability / Cr 4298 | `PosTabPaymentIT.storeCreditAdjustmentPosts` |

Differences from the approved plan (need the owner's word):
- **Finding 3:** shifts opened from a registered sync device (Android) still only warn. ADR-S083 and
  `SyncCashCloseIT.normalClose` fix that behaviour; the block applies to browser tills.
- **Finding 5:** a tab *charge* still posts nothing. It has no sale lines to post revenue from, and no client calls it.
  The receivable of an on-account sale comes from its invoice; a payment against a charge with no invoice is an
  unallocated customer receipt.
- **Finding 5:** the web till has never had a way to add a tab charge, so a tab balance is 0 there and a tab payment is
  refused ("more than the tab balance"). On-account sales are collected from the open-credit screen. Whether an
  on-account sale should also show on the tab is an open decision.
- **Finding 6:** `credit/redeem` is kept and posts a journal, instead of being refused.

## Wave 2a — what was changed (2026-12-14, branch `phase/R-pos-ready-w2a`)

State on 2026-12-14: Wave 1 is merged (PR #180) and live since 2026-12-09. Detail and deviations of this wave:
`docs/spec/pos.md`, "Terminals readiness W2a".

| Finding | Fix | Proof |
|---|---|---|
| `block` items sell and fail afterwards | Refused before the bill, with the engine's message | `PosTillStockGuardIT.blockItemRefusedBeforePayment` |
| Missing or inactive till location | A sale of stock is refused; a shift does not open on a register whose location is inactive; a register cannot name another branch's location | `PosTillStockGuardIT` (2 tests) |
| Expiry / serial check in the wrong unit, all variants | Base unit, the line's variant | none of its own; the retail suites still pass |
| Revenue can stay without its cost | Checks `pos_sold_not_issued` and `pos_stock_abandoned`; count on the posting monitor | `PosSoldNotIssuedIT` (2) |
| Offline sale dated in a closed period is refused | Posted on the first open day and flagged (owner decision) | `PosClosedPeriodSaleIT` (2) |
| Blind close only in the UI | The server blanks expected cash for a cashier on an open shift | `PosBlindCloseAndLedgerReportIT.blindCloseIsServerSide` |
| POS-vs-ledger report gives false differences, no tender section | POS entries only, no-receipt returns, rounding, `tenders` section | `PosBlindCloseAndLedgerReportIT.ledgerReportFollowsPosEntries` |
| Card mapped straight to a bank account | `directToBank` on the settlement sources | `PosBlindCloseAndLedgerReportIT.directToBankFlag` |

Corrections to the review above:
- "Nothing shows the unsettled clearing balance at shift or day end" was overstated. The shift close already lists each
  tracked card / wallet account with its expected balance, and Money → Settlements lists every card and mobile-money
  account with its ledger balance and a suggested sweep. What is left is a pointer from the close screen to that page
  (Wave 2b) and the `directToBank` warning.
- Abandoning a failed stock job already needed `pos:override` and a note of at least 10 characters.

Moved to Wave 3: `MenuProduct.variantId` (recipe ingredient as a product variant); it needs the recipe editor too.

## Wave 2b — what was changed (2026-12-16, branch `phase/R-pos-ready-w2b`, web only)

Detail and open points: `docs/spec/pos.md`, "Terminals readiness W2b".

| Finding | Fix |
|---|---|
| Retail till keeps a stale cart when the order changed elsewhere | Reloads the order and asks the cashier to check the total |
| No receipt after a reload mid-payment | The confirmed sale opens its receipt |
| Cafe / restaurant dialog without cash rounding and gift cards | Both passed, as on the retail till |
| Payment reference only a hint | Required when the method is set up so |
| Override button at a fixed 10 % | Follows the configured tier |
| `IDR` fallback; UGX-only cash count | Organisation currency; notes per currency |
| Refund leaves expected cash stale; silent kitchen-screen errors; transport error shown | Fixed |
| Blind close figures blanked by the server read as zero | Shown as hidden; no difference before the count |
| No pointer to unsettled card / mobile money | Notice with total and link at day end; link at shift close; direct-to-bank warning |
| Sold-not-issued count and closed-period flag not on screen | Posting monitor notice; labels |
| Customer cannot pay a credit sale from the till's customer dialog | Unpaid sales listed there with "Receive payment" |

Checks: web type check, 482 web tests (10 new), phrase check, lint without errors, production build. Not exercised in
a browser: that is the Playwright pass of Wave 3.

## Live DEMO data check

Run 2026-12-08, read-only (`BEGIN TRANSACTION READ ONLY`), organisation DEMO only. Nothing to repair.

| Check | Result |
|---|---|
| Stock posting jobs | 7, all `done`; none pending, failed or abandoned |
| POS stock exceptions | none (the 2 open rows are the known `integrity_feature_risk` / `integrity_negative_quants` findings, not POS) |
| POS orders | 12, 7 invoiced; 1 invoiced order has a voided line |
| Finding 1 exposure (invoiced orders whose live lines are not numbered 1..n) | 0 |
| Customer tabs / tab ledger rows | 0 / 0 |
| Store credit | 1 customer, 3,333 (from one refund); no `sale` redemption rows outside a payment |
| Shifts | 2 closed, 1 open |
| POS payments | cash 7 in (62,230) / 1 out (8,600); gift card 1 in / 1 out (15,000); no card or mobile money, so no unsettled clearing balance |
| Ledger | 2195 gift cards 20,000 credit (matches the test card), 2196 returns clearing 0 |

DEMO holds too few POS sales to prove anything about volume; the drills remain the evidence.
