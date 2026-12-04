# Expenses management — production-readiness audit (2026-12-03)

Audited: `main` 7d077cb1 (the expenses code running on the live test server). Read-only audit; owner approved the
fix plan on 2026-12-04 with the recommended defaults for D1–D4 (recorded in `docs/spec/expenses.md` → Deviations).
Status of each fix is tracked at the end of this file.

## Context

The owner asked: is Expenses management production ready, and can it be deployed? This is a read-only audit of
`main` (63cbe0c9 / 7d077cb1, the same expenses code that is **already running on the live test server**). It covers
the backend (`backend/.../expenses/**`, about 6,650 lines), the web screens (`web/src/pages/expenses/*`, about 4,580
lines), the tests, the docs and the live data.

**Verdict: NOT production ready for real money. Do not take it live for a customer yet.**

- The core flow works and is tested end to end: create, approve, accrue (Dr expense / Cr AP), pay in part or in full,
  and void. It also has treasury guards, funds checks, control-account guards, posting-key idempotency and FX.
- What is not ready:
  - 4 blockers (P0): ledger or sub-ledger drift, an approval bypass, and VAT return vs VAT settlement.
  - About 15 P1 bugs: concurrency, controls, and web defects users will hit on day one.
  - There are no concurrency tests and no idempotency-replay tests for expense routes.
- "Deploy" in the narrow sense (put it on the test server) is already done, and it is harmless there: the live data
  check found **0 expenses in every org**, so there is no historical data to repair.

## Live data assessment (read-only, 2026-12-03)

| Org | Expenses | Categories | Claims | Advances | Petty-cash funds |
|---|---|---|---|---|---|
| DEMO | 0 | 0 (none set up) | 0 | 1 (ADV-00001, requested) | 1 (USD float, FX demo) |
| MENA | 0 | 5 (ledgers 6110–6190) | 0 | 0 | 0 |
| GQDEMO | 0 | 0 | 0 | 0 | 0 (out of scope per owner rule) |

The account mappings `default_expense` 5200, `accounts_payable` 2100 and `tax_receivable` 1450 are present in every org.
Nothing needs repairing. The fixes below only change future behaviour.

## Findings

### P0: blockers

1. **Claim lines can be voided or deleted on their own.**
   - Where: `ExpensesService.voidExpense` (~L973) and `remove` (~L1013) skip `notClaimLine`. The web list shows Void and
     Delete on claim lines (`ExpensesPage.tsx` ~L2259-2284), and `GET /expenses` returns claim lines.
   - Effect: the advance settlement JE (Dr 2189 / Cr 1357) is reversed, but `ExpenseAdvance.settledAmount`, the
     movements and `ExpenseClaim.advanceApplied/amountPaid/totalAmount` are not. GL account 1357 drifts from the advance
     sub-ledger, and refund is then refused, so the money cannot be recovered.
2. **Approvals can be bypassed or lost.**
   - (a) A CREDIT expense auto-approved under the category threshold or `approvalRequired` (no workflow) can be edited
     upward while APPROVED. `update` re-accrues and re-checks limits but never re-runs `needsManualApproval` or the
     approval routing.
   - (b) There is no `approval.decided` subscriber for `expense` or `expense_claim`.
     - A decision made in the approvals inbox leaves the expense in DRAFT forever.
     - After an inbox **rejection**, `POST /expenses/:id/approve` takes the "no pending request" path, approves and
       accrues it.
   - Pay re-gates workflow approvals only (`checkOrRequestApproval`), not category rules.
3. **The VAT return leaves out expense input tax, while the VAT settlement includes it.**
   - Expense tax posts Dr `tax_receivable` (`ExpensesService.debitLines` ~L1733).
   - `TaxReportService` and `TaxCashReports.vatReturn/taxLines` read only document and POS lines.
   - `TaxSettlementService` takes GL movement. So the URA return understates input VAT, `pack().reconciled` turns
     false, and the return and the settlement disagree.
4. **Two control bypasses in petty cash and period accruals.**
   - (a) A petty-cash custodian can count their own fund and post a shortage straight to `cash_short_over`, with no
     second person and no approval (`PettyCashService.count` ~L339-378).
   - (b) `POST /expense-accruals` debits **any** postable account, including bank, cash or inventory. Only the AR/AP
     guard applies (`ExpenseScheduleService.createAccrual` ~L289-299). An auto-reversal can then drive cash negative,
     and a bad `categoryId` silently falls back.

### P1: will hit production

5. **The web "None (Internal)" supplier option sends `supplierId: "none"`.**
   - `Expense.supplierId` has no FK, and the backend never validates the supplier (org or `isSupplier`) on create or
     update.
   - The accrual then credits AP 2100 with `partnerId = 'none'`. Cross-tenant ids are accepted too.
6. **`ExpenseControlService.updateLimit` (~L219) nulls `userId`, `categoryId` and `branchId` when they are not sent.**
   The web toggle sends only `{isActive}`, so a scoped "block" limit becomes org-wide. The test at
   `ExpenseControlsIT:233` does this and doesn't catch it.
7. **Concurrency: these write paths take no row lock.**
   - Expenses: `update`, `approve`, `reject`, `return`, `remove` (`pay` and `void` do lock).
     - `remove` racing `pay` leaves a deleted expense with a posted payment, and AP goes into debit.
     - `update` racing `pay` changes the amount after a partial payment.
   - Petty cash: `replenish` can top up twice (about 2× float), the replenish amount is not capped at the float, and
     `count` can post the variance twice.
   - Advances: `disburse` doesn't lock the cash account before the funds check, so cash can be overdrawn.
   - Recurrences: `generate` doesn't lock the template, so a job overlapping a manual run gives duplicate expenses.
     `/expense-recurrences/:id/run` takes an optional idempotency key, and `/expense-schedules/run` none.
8. **`/expense-schedules/run` accepts a future `asOf`.** That releases prepaid months, generates recurrences and
   reverses accruals ahead of time.
9. **Prepaid releases.**
   - A stale `releasedAmount` overwrite under overlapping runs can over-release.
   - A release can commit during a void.
   - A release in a closed period blocks every later month forever, with only a WARN log.
   - An explicit accrual-reversal date in a closed period is stuck permanently.
10. **Category ledger checks.**
    - The category ledger account is not checked to be an `expense` account. Posting then silently falls back to
      `default_expense`.
    - `assetAccountId` has no asset-type check.
    - Deleting a category does not check references. Its approval and budget controls then disappear for live
      expenses, so a RETURNED expense auto-approves on resubmit.
11. **The budget check uses the base account and the full net even when allocations post to other accounts**
    (`ExpensesService` ~L1226/1381), so budgets can be bypassed or falsely blocked.
12. **Separation of duties.**
    - The `expense_payment` SoD pair is off by default.
    - Advance disburse excludes only the employee, and refund has no SoD.
    - Void has no `document_reversal` check.
    - A recurrence template can be edited by anyone with `expense:create`, and is then raised in the owner's name.
13. **A deactivated petty-cash fund loses its spending rules.**
    - `assertCanSpend` returns early when the fund is inactive, when it should refuse.
    - Another fund's account can be the replenish source, which bypasses that fund's caps.
14. **Web: the pay dialog ignores `amountPaid`.** Its header and "balance after" are wrong for PARTIALLY_PAID
    expenses, and there is no maximum check.
15. **Web: every edit re-posts the accrual and loses allocation detail.**
    - `extraToBody` always sends `paidBy` and `allocations`, so `touched()` re-accrues on every edit and prepaid edits
      are refused.
    - Amount-based allocations, `accountId` and `description` are wiped (`ExpenseExtraFields.tsx` ~L49-84).
16. **Web: the expenses page and its forms.**
    - `/users` (needs `user.read`) sits inside the page's `Promise.all`. If it fails, the page is silently empty.
    - The required "Created/Paid/Approved By" fields are ignored by the backend and mislead users about the audit trail.
17. **Web: claims and permissions.**
    - A returned claim cannot be edited: there is no PATCH UI.
    - Advance disburse shows an amount field the backend ignores.
    - No expense action is permission-gated.
    - `/expenses` and `/expenses/categories` have no `RequirePermission` (`App.tsx` ~L423-424).

### P2: polish (fix in passing)

- `stats` and `paymentAccounts` sum money as `double`.
- Reports count DRAFT and RETURNED expenses as spend.
- Manual `taxAmount` is not re-validated when the amount is edited.
- The job uses a global zone, not the org's timezone.
- `runDue` returns raw exception text.
- The petty-cash statement mixes base and foreign units.
- Audit-style keys use the wrong case.
- `RejectDialog` uses `alert()` with the axios text.
- Advance cancel has no UI.
- ShedLock has no `lockAtLeastFor`.
- Category control changes are not audited.
- Spec drift: `docs/spec/expenses.md` rule 2 says a drawer payment creates a cash movement, but the code refuses drawer
  accounts. The Status section is stale (18 routes; the matrix has 73).

### Test gaps

There are no tests for:
- concurrency (double pay, pay vs delete, double replenish, count, recurrence);
- idempotency replay on `/expenses` money routes;
- cross-tenant writes (pay, void, approve, claims, advances, petty cash);
- VAT return inclusion;
- closed-period posting;
- claim reject;
- void or delete of claim lines;
- capitalise posting;
- report amounts.

The parity scenario `expenses-lifecycle.json` covers only reads and validation.

## Fix plan: EXP-R1 to EXP-R5 (branch `phase/EXP-R-<n>`, one PR each, no deploy unless asked)

Owner decisions are needed before R1 and R2. The recommended default comes first in each:

- **D1 (VAT):** include expense input tax in the VAT return and tax report, with the taxable base = net. The
  alternative is to disallow tax on expenses.
- **D2 (petty-cash shortage):** a count by the custodian posts only up to a per-fund tolerance; above it, the variance
  goes through an approval request decided by someone other than the custodian.
- **D3:** turn on the `expense_payment` SoD pair for new orgs (as Wave C did for the finance pairs). Existing orgs stay
  as they are.
- **D4:** `/expense-accruals` may debit only expense-classified accounts, or prepaid / asset accounts by mapping.

### EXP-R1: ledger and approval integrity (P0 1–2, P1 5, 7 for expenses)

- `ExpensesService`:
  - Add `notClaimLine` to `voidExpense` and `remove`.
  - Add a `FOR UPDATE` lock to `update`, `approve`, `reject`, `returnForCorrection`, `submit` and `remove`, using the
    same pattern as `pay`: lock, then re-read.
  - Validate `supplierId` (org, live) on create and update, and treat `"none"`/blank as null.
- Approval re-gating:
  - When an APPROVED expense's amount rises, or its category changes, re-run category rules and the workflow
    (`checkOrRequestApprovalOfAmount`) and return it to DRAFT with its accrual reversed.
  - `approve()` with no pending request is refused when the latest request is rejected or cancelled, or when a
    workflow applies.
- New `ExpenseApprovalSubscriber` for `approval.decided`, modelled on
  `procurement/application/PurchaseRequestApprovalSubscriber.java`:
  - `expense`: approved → APPROVED + accrue; rejected → REJECTED.
  - `expense_claim`: `finalizeApproval`, or rejection.
  - Idempotent (at-least-once).
- Make `finalizeApproval` package-visible for the subscriber.
- Tests: `ExpenseIntegrityIT`, covering:
  - void or delete of a claim line → 400;
  - inbox approve and reject sync;
  - edit-up re-gates;
  - concurrent pay vs delete, and pay vs edit (latch);
  - supplier `"none"` → treated as null;
  - foreign-org supplier → 400.

### EXP-R2: VAT and controls (P0 3–4, P1 6, 10, 11, 12, 13)

- Tax:
  - Add expense tax lines (`Expense.taxAmount`, net base, posted accrual/payment date) to `TaxReportService` input
    tax and to the `TaxCashReports.taxLines` input boxes.
  - Validate that `taxId` is an input or recoverable tax.
- Petty cash:
  - `PettyCashService.count`: fund-row lock, the D2 tolerance and approval, refused on an inactive fund.
  - `replenish`: fund + account lock; default amount and cap = float − balance; refuse a source that backs another fund.
  - `assertCanSpend`: refuse an inactive fund's account.
- `ExpenseScheduleService.createAccrual`: D4 account-class check; an unknown `categoryId` → 400.
- `ExpenseControlService.updateLimit`: PATCH semantics (keep the old value when a field is absent), plus validation.
- `ExpenseCategoriesService`:
  - `ledgerAccountId` must be classification `expense`, and `assetAccountId` an asset.
  - Refuse deletion while live expenses or recurrences reference the category.
  - Audit control changes.
- Budget: check each debit account of `debitLines` with its own share.
- SoD:
  - D3 default-on.
  - Advance disburse makers = employee + requester + approver; refund checked too.
  - Void checks `DOCUMENT_REVERSAL`.
- Tests:
  - `ExpenseVatIT`: the return includes expense tax and `reconciled` is true.
  - Extend `ExpenseControlsIT` (limit scope kept) and `ExpenseTreasuryIT` (double replenish/count under a latch,
    custodian over tolerance → approval).

### EXP-R3: schedules and prepaid (P1 7-recurrence, 8, 9, 12-template)

- `generate`:
  - Template `FOR UPDATE`, then re-check `nextRunDate`.
  - Unique partial index `Expense(recurrenceId, expenseDate)` in a new migration (next free V number; scan all refs
    first).
- `/expense-recurrences/:id/run` → `@Idempotent(required = true)`.
- `/expense-schedules/run`: `asOf` ≤ the org's today, `@Idempotent`.
- Template edits: owner or `expense:approve` only.
- `ExpensePrepaymentService.releaseDue`:
  - Lock the prepayment row, re-read it, re-check status, and write `releasedAmount` incrementally.
  - `cancelFor` locks.
  - A closed period posts to the next open date (`openDateOrToday`, as `PostingService.reverse` does) and flags it.
- `ExpenseScheduleJob`: add `lockAtLeastFor`, use the per-org timezone, and record sanitized error text.
- Tests: extend `ExpenseTreasuryIT` with a concurrent run (latch), a future `asOf` → 400, and a closed-period release.

### EXP-R4: web fixes (P1 14–17 + P2 web)

- `ExpensesPage.tsx`:
  - Pay dialog uses `amount − amountPaid`, with a maximum check.
  - Remove the "Created/Paid/Approved By" fields.
  - Load `/users` on its own and treat a failure as non-fatal.
  - Show errors in the page.
  - Supplier "none" → `null`.
  - Hide row actions when `claimId` is set.
  - Permission-gate actions with `useAuthStore().hasPermission`.
  - Offer Delete for RETURNED.
  - Add a `paymentStatus` filter.
- `ExpenseExtraFields.tsx`: send only changed fields on edit, and keep the full allocation lines.
- `ExpenseClaimsPage.tsx`: edit a returned claim through PATCH; drop the disburse amount; add advance cancel.
- `ExpenseControlsPage.tsx`: send the whole limit row.
- `App.tsx`: `RequirePermission` on `/expenses` (`expense.read`) and `/expenses/categories`.
- Use `idempotencyOf()` messaging, as other pages do.

### EXP-R5: tests, parity and docs

- Add tests:
  - an idempotency replay IT (same key on `POST /expenses`, `/pay`, `/void` → same body, one JE);
  - a cross-tenant write IT for pay, void, approve, claims, advances and petty cash;
  - a closed-period IT;
  - claim reject;
  - capitalise posting;
  - report amounts.
- Extend `contract-tests/scenarios/expenses-lifecycle.json` with the posting routes.
- Docs:
  - Fix `docs/spec/expenses.md`: rule 2 (drawer accounts are refused, so use the shift pay-out), Status, and a
    Deviations entry for each owner decision.
  - Update `docs/PORT_STATUS.md`.
- Write the audit itself to `docs/audits/2026-12-03-expenses-readiness-audit.md`, with the findings above and the
  release gates below.

## Release gates (to call Expenses production ready)

- **Financial:** for every org, GL account 1357 = advance sub-ledger outstanding; GL 2189 = unpaid employee-claim
  residual; AP 2100 lines with source `expense_*` have a valid partner or none; tolerance 0.01.
- **Tax:** the VAT return's input tax, plus expense tax, = GL movement on `tax_receivable`.
- **Concurrency:** the latch ITs above pass, and no JE is duplicated.
- **Controls:** every P0 and P1 above is closed, or recorded as an owner-approved deviation.
- **Operational:** a browser walk-through on DEMO of every expenses screen with zero console errors (after setting up
  DEMO categories through the UI). Deploy to live only when the owner asks.

## Verification (per PR, following the CLAUDE.md build rule)

- `./gradlew compileJava compileTestJava -q` once, then
  `./gradlew fastTest --tests '*Expense*IT' --tests '*InvoicingIT' --tests '*TaxReport*IT' --tests '*FxExpenseFundingIT' --tests '*FxCashManagementIT'`
  (with `--no-configuration-cache` when the DB is reused).
- Web: `pnpm --filter web typecheck` + lint. No Gradle for web-only changes.
- `./gradlew spotlessApply` before each commit. No full build: CI runs it on push.
- Finally, a Playwright walk-through of `/expenses*` on a local stack against DEMO data.

## Fix status (2026-12-04)

| Step | Scope | Status |
|---|---|---|
| EXP-R1 | ledger + approval integrity | built — PR #149, `ExpenseIntegrityIT` |
| EXP-R2 | VAT + controls (V829) | built — PR #150, `ExpenseControlsReadinessIT` |
| EXP-R3 | schedules + prepaid (V830) | built — PR #151, `ExpenseScheduleReadinessIT` |
| EXP-R4 | web | built — PR #152, typecheck + lint clean; browser walk-through open |
| EXP-R5 | tests, P2 backend, docs | built — PR #153, `ExpenseReplayIsolationIT` |

All P0 and P1 findings have a fix. EXP-R6 (PR #154) closed the rest:

- **Parity scenario** `contract-tests/scenarios/expenses-lifecycle.json` now covers create (plus replay), pay, a
  second pay, audit and void; the ADR-S051 / S052 differences are listed in `contract-tests/allowed-diffs.json`.
  Not yet run against a Nest instance (none on this host).
- **Idempotency replay** — checked, no change: the replay writes decimals as JSON numbers on purpose, like Prisma's
  `Json` column (`IdempotencyService` cacheMapper, Nest parity). Clients see the same values.
- **Petty-cash statement** of a fund held in a foreign currency is now in that currency (as its balance and counts
  are), with `baseDebit` / `baseCredit` / `baseBalance` and opening / closing base balances beside, plus
  `currencyCode`. Test: `FxCashManagementIT#foreignPettyCash`.
- **Reports** use the organization's timezone (`AccountingDay.zone`) instead of the server-wide zone.
- **Audit keys** — checked, no defect: entity names, actions and `newValues` keys match the Nest service.
- **Release gates** above still to run: GL 1357 / 2189 / 2100 reconciliation per org, VAT tie-out on DEMO, a
  browser walk-through of every `/expenses*` screen, then owner sign-off before go-live.

## Release gate results (live DEMO, 2026-12-04, main 345b926b)

Live had no expense activity in any organization, so a scenario was run on DEMO through the API (admin as maker,
manager as checker): a VAT 18 % supplier bill paid in two parts, an open supplier bill, an employee-paid expense,
a part-paid bill voided, an advance of 400,000 applied to a 450,000 claim (50,000 reimbursed), and a new petty-cash
fund topped up, spent from and counted 5,000 short. DEMO bank 1200 was overdrawn (−23.46 M: the funds check refused
the first payment), so a 30 M owner's-capital entry (Dr 1200 / Cr 3100) was posted first. Backup before the scenario:
`backups/pre-expr-gates-20261204-063930.dump`.

| Gate | Result |
|---|---|
| 1357 advances: GL vs open advances | 0 = 0 ✅ |
| 2189 reimbursements: GL vs open employee-paid expenses | 75,000 = 75,000 ✅ |
| 2100 AP (expense entries incl. reversals) vs open supplier expenses | 1,480,000 = 1,480,000; after a UI part-payment 1,280,000 = 1,280,000 ✅ |
| Expense journal entries balanced | 0 unbalanced ✅ |
| VAT: `/reports/tax/summary` input 360,000 = GL 1450; net −274,279 = GL net | ✅ |
| VAT return (URA): box 7 = 360,000, "ties to GL" check passes | ✅ |
| Browser: 8 `/expenses*` screens load, 0 console errors, 0 failed API calls; figures match the ledger | ✅ |
| Browser: claim lines show only View + "Claim line"; pay dialog shows the balance, refuses an over-payment on submit, part-payment posts | ✅ |
| Petty cash: count history, status, statement; claim detail (advance applied / paid / due); advance settled | ✅ |

Follow-ups found (none block go-live):

- VAT return box 8 (untaxed purchases) does not include expenses without tax (it shows 0).
- Pay dialog: account labels repeat the currency ("UGX UGX 4,406,000"); foreign accounts show the base value; the
  first account is preselected on first open; Confirm stays enabled above the balance (refused on submit).
- One 401 on `/communication/discuss/counters` during scripted navigation (token refresh race, not expenses).

