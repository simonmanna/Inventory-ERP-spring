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
| W4 | Till read routes (cashier-only login), release gates on a copy of live |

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

## Wave 3 — what was changed (2026-12-17, branch `phase/R-pos-ready-w3`)

Detail and open points: `docs/spec/pos.md`, "Terminals readiness W3". Migration `V863__pos_recipe_combo_variant.sql`.

| Finding | Fix |
|---|---|
| No safe drop or bank deposit on the till | Both in the More dialog of both tills; the cafe / restaurant till also gets Cash In, Cash Out and No sale |
| A cashier cannot list the safes and banks (no `account:read`) | `GET /cash-sessions/{id}/drop-targets` |
| No stock figure on the tiles | Badge on both tills from `GET /pos/stock-levels`: quantity left, amber at 5 or fewer, red at zero |
| A failed kitchen ticket or fiscal operation is seen only on its own screen | Alerts `pos_print_failed` and `pos_fiscal_failed`, four gauges and monitoring rules |
| A recipe or combo cannot use a product kept per variant | `variantId` on recipe ingredients and combo items, used by the stock check, the issue, the snapshot, kitchen waste and the restock refund; picker in both editors |

### Scripted drills

Run on a throwaway stack: a freshly seeded DEMO database, the Wave 3 build, fake network printers. No live data was
read or changed. Scripts: `tools/demo-data/restaurant/drill.py` and the new `tools/demo-data/retail/drill.py`;
steps in the two pilot runbooks.

| Drill | Result |
|---|---|
| Retail (R0–R9) | 10 passed, 0 failed |
| Restaurant (§0–§7.3) | 20 passed, 0 failed, 2 skipped (branch relay: DEMO has one branch; two replicas: not provided) |

What the gate steps showed:
- Retail: Z report = payments by tender; POS revenue moved 43,000 = ledger 43,000; sold-not-issued 0 before and
  after; drawer ledger = counted cash after a safe drop and a bank deposit; a close with a sale still queued is
  refused (`SYNC_PENDING_OPS`); wallet settled to the bank less the fee; no open stock job, no dead letter.
- Restaurant: Z tenders cash 143,159 and card 107,685 = payments; drawer ledger 110,159 = counted 110,159 after 30,000
  dropped and banked; each drill invoice's ledger = invoice; a ticket caught mid-print by an API stop ends
  `uncertain`, is never re-sent, and raises one `pos_print_failed` alert (still one after a second scan).

### Browser pass (Playwright, both tills)

Same throwaway stack; an office user signed in to the browser, the cashier signed in by PIN, manager approval by
e-mail and PIN. Run on the development server, then repeated on the production bundle with the cashier's own login
(see "New blocker" below: the first run hid it).

| Check | Restaurant till | Retail till |
|---|---|---|
| Stock badge on tiles | Only on the stock-tracked dish (99) | On the 44 stock-tracked tiles |
| Cash sale, receipt | 48,000, receipt opens | 10,000, receipt opens |
| Badge after the sale | 99 → 98 (about 45 s: settled order, stock posted by the job) | 35 → 33 (about 50 s) |
| More dialog | Cash In, Cash Out, No sale, Safe drop, Bank deposit | The same, plus Gift card |
| Safe drop | Refused without a manager; recorded with one | Recorded with a manager |
| Bank deposit | Recorded by the cashier alone | Recorded by the cashier alone |
| Shift close | Expected 146,159 = counted; closed | Expected 9,000 = counted; closed |

Recipe editor and combo editor: the variant picker shows for a product with variants and the chosen variant is saved
(checked in the database).

Three defects found by the pass and fixed in this wave (web only; `docs/spec/pos.md` W3 item 8):

| Defect | Fix |
|---|---|
| A cashier saw "Missing required permission(s): account:read" at every shift start (Cash In / Cash Out loaded the chart of accounts at once). On the retail till before this wave; Wave 3 would have brought it to the restaurant till | List loaded when the dialog opens; a cashier gets safes and banks |
| A cashier's shift close sent a Z-report request the server refused (no `pos:reports`) | Asked only when allowed; the statement uses the polled figures as before |
| When the PIN cashier's sign-in ended while the till was on screen, no PIN screen showed and the till carried on as the signed-in office user | The PIN screen comes back whenever there is no PIN cashier |

After the fixes the tills load and sell with no console error from the application. Still logged by the browser,
and expected: a 401 each time the 15-minute access token runs out (renewed without the user noticing); a 400 when a
close is sent with a wrong wallet figure (shown as a message); on the drill stack only, a 404 from the discussion
counters because that module is switched off there.

Observed, not changed: with blind close on, the close table hides the expected figure, and a bank deposit made from
the till to a bank account that is also a shift-tracked payment account counts in that account's expected balance
(the cashier must enter it, or the close is refused with the difference).

Checks: `PosRecipeVariantIT` (3), `PosTillW3IT` (4), `AlertsIT`, `PosSaleIT`, `AccountingIT`; the POS, menu, combo,
cash-session, alerts, kitchen and treasury classes (320 tests); Modularity and Architecture tests; web type check,
494 web tests (7 new), phrase check, lint without errors, production build. The full build was not run.

### New blocker found by the browser pass: a cashier-only login (closed in Wave 4)

The till's lists are read with the permissions of the cashier who signed in by PIN. The seeded Cashier and Waiter
roles, and the Cashier (4 users) and Waiter (1 user) roles on live DEMO (read-only check, 2026-12-17), lack four
read permissions, so on the production bundle:

| Till | Refused for such a role | Effect |
|---|---|---|
| Both | `GET /cash-registers` (`cash_register:read`) | "No active cash registers": the cashier cannot open a shift at the till |
| Retail | `GET /products` (`product:read`), `GET /product-categories` (`product_category:read`) | Empty product grid ("All items (0)") |
| Retail | `GET /users` (`user:read`) | Staff list for the till's pickers is empty |

It works only while the lists were loaded by an office user who signed in to the browser before the cashier's PIN,
and it breaks again at the next page reload. Every earlier browser check used an administrator, which is why it was
not seen. The restaurant till's menu, badges and sales are not affected (they use POS routes).

Checked on the throwaway stack: with `cash_register:read`, `product:read`, `product_category:read` and `user:read`
added to the Cashier role, the cashier's own login loads both tills with no refused request and no console error
(retail: 132 items, 45 badges; the PIN sign-in is kept across a reload).

Two ways to close it, for the owner to choose:
1. **Role setup (no code):** add the four permissions to every role that sells on a till. Done in Settings → Roles.
   The cashier then also sees the product list and the registers in the back office (cost prices included).
2. **Till routes (code, a further PR):** narrow read routes for the till (`cash_session:open` for the registers,
   `pos:read` for the sellable products and categories), as this wave did for safes and banks, so a cashier needs no
   back-office read permission.

Owner decision 2026-12-18: option 2. Built as Wave 4 (below); the runbooks no longer ask for the four permissions.

### What is still open after Wave 3

Superseded by "What is still open after Wave 5" below; the first two points are closed there.

- **Release-gate run on a copy of live.** The drills ran on a freshly seeded database, not on a non-production copy
  of live. The gates (Z = payments = ledger, sold = issued, drawer ledger = counted cash, no posting exception, no
  dead letter, browser drill) are to be repeated on such a copy before go-live.
- **Cashier-only login** (above): choose role setup or till routes. Until then a till role without the four read
  permissions cannot open a shift at the till.
- **Owner side:** review and merge of the three PRs; a yes or no on the ⚑ points of W1, W2a, W2b and W3 in
  `docs/spec/pos.md`; HTTPS on the server (needs a domain name; without it the till has no offline mode); on-site
  drills with the real printer, scanner, cash drawer and kitchen screen.
- **Not built** (enhancements): split by seat, mix-and-match and happy-hour promotions, gift card reload.

## Wave 4 — what was changed (2026-12-18, branch `phase/R-pos-ready-w4`)

Detail and the ⚑ points: `docs/spec/pos.md` "Terminals readiness W4". No migration, no seeded role changed.

- **Till read routes.** `GET /cash-registers/for-till` (`cash_session:open`), `GET /pos/catalog/products`,
  `/categories`, `/resolve-barcode`, `/variants` (`pos:read`), `GET /cash-sessions/open-for-till` (`pos:read`). The
  catalogue rows are an allow-list without cost or purchase fields; the open shift carries no amount. The web tills
  read them; the handover dialog reads the existing `GET /pos/auth/staff`. Back-office screens are unchanged.
- **Waiter on a shared till.** Found by the gate run below: the seeded Waiter role holds no `cash_session:*`
  permission, so a waiter who signed in by PIN after the cashier was shown "Open your shift". Closed with the
  open-shift route, a till that remembers the register of a shift it finds, a plain message for staff who cannot
  open a shift, and a shift button shown only to staff who may use it.
- **Home page.** The dashboard no longer asks for the product count without `product:read` (a refused request on
  every cashier sign-in).
- **Drill scripts.** Both drills now run on an organisation with settings of its own: with blind close on they read
  the expected cash with the manager's login, and the restaurant drill switches the organisation's own service
  charge off for the run and puts it back at the end.

Checks: `compileJava compileTestJava`; `fastTest` for `PosTillCatalogIT` (6 tests), `PosSaleIT`, `AccountingIT`,
`CashSessionIT`, `PosTillW3IT` on a fresh test database; `ModularityTests` and `ArchitectureTests`; 507 web tests
(13 new), type check, phrase check, lint without errors, production build. The full build was not run.

### Release gates on a non-production copy of live (2026-12-18)

Setup: `pg_dump` of the live database (read only on live) restored into a scratch database in the test container;
the Wave 4 jar and production web bundle on loopback ports; the trial length as on live; no live secret, no
mail. Migration V863 applied on the copy in 0.5 s. On the copy only: a known password for the DEMO drill users, a
POS PIN for the cashier and the waiter, and the restaurant demo menu and tables (live DEMO has none). Organisation
DEMO only. The copy was dropped afterwards. Both drills were run again on the final jar, after the last code change.

| Gate | Result |
|---|---|
| Retail drill (`tools/demo-data/retail/drill.py`) | 10 passed, 0 failed, 0 skipped |
| Z report = payments = ledger | POS 43,000 = ledger 43,000; cash 31,000 / 31,000; mobile money 12,000 / 12,000 |
| Quantity sold = quantity issued | A: 40 − 5 = 35 on hand; B: 40 − 6 = 34 on hand; sold-not-issued 0 |
| Drawer ledger = counted cash | 6,000 = 6,000 after 25,000 dropped and banked |
| Open stock posting jobs, sync dead letters | 0, 0 |
| Close with a sale still queued on the till | refused (`SYNC_PENDING_OPS`), then a normal close |
| Restaurant drill (`tools/demo-data/restaurant/drill.py`) | 21 passed, 0 failed, 1 skipped (§5 two replicas: needs a second API replica); payments = bill on every settle, Z report = payments by tender, each invoice's ledger entry = invoice, no failed print job, no dead letter |
| Browser, restaurant till, cashier's own login | register list, open shift, menu and stock badge, sale with the 10 % service charge and change, receipt, safe drop with manager PIN, bank deposit, close with a difference of 0: no refused request, no console error |
| Browser, restaurant till, waiter by PIN after the cashier | finds the shift, opens a table, sends to the kitchen: no refused request. A cash payment is refused by rule ("This register is open under another cashier…", shared drawer off); the cashier settles the table |
| Browser, retail till, cashier's own login | 191 items and categories from the till routes, search, stock badge, two cash sales, receipts, handover dialog with staff names, blind close with a difference of 0, stock down by the 2 sold: no refused request, no console error |

What the copy showed about live DEMO (settings, not defects):
- **Blind close is on** for the retail till: a cashier is not told the expected cash before the count.
- **Service charge of 10 % is on** for dine-in.
- **No restaurant demo data** (no menu, 7 seed tables, no printers) and POS mode retail: the restaurant till was
  checked on the copy only.
- **Licence:** live runs on a trial licence. When the trial ends every write is refused ("The trial period has
  ended…") until a licence is activated; the end date was reported to the owner.

Seen on the copy and left as they are:
- A payment the server refuses with a rule (the waiter's above) is kept in the till's "Rejected offline sales" list
  until someone discards it. It does not block the shift close (the refusal is marked safe to retry).
- A product image whose file is missing answers 500 instead of 404 (the copy has the rows without the files).
- The stock badge follows a sale after its refresh interval (about half a minute), not at once.

### Merge and deploy (2026-12-18)

- **Merged** with admin rights at the owner's request, in order, as merge commits, after CI was green on all four:
  #208 (W2a), #209 (W2b), #211 (W3), #213 (W4). `main` = 2f238050; its tree is the Wave 4 tip that passed CI and
  the gates above. The branches are kept.
- **Rehearsal** with the release jar on a fresh copy of live with live's database roles: V863 applied in 0.13 s,
  no failed migration, the API started with no ERROR line. The copy was removed.
- **Deployed** to the live server at 04:32 server time: database dump, jar, web and settings backed up first
  (`pre-deploy-20261218-043209.dump`); V863 applied by the migrate unit (head 863); API healthy after 96 s, no ERROR
  line; web site swapped.
- **Check on live DEMO with the cashier's own login** (read only): refused on `/products`, `/cash-registers`,
  `/product-categories` and `/users` (she holds none of the four back-office reads); from the till routes 3
  registers, 187 products with no cost or purchase field, 17 categories, variants without cost, 10 staff names,
  stock levels for 150 products. In the browser on the live site: the home page and the till load with no refused
  request up to the PIN pad (the only console line is the missing `favicon.ico`).
- **Not done at deploy time:** PIN sign-in, a sale and a shift close as a cashier (no PIN was known and no account on
  live was changed). Done later the same day with the owner's permission: next section.

### Live test on DEMO (2026-12-18, owner's permission)

The owner allowed PINs and accounts on live DEMO to be used for a full rehearsal. A database dump was taken first
(`pre-pos-live-test-20261218-081921.dump`). Everything went through the API or the web site; SQL was read-only.

| Test on live DEMO | Result |
|---|---|
| Retail drill (`tools/demo-data/retail/drill.py`) | 10 passed, 0 failed, 0 skipped |
| Retail gates | POS 43,000 = ledger 43,000; cash 31,000 / 31,000; mobile money 12,000 / 12,000; sold = issued for both products; drawer ledger 6,000 = counted 6,000; open stock jobs 0; dead letters 0 |
| Retail till in the browser, cashier's own login and PIN, existing till KRD-T1 | shift opened on the drawer's ledger balance; cash sale with change and mobile-money sale with reference; receipts; line void with PIN and reason; safe drop with manager PIN; bank deposit; blind close: expected 35,050 = counted 35,050, difference 0; stock of the three products down by what was sold; no refused request apart from finding 1 below |
| Restaurant drill (`tools/demo-data/restaurant/drill.py`), DEMO switched to restaurant mode for the run | 20 passed, 0 failed, 2 skipped (API kill and second server: not done on live) |
| Restaurant till in the browser | waiter by PIN on the cashier's till: table, order, "Send items", kitchen and bar tickets on the two printers, kitchen screen over the live proxy with its realtime stream; cashier settled the table (service charge and VAT on the receipt) and closed the shift with difference 0; no refused request, no console error |
| API log during the run | 2 ERROR lines, both the drill's deliberate second settle of a paid bill ("Invoice is already fully paid") |

The first restaurant run failed 4 steps because the second waiter created for it held no `pos:void`; that is the
drill's requirement, not a fault of the till. The order it left open was settled, the shift closed with Z = payments,
and the whole drill was run again on a new shift (the 20 / 0 / 2 above).

**Findings, fixed by #216 and #217 (merged and deployed 2026-12-19, see below):**

1. The retail tile grid showed a product the lifecycle policy does not let the till sell (state "concept"); the
   sale was refused with a clear message. The till catalogue now flags such a product (`saleBlocked`) and the grid
   gives it no tile, no search hit and no place in the category counts.
2. The open-shift dialog started on the first register by code, not on the register the device used last.
3. On a blind close, cash banked from the drawer showed as a bank variance with nothing in the row to explain it;
   the table now has a "Banked / moved" column when there is such a movement.
4. Drill tooling: the retail drill saved two payment methods with one label; the restaurant seeder's default printer
   mode is one the API refuses; the second waiter's needs were not written down.

**Observations, not changed:** the receipt prints "Tel:" and blank address lines when the company has no address or
phone; in retail mode saved orders create kitchen tickets (the profile's `autoFireOnSave`), which nobody serves in a
shop without a kitchen screen.

**Left on live DEMO by the test:** DEMO is back in retail mode with its settings as before. The restaurant demo data
(18 tables, 14 dishes, two stations) stays. Switched off: the two drill registers, four drill products, the drill
menu item, the extra waiter login, the two test printers. Deleted: the drill's three payment methods. The kitchen
tickets of the test were served. Seven `DRILL` / `RDRILL` cash accounts keep the drill's money (they cannot be
switched off through the API), and the organisation's payment methods are now saved rows instead of the worked-out
defaults. The cashier and the waiter have new till PINs and the manager a new override PIN; they are in a protected
file on the server, not in this repository.

**Fixes merged, deployed and checked on live (2026-12-19).** #216 (the fixes above) was merged with admin rights at
the owner's request after CI was green (`main` b4745773) and deployed at 01:30 server time: database dump first
(`pre-deploy-20261219-013024.dump`), jar and web, no migration (head 863), API healthy after 105 s, no ERROR line.
The check on live DEMO as the cashier then showed:

| Fix | On live |
|---|---|
| Open-shift dialog | starts on the register the device used last (KRD-T2 remembered, KRD-T1 is first by code) |
| "Banked / moved" column | a 1,000 bank deposit shows as +1,000 on the bank's row of a blind close; with the bank's figure entered the variance is 0; the shift closed with expected 34,050 = counted 34,050 |
| Blocked products | the route flags 7 DEMO products, **but the grid still showed their tiles**: the filter ran on the mapped tile objects, which do not carry the flag, and its test only matched source text |

The third row was corrected by #217 (web only): the filter runs on the catalogue rows and covers the grid, the name
search and the category counts, with a behaviour test. The corrected bundle was tried in the browser against the live
API before the merge (180 items instead of 187, the four blocked blocks without a tile, the sellable ones with one,
no hit for a blocked name), then merged after green CI (`main` cdcf2ead) and swapped in at 02:11 server time; the live
site is file for file the bundle that was tried. The check left one more closed shift on KRD-T1 (difference 0) and
1,000 moved from that drawer to Bank Account 1.

### Wave 5 (2026-12-19): a waiter's own device, the customer form, the receipt header

Branch `phase/R-pos-ready-w5`, PR #218; `docs/spec/pos.md` "Terminals readiness W5". No migration.

| Gap | Before | Now |
|---|---|---|
| A waiter with a tablet of their own | "No shift is open on this till"; the tablet could not be used | the locked screen lists the tills whose shift is open (`GET /cash-sessions/open-tills`, `pos:read`, no amounts); one tap joins the till and the tablet remembers it |
| A cashier adding a customer | the form was shown, the server refused it without `partner:create` | the form is offered only with `partner:create`; otherwise "Ask a manager to add the customer" |
| Receipt of a company without address or phone | empty lines and a bare "Tel:" under the name | only the lines that hold something are printed (text, HTML, PDF, ticket) |

**Checked with the release build on a copy of live taken the same day** (API on a scratch database with live's roles,
the production web bundle served over it; nothing on live touched):

- The cashier, by her own login and PIN, opened a shift on KRD-T1 (float = the drawer's ledger, 34,050). Her customer
  dialog showed the note instead of the form (she holds `partner:read` only).
- The waiter signed in on a second, separate browser origin (a device that remembers no register). Its locked screen
  read "No shift is open on this till … Or pick the till you are working with: KRD Counter Till · KRD-T1 · Kampala
  Road Cafe · opened by Sarah Cashier". One tap unlocked the till. Checked on the retail till and, with the copy in
  restaurant mode, on the restaurant till: table T101, one item, "Send items" → order saved, kitchen ticket created,
  every request 200 / 201.
- Before any shift was open the list was empty and the waiter saw only the "ask a cashier" text.
- A receipt of DEMO (no address, no phone) printed the name with no empty address lines and no phone label.
- No refused request on either device. The copy's error log held only missing image files (the copy has no file
  store) and its own scheduled backup (the scratch roles), nothing from the till.

### What is still open after Wave 5

- **Sign-offs:** done. The owner approved every ⚑ point of W1 to W5 on 2026-12-19 (`docs/spec/pos.md`).
- **HTTPS:** done on the live test server on 2026-12-19, at the owner's choice with a free certificate for the bare
  IP address (Let's Encrypt short-lived profile, about 6 days, renewed by certbot's timer; `docs/OPERATIONS.md` §2a).
  The https address answers with a trusted certificate, a cashier's login and the till routes work over it, and the
  renewal dry run passes. The http address is unchanged (no redirect). A customer site should use a domain name and
  a normal certificate. The embedded analytics dashboards are still served over http, so they show on the http
  address only.
- **Owner side:** on-site drills with the real printer, scanner, cash drawer and kitchen screen; a licence before the
  trial ends.
- **Restaurant till on live:** proven on live DEMO on 2026-12-18 (above); DEMO is back in retail mode.
- **A waiter with a device of their own:** closed by Wave 5 (below).
- **A cashier adding a new customer** needs `partner:create` on the role; since Wave 5 the till says so instead of
  showing a form the server refuses.
- **Not built** (enhancements): split by seat, mix-and-match and happy-hour promotions, gift card reload.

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
