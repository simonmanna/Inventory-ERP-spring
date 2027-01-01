# Accounting, treasury and cash — `accounting`

| | |
|---|---|
| Phase | P2 |
| Nest source | `reference/nest-api/src/modules/accounting` |
| Routes | 110 — full table: [generated/accounting.md](generated/accounting.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.accounting` |

## Purpose

Chart of accounts and categories, account mappings (posting keys → accounts), journals and journal entries (post/reverse), cost centers, currencies and FX rates/revaluation, fiscal period close/lock/reopen, bank accounts, treasury transfers, bank reconciliation, financial reports and snapshots, money operations (`accounts/cash-flow`), POS payment methods, cash registers, cash sessions (shifts), tender settlements.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| chart of accounts | `/accounts` CRUD, tree, reorder, deprecate; `/account-categories` read + usage; `/account-mappings` registry/missing/PUT |
| journals | `/journals` CRUD; `/journal-entries` CRUD + post + reverse; posting engine in `accounting/posting` |
| periods | `/fiscal-periods/:id/close|lock|reopen` (period close checks) |
| fx | `/currencies`, rates, revaluation (`FxRevaluation`) |
| bank | `/bank-accounts`, `/treasury/transfer` (idempotent), `/bank-reconciliation` import/match/unmatch/status |
| reports | `/reports/accounting/*` (trial balance, GL, account ledger, P&L, balance sheet (+detailed), cash flow, tieout, pos-gl-reconciliation, rebuild snapshots), `/reports/export/*.csv|pdf`, `/reports/inventory/valuation|gl-tieout`, `/reports/dashboard-kpi|dashboard-activity` |
| money operations | `/accounts/cash-flow`: overview, activity, operation types, transactions, deposit, withdraw (idempotent) — `money-activity*`, `money-overview`, `money-settlement` |
| payment methods | `/accounts/pos-payment-methods` CRUD (tender → account) |
| cash registers | `/cash-registers` CRUD + drawer balance |
| cash sessions | `/cash-sessions/*`: open, close, movement, force-close, banking, reconcile, daily report/reconcile, variance, expected, movements, history, tender-settlements |

## Business rules to reproduce exactly

1. Journal entry must balance (Σdebit = Σcredit, `approxEqual` 0.0001) and date must fall in an open period; `postingKey` unique per org makes postings idempotent; reversal creates a mirrored entry linked by `reversalOfId`.
2. Account mappings: every automatic posting resolves accounts through mapping keys (`packages/shared/src/accounting/account-mappings.ts`); missing mapping → error listing the key (verbatim).
3. Period close/lock: closed periods reject postings; lock is irreversible except `reopen` with permission `fiscal_period:reopen`.
4. Cash session open: register must have its own active drawer cash account; opening count may not be below the drawer ledger balance (unless `autoAdjust`); added float requires a funding account (safe/bank) with sufficient recorded funds and a reason.
5. Movements: `pay_in | pay_out | adjustment`, non-zero amount, reason, counterpart account, cannot overdraw the drawer, only the session owner (or manager); pay_out requires manager sign-off (`approvedById`/`managerPin`); corrections to a closed shift = adjustment with `correctionOfSessionId` and permission `cash_session:correct`.
6. Close: expected cash computed per payment method; counted cannot be negative; a variance needs a reason and approval from a holder of `cash_session:approve_variance` (manager PIN); `autoAdjustCash` records the difference as pay-in/pay-out; closing first drains pending stock postings and is blocked by open sync dead letters; variance and bank deposit post to GL.
7. Force-close: requires `cash_session:force_close`, a reason, and must target another cashier's shift. Any holder of `cash_session:close` may close an open shift on a shared terminal (recent change, commit 93c3414).
8. Handover (`/pos/shift/handover`): different incoming cashier; approving manager must be neither cashier and hold `cash_session:approve_variance`.
9. Closing amounts visibility is controlled by a setting (commit 17126b5) — respect it in responses.
10. Status machine: `open → closed → reconciled`.

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

`journal.posted`, `journal.reversed`, `cash.received`, `cash.paid`, `bank.transfer`, `cash.session.opened/closed`, …

## Scheduled jobs

report snapshot cron (`snapshot-cron.worker.ts`).

## Notes and pitfalls

- Port `accounting/treasury` specs (5) and `accounting/posting` specs (3) first — they pin the cash rules.
- Trial balance / P&L queries are heavy SQL: port the raw SQL as-is via `JdbcClient`.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [x] DTO records with Bean Validation mirroring class-validator rules
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported (module unit specs); integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/accounting-*.json` — written, not yet run against Nest
- [ ] Web screens for this module work against Spring (no console errors) — not yet checked
- [x] `docs/PORT_STATUS.md` updated

## Deviations

IPR Phase 2, stream C (branch `fix/ipr-2`, **pending owner sign-off**; evidence
[2-accounting-mfg](../audits/ipr-evidence/2-accounting-mfg.md); policy table
[inventory-accounting-policy](inventory-accounting-policy.md)):

- **GL-10: live value checks at period close.** `POST /fiscal-periods/:id/close` re-runs the inventory value checks
  (`valuation_vs_subledger`; with `inventory.glTieOut.enabled` also `valuation_vs_gl`, `valuation_vs_gl_by_product`)
  and refuses while one fails: 400 "Cannot close '<period>': the inventory value check(s) <key> (<n> row(s); <note>)
  fail as of the period end. Correct the stock value or the GL, then close." Switch: organisation setting
  `inventory.closeGate.liveValueChecks` (default on). Open value findings block whatever their raise date (the
  `createdAt ≥ period start` filter is gone, also from the `inventory_integrity_value` checklist item).
  **IPR review 2 (R2-1):** the checks run **as of the period end**, not today: `valuation_vs_gl` compares the
  historical stock value from the ledger (`valuation(asOf)`, rows dated by their journal) with the GL
  `postingDate ≤ period end`; `valuation_vs_gl_by_product` reads only GL lines and ledger rows dated up to the period
  end; `valuation_vs_subledger` (current quants against the ledger) has no history, so it runs only while the period
  end is not in the past and is skipped (with a note) for a past period. A finding counts only when it was raised up
  to the period end (`createdAt ≤ period end`; close gate and checklist item). So a variance or a finding raised after
  the period end, or a journal dated after it, no longer holds the close, and a period variance offset by a later
  entry still does. The check is still recomputed at close time (GL-10).
- **GL-1 / GL-5:** the inventory GL tie-out reads base-currency amounts (see inventory.md).

FX-2 ([ADR-S082](../adr/ADR-S082-fx2-functional-currency-rate-policies.md), owner decisions 2026-11-20; A–G on main, FX-3..FX-8 built):

- Posting refuses when the company has no functional currency (no USD fallback). `PATCH /organizations/me/settings`
  refuses clearing `currencyCode`: "The functional currency is required".
- Exchange rates carry a type (`official|bank|cash|market`) and an approval status. Additive routes:
  `POST /currencies/rates/{id}/approve|reject` and `GET|PUT /fx-rate-policies[/{context}]`. `GET /currencies/rates`
  rows gain id, type, status, createdBy, approvedBy and shared.
- A company rate policy per context can require approved rates, forbid stated rates, or bound them by a tolerance.
  Beyond the tolerance, the caller needs `currency:rate_override` and the header `X-Fx-Rate-Override-Reason`.
  Without policies, behaviour is unchanged.
- FX revaluation follows each account's monetary setting (default by category), so foreign liabilities such as loans
  are now revalued. AR/AP are revalued per partner, with `partnerId` on revaluation lines and rows.
- The run refuses while warnings exist unless sent with `acknowledgeWarnings: true` (additive field). Additive routes:
  `POST /fx-revaluations/warnings`, `GET /fx-revaluations/accounts` and `PUT /fx-revaluations/accounts/{id}`.
  A closing rate more than 7 days older than the revaluation date is such a warning (`stale_rate`, 2027-01-01);
  preview lines carry `rateAsOf`. The close checklist item `fx_revaluation` is met by a revaluation as of the period's
  last day, not by one of an earlier month. The FX report by document is labelled with the document or journal number.
- The posting engine refuses a foreign-currency line on a functional cash, bank or mobile-money account, and a foreign
  receivable or payable line without a partner.
- Customer deposits have a kind: `advance` (default) or `refundable` (account 2176, revalued). A refundable deposit
  cannot be applied to an invoice. Additive: `kind` on `POST /customer-deposits`,
  `GET /customer-deposits/classification-review` and `POST /customer-deposits/{id}/classify`
  (`sales:deposit:classify`).
- Expense payments may come from an account held in the expense's currency (realised FX at carrying value). A foreign
  accrued expense paid from a functional account realises FX at the payment-date rate. `POST /expenses/{id}/pay` gains
  `exchangeRate` and `foreignAmount`. Paying from an account held in another currency is refused.
- Additive route `POST /payments/{id}/allocations` allocates a payment's unallocated advance to open documents with
  realised FX. Credit-note allocation realises FX. Foreign loans and foreign opening balances (`currencyCode`,
  `exchangeRate` on `/opening-balances` lines) carry their currency.
- FX-3..FX-8 (additive):
  - `exchangeRate` on credit-note refunds, PO pay, advance disburse / refund, petty-cash replenish and shift banking;
  - `currencyCode` on expense advances; `depositKind` on rental checkout;
  - routes `GET /fx-treasury/report[/lines]`, `POST /currencies/rates/fetch`, `GET /currencies/rates/fetch-status|missing`,
    `GET /rental/deposits/classification-review`, `POST /rental/agreements/{id}/deposit/classify`;
  - close-checklist item `fx_revaluation`.
  - A foreign credit is refunded in its own currency (the FX-1 refusal is removed).
- A foreign PO receipt is valued at the receipt-date rate (table, else the PO rate) and records it on the receipt.
  Bills remeasure AP from the receipt's rate. The PO pay route measures what is owed at the receipts' carrying rate.

FX gain/loss correctness (FX-1, [ADR-S081](../adr/ADR-S081-fx-gain-loss-correctness.md), owner-approved 2026-11-20):

- `GET /currencies` lists only the currencies ticked under Settings > Company > Currencies (`accounting.allCurrencyCodes`)
  plus the base currency; with none ticked it lists the whole catalogue as before (owner request 2026-12-30).
- `POST /currencies/rates` refuses a rate ≤ 0: "rate must be greater than zero" (Nest accepted 0).
- `POST /journal-entries/{id}/reverse` refuses the automatic reversal of an FX revaluation.
- Refunding an open foreign-currency credit (`/sales/credit-notes/{id}/refund`, sales return with refund) is refused
  instead of paying its face value in the functional currency.
- A supplier payment from a foreign account is refused when it exceeds the account's balance in its currency.
- FX revaluation excludes prepaid expenses (non-monetary).

Foreign-currency treasury (R-8, [ADR-S076](../adr/ADR-S076-foreign-currency-treasury.md), owner-approved 2026-11-16):

- **Functional-currency lock.** `PATCH /organizations/me/settings` (`currencyCode`) and `PUT` company settings
  (`baseCurrencyCode`) refuse a change once entries are posted: "The functional currency cannot change once entries
  are posted". Nest allowed it at any time.
- **Account-currency lock.** `PATCH /accounts/:id` and `PATCH /accounts/cash-flow/:id` refuse a `currencyId` change
  once the account has postings.
- **Foreign cash accounts in the engine.** A line on a designated foreign cash, bank or mobile-money account must be in
  its currency ("Account X is held in USD; post it in USD"). Deposits, withdrawals and transfers on such accounts take
  amounts in that currency and post realised FX.
- **Restrictions.** Expenses, expense advances, petty-cash replenishment and shift banking refuse foreign accounts.
  Statement import into a foreign account refuses lines in another currency. Reconciliation of a foreign account runs
  in its currency.
- **Additions.** New routes `/fx-treasury/accounts|designations|summary`; additive request fields `exchangeRate`
  (deposit / withdrawal) and `receivedAmount` / `exchangeRate` (transfer).
- **Revaluation.** It covers cash-equivalent accounts too, and records one row per (period, account, currency).

Post-parity hardening (owner-approved 2026-11-10): opening shortage approval (`adjustmentReason` /
`approvedById` / `approverEmail` / `managerPin` on `POST /cash-sessions/open`), auto-adjusted close keeps the variance
review, `cash.varianceApprovalThreshold` setting, approver-PIN lockout through `CredentialGuard`, ambiguous-shift
error, per-branch close lock and open-order check, handover carries open orders. Details: `docs/spec/pos.md`
"Post-parity hardening".

Owner-approved 2026-11-27:

0. **Accounting day = organisation-local calendar day** (ADR-S070). Nest buckets the ledger by UTC day: period
   control, entry-number year and every ledger report compare `postingDate` against UTC day bounds. Here
   `Organization.timezone` decides: a bare report date is a local day, fiscal-period / year / VAT-settlement /
   books-lock bounds are local wall clock, and a date-only posting (UTC midnight) is stored at local noon of its date.
   A Kampala sale at 22:30 UTC on 31 January is a 1 February entry. UTC organisations are unchanged (every
   conversion is the identity).
1. **`GET /reports/accounting/pos-gl-reconciliation`**: `inventory.jobCounts` values are numbers and
   `unpostedJobs` is their sum. Nest groups with `_count: { _all: true }`, so in production each value is
   a `{ "_all": n }` object and `unpostedJobs` becomes the string `"[object Object]00"` (the note then
   always says every job has posted). The Jest spec mocks `_count` as a number, which is the behaviour
   kept here.
2. **`GET /reports/export/invoice/:id.pdf`** is rendered with OpenPDF instead of PDFKit: same text,
   order and alignment, different bytes and font metrics. Like Nest, the id still comes from `?id=`
   (the path segment is ignored) and a missing `id` renders the organization's first document.
3. **Unhandled errors** (an invalid date in a report query, `to` before `from` on POS → GL
   reconciliation, a non-numeric `limit` on dashboard activity) answer 500 like Nest, but the
   development-only `error` detail text comes from Java rather than Prisma. Exception (finance readiness audit B5,
   2026-11-24): the balance sheet (`/reports/accounting/balance-sheet` and `/detailed`) answers 400 "asOf is
   required (YYYY-MM-DD)" or "asOf must be a valid date (YYYY-MM-DD)" instead of 500.

Approved by the owner (`phase/inv-hardening`, [inventory deviation](inventory.md#deviations) 20):

4. **Inventory GL tie-out date basis + daily check.** `GET /reports/inventory/gl-tieout` and the historical
   `GET /reports/inventory/valuation?asOf=` date stock ledger rows by their source's inventory journal posting date
   (else `createdAt`); job `inventory-gl-tieout-check` (daily 02:40 UTC) raises an `InventoryException`
   (`gl_tieout_variance`) + in-app alert above `inventory.glTieOut.tolerance` (setting `inventory.glTieOut.enabled`).
   The open variance is the advisory close-checklist item `inventory_gl_tieout`; the period-close guard on open
   inventory exceptions (Nest message about sale lines) and the blocking `inventory_exceptions` check leave it out.

Same as Nest, kept on purpose:

- `PATCH /cash-sessions/:id/reconcile` writes `notes` as sent. The `guard_cash_session` trigger lets a
  closed shift's notes only be appended to, so a body whose `notes` does not start with the stored notes
  fails with 500, exactly as in Nest. Omitting `notes` keeps the stored value.
- Re-closing a period after `reopen`: Nest answered "Nothing to close" until new revenue/expense was posted (the
  reversal of the closing entry posted today). Superseded: the reopen reverses the closing entry on its own date (G-5),
  so the period closes again with its activity, and a period with no profit and loss to close is closed without a
  closing entry (finance audit A3, below).
- `GET /reports/export/trial-balance.csv` keeps Nest's SQL verbatim: the entry status/date filter sits in
  the `LEFT JOIN`, so lines of draft or later entries still count in the sums.
- `RevaluationService` (FX revaluation) has no route in Nest either; it is module API only.

## Finance readiness audit deviations (owner-approved 2026-11-23 with the audit plan)

Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md`.

**A1: period end dates (P1-1).**

- Fiscal period bounds are org-local wall clock (ADR-S070), so a period ends at 23:59:59.999 of its last day.
- **Requests.** A date-only `endDate` on `POST /fiscal-periods` and `PATCH /fiscal-periods/:id` is stored as
  23:59:59.999 of that day. Nest stores 00:00, which drops the last day from period control and from the close. A
  full ISO timestamp is stored as given.
- **Onboarding and seed.** The onboarding period (`FY<year>`) and the demo seed's periods end at 23:59:59.999 on
  31 December. `FiscalYearService` already did this; every writer now uses `kernel.common.WallClockDays`.
- **Existing periods are not migrated.**
  - Open ones are extended by the reviewed script `docs/audits/2026-11-24-repair-midnight-period-ends.sql` (dry run
    by default, one `AuditLog` row per change).
  - Closed or locked ones are fixed one at a time (reopen, fix, close again), each approved by the owner.
- **Web.** The fiscal period, fiscal year and year-close screens show stored bounds as calendar days (`wallDay` /
  `wallDate` in `web/src/lib/format.ts`). `new Date(...)` showed an end at `…T23:59:59.999Z` as the next day east of
  UTC.
- **Tests.**
  - `PeriodBoundsIT`.
  - `AccountingFixtures.periodFor` now looks a period up at 23:59:59 of the day and skips deleted periods.
  - `monthlyPeriods` asserts the stored end of day.

## Accounting remediation deviations (ACC-1 … ACC-4, owner-approved 2026-11-03)

Evidence and the original defects are in `docs/accounting/ACC-0-verification.md`. The phase plan is in
`docs/accounting/ACC-EXECUTION-PLAN.md`.

**ACC-1: reporting**

- **B1.** Closing entries are left out of P&L and of every ranged movement in the reporting engine. This covers
  `sourceType` `period_close` and `fiscal_year_close`, including their reopen reversals. A closed period still reports
  its result. Point-in-time balances (balance sheet, post-closing TB) keep the closing entries.
- **B1.** `GET /reports/accounting/trial-balance` takes an optional `view=pre_closing|post_closing`. The default is
  unchanged. The `view` field is echoed only when it was asked for.
- **B10.** `GET /reports/accounting/profit-and-loss` always computes from the ledger. The cumulative `ReportPnLSnapshot`
  ignored the date range and carried no other income/expense.
- **B10.** The trial-balance snapshot answers only open-ended post-closing requests.
- **B10.** The balance sheet keeps inactive accounts that still carry a balance.
- **B2.** Fiscal-year close checks, and the `FiscalYearBalance` snapshot, use base amounts (`baseDebit`/`baseCredit`).
  Before this, a multi-currency organization could not close its year.

**ACC-2: foreign currency**

- **B4: rates per organization.**
  - V320 adds `CurrencyRate."organizationId"` (null = shared), the unique key `(org, from, to, asOf)` and RLS.
  - A tenant's `POST /currencies/rates` writes its own rate.
  - Resolution, rate lists and the rate-history report use the organization's own rate first, then the shared one.
  - Intercompany consolidation still averages across all rows; it is group-level by design.
- **B3: revaluation lifecycle.** Owner decision C1, simplified:
  - Each adjustment posts at `asOf` with a linked automatic reversal on the next day.
  - The carrying basis is the original foreign-currency lines only.
  - A re-run for the same date posts only the difference. Amounts are BigDecimal.
  - The adjustment hits the monetary account itself; a separate valuation-adjustment account is a later option.
  - New routes (extension, Nest has none): `GET /fx-revaluations`, `POST /fx-revaluations/preview` (`currency:read`)
    and `POST /fx-revaluations` (`currency:update`), body `{asOf}`.
- **B14.** Expense accrual and payment entries post in the expense's currency and rate. Line amounts are base ÷ rate;
  `PostingService` converts back and writes the FX snapshot.

**ACC-3: posting integrity**

- **B6: reversal-date policy (D-B6).** `PostingService.reverse` without a date reverses on the original's own date
  while its period is open; otherwise it uses today. A closed or locked period is never posted into.
  - This replaces Nest's "always today".
  - Reopening a period therefore reverses its closing entry inside that period.
- **B7: invoice cancel returns the invoice's own auto-issued stock.**
  - It posts a linked `return_in` at the issue cost (`sales_invoice_cancel`). Stock quantity, value and COGS come back.
  - The return runs once only.
  - Goods issued by a delivery are left to a credit note plus return.
  - A repeated cancel keeps Nest's 200 echo (D-B7b) and changes nothing.
- **B12: decimal arithmetic.**
  - Vendor-bill PO links split at 2 dp; the last link takes the remainder.
  - The legacy payroll progressive tax uses BigDecimal.
- **P1-a.** Posts with the same `postingKey` serialize on a transaction advisory lock and replay the first entry. Before,
  the second caller got a 500 from the unique index.
- **B13.** A payroll run posts on its pay-period end date while that period is open, otherwise today. Expense payments
  still post today: there is no payment-date field yet.

**ACC-4: AR/AP documents**

- **B15.** A posted vendor bill's `amountResidual` is its whole open payable: the postable part plus the vouchered
  share at bill price.
  - Before, a PO-backed bill showed residual 0 (or only the price variance) because the receipt voucher had already
    raised AP. The supplier could not be paid against it, and the AP sub-ledger did not match the GL.
  - The GL postings are unchanged.
- **B9: customer credit notes.**
  - Refused when they credit more of a product than the referenced invoice sold, or more than its total, net of earlier
    credit notes.
  - Each application to an invoice is recorded in `CreditAllocation` (V321).
  - The unapplied remainder stays on the credit note's residual.
  - New extension `POST /credit-notes/:id/allocate {documentId, amount}` (`credit_note:post`, Idempotency-Key optional)
    applies open credit to a later invoice of the same customer. It posts nothing to the GL.
- **B8: debit notes.** Debit notes (non-RTV) post line tax from `taxId`: input VAT inbound, output VAT outbound. The
  AR/AP leg carries subtotal + tax, `taxAmount`/`totalAmount` are stored, and the referenced posted bill or invoice's
  residual grows by the note total.
  - The return-to-vendor path is unchanged.
  - A supplier credit (a claim that reduces AP) is still a capability gap.

**ACC-5: fixed assets (B11)**

- **Acquisition record** (first create) capitalises the asset: Dr `fixed_asset_valuation` / Cr the vendor's payable,
  or `suspense` (asset clearing) when no vendor is known.
  - The amount is the capitalised cost, else purchase + freight + install + other.
  - Removing the record reverses it. Updating it never capitalises twice.
- **Revaluation** posts the change in carrying amount. An increase goes to Cr `asset_revaluation_surplus`. A decrease
  first releases that asset's surplus, and the rest is a loss on `asset_gain_loss`.
- **Disposal** posts Dr posted accumulated depreciation and Dr proceeds (default cash), Cr cost (plus revaluations),
  with the gain/loss going to `asset_gain_loss`.
- **Depreciation entries** carry the key `asset_depreciation:<id>`.
- **`double_declining`** = 2 × the straight-line rate. Nest used 4 ×; `declining_balance` keeps Nest's 2 ×.
- **CIP capitalisation** (ADR-S074): a capital project's cost accumulates in 1690 Construction in Progress (mapping
  `construction_in_progress`). A capitalisation posts Dr `fixed_asset_valuation` / Cr CIP and creates `constructed`
  assets with an in-service date, where depreciation starts. It can be reversed while no depreciation is posted.
- **Impairment (ADR-S073).** It posts Dr `asset_impairment_loss` / Cr `accumulated_impairment`. Depreciation after an
  impairment is re-based, a reversal is capped, and disposal clears the impairment. See
  [§ ADR-S073](#adr-s073-gl-automation).
- **Not built:** units of production and per-category accounts.

**ACC-6: bank reconciliation (B5)**

- **D-B5: auto-match is always direction-aware.** A negative line takes an outbound payment, a positive line an inbound
  payment. A payment already matched in any run is never taken again.
  - Nest's unsigned rule (outgoing lines never matched; the same payment re-matched across runs) is gone.
  - `signed` is still accepted.
- **New routes (extension):**
  - `GET /bank-reconciliation/statement?bankAccountId&asOf&closingBalance` (`bank_account:read`) proves
    closing + outstanding book items = ledger + unrecorded statement items.
  - `POST /bank-reconciliation/statement {bankAccountId, asOf, closingBalance, notes}` (`bank_account:update`) locks a
    reconciled statement (V322). After that, lines on or before `asOf` cannot be imported, matched, unmatched or
    excluded.
- **Matching rules, partial and grouped matches, and bank-charge journals (ADR-S073).** See
  [§ ADR-S073](#adr-s073-gl-automation).
- **Not built:** matching a statement line to a GL line that has no payment behind it.

**ACC-7: tax and fiscal positions** (capability gaps)

- **Fiscal positions now act (V323).**
  - Each position has a map from source tax to target tax (`FiscalPositionTax`); a null target means exempt.
  - Partners carry a default `fiscalPositionId`.
  - Invoice create, update and journal preview, and documents created through the builder, resolve the position: the
    one stated on the document, else the partner's. The mapping is applied to every line's tax before the tax engine
    runs.
  - New routes (extension): `GET/PUT /fiscal-positions/:id/taxes` and `POST /fiscal-positions/:id/partners`.
- **VAT settlement:**
  - `GET /tax-settlements/preview?from&to` (`report:accounting`) shows output VAT, input VAT and the net.
  - `POST /tax-settlements {from,to}` (`tax:settle` since finance audit A4, was `journal_entry:create`; idempotent) posts Dr tax payable / Cr tax receivable for
    the input VAT and records the period (`TaxSettlement`).
  - `GET /tax-settlements` lists the settled periods.
  - `POST /tax-settlements/:id/reverse` undoes the latest settlement in force (finance audit A3, below).
- **Tax-period lock:** `PostingService` refuses any line on a tax account dated on or before the latest settled period
  end (settlements in force: a reversed one locks nothing). Tax accounts are the output, input and withholding mappings
  plus each tax's own account.
- **Built since (ADR-S071, V482):**
  - tax groups;
  - several taxes per line (`taxIds`) through `TaxCalculationService`, compound and inclusive included;
  - withholding tax on vendor bills, with a residual net of withholding, `withholding_payable` and issued
    certificates;
  - withholding suffered on customer receipts (`withholding_receivable`, received certificates);
  - reverse-charge VAT on vendor bills;
  - `/withholding-certificates` routes and the filing report.
  - See [ADR-S071](../adr/ADR-S071-tax-groups-withholding-reverse-charge.md).
- **Not built:**
  - remitting withholding to the authority as a dedicated flow (today it is a journal or a supplier payment);
  - recording the partner-default position name on the document;
  - ~~an invoice cancelled after settlement still reverses on its original date when that accounting period is open~~ —
    fixed by the 2026-11-15 review (G-2): a reversal whose original date is inside a settled VAT period is dated today.

## Accounting review deviations (2026-11-15, owner-approved: "fix the above")

Findings and evidence: `docs/audits/2026-11-15-accounting-review.md`. IDs below (R-, G-, P-, U-) are that review's.
Where Nest behaves the same, the change is a deliberate deviation from the reference.

**Reports**

- **R-1 (Nest has the same bug).** A bare `YYYY-MM-DD` `to` / `asOf` is the **last** instant of that org-local day
  (`LedgerQueries.dateEnd`), so `postingDate <= to` keeps the whole end day. It applies to trial balance, P&L, balance
  sheet (summary and detailed), account and general ledger, detailed, consolidated and branch reports, POS-GL
  reconciliation, TB CSV export, tax report, statements and intercompany consolidation. Before, the end day was dropped
  and Cash Flow (end-inclusive) disagreed with P&L over the same range.
- **R-2.** Budget vs actual, the budget-control commitment check, consolidated / branch P&L, the dashboard net
  income, cost-centre and analytic reports exclude closing entries (`LedgerQueries.CLOSING_FILTER`).
- **R-4 (Nest same).** A snapshot is stale when any balance-affecting line up to `asOf` was posted after it was taken
  (`coalesce(postedAt, createdAt)`), not only when dated after it.
- **R-5 (Nest same).** The TB CSV export sums only lines whose entry passes the status / date filter.
- **R-6.** The bank-reconciliation summary's book balance counts `posted` and `reversed` entries.
- **R-7.** Auto-match and manual match take the per-account advisory lock; an auto-match update requires the line to be
  still `unmatched`.
- **R-9.** Ageing summaries, exposure and sub-ledger tie-outs add open items in base currency (`residual × document
  rate`; unapplied payments at the payment rate). Detail rows keep the document currency and amount.
- **R-10.** The tax report converts procurement debit notes at their rate.
- **R-12 (Nest same).** `GET /reports/accounting/account-ledger/:id` adds `openingBalance` (everything before `from`)
  and `normalBalance`; the running balance starts from the opening balance. Ledger rows (account and general) add
  `journalEntryId`. `GET /reports/accounting/general-ledger` accepts `accountId` and `pageSize` (1–500, default 100).
- **R-3.** VAT settlement measures output VAT on `tax_payable` **and every tax's own account**, input VAT on
  `tax_receivable`, and excludes treasury "Tax payment" entries (and their reversals). A settlement must start the day
  after the last settled period (no gaps). The settlement range ends at 23:59:59.999.

**Ledger**

- **G-1.** A foreign-currency payment's AR / AP line carries the documents' currency and the payment amount
  (`PostingRequest.Line.inCurrency`); its base stays the carrying value. FX revaluation therefore sees settled items as
  settled. A receipt voucher of a foreign PO carries the PO currency on its AP line (P0-5), and a foreign bill re-measures
  its vouchered share to the bill rate (`vendor_bill:fx_voucher:<id>`, Dr/Cr AP vs FX gain / loss; reversed on cancel).
  A foreign PO's payment (`/purchase-orders/:id/pay`) tags its AP line with the PO currency and the amount paid in it,
  so it settles that currency balance.
- **G-2.** The VAT tax-period lock also applies to staging and approving drafts and to reversals. A reversal with no
  stated date whose original date is inside a settled VAT period is dated today. A settlement entry's reversal is exempt.
- **G-3.** A period inside a closed fiscal year cannot be reopened ("reopen the fiscal year first").
- **G-4.** Fiscal-year `netIncome` excludes closing entries and their reopen reversals.
- **G-5 (Nest same).** Period reopen flips the period to open first, then reverses the closing entry, so the reversal
  keeps the closing entry's date inside the period: the period can be closed again and no closing amounts land in the
  current period.
- **G-6.** A foreign-currency entry must balance in its own currency too (tolerance 0.01). The rounding line is stored
  in base with no currency. V499 adds `NOT VALID` CHECK constraints: non-negative amounts, never debit and credit on one
  line.
- **G-7 / G-8.** Reverse and draft approval lock the entry row; approval re-checks the draft's accounts.
- **G-9.** Opening balances refuse accounts that do not allow manual posting, as manual journals do. (Corrected
  2026-12-23: this named inventory and tax accounts, but the chart of a new company allows manual posting on them, so they
  are accepted there. Only an account that is closed to manual posting is refused.)
- `POST /fx-revaluations` is `@Idempotent` (answers 200, not 201).
- **U-1.** `POST /accounts` requires `categoryId` only for a postable account (`isPostable` not `false`), with the same
  messages; a group account is created without one (Nest required it always and also forbade it on a group, so groups
  could only be made by editing). A request that fails another field's constraint does not also list the `categoryId`
  messages (validation group sequence).
- `GET /journal-entries` accepts `journalId`, `status`, `from`, `to` (inclusive org-local dates) and filters by
  organization explicitly; `GET /journal-entries/:id` too.

**Postings**

- **P-1 (Nest same).** Cancelling a vendor bill returns the stock it auto-received (`return_to_supplier`, Dr GRNI / Cr
  stock at issue cost; a cost difference clears GRNI against price variance).
- **P-3.** A foreign bill matched to a receipt without a PO converts that receipt's (functional) value at the bill rate
  before computing the price variance.
- **P-5 (Nest same).** A return-to-vendor debit note posts Dr AP gross / Cr stock, Cr input VAT, variance to purchase
  price variance (stock adjustment expense when unmapped), stores its tax and total, and lowers the referenced bill's
  open amount. Not done: debiting GRNI for unvouchered receipts.
- **P-6.** POS invoices and refunds split a group tax over its children's accounts (`PosInvoiceService.taxSplit`).
- **P-7.** A credit note must be in the credited invoice's currency; allocation refuses different currencies.
- **P-8.** Asset capitalisation credits asset clearing (`suspense`, tagged with the vendor) instead of AP; the supplier's
  bill clears it.

## Accounting controls deviations (2026-11-17, owner-approved: "fix all the above issues")

Findings: the ERP capability assessment of 2026-11-17 (risks R1–R15). Nothing here edits posted history; settled claims
and closed periods from before this change are corrected, if at all, by approved entries.

**GL integrity and periods**

- **R1 (Nest same).** `PATCH /fiscal-periods/:id` refuses `status` (400; use the close / reopen / lock routes). Dates
  change, and `DELETE` works, only on an open period with no posted or reversed entry in its old or new range. Periods
  of one org cannot overlap or end before they start (service + V512 trigger). `FiscalPeriodControl` takes the most
  restrictive covering period, and a soft-deleted closed / locked period still blocks postings.
- **R2.** V513: lines cannot be inserted into an entry posted by an earlier transaction (`JournalEntry."postedTxn"`
  stamp), and a deferred constraint trigger refuses, at commit, any posted / reversed entry whose base debits and
  credits differ. A historical unbalanced entry can no longer be reversed until corrected.
- **R7.** The evidence-purge bypass needs a superuser or the `erp_evidence_purger` role (`docs/DATABASE.md` §6).
- **R6 (partial; owner decision 2026-11-17).** Account and mapping queries carry explicit `organizationId`
  predicates. FORCE ROW LEVEL SECURITY and fail-closed policies are a separate infrastructure phase with its own
  reviewed migration plan (roles, worker context, policy normalisation, then FORCE), not part of this branch.
- **R3.** Recurring templates and deferral schedules refuse accounts that disallow manual posting and designated AR/AP
  control accounts (on save, approval and every run), and need approval by a second user holding `journal_entry:post`
  (`POST /recurring-entries/:id/approve`, `POST /deferrals/:id/approve`, V514). An unapproved post-mode template
  stages drafts; an unapproved schedule releases nothing. Existing rows start unapproved.
- **Control accounts (owner decision 2026-11-17, V518).** An account is an AR / AP control account only when
  `Account.controlAccountType` is `ar` / `ap` (seeded on 1300 / 2100; V518 backfills the accounts mapped as
  `accounts_receivable` / `accounts_payable` or used as partner receivable / payable accounts; never by name). Manual
  journal entries, recurring templates, deferral schedules, treasury deposit / withdrawal counterparts, cash-drawer
  movements and `post_entry` bank rules cannot post to them; sub-ledger postings (system context) and reversals can.
  The exception is a control-account adjustment: a manual entry with `controlAdjustment` and a mandatory reason, a
  partner on every AR/AP line, staged by a holder of `journal_entry:control_adjust` and posted by a different user
  holding `journal_entry:post` and `journal_entry:control_adjust`; both steps are audited, and reversing one also needs
  `journal_entry:control_adjust`. Setting or changing an account's designation is audited; mapping
  `accounts_receivable` / `accounts_payable` to an account designated another control type is refused.
- **Control accounts in sub-ledger documents (owner decision 2026-11-17, round 2).** A designated AR / AP account
  cannot be a user-chosen account anywhere a sub-ledger service posts: invoice, credit-note and bill lines (refused on
  create / update and again at posting, which also catches a product category or `sales_revenue` /
  `default_expense` mapping pointing at AR / AP), debit notes, expense allocations, categories and accruals, every
  payment / refund / deposit tender account, the deposit-application account, the customer write-off account and the
  Sales Settings bad-debt / returns accounts (`ControlAccountGuards`). The documents' own receivable / payable lines
  still post to the configured AR / AP, partner-tagged.
- **Write-offs through the sub-ledger.** Customer: `POST /sales/invoices/:id/write-off` (a credit note against the
  invoice, Dr a non-control write-off account / Cr AR). Supplier: `POST /vendor-bills/:id/write-off`
  (`expense:write_off`, Idempotency-Key, reason; Dr AP partner-tagged / Cr a non-control account, default
  `purchase_discount`; lowers the bill's residual; `sourceType vendor_bill_writeoff`), reversed only by
  `POST /vendor-bills/:id/write-offs/:entryId/reverse` (same permission, reason, the `document_reversal` SoD pair,
  idempotent; the amount goes back on the bill). A bill's `amountPaid` includes write-offs; the bill page shows them
  separately.
- **Document-level reversals (owner decision 2026-11-17).** `POST /journal-entries/:id/reverse` refuses an entry a
  sub-ledger document posted (`SubledgerSources`: invoices, POS sales, bills, credit and debit notes, payments,
  deposits and their applications, write-offs, claims, opening balances, goods receipts, expenses, and reversals of
  those) and names the document action. The document workflows reverse the GL and the sub-ledger in one transaction:
  invoice cancel, bill void, `POST /credit-notes/:id/reverse` (`credit_note:reverse`, unwinds credit allocations),
  `PATCH /procurement/debit-notes/:id/reverse` (`debit_note:reverse`, restores the adjusted document's residual by the
  stored `documentAdjustment`), payment void (refused while bank-matched) and
  `POST /customer-deposits/:id/applications/:paymentId/reverse`. Each needs a reason and its permission, passes the
  action's approval gate when the tenant configures one and the opt-in `document_reversal` segregation-of-duties pair,
  and writes one `DocumentReversal` row (V520, unique per document: original and reversal entries, released
  allocations, who / when / why) plus an audit row; a replay returns the first result. Invoices and bills with
  payments, write-offs, posted notes or settled claims are refused with the list of what to undo first.
- **Generic reversal allowlist (finance readiness audit A2, owner decision 2026-11-23).** The 2026-11-17 decision left
  every non-sub-ledger source reversible through `POST /journal-entries/:id/reverse`, so a period close, a VAT
  settlement, cash-session, treasury, fixed-asset, payroll, stock or costing entry could be reversed behind the back of
  the records it belongs to (audit P1-2). Now the generic route — and the `journal_entry` workflow's `reverse`
  transition, which applies the same guard (`SubledgerSources.assertGenericReversible`: FX-1, allowlist,
  `journal_entry:control_adjust`) — accepts only manual entries (no source type; control-account adjustments included)
  and the sources in `GENERIC_REVERSAL_SOURCE_TYPES` (`packages/shared/src/accounting/journal-reversal.ts`, served to the
  API as `contracts/journal-reversal.json` by `tools/contracts2java/accounting.mjs`): `recurring_entry`. Everything else
  is refused with a 400 that names the action reversing it — its own route where the process has one (period reopen,
  VAT settlement undo (finance audit A3), payroll-run reversal, bank unmatch, allocation-run / costing-run / stock-document / production / landed-cost / fleet /
  quarry / project reversals, acquisition removal, impairment reversal, FX revaluation re-run), otherwise an adjusting
  manual journal entry. Unknown and future sources are refused by default; a `reversal` entry is judged by its original.
  The journal-entry detail's additive `sourceDocument` block now covers every refused source (`id` may be null when the
  entry names its document by number only), and the web shows Reverse only for manual and recurring entries.
- **R8.** Posting a draft re-runs the full line validation on its stored lines.

**Sub-ledgers**

- **R11 (owner decision 2026-11-17, V515, V519).** A settled supplier claim posts its own supplier credit
  (`supplier_claim:<id>`, Dr AP partner-tagged) and reduces the bill's residual, with a settlement classification:
  `price_variance` (Cr PPV on stock lines, the expense account on others, + input VAT), `expense_correction` (Cr the
  non-stock lines' expense accounts + VAT), `vat_adjustment` (Cr input VAT only, capped at the bill's unreversed VAT) or
  `stock_adjustment` (quantity lines verified by a second user; the goods leave stock through the return-to-supplier
  stock movement, Cr the stock account at issued cost, difference to PPV; Dr GRNI instead of AP for unbilled ad-hoc
  receipts; an agreed amount above the verified goods' receipt cost is credited to PPV as a price concession, so the
  whole agreed amount is credited). A claim without verified quantities never credits stock or GRNI. The bill's
  residual is lowered in the bill's own currency. No debit note is created; claims return
  `journalEntryId`. Settling against a draft or cancelled bill is refused. Legacy settlements:
  `docs/runbooks/supplier-claims-legacy-settlement.md`.
- **R12 (owner decision 2026-11-17).** A payroll run with a deduction that maps to no liability / receivable account is
  refused (400 listing the components); nothing falls back to salary expense, and a manual one-off deduction names its
  credit account when it is queued. Payroll keeps full BigDecimal precision
  internally and rounds each line once, to the currency's minor unit, when the run is calculated; gross, deductions and
  net are sums of the rounded lines, and payslips, bank files and the journal read the same stored values
  (`docs/spec/hr.md` Deviation 4).
- **R13.** Inclusive / exclusive is decided per tax, and inclusive compound taxes are backed out in compounding order.
- **R14.** Units of production depreciates by recorded usage (`/fixed-assets/:assetId/depreciation/usage`,
  `Asset.totalUnits`, V517) and never falls back to straight line; declining balance uses `AssetCategory
  .decliningFactor` (default 2.0). Each asset's register change and journal entry commit together.
- **R15.** FA-to-GL reconciliation compares register cost + revaluation and accumulated depreciation + impairment
  with the accounts fixed-asset postings use only (no CIP or intangibles).

**Treasury, FX and reporting**

- **R4.** Consolidation average rates read the parent's own then global rates only, time-weighted over the period.
- **R5.** Bank reconciliation also matches unreconciled GL lines on the bank account (`matchedJournalLineId`, V516),
  and a `post_entry` rule matches an existing payment or GL line instead of posting a duplicate.
- **R9.** Bank matching compares payments in the bank account's currency; the statement uses one org-local cut-off.
- **R10.** The direct cash-flow statement spreads cash only over opposite-side lines and reports revaluation in a new
  `effectOfExchangeRateChanges` field (IAS 7). Payments, treasury transfers and cash deposits / withdrawals honour an
  explicitly stated rate of 1 (`CurrencyService.resolveStated`; internal callers pass no rate); stored documents still
  treat 1 as "not stated" (`exchangeRate` column default).

## Accounting and costing review deviations (2026-11-17)

Owner-approved 2026-11-17 ("code & develop the above fixes & enhancements"). Audit and outcome per finding:
[`docs/audits/2026-11-17-accounting-costing-review.md`](../audits/2026-11-17-accounting-costing-review.md). The costing
items are in [costing](costing.md#review-2026-11-17--accounting-and-costing-fixes); the purchasing and bill items in
[procurement](procurement.md#deviations) and [invoicing](invoicing.md#deviations); the POS abandon route in
[pos](pos.md#deviations).

| # | Where | Before (Nest / earlier Spring) | Now |
|---|---|---|---|
| ACR-1 | `POST /fiscal-periods/:id/reopen` | took the latest `period_close` entry by date with no status filter, so a second reopen could pick the already-reversed one | the period's own posted closing entry (`sourceId`); the date window is a fallback for old entries |
| ACR-17 | period close (gate and checklist) | every pending stock document of the organisation blocked the close | only those raised up to the period end. A failed POS stock-posting job can be abandoned (`POST /pos/posting-monitor/jobs/:id/abandon`, see pos), so it no longer blocks the close for ever |

## Finance readiness audit A3: the close process (owner-approved 2026-11-23 with the audit plan)

Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md` (findings P2-1, P2-3, P2-4, P2-13 and the lock
race). Tests: `CloseProcessIT`.

- **A period with no profit and loss to close is closed (P2-1, owner-approved deviation).** Nest refused "Nothing to
  close for '…': no posted revenue or expense in this period". When every P&L account nets to zero over the period (no
  postings, balance-sheet movements only, or everything reversed), `POST /fiscal-periods/:id/close` now closes it
  without a closing entry and answers `{ "journalEntryId": null, "netIncome": "0" }`. The audit row and the
  `fiscal_period.closed` event carry `closingEntryId: null`. Reopen works as for any closed period.
- **Break-even is closed account against account (P2-1).** When revenue equals expenses but the accounts carry
  balances, the closing entry zeroes them against each other with no Retained Earnings line: a zero line is refused
  by the engine, so the close used to fail. The `retained_earnings` mapping is only needed when net income is not zero.
- **The year close only waits for periods with profit and loss (P2-1).** The year checklist item `periods_closed` is
  now "Every period with profit and loss closed": it counts open periods where some P&L account does not net to zero.
  `POST /fiscal-years/:id/close` closes the other open periods itself: empty ones as before (`emptyPeriodsClosed`),
  and ones with postings but no profit and loss through the period close, with all its checks
  (`zeroProfitAndLossPeriodsClosed`, new in the response and the audit row).
- **Ledger totals never drop an account (P2-3).** The account metadata cache (`AccountResolverService`, 30 s per
  instance) is reloaded when an id is missing: an account created on another API instance inside the cache window was
  left out of a closing entry. The period close, the year close and its snapshot, the trial balance, P&L, balance
  sheet, cash flow and the report snapshots read accounts through `ledgerMeta`, which also reads accounts deleted after
  they were posted to (a cash account removed under Cash flow keeps its balance on the balance sheet) and fails the
  request when a ledger line names no account of the organization, instead of skipping it.
- **A VAT settlement can be undone (P2-4).** `POST /tax-settlements/:id/reverse` (idempotent; `tax:settle` like the
  settlement itself, finance audit A4 below) undoes the latest settlement in force:
  - it reverses the settlement's offset entry, dated as any reversal: the original date while its fiscal period is
    open, else today (settling that VAT period again then needs the fiscal period reopened);
  - it marks the row reversed (`reversedAt`, `reversedBy`, `reversalJournalEntryId`, migration V651) and answers the
    row; the row stays in `GET /tax-settlements` as the record of what was filed;
  - the VAT lock and `settledThrough` ignore reversed settlements, so the period can be corrected and settled again
    (the one-settlement-per-period-end index now applies to settlements in force only);
  - an older settlement answers 400 "Only the latest VAT settlement can be reversed: VAT is settled through
    <date>; reverse that settlement first"; a reversed one 400 "This VAT settlement is already reversed";
  - a settlement entry already reversed through the generic journal reversal (possible before finance audit A2) is
    not reversed twice: the existing reversal is recorded.
  - The VAT measure of a period leaves out reversals of settlement entries, as it leaves out the settlements: the
    reversal used to count as output and input VAT and doubled the offset of the next settlement.
  - Web: the period-end page's VAT card has "Undo latest settlement".
- **Late POS cost of sales holds the close of the sale's period (P2-13).** The close and its checklist count an
  unposted stock-posting job in the period of its sale (the invoice's issue date, else the order's time: the date the
  job posts stock and COGS at), and an open sale-line inventory exception in the period of its invoice. An offline
  sale of the 31st synced on the 2nd used to queue its job in the next month, so the month closed and the COGS posted
  in the next period. A job or exception raised inside the period still counts as before.
- **Locking waits for a concurrent reopen.** `POST /fiscal-periods/:id/lock` takes the period row lock before it reads
  the status, as close and reopen do. It used to read without a lock, so a reopen committing in between was
  overwritten and the reopened period ended up locked.

## Finance readiness audit A4: permissions and the database role (owner-approved 2026-11-23 and 2026-11-24)

Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md` (findings P2-9, P2-10, part of P2-11; release
gate G3). Tests: `GlControlPermissionsIT`, `DatabaseRoleValidatorIT`, `AuthorizationMatrixIT`.

- **The dashboard figures need `report:accounting` (P2-9, owner-approved deviation).** Nest answered
  `GET /reports/dashboard-kpi` and `GET /reports/dashboard-activity` to any signed-in user: the cash position, revenue
  and net income of the month, the receivables ageing, and the latest invoices, payments and journal entries with
  partner names reached cashiers and waiters. Both now answer 403 "Missing required permission(s): report:accounting"
  without it. The web home page does not call them without the permission and shows the POS and inventory cards only.
- **VAT settlement has its own permission, `tax:settle` (P2-10, owner decision 4).** `POST /tax-settlements` posts the
  offset entry and locks the period's tax postings in one step, and `POST /tax-settlements/:id/reverse` undoes the
  latest settlement. Both needed only `journal_entry:create`, the permission of the maker of a draft entry. Migration
  V652 grants `tax:settle` to `Administrator` and to every role holding `journal_entry:post`; a role that drafts entries
  without posting them can no longer settle VAT (owner-confirmed 2026-11-24). The web shows "Settle and lock" and "Undo
  latest settlement" only with `tax:settle`.
- **Rebuilding the report snapshots also needs `fiscal_period:update` (owner-approved deviation 2026-11-24).** Nest
  asked only `report:accounting`, the read permission of the reports, for `POST /reports/accounting/rebuild-snapshots`,
  a write over the whole ledger. It now needs both; the balance sheet's "Rebuild Snapshots" button shows only with both.
- **The production API refuses a database role that row-level security does not apply to (P2-11).** Under the `prod`
  profile, start-up stops with "Refusing to start: DB_USER '…' …" when the API's role (`DB_USER`) is a superuser, has
  `BYPASSRLS`, or owns (or is a member of the role that owns) a table with row-level security: Postgres does not apply
  the tenant policies to such a role, so the database backstop behind the `organizationId` filters is off. That is the
  case when only `DB_USER` is set and Flyway and the API share the owner role. Run the migrations as the owner
  (`FLYWAY_USER`) and the API as a role that owns nothing (`docs/DATABASE.md` section 6). `APP_DB_ROLE_CHECK=warn`
  logs the findings and starts anyway, for an emergency only.
- **Permission tests.** `AuthorizationMatrixIT` adds the wrong-permission matrix: every write route that declares
  permissions answers 403 to a user holding every permission of the catalogue except the route's own.
  `GlControlPermissionsIT` fixes the permissions of 23 general-ledger controls (journals, period and year end, VAT,
  snapshots, dashboard, treasury, FX, allocations, opening balances) in a table, so weakening one shows in review.

## Finance readiness audit A5: receivables and payables tie-out (owner-approved 2026-11-23 with the audit plan)

Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md` (finding P2-5). Tests: `ArApTieOutIT`.

- **One measure for the tie-out (P2-5, deviation).** Nest's tie-out (`tieout.service.ts`: the nightly snapshot behind
  `GET /reports/accounting/tieout`) compares the one mapped `accounts_receivable` / `accounts_payable` account with the
  residuals of sales invoices, POS invoices and vendor bills, each summed in its own currency. A foreign-currency
  document counted at face value against a base-currency ledger, credit and debit notes and unapplied payments were left
  out, and differences between partners that cancel out did not show. The snapshot now uses the measure of the
  `ar.reconciliation` / `ap.reconciliation` reports (`SubledgerTieOut`): open items in base currency at their posting
  rate, less payments not yet applied, against every receivable / payable account, per partner. A side is balanced when
  its totals agree and no partner differs (tolerance 0.01). The variance keeps its sign (GL − sub-ledger) and the
  response its fields; `arDetails` / `apDetails` keep `glBalance` and `subLedgerBalance` and add `asOf`, `basis`,
  `partnersDiffering` and up to 50 `partners`, largest difference first. A snapshot no longer needs the AR / AP account
  mappings.
- **Open items at their posting rate.** A foreign-currency document created through the API stores rate 1, meaning
  "not stated" (FX-1), and posts at the rate table's rate. The reports measured its residual at the stored 1. They now
  use the rate its journal entry posted at (the entry's rate snapshot, else base ÷ amount of its lines), as payments
  already do (`DocumentFxRates`); a base-currency document is measured at 1. An open item's `currency` is now its code,
  empty for the base currency: the reports looked the currency up by id, but documents store the code, so it was always
  empty.
- **Unapplied payments on their own side.** A payment counts as unapplied for customers only when its entry posted the
  partner's leg to a receivable account, and for suppliers only to a payable account, the rule payment allocation
  already applies (FX-2). A customer's credit-note refund (outbound, against the receivable) counted as an unapplied
  supplier payment in the AP reconciliation, ageing and tie-out.
- **Integrity check I8, `ar_ap_tieout`.** `GET /reports/accounting/integrity` lists each partner that differs today
  (side, partner, sub-ledger, GL, difference = sub-ledger − GL, as the reconciliation reports show it), plus a total row
  when the totals differ though no single partner does. The nightly ledger monitor opens a finding and alerts on it.
- **Close checklist.** An advisory item `ar_ap_tieout` counts the partners that differ at the period's last day. It is
  measured in its own read-only transaction: a failure to compute it shows on the item and leaves the rest of the
  checklist alone.

## Finance readiness audit A6: posting-key reuse (owner-approved 2026-11-23 with the audit plan)

Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md` (finding P2-12). Tests: `PostingKeyReuseIT`.

- **A replay is compared with what it replays.** `PostingService` returns the posted entry of a posting key it has
  already seen (ACC-3), whatever lines the second request carries. A caller reusing a key for a different posting got
  the first entry back and the ledger missed the second. On every replay `PostingKeyReplayGuard` now compares the
  request with the stored entry: net base amount per account and partner, the request valued at the stored entry's own
  rate (its rate snapshot, else base ÷ amount of its lines), tolerance 0.01 per pair; another currency is a difference
  too. A true retry is unchanged.
- **Warn first, refuse later (setting).** Organisation setting `accounting.postingKeyReuse`: `warn` (default) returns
  the stored entry as before, logs a WARN and records a `PostingKeyConflict` row (V653, tenant RLS: key, entry, source,
  up to 50 differing pairs); `refuse` answers 409 `Posting key <key> was already used by journal entry <number> with
  different lines`. The plan switches the default to `refuse` after one release without conflicts.
- **Integrity check I13, `posting_key_reuse`.** `GET /reports/accounting/integrity` lists the unresolved conflicts; the
  nightly ledger monitor opens a finding and alerts on them. A conflict is closed by whoever reviewed it, in SQL (there
  is no route yet): `UPDATE "PostingKeyConflict" SET "resolvedAt" = now(), "resolvedBy" = '<user id>', resolution =
  '<what was done>' WHERE id = '<conflict id>';`. Nothing is reposted automatically: the missing posting is entered
  again through its own route.
- **Gratuity accrual: one key per run.** `POST /hr/separations/gratuity/accrue` posted under `hr_gratuity:<as-of date>`.
  A second run on the same date (it accrues only employees with no provision row for that date, such as a hire added
  since) replayed the first entry: its provision rows were written but the ledger kept only the first run. The key now
  also names the employees of the run (`hr_gratuity:<date>:<hash>`), so each run posts its own entry.

## Finance readiness audit gate G1: integrity checks I10 and I12 (owner-approved 2026-11-23 with the audit plan)

Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md` (release gate G1, invariants I10 and I12). Tests:
`AssetAndDrawerIntegrityIT`.

- **I10 `fixed_assets`.** The fixed-asset register against its accounts, with the measure of the fixed asset
  reconciliation report (`fa.reconciliation`, through the `FixedAssetTieOut` port): the cost with revaluations of the
  assets held against the fixed-asset cost accounts, and posted depreciation plus net impairment against the
  accumulated depreciation and impairment accounts, as of today (organisation time), tolerance 0.01 per line. One row
  per line that differs: register, GL, difference = register − GL, as the report shows it. The audit's tolerance is
  per asset category; the register is compared with its accounts in total, as the report does, because categories
  share accounts. Which assets count on a date, and the granite quarry demo seed's plant: fix step B0 below.
- **I12 `cash_drawers`.** Each closed cash session: its own journals moved its drawer account by its counted cash less
  its opening float, tolerance 0.01. Its own journals are the ones the session reconciliation already ties to it: the
  entries of its payments (not cancelled), of its drawer movements without a payment (the movement's entry, else its
  `cash_movement` entry) and its over / short entry. An entry reversed later still counts; the mirror belongs to the
  shift that recorded the void. The opening-float entry and banking after the close are outside the shift. One row per
  session that differs, has no drawer account or has no count (every close stores one; only direct SQL leaves it
  empty).
- Both run in `GET /reports/accounting/integrity` and the nightly ledger monitor (finding and alert).

## Finance readiness audit B0: the asset register (owner-approved 2026-11-24)

The owner asked on 2026-11-24 to fix the issues the audit found and to register the granite quarry demo company's
plant. Tests: `FixedAssetReconciliationIT` (`capitalisedBeforeInService`), `GraniteQuarryDemoSeedIT` (I10 ties on a
fresh seed).

- **An asset counts from the day it is on the books.** In `fa.register` and `fa.reconciliation`, and so in I10, an
  asset capitalised from a project counts from its first project capitalisation date, the day the capitalisation posts
  it to the cost account. Any other asset counts from its purchase date. Before B0 a capitalised asset counted from its
  in-service date, which the capitalisation also stores as its purchase date. A capitalisation dated before the
  in-service date therefore showed its whole cost as a difference until that date.
- **The granite quarry demo seed registers its plant.** `GraniteQuarryDemoSeed` posts the plant as an opening balance
  and its first month of depreciation as a journal. It now also adds the category "Plant and machinery", the crusher
  plant (`AST-GQ-CRUSHER`) and the block machine (`AST-GQ-BLOCK`). These are straight line over 240 months, with the
  month's depreciation recorded as posted by the seed's month-end depreciation journal. They are register rows only:
  an acquisition or a depreciation run would post the plant to the GL a second time.
- **A company seeded before B0** gets the same rows from `docs/audits/2026-11-24-register-gqdemo-plant.sql`. It runs
  as a dry run by default and needs `-v apply=1` to commit. It writes an `AuditLog` row per row and posts no journal
  entry. It stops and changes nothing unless all of these hold:
  - both seed journals are posted in the same month;
  - the opening journal debits the fixed-asset account by the plant's cost;
  - the depreciation journal credits accumulated depreciation by the month's charge;
  - no `AST-GQ-*` asset exists yet;
  - afterwards, the register ties to those accounts.

  After applying it, run the integrity check.

## Finance readiness audit B1: period coverage (owner-approved 2026-11-24)

Audit finding P2-2: periods were optional, nothing could set the books lock date, postings in gaps or years ahead
went through silently, and nothing warned when next year had no periods. The owner approved Wave B on 2026-11-24.
Everything below is new; Nest has none of it. Tests: `PeriodControlsIT`, `FiscalPeriodCoveragePlanTest`.

- **Period controls, `GET` and `PUT /fiscal-periods/controls`.** GET needs `fiscal_period:read` and PUT needs
  `fiscal_period:update`. PUT replaces the whole set:
  - `booksLockDate`: nothing dated on or before it posts, whatever the period's status. It is a date: it locks its
    whole day, stored as `23:59:59.999` org-local wall clock, like a period end (A1). It must be before today, and no
    draft journal entry may be dated on or before it. Moving it earlier or removing it reopens posted history, so it
    also needs `fiscal_period:reopen` (403 "Missing required permission(s): fiscal_period:reopen").
  - `requireFiscalPeriod` (off by default): a posting on a day no open period covers is refused. Turning it on needs an
    open period covering today.
  - `autoCreatePeriods` (setting `accounting.autoCreatePeriods`, on by default): see the next point.
  - `futurePostingLimitDays` (setting `accounting.futurePostingLimitDays`, 0–36500, default 366 since Wave D, D5;
    3650 before): see the last point.

  The response adds `today`, `periodsThrough` (end of the last period), `openPeriodCoversToday` and
  `autoCreateLeadDays`. Each change is audited: the lock date and the switch on `Organization`, the settings by the
  settings service. The fiscal periods page shows them as a "Period controls" card.
- **Next year's periods are created ahead.** A nightly job (03:25 UTC, `FiscalPeriodCoverageJob`) checks every
  organization that has fiscal periods. When the last period ends within 60 days, it creates the next fiscal year with
  its periods through `FiscalYearService.create`:
  - after a period of a fiscal year: a year from the next day, with that year's periodicity;
  - after a period of no fiscal year (onboarding and the seed create one yearly period): the fiscal year that holds
    the next day (`accounting.fiscalYearStartMonth`), with the periodicity of that period's length.

  It sends an in-app notice when it creates a year. With the setting off, or when the year cannot be created (for
  example a year already exists there without periods), it raises an alert instead, at most once a week. An
  organization without periods is left alone.
- **A posting far in the future is refused.** "Posting date D is more than N days after today (T); check the date".
  The check sits in `FiscalPeriodControl`, so it covers every posting, reversal and draft. The default was ten years:
  it caught a mistyped decade (2062 for 2026) but not a mistyped year (2027 for 2026). Since Wave D (D5, owner
  decision S4) the default is 366 days; a company that posts further ahead raises its own limit. The test suite
  deliberately posts payroll several years ahead, so its shared company DEMO is given 3650 explicitly
  (`ApiTestSupport`).
- **Postings outside every period** are already reported nightly: integrity check I5 (`uncovered_day`, A0).

## Finance readiness audit B2: reversing an opening-balance batch (owner-approved 2026-11-24)

Audit finding P2-6: an opening-balance batch could not be undone. The generic journal reversal refuses it (A2), because a
bare GL reversal would leave the customer and supplier open items behind, and it had no route of its own.

- `POST /opening-balances/{batchId}/reverse`, body `{ reason, date? }`. It needs both `opening_balance:post` and
  `journal_entry:reverse`, because it undoes posted history. An `Idempotency-Key` is required.
- All or nothing, in one transaction:
  1. Each customer invoice of the batch is cancelled, and each supplier bill voided, through its own workflow: the
     approval gate, separation of duties and the refusal while anything is settled against it all apply, with the
     batch's reason.
  2. The batch's GL entry is reversed by the posting engine on `date`, else on the original date. A closed period or
     the books lock date refuses it; pass a later `date` then.
  3. One audit row (`OpeningBalanceBatch`, `cancel`) lists what was reversed.
- Documents already cancelled one by one are skipped. A batch with nothing left is refused: "Opening-balance batch X is
  already reversed". An unknown batch is a 404.
- The generic route still refuses the batch's entry, and its message now names this route.
- Web: the opening balances page lists the batches with a "Reverse batch" action (asks for the reason).

No Nest counterpart.
## Finance readiness audit B4: database and deployment hardening (owner-approved 2026-11-24)

Audit finding P2-11 and the database items of the P3 list.

- **Guard functions (V655 and `afterMigrate`):** every trigger function in `public`, plus `evidence_purge_enabled` and
  `evidence_row_changed`, runs with `search_path = public, pg_temp`. They name tables unqualified, so before this a
  temporary table could shadow `"JournalEntry"` and blind a guard. `afterMigrate` repeats the pin, so trigger functions
  added later are covered too.
  - Deviation from the plan: they are not made `SECURITY DEFINER`. Pinning the path closes the hole, and the guards keep
    running as the caller, under its row-level security.
- **Constraints (V655):**
  - The V499/V320 CHECKs (`JournalLine_amounts_non_negative`, `JournalLine_one_side`, `CurrencyRate_rate_positive`) are
    validated.
  - New: `JournalLine_exchangeRate_positive`, a unique `reversalOfId` (an entry is reversed at most once), and foreign
    keys on `reversalOfId` and `reversedEntryId`.
  - Each is validated only when existing rows pass. Otherwise it stays `NOT VALID` (still enforced on new rows) with a
    WARNING, so an old database cannot block startup. The live database passed every check read-only on 2026-11-24.
- **Bank statement duplicates (V656):**
  - Every statement line carries `dedupeKey`, unique per bank account, and the import inserts with
    `ON CONFLICT DO NOTHING` (counted as `skipped`).
  - The key is the bank reference, else the UTC day, amount, description hash and the line's occurrence among identical
    lines of the same file.
  - Re-importing a statement, an overlapping statement, or two imports racing no longer duplicate lines; two identical
    charges in one statement both stay.
  - Limit: a second statement holding a genuinely new line identical to one already imported (same day, amount and
    description, no reference) is skipped; the response counts it.
  - Before, only lines with a reference were checked, and with a racy count.
- **Separate migration step and backup role** (`docs/OPERATIONS.md` 4b):
  - `java -jar app.jar --migrate-only` migrates as the owner and exits.
  - The API runs with `SPRING_FLYWAY_ENABLED=false` and without the owner's login.
  - `pg_dump` uses a backup role (`pg_read_all_data`, `BYPASSRLS`, `CREATEDB`).
  - `docker-compose.prod.yml` gains a one-shot `migrate` service. It also stops giving the API role the owner's password.

## Finance readiness audit B5: fixes for issues found during the audit (owner-approved 2026-11-24)

The owner asked on 2026-11-24 to fix the issues the audit found. Each fix below is a deviation from Nest.

- **A cash or bank account with history is kept.** `DELETE /accounts/cash-flow/:id` first refuses an account in
  active use by a register, payment method or open shift, as Nest does. Since B5 it then makes the checks of
  `DELETE /accounts/:id`, with the same messages. It refuses:
  - a protected or system account;
  - an account with child accounts;
  - an account with journal lines ("Account has journal entries and cannot be deleted. Deprecate it instead so
    history is preserved.");
  - an account in an account mapping.

  Nest soft-deletes such an account, which drops its balance from every report that skips deleted accounts.
  Test: `CashAccountDeleteIT`.
- **A foreign payable is relieved at the bill's posting rate.** Two routes relieve a foreign bill at its carrying
  rate, the rate it posted at (`DocumentFxRates.documentRate`):
  - a bill write-off, `POST /vendor-bills/:id/write-off`;
  - a supplier claim settled against a bill, `POST /procurement/claims/:id/settle`.

  A bill that stores the default rate 1 ("not stated", FX-1) posted at the rate table's rate. Passing that stored 1 on
  made the relief post at the table rate of the day. Once the rate had moved, the payable's base did not clear, and the
  AP tie-out (I8) showed the difference. Nest has the same flaw. Tests: the B5 tests in `ArApTieOutIT`.
- **Discarding a draft journal entry** (`DELETE /journal-entries/:id`, still `journal_entry:create`):
  - only the draft's author, or a user who also holds `journal_entry:post` (the checker), may discard it. Anyone
    else gets a 403: "Only the author of draft X, or a user who can post journal entries, may discard it";
  - each discard writes an audit row (`JournalEntry`, `delete`) with the entry number, description, date, author and
    total.

  Nest lets any holder of `journal_entry:create` discard anyone's draft, without a trace.
- **A reversal is not dated before its original.** A reversal date chosen by the caller that falls on an earlier day
  than the entry it reverses is refused: "A reversal cannot be dated before the entry it reverses (X is dated D)". The
  same day or later is accepted. The default date (the original's, or today when that is closed) is unchanged.
- **The balance sheet without `asOf`** answers 400 (see Deviation 3).
- **Idempotency keys** (kernel, all keyed routes):
  - A request refused while its arguments were read, bound or validated (before the handler ran) releases its key.
    Before, the key stayed `pending`, and a corrected retry with the same key answered 409 or `OPERATION_PENDING`
    forever. The web client rotates keys on 4xx, so mainly other clients (Android, scripts) were affected.
  - A multipart request (`POST /bank-reconciliation/import-file`) is fingerprinted by its form fields and each
    file's SHA-256. Before, the file was left out, so reusing a key with another file replayed the first file's
    result.
  - Not changed: keys stay unique per organization, not per user. They are client-generated UUIDs; a collision
    between two users of one organization is not a practical risk.

  The audit's "FX snapshot on reversals" item needed no change: a reversal line copies the original line's currency
  and exchange rate.
- **A shift's cash posts on its business date.**
  - Affected: cash pay-ins and pay-outs, cash adjustments, bank deposits made during a shift, and the over/short
    variance at close.
  - Each posts at the time it happens while the shift's business date is today. For an earlier business date (a
    shift closed after midnight) it posts at the last moment of that day, or now when that day no longer accepts
    postings (closed period, books locked).
  - Before, they always posted now, so a late close moved the shift's cash into the next day, or the next period.
  - Banking a closed shift's drawer later (`banking after close`) still posts on the day the cash reaches the bank.
- **A locked bank reconciliation freezes the bank account's ledger** through its statement day, as it already froze
  the statement lines.
  - Any posting to that account dated on or before the day is refused: "Bank account X is reconciled through D;
    nothing can be posted to it on D'. Date it after D."
  - This covers every path into the books (post, draft, post a draft, reversal).
  - A reversal without a date whose original falls in the reconciled range is dated today, as for settled VAT.
  - FX revaluations are exempt: they move only the base-currency value of a foreign bank account, not the balance the
    bank statement shows.
- **Close checklist reminders** (`GET /fiscal-periods/:id/close-checklist`). Five new advisory items, none blocking:
  - `vat_settled`: tax was posted in the period, and no unreversed VAT settlement reaches the period end;
  - `depreciation_posted`: depreciable assets whose depreciation through the period end is not posted (ADR-S103:
    it counted only computed but unposted rows, so a month never run passed);
  - `payroll_posted`: payroll runs whose pay period ends in the period and are not posted to the GL (reversed runs
    excluded);
  - `recurring_failed`: failed recurring journal runs dated in the period;
  - `deferrals_released`: deferral releases due by the period end that are still planned.

  The AR/AP tie-out item already exists (A5).
- **First use of a system account** (`ensureByCode`): two requests creating the same missing account at once both
  inserted it, and the second failed on the unique code (a 500). Creation is now serialised per organization and code,
  under a transaction advisory lock taken only when the account is missing, and the lookup runs again under the lock.
- **Expense form currency:** the amount label shows the organization's currency instead of a hard-coded "UGX".
- **Supplier debit note lines** go into the posting engine as exact decimals. Before, they went through a JavaScript-style double, which loses cents above about 10^13. The other posting callers already pass decimal strings.
- **Recurring drafts through the engine:**
  - `PostingService.stageDraft` now keeps a draft's posting key (`recurring:<template>:<date>`) and its maker.
  - Staging the same key again returns the existing entry.
  - Before, the recurring service patched both onto the draft afterwards with raw SQL.
- **Bank rules after an import:** a line a rule could not auto-post is now logged at WARN, with the count, the line
  and the reason. Before, it was logged only at DEBUG, so nobody saw it. The line stays unmatched, as before.

## Extensions beyond Nest (ADR-S005)

These are additive routes the owner asked for. Nest has no counterpart.
- `/budgets` (CRUD, `PUT /:id/lines`, `POST /:id/approve`, `POST /:id/reopen`, `GET /:id/vs-actual`), with
  permissions `budget:*`. Tables are `Budget` and `BudgetLine` (V8). Lines can be edited only while the budget is
  draft, and approving it locks them. Actuals are posted GL lines in each account's natural sign, filtered by the
  budget's branch or cost centre.
- `GET /reports/accounting/consolidated?from&to&statement=pl|tb` (`report:accounting`) shows each branch side by
  side, plus the consolidated total. Lines are attributed by their line `branchId`; lines without one fall into
  `unassigned`.

## Status

P2: 110/110 routes. Tests: `AccountingIT` (seed, accounts, journal entries + maker-checker, period
close/reopen/lock, journals/cost centers/currencies/mappings, authorization matrix, tenant isolation),
`TreasuryIT` (idempotent money operations, registers, full cash-session simulation against the GL),
`ReportingIT` (statements, detailed report, snapshots + tie-out, POS → GL reconciliation, inventory
valuation/tie-out, CSV/PDF exports, dashboard, FX revaluation, journal_entry workflow), `TreasurySpecsIT`
(ports of `pos-payment-method`, `cash-session` guards and the remaining `period-close`/`posting` cases),
`AccountingUnitTest` + `AccountingSpecsTest` (ports of `posting.math`, `money-activity.taxonomy`,
`org-dates`, `coa-template`, `accounting-invariant`, `pos-gl-reconciliation`, `session-reconciliation`,
`currency` specs). The listed `test/business-simulation/*` and `test/integration/*` specs drive POS,
inventory and stock-posting flows and are ported with P3–P5. Parity scenarios are written
(`accounting-ledger`, `accounting-treasury`, `accounting-reports`) but have not been run against Nest.

## ADR-S007 extensions — cost-centre accounting (roadmap 1.8)

- `CostCenter`: `parentId`, `branchId`, `category`, `description`, `managerUserId`, `validFrom`, `validTo`;
  tenancy + soft-delete filters added (**deviation / fix**: the Nest-port list was not tenant-filtered).
- Posting engine applies, per entry: split rules (`dimensions.costAllocationRuleId`), defaults (partner → branch →
  user) on revenue / expense lines, account rules (`required` / `forbidden`), validity on the posting date.
- Manual journal lines accept `branchId`, `costCenterId`, `dimensions` (additive DTO fields).
- `ensureByCode` sets `isActive` / `isPostable` explicitly on the created account (fix).

| Method | Path | Permission |
|---|---|---|
| GET | `/cost-centers/tree` | `cost_center:read` |
| GET/POST, DELETE | `/cost-centers/defaults`, `/defaults/{id}` | `cost_center:read` / `update` |
| GET, PUT | `/cost-centers/account-rules`, `/account-rules/{accountId}` | `cost_center:read` / `update` |
| GET | `/cost-centers/allocation-rules`, `/{id}`, `/{id}/preview?periodFrom&periodTo` | `cost_center:read` |
| POST/PATCH/DELETE | `/cost-centers/allocation-rules`, `/{id}` | `cost_center:allocate` |
| POST | `/cost-centers/allocation-rules/{id}/run` (Idempotency-Key) | `cost_center:allocate` |
| GET, POST | `/cost-centers/allocation-runs`, `/allocation-runs/{id}/reverse` | `cost_center:read` / `allocate` |
| GET | `/cost-centers/reports/profit-and-loss?from&to[&costCenterId]`, `/reports/matrix?from&to` | `cost_center:read` |

Tests: `CostCenterAccountingIT`. Web: Cost Centers (hierarchy fields), Cost Centre Accounting (P&L, matrix,
hierarchy, allocation rules / runs, defaults & account rules).

## Phase 4 bank reconciliation

FIN-1: `GET /bank-reconciliation/{lines,runs,summary}`, `GET /bank-reconciliation/lines/{id}/candidates` (`bank_account:read`), `POST /bank-reconciliation/lines/{id}/{match,exclude}` (`bank_account:update`). `POST /bank-reconciliation/match` takes an optional `signed` flag; without it the behaviour is unchanged.
`bankAccountId` on these routes is the GL account id. Screen `/bank-reconciliation`. Tests: `BankReconciliationIT` (9), `Acc0BankReconciliationIT` (4),
`BankLedgerMatchIT` (3); they pass (checked 2026-12-15, Wave D) and run in CI on every push.

## Phase 4 period-close checklist

FIN-3: `GET /fiscal-periods/{id}/close-checklist` (`fiscal_period:read`), `PUT /fiscal-periods/{id}/close-checklist/{key}` (`fiscal_period:update`), table `PeriodCloseSignOff` (V72). The checklist does not gate `close`.
Screen `/fiscal-periods/:id/checklist`. Tests: `PeriodCloseChecklistIT` (7), `FinancialStatementsIT` (3),
`core/TaxesIT` (2); they pass (checked 2026-12-15, Wave D) and run in CI on every push. Since Wave A3 an open
ledger-check finding blocks the close; since Wave D6 the sign-off has its own permission (see D6).

## INT-3 bank statement files (Phase 4)

`POST /bank-reconciliation/import-file` (multipart `file`; `bankAccountId, currencyCode, format` = auto, csv, mt940, camt053;
`dryRun`; `bank_account:update`) parses with `BankStatementParser` and imports through the unchanged
`BankReconciliationService.importStatement`. CSV: header row found in the first 30 rows, comma, semicolon or tab, one amount
column or debit + credit columns, day-first dates, thousands in either style. MT940: `:61:` + `:86:`, reversals flipped.
camt.053: `Ntry` elements, DTDs refused. A line without a bank reference gets a stable hash reference (date, amount, text,
occurrence in the file), so a repeat import skips it and two identical charges stay. Screen: `/accounts/bank-import`.
Tests: `BankStatementParserTest` (5), `documents/LabelsAndBankFilesIT` (4); they pass (checked 2026-12-15, Wave D) and
run in CI on every push.

## Branch performance (BR-2)

Status: built; tests pass (checked 2026-12-15, Wave D). `GET /reports/branches/comparison` (`report:accounting`, `BranchPerformanceService`):
ledger P&L, sales, open receivables, stock value, deliveries and production per branch plus a total. Screen:
`/reports/branches`. `ReportFilterBar` (`web/src/components/report-filter-bar.tsx`) is the shared filter row. Tests:
`BranchPerformanceIT`, `AccountingExtensionsIT.budgetByBranch`.

## ADR-S073 GL automation

Status: built 2026-11-10 (branch `phase/acc-gl`). Spring-only extensions: Nest has no counterpart. Design:
[ADR-S073](../adr/ADR-S073-recurring-deferrals-bank-rules-impairment.md). Tables (V501–V503):
`RecurringJournalTemplate`, `RecurringJournalRun`, `DeferralSchedule`, `DeferralRelease`, `BankMatchRule`,
`BankStatementMatch`, `AssetImpairment`, plus `BankStatementLine.matchedRuleId` and `BankStatementLine.journalEntryId`.

| Method | Path | Permission |
|---|---|---|
| GET | `/recurring-entries`, `/{id}`, `/{id}/runs` | `recurring_entry:read` |
| POST, PATCH, DELETE | `/recurring-entries`, `/{id}` | `recurring_entry:manage` |
| POST | `/recurring-entries/{id}/pause`, `/{id}/resume` | `recurring_entry:manage` |
| POST | `/recurring-entries/{id}/run {date?}` (Idempotency-Key) | `recurring_entry:manage` |
| GET | `/deferrals`, `/deferrals/{id}`, `/deferrals/report?asOf` | `deferral:read` |
| POST | `/deferrals`, `/deferrals/{id}/cancel` | `deferral:manage` |
| POST | `/deferrals/from-journal-line`, `/deferrals/{id}/release`, `/deferrals/run` (Idempotency-Key) | `deferral:manage` |
| GET | `/bank-reconciliation/rules?bankAccountId`, `/lines/{id}/open-payments`, `/lines/{id}/allocations` | `bank_account:read` |
| POST, PATCH, DELETE | `/bank-reconciliation/rules`, `/rules/{id}` | `bank_account:update` |
| POST | `/bank-reconciliation/rules/apply?bankAccountId`, `/lines/{id}/allocate`, `/payments/{id}/allocate` (Idempotency-Key) | `bank_account:update` |
| GET | `/fixed-assets/{assetId}/impairments` | `fixed_asset:read` |
| POST | `/fixed-assets/{assetId}/impairments`, `/impairments/reversal` (Idempotency-Key) | `fixed_asset:impair` |

**Posting keys:**
- recurring entries: `recurring:<templateId>:<date>`;
- deferral releases: `deferral:<scheduleId>:<periodIndex>`, and `deferral:<scheduleId>:initial` for the reclass;
- bank rules: `bank_rule:<lineId>`;
- impairment: `asset_impairment:<impairmentId>`.

**Jobs:** `GlAutomationJob` runs `accounting-recurring-entries` at 01:30 and `accounting-deferral-releases` at 01:40.
Both are ShedLock-guarded and gated by `app.jobs.enabled`.

**Recurring entries:**
- An occurrence is unique per template and date, so a job that runs twice or a manual re-run replays the existing
  occurrence.
- Draft mode stages a draft whose maker is the template author (maker-checker).
- A closed or locked period refuses the occurrence. The job records it as `failed` and does not advance the schedule.

**Deferrals:**
- Slices are planned when the schedule is created: `monthly` equal slices, or `daily` slices weighted by the days in
  each calendar month. Each is rounded to 2 dp and the last takes the remainder.
- Cancelling releases nothing further.
- The report compares the schedules' remaining balance with each deferral account's GL balance.

**Bank:**
- Rules run after every import (after commit, one transaction per line) and on demand.
- `post_entry` books charges, interest and fees, with optional tax included in the amount.
- `match_payment` is direction-aware (D-B5).
- Allocations support one line to several payments and several lines to one payment, partial on either side. A line
  stays `partial` until its allocations cover it.
- Outstanding book items and unrecorded statement items net the allocations.
- `unmatch` removes allocations and reverses a rule entry.
- Locked statements still freeze their lines.

**Mappings** (optional, created on first use): `asset_impairment_loss`, `accumulated_impairment`, `prepaid_expense`.

**Web:**
- Accounting has two new screens: Recurring Entries (`/recurring-entries`) and Deferrals (`/deferrals`).
- Bank Reconciliation has a matching-rules panel and a split/allocate dialog.
- The asset page has an Impairment tab.

**Tests:** `GlAutomationIT`, `GlSchedulesTest`.


## Ledger integrity check (finance readiness audit A0, 2026-11-23)

Spring-only: Nest has no counterpart. Audit record: `docs/audits/2026-11-23-finance-accounting-readiness.md`.

**Route.** `GET /reports/accounting/integrity`, under the class-level `report:accounting` of
`AccountingReportingController`. Since Wave D (D7) this route serves the report of the last recorded run and the
live scan described here is `GET /reports/accounting/integrity/live`; see "D7 — evidence and performance".
- It runs read-only checks I1–I7, I9 and I11 of the audit: entries balance in base and in their own currency, FX lines,
  trial balance, account classification, period coverage, closed periods, reversal links, VAT settlements and the
  inventory tie-out. Since A5 it also runs I8, the AR / AP tie-out per partner, since A6 I13, posting keys replayed
  with other lines, and since gate G1 I10, fixed assets, and I12, cash drawers (sections A5, A6 and G1 above): all
  thirteen checks of the audit.
- It returns `{checkedAt, ok, rowLimit, checks[]}`. Each check lists at most 5,000 rows.

**Nightly job.** `LedgerIntegrityJob` (03:10 UTC, ShedLock `ledger-integrity-check`) runs `LedgerIntegrityMonitor` for
each organisation with journal entries.
- One open `LedgerIntegrityFinding` row (V650, tenant RLS) per failing check: refreshed while the check fails, resolved
  when it passes.
- An in-app notification (category `accounting`, kind `ledger_integrity`) goes out when a finding opens.
- `inventory_gl` stays with `InventoryTieOutMonitor`.

**No automatic repair.** Nothing is corrected automatically. The read-only data checks are in
`docs/audits/2026-11-23-accounting-data-checks.sql`.

**Tests:** `LedgerIntegrityIT`.

## Finance readiness audit B6: missing tests (owner-approved 2026-11-24)

- **Automatic ledger check.** `LedgerInvariantsCheck` is registered on `ApiTestSupport`. After every integration test class under `com.inventoryerp.accounting`, it checks each journal entry the class created, in every organization:
  - entries are balanced in the base currency;
  - single-currency entries are also balanced in that currency;
  - every entry has at least two lines;
  - lines and accounts belong to the entry's organization;
  - each reversal points at an original that is reversed by it, and mirrors it account by account.

  It also runs the I10 (fixed assets) and I12 (cash drawers) tie-outs from `LedgerIntegrityService`, but only in the organizations the class created; the shared DEMO history is excluded. A class that corrupts the ledger on purpose opts out with `@LedgerInvariantsCheck.Skip("reason")`. Three classes do: `LedgerIntegrityIT`, `Acc0ControlsIT` and `AssetAndDrawerIntegrityIT`. The I10 and I12 tie-outs run only for a register the class used (a test may post to an asset or drawer account as a plain account).
- **`FinanceGapsB6IT`** covers:
  - Cross-tenant refusals: journal read and reverse, period close and reopen, treasury transfer, withdraw, tax-settlement reverse and session force-close. Nothing is written to the other organization's books.
  - Replay with the same key: a journal reversal and a period close.
  - Concurrency:
    - parallel transfers never overdraw the source account;
    - two parallel posts of one draft post it once;
    - parallel opens of one register open one session.
- **Still not covered:**
  - a period close racing a posting into the same period;
  - concurrent tax settlements, revaluations and allocation runs;
  - replay of the recurring run, deferral release and bank import routes.

## Accounting readiness Wave C (audit 2026-12-03, owner-approved)

Audit of `main` 1c15bc3d: the engine is sound; the gaps were in how other modules post. Wave C fixes them step by
step (C1…C8). Behaviour that differs from the NestJS reference is approved by the owner (2026-12-03).

### C1 — posting correctness in the modules that post
- **Delivery loss** (`FleetDispatchService.syncDeliveryLoss`): the posting key names the revision of the line's loss
  (`delivery-loss:<line>:r<n>:<value>`), the line is locked, the value is rounded to the base currency's decimals. A
  key built from the value alone could repeat (0 → 5 → 0 → 5) and the replay would drop the posting. Today's routes
  only lower a line's loss after the first proof of delivery, so the collision was not reachable; the fix is defensive.
- **Loyalty redemption** (`PosLoyaltyService.redeemPoints`): the points deduction and the store credit with its journal
  are one transaction; the value is a decimal at the base scale (was a `double` product).
- **Gift cards and no-receipt returns**: `POST /pos/gift-cards` and `POST /pos/returns/no-receipt` require an
  `Idempotency-Key` (the web client always sends one); their non-cash journals are dated on the shift's business date.
- **No-receipt return accounts**: the return reverses revenue on the account a POS sale of the product credits (the
  category income account; the product income override is not used by sales) and output tax over a group tax's child
  accounts (`PosTaxSplit`, shared with sales and refunds). Group shares are rounded to the money scale (was 6 dp).
- **Tips** (ADR-S100): `POST /pos/tips/{id}/reverse` (Spring-only, `cash_session:cash_out`, Idempotency-Key required)
  reverses a tip on its open shift: a card / mobile tip mirrors its journal, a cash tip is paid back out of the drawer.
  Only outstanding tips can be reversed. V820 adds `PosTip.kind = 'reversal'` and `reversalOfId`. A goods refund does
  not reverse the tip (the gratuity is not part of the bill).
- **Cash system movements** (`CashSessionService.recordSystemMovement`) carry their `journalEntryId` (gift cards and
  tips read it; it was always null).
- **Rebate accrual** (`SalesRebateService`): dated on the day measured (period end or as-of day) while open, else today
  (was always today); rounded to the base currency's decimals (was 2); keyed `rebate_accrual:<id>:r<n>`.
- **Revenue deferral FX** (`SalesRevenueDeferralService`): the invoice's rate comes from its journal's rate snapshot,
  then from a line in the invoice currency (the lowest line rate could be the engine's rounding line at 1).
- **`ensureByCode`** refuses to adopt an existing account of another classification (a custom chart's 2190 expense
  account no longer receives tips payable).
- **WIP**: production consume / output refuse when `wip` is not mapped (stock valuation was used, so production netted
  to zero).
- **Posting keys**: `invoice:<id>`, `credit_note:<id>`, `pos_writeoff:<invoiceId>`, `store_credit:<source>:<document>`
  (a refund or return already turned into store credit is not credited twice).
- **Rental checkout**: a line total that does not divide by its quantity is billed as one unit at the exact total.

### C2 — bank statement files land where reconciliation reads them
- `POST /bank-reconciliation/import-file` resolves a `BankAccount` row id (what the Money → Bank import page sends) to
  the bank's GL account and stores, locks and dedupes the lines there, as `BankReconciliationService` and the
  reconciliation screen do; a GL bank / cash account id is accepted as is. The response adds `bankAccountId` (the GL
  account). A foreign-currency bank's file defaults to that bank's currency.
- V821 moves lines already imported under a `BankAccount` id to its GL account (a line that would duplicate one already
  there is left in place).

### C3 — sub-ledger tie-outs, alerting and the close gate (P1-5)
- New ledger integrity checks (Spring-only, `GET /reports/accounting/integrity`, in report order after
  `cash_drawers`). Each compares a GL account with its sub-ledger and reports one row with `subledger`, `gl`,
  `difference` when they differ by more than 0.01. A check whose account was never mapped is `skipped`.
  - `tips_payable`: `pos_tips_payable` = tips − pay-outs − reversals (`PosTip`).
  - `gift_cards`: `gift_card` = the balance of every `PosGiftCard`. An expired card keeps its balance as a liability
    until it is written off.
  - `store_credit`: `store_credit` = Σ `StoreCredit.balance`.
  - `deferred_revenue`: each sales deferral liability account = its open `SalesRevenueDeferral` layers + unreleased
    revenue `DeferralSchedule`s that release from it.
  - `unbilled_revenue`: `unbilled_receivable` up to today = posted `SalesUnbilledAccrual`s whose `reverseOn` is still
    ahead.
  - `bank_statements`: each bank account's ledger balance through its latest locked reconciliation's day (org-local,
    own currency for a designated foreign account) = the `ledgerBalance` that reconciliation recorded.
- Not built as checks (a sub-ledger with no single balance to compare): customer deposits, VAT payable against
  unsettled tax, petty cash, payroll liabilities, GRNI, landed-cost clearing, intercompany. They stay on their own
  reports. *Wave D (D2) added checks for all of these except VAT, statutory payroll payables and
  the balances between group companies; see "D2 — the remaining sub-ledger tie-outs".*
- Alerting: when no active user holds `report:accounting`, the alert goes to the holders of `role:update`
  (administrators) instead of nobody. A gauge `erp.ledger.integrity.open` (open findings, all organisations) feeds
  the critical alert `LedgerIntegrityFindingsOpen` in `infra/monitoring/alerts.yml`. A check that could not be
  computed counts as a job failure (`erp.job.failures{task="ledger-integrity-check"}`). Deleted organisations are no
  longer checked.
- Close (owner decision 2026-12-03, deviation): an open `LedgerIntegrityFinding` holds `POST
  /fiscal-periods/{id}/close` with "Cannot close '<period>': the ledger integrity check has open findings: …". The
  checklist has the matching blocking item `ledger_integrity`. The close may override it with a body
  `{"integrityOverrideReason": "…"}` (≤ 500 characters). That needs the new permission `fiscal_period:close_override`
  (V822: Administrator and every role holding `fiscal_period:reopen`). The override is audited on the `FiscalPeriod`
  with the findings it overrode. A year close closes its periods with no profit and loss through the same gate, with
  no override. Close such a period on its own, with the override, before the year close.
- New Spring-only routes, all under `report:accounting`:
  - `GET /reports/accounting/integrity/findings`: open findings, and those resolved in the last 30 days.
  - `POST /reports/accounting/integrity/run`: also needs `fiscal_period:update`. It runs the nightly monitor now and
    returns `{ok, opened, resolved, checkedAt}`.
  - `GET /reports/accounting/integrity/posting-key-conflicts`: unresolved posting-key conflicts (I13).
  - `POST /reports/accounting/integrity/posting-key-conflicts/{id}/resolve` with `{resolution}`: also needs
    `journal_entry:post`. It is audited. A blank resolution returns 400, and an already-resolved conflict returns 400.
- Web: Accounting → Reconciliation → **Ledger Integrity** (`/ledger-integrity`, report `accounting.ledger-integrity`)
  shows the open findings with sample rows, the posting-key conflicts to resolve, resolved findings, a "Check now"
  action and the live checks.
- Tests: `AcctC3IT`, covering:
  - gift-card and bank tie-out and drift;
  - the close gate, a 403 without the override permission, and the audited override;
  - conflict listing and resolution, a cross-org 404, and 403 without `report:accounting`.

### C4 — close and periods
- **Deferral releases** (`DeferralService`) post on the last moment of the slice's period-end day in the org's zone.
  Before, they posted at 00:00 UTC of that day. A slice whose day is in a closed period posts today instead (as the
  other automated postings do). Before, it failed every night with only a WARN log line.
  - A slice that still fails keeps the reason in `DeferralRelease.lastError` / `lastFailedAt` (V823); a post clears
    them.
  - The close checklist has an advisory item, `deferral_releases`: slices due by the period end that have not posted.
- **Refused offline sales hold the close.** Some money ops recorded offline can be refused on sync:
  - the ops are `sale.checkout`, `tab.settle`, `sale.refund`, `sale.void`, `payment.receive`, `expense.create` and
    `cash_session.movement`;
  - while their dead letter is open or under investigation, and dated up to the period end, they hold `POST
    /fiscal-periods/{id}/close`. The message is "Cannot close '<period>': n sale(s) or payment(s) recorded offline up
    to the period end were refused and are still open in Sync dead letters. Re-date, correct or discard them before
    closing.";
  - the checklist has the matching blocking item, `sync_money_dead_letters`.
  Before, only stock ops held the close, so revenue could be missing from a period that was already closed.
- **`POST /sync/dead-letters/{id}/redate`** (Spring-only, `pos:override`, note required, audited with the original
  time):
  - it runs a refused `sale.checkout` / `tab.settle` once under its original opId, dated now. These are the ops dated by
    `occurredAt`, so the new date moves them into the open period;
  - it only accepts a refusal caused by a closed or locked fiscal period (400 otherwise);
  - other money ops carry their date in the payload and are corrected from the device;
  - web: the Sync dead letters page shows a "Post dated today" button for such sales.
- **Time zones** (deviation: Nest stored any string):
  - `PATCH /organizations/me/settings` and the bootstrap accept only an IANA zone name ("timezone must be an IANA time
    zone name such as Africa/Kampala"). A fixed offset or an unknown name was stored and silently read as UTC, and
    `+03:00` broke the year close.
  - An offset already stored reads as its `Etc/GMT` region when it is a whole number of hours (`+03:00` →
    `Etc/GMT-3`), so SQL that inlines the zone id gets a name Postgres reads correctly.
  - Other offsets go through interval arithmetic in `AccountingDay.sqlFromWallClock`, like the integrity check's
    `wallToUtc`.
- **Strict defaults** (owner decision 2026-12-03):
  - an organisation created by `POST /organizations/bootstrap` has `requireFiscalPeriod = true` and
    `accounting.postingKeyReuse = refuse`;
  - the property `erp.accounting.new-org-strict-posting` (default `true`) controls this; the integration suite turns
    it off, because its tests were written against the earlier defaults;
  - V824 sets both for an existing DEMO (live). A DEMO the seed creates later (a fresh install, CI) keeps the seed's
    settings;
  - other existing organisations keep their settings.
- **Tests:** `AcctC4IT`. It covers:
  - deferral dating and the stored failure;
  - the dead-letter close gate and the re-date refusals;
  - time zone validation, normalisation and the offset SQL;
  - the defaults.
  The successful re-date path, a sale actually posting, is not covered by an IT. It needs a device, a cash session
  and a closed DEMO period; it runs through the same `push.retry` as `/retry`.

### C5 — controls and audit trail (P1-6)
- **New permissions** (deviation: Nest gated these with `fiscal_period:update` / `bank_account:update`):

  | Permission | Route |
  |---|---|
  | `fiscal_period:close` | `POST /fiscal-periods/{id}/close` |
  | `fiscal_period:lock` | `POST /fiscal-periods/{id}/lock`, which cannot be undone |
  | `fiscal_year:close` | `POST /fiscal-years/{id}/close` |
  | `bank_reconciliation:approve` | `POST /bank-reconciliation/statement`: signing off (locking) a reconciliation |
  | `bank_reconciliation:reopen` | `POST /bank-reconciliation/statements/{id}/reopen` (2026-12-22, V875) |

  Matching stays `bank_account:update`. V825 grants the period permissions to every role holding
  `fiscal_period:update`, and `bank_reconciliation:approve` to every role holding `bank_account:update`, so nothing
  changes for an existing role until it is edited. The web Close / Lock / Close the year / Lock reconciliation buttons
  follow the new permissions. The SoD conflict report also flags `bank_account:update` + `bank_reconciliation:approve`.
- **Separation of duties.** Three new pairs:
  - `journal_reversal`: whoever created or posted a journal entry cannot reverse it through `POST
    /journal-entries/{id}/reverse`;
  - `vat_settlement`: whoever settled a VAT period cannot reverse the settlement;
  - `bank_statement_signoff`: whoever matched or excluded the account's statement lines up to the statement day (from
    the audit trail) cannot lock the reconciliation.

  A new organisation starts with these three and `document_reversal` switched on, next to the inventory pairs
  (`erp.sod.new-org-active-pairs`; owner decision 2026-12-03). Existing organisations switch them on under Settings →
  Separation of duties. Settling VAT itself stays one step, gated by `tax:settle`: there is no prepared return to hold
  a maker against. The integration suite keeps the earlier defaults in its config; `AcctC5IT` turns the production
  defaults on.
- **Audit trail.** These are now audited (the AuditLog itself has been append-only since V794):
  - manual journal post (`POST /journal-entries/{id}/post`, action `post`);
  - generic reversal (action `cancel` with `{action: reverse, reversalId}`);
  - currency rate create (every source, including the rate feed), approve and reject;
  - FX rate policy saves;
  - stated rates let through beyond tolerance by a `currency:rate_override` (entity `FxRateOverride`).
- **Role templates** Bookkeeper, Accountant and Finance Manager (RoleTemplates.FINANCE for new organisations; V827
  for existing ones; existing roles with those names are untouched). V879 adds the opening-balance permissions of
  ADR-S108 to them (and to Sales Manager) where a company still has them; V887_6 adds the lists their
  forms need: `journal:read` (all three; a new entry had no journal to choose) and `product:read` (Bookkeeper; a bill
  without its products is not matched to the goods received).
- **Evidence guards** (V826):
  - `TaxSettlement` cannot be updated or deleted, except being reversed once (`reversedAt`, `reversedBy` and
    `reversalJournalEntryId` set while empty);
  - `DocumentReversal` is append-only; `FxRevaluation` is never deleted, and is re-stated by a revaluation run only
    while its period is open;
  - all of them keep the operator purge escape (`app.evidence_purge`).
- **CurrencyRate RLS** (V826): the single V320 policy let a company update and delete the shared rates
  (`organizationId` NULL). Now `currency_rate_read` keeps the shared rows readable, and `tenant_isolation` (now own rows only) limits
  insert, update and delete to the company's own rows, or a system context.
- **Not built:** a database-level closed-period guard and same-org account checks on journal lines. The engine checks
  both on every path, and the integrity check reports them.
- **Tests:** `AcctC5IT`, plus updated `GlControlPermissionsIT` (permission matrix) and `CloseProcessIT` (its tampering
  step now uses the purge escape).

### C6 — operations and performance (P1-7, P2-8)
- **Restore.** `POST /backups/restore` restores with `--no-owner --no-privileges --no-acl` (`BackupService.restoreArgs`),
  and so does `scripts/rollback.sh`. A restoring role that is not the dump's owner used to stop at the dump's
  `ALTER DEFAULT PRIVILEGES FOR ROLE <owner>`. The restored database gets the API role's grants from the afterMigrate
  callback. `RestorePrivilegesIT` restores a dump with default privileges as a non-owner role with the service's
  arguments, and shows the old arguments still fail. It needs local client tools of the server's major version.
- **WAL archiving and point-in-time recovery:** runbook `docs/runbooks/wal-pitr.md`. Turning it on for live is an ops
  step that needs the owner's OK.
- **API role timeouts.** The afterMigrate callback sets `statement_timeout = 10min` and
  `idle_in_transaction_session_timeout = 5min` on the API role (`DB_USER`), only when the operator has not set them.
  Nothing changes when the API and Flyway use the same role.
- **Account ledger.** `GET /reports/accounting/account-ledger/{id}` takes optional `page` and `pageSize` (≤ 1000).
  A paged answer adds `page`, `pageSize`, `total` and `pageOpeningBalance`; `closingBalance` stays the range's closing
  balance. Lines come in a stable order (date, entry number, line number, id). An unpaged request over 20 000 lines is
  refused with 400. Otherwise the unpaged answer is unchanged. The web page shows 200 lines a page.
- **Integrity report.** The Ledger Integrity page (C3) reads the stored findings of the nightly run. The live check
  runs only on **Check now** or **Show every check**.
- **Volume:** `GlVolumePerfIT` (`./gradlew perfTest --tests '*GlVolumePerfIT'`, `-Dgl.volume.entries`,
  `-Dgl.volume.assert=true`, `-Dgl.volume.p95.ms`). It seeds a large ledger and times the trial balance, P&L, balance
  sheet, the paged account ledger and the integrity check. It is not part of the build. The incremental snapshot
  (B3) is built only if a budget fails on production-like hardware.

### C7 — rental deposits on the GL (P1 owner decision)
- Rental deposit collect, refund, forfeit and settlement application post to the GL, on Rental Deposits Held (2178,
  `rental_deposit`) and Forfeited Deposit Income (4296, `deposit_forfeit_income`). The settlement charges are always
  invoiced, and the deposit pays that invoice. Deposits collected before C7 stay sub-ledger only. This is a deviation
  from Nest, recorded with its posting table in `docs/spec/rental.md` → Deviations.
- New integrity check I20 `rental_deposits`. New `SubledgerSources` kind `rental_deposit` (generic reversal refused,
  pointing to refund or forfeit).
- Found on the way, fix in C8: `CustomerDepositService.depositAccount()` asks for category `current_liabilities`, which
  does not exist (the key is `current_liability`). An organisation with no `customer_deposit` mapping and no account
  2350 would get a 400 on its first customer deposit.

### C8 — hygiene (P3)
- **Rate snapshots.** An approved foreign-currency draft records a rate snapshot when it is posted (source `document`,
  the rate stated on its lines), and a reversal copies its original's snapshot. Before this, both stored none. The
  `fx_lines` note now names only the older entries.
- **Draft discard.** A draft with no author (staged by the system) is discarded only by a holder of
  `journal_entry:post`. The author of a draft can still discard their own.
- **Recurring journals** are dated at the start of the organisation's day (`AccountingDay.start`), not UTC midnight,
  which lands on the day before west of UTC. Test: `GlAutomationIT.recurringDateIsOrgLocal`.
- **Customer deposits.** `CustomerDepositService.depositAccount()` asked for category `current_liabilities`, a key
  that does not exist. It now asks for `current_liability`, so the first customer deposit no longer fails with 400 when
  the account is missing.
- **Web:** no hard-coded UGX on the Report Centre, menu modifiers, accompaniment groups and item dialog. They use
  `formatCurrency` (the organisation's currency and its decimals), and the labels name the organisation's currency.
- **`LedgerInvariantsCheck`** now also runs the entry invariants after every POS, invoicing, sales, procurement and
  rental test class. The register tie-outs stay with the accounting classes.
- **Not done in C8:**
  - the two seed contributors still insert journals directly (demo data only);
  - replay tests for treasury and bank import, a close-vs-post race test, and a cross-tenant test for FX revaluation
    are still to add.
- **Tests:** `AcctC8IT`, `GlAutomationIT.recurringDateIsOrgLocal`.

### C0 — read-only data checks
`docs/audits/2026-12-03-acct-c0-checks.sql` sizes each finding on a restored copy of live: `psql -v org_code=DEMO -f …`.
Every statement is a SELECT. Run it on the copy before any repair; repairs need the owner's OK.

## Accounting readiness Wave D (review 2026-12-14, owner-approved)

Review of `main` 4e903c54: the ledger engine is ready. Wave D closes the remaining gaps around it step by step
(D0…D8); each step is recorded here when it ships. Behaviour that differs from the NestJS reference is approved by the
owner (2026-12-14, decisions S1…S7).

### D0 — read-only data checks
`docs/audits/2026-12-14-acct-d0-checks.sql` sizes each finding on a restored copy of live: `psql -v org_code=DEMO -f …`.
Every statement is a SELECT. Run it on the copy before any repair; repairs need the owner's OK. Its supplier queries
are copies of `ApOpenItemsSql`; regenerate them when that class changes. Each later step adds its own blocks.

### D1 — unpaid supplier expenses are supplier debts (decision S1)
- **Finding.** An approved CREDIT expense credits the payable control account with the supplier as partner
  (ADR-S051). The supplier sub-ledger measure (`ApOpenItemsSql`) counted vendor bills and receipt-voucher payables
  only. So the ledger owed a supplier more than the AP aging, the supplier balance and the statement showed, and
  integrity check `ar_ap_tieout` failed every night for any company with an unpaid supplier expense, which blocks
  period close.
- **Fix: the reports catch up, postings are unchanged.** New measure `ApOpenItemsSql.OPEN_EXPENSE_PAYABLES`: an
  expense that is not void or deleted, names a supplier, and whose live accrual entry credited a payable control
  account with that supplier as partner. Open amount = `amount − amountPaid`, in base currency at the expense's own
  rate (every payment and advance settlement relieves the payable at that rate). Left out, as the ledger leaves them
  out of AP: cash expenses, employee-paid expenses (reimbursement payable, no partner) and expenses approved before
  ADR-S051.
- **Readers that now include it** (deviation from Nest, which has no expense accrual):
  - `GET /reports/ap/aging`, live and from its nightly snapshot: aged from the expense's due date, else its date;
  - `GET /procurement/suppliers/balances` and `/stats`: payable, overdue, due soon;
  - `GET /reports/ap/suppliers/:id/statement` (JSON, PDF, e-mail): the open items list the expense by its code, and
    the accrual and payment lines carry the expense code as reference;
  - report open items (`reporting.OpenItems`, kind `expense`): AP aging reports, the payment forecast, the
    `ap.reconciliation` report, the tie-out snapshot and integrity check `ar_ap_tieout`. Before today the open amount
    is rebuilt from the payments posted up to the date.
- **Not changed.** The supplier-overpayment cap (`PaymentService.supplierOutstanding`) still counts bills only: a
  supplier payment is allocated to bills, an expense is paid on the expense itself.
- **No migration and no data repair.** The ledger was right. On live DEMO (read-only check, 2026-12-14) the measure
  adds 1,280,000 for the one supplier that differed and every supplier then agrees with the ledger.
- **Tests:** `ArApTieOutIT.supplierExpenseIsASupplierDebt` (accrue, part-pay, void),
  `ArApTieOutIT.foreignSupplierExpenseAtItsOwnRate`, and `ExpenseAccrualIT` (the supplier balance equals the payable
  account after every step: accrue, pay, void, edit, delete, cash-basis payment).

### D2 — the remaining sub-ledger tie-outs (I21–I28)
- **Finding.** Eight sub-ledgers had no nightly check (Wave C left them "on their own reports"). A difference between
  such a register and its account showed only when someone opened the right report.
- **New checks** in `LedgerIntegrityService` (Spring-only, `GET /reports/accounting/integrity`, after
  `bank_statements`; the nightly monitor and the close gate use them like every other check). A tie-out reports one row
  per account with `line`, `accountCode`, `subledger`, `gl`, `difference` (sub-ledger − ledger) when the two differ by
  more than **one unit of the base currency**. The ledger side leaves out unrealised FX revaluation and its
  reversals, because these registers are kept at the rate each item was booked at.

  | Key | Account (mapping) | Must equal |
  |---|---|---|
  | `customer_deposits` (I21) | `customer_deposit`, `customer_refundable_deposit` | Open part of every customer deposit that is not void, at the rate it was received at: `round(amount × rate, 6) − round((applied + refunded) × rate, 6)`. Advance and refundable deposits each on their own account (one line in total when both keys share an account). |
  | `grni` (I22) | `grni_accrued` | Received, not yet billed quantity × receipt cost on posted goods receipts **without** a purchase order (the measure of `GET /procurement/reports/grni`). A receipt against a purchase order is vouchered to the supplier and leaves nothing here. |
  | `employee_reimbursements` (I23) | `employee_reimbursement_payable` | `amount − amountPaid` of employee-paid expenses whose live accrual credited the account (ADR-S051). |
  | `expense_advances` (I24) | `expense_advance` (an asset) | `disbursed − settled − refunded` of disbursed and settled advances, at the rate each was paid out at. |
  | `payroll_net_pay` (I25) | `net_pay_payable` | Net pay of `APPROVED` payroll runs + net amount of `APPROVED` final settlements (both become `PAID` when the payment posts). |
  | `landed_cost` (I26) | `landed_cost_clearing`, `landed_cost_accrual` | Clearing: charges of posted vouchers booked to clearing that no generated supplier bill offsets (no bill, a cancelled bill, or a linked bill), less the supplier bills entered by hand with a line on clearing, at the rate they posted at. Such a bill (customs assessment first, voucher later) puts clearing in debit before its voucher is posted and again after the voucher is reversed; both are explained, not findings. Accrual: `remainingAmount` of posted and partly cleared accruals. |
  | `petty_cash` (I27) | each fund's account | No fund holds less than nothing, and every accepted count with a difference has its posted cash short / over journal. A fund has no register of its own (its balance **is** the ledger account), so there is no total to tie. |
  | `intercompany` (I28) | — | Every posted invoice to a group company was mirrored into that company: no `IntercompanyTransaction` left `failed` (older than 15 minutes; a mirror is settled in the request that starts it). |

- **I29 `currency_drawers`** (ADR-S106, reconciliation gate MC-3.5; added after Wave D, listed after `cash_drawers`).
  I12 ties the drawer a shift keeps in the company's currency. I29 does the same for each drawer of another currency,
  in that currency: no such drawer holds less than nothing; each drawer movement of a shift (`CashCurrencyMovement`)
  is what its journal entry put on the drawer account, in the currency and in value, and has an entry; a counted
  shift's own journals (the entries of its movements and its over / short entry) moved the drawer by its count less
  its opening float. The opening entry and banking after the close are outside the shift, as in I12. A drawer left
  uncounted by an offline close has nothing to tie until it is counted. Rows: `problem`, `sessionId`, `accountCode`,
  `currency`, `journalEntryId`, `expected`, `gl`. Skipped when no till of the company holds another currency. Tests:
  `PosTillCurrencyReconciliationIT`. The POS route `GET /pos/reports/currency-reconciliation` shows the same and more
  per drawer (`docs/spec/pos.md`, MC-3.5).

- **Skipped** (reported `skipped`, never a finding): the account is not mapped; payroll has posted no run and no final
  settlement (some companies use Net Pay Payable outside payroll); the company has no petty cash fund; the company
  has no intercompany document.
- **Left on their reports, and why.**
  - *VAT.* Settled periods are already tied by `tax_lock` (I11): settlements run in order with no gap or overlap, only
    the latest can be undone, and the ledger refuses tax postings into a settled period. What is on the VAT accounts
    is therefore the VAT of the time not yet settled, which the next settlement reads from the ledger itself. The
    comparison with the documents is the VAT return's own tie (`TIES_TO_GL`) and the Tax Reconciliation report, per
    period; it is read with the return, not nightly.
  - *Statutory payroll payables* (PAYE, pension, social security, insurance). Version 1 runs keep no remittance
    record to tie to.
  - *Balances between group companies.* They are compared in the parent's intercompany reconciliation, which reads
    both ledgers; timing and FX differences are normal there.
- **What a finding means in practice.** A manual journal on one of these accounts, with nothing in the register behind
  it, is a finding until it is corrected or the close is overridden (audited). Net pay cleared by a manual journal
  instead of *Settle* shows on `payroll_net_pay`.
- **Tests.** `AcctD2IT` (4): deposits and employee-paid expenses through the API on a new company; the other
  registers against manual journals; each check is broken on purpose, reports the account and the difference, and
  ties again. `LedgerInvariantsCheck` now runs the entry invariants after the test classes of expenses, HR, fixed
  assets, inventory, manufacturing and fleet too, and ties I21–I27 in every company an accounting test class created.
- **No migration and no data repair.** The D0 script has one block per check. On live DEMO (read-only, 2026-12-15) all
  eight are clean: customer deposits 170,000 = 170,000, goods received not invoiced 4,050,000 = 4,050,000, employee
  reimbursements 75,000 = 75,000; the others are zero on both sides or skipped.

### D3 — a ledger finding reaches someone (decision S6)
- **Finding.** The nightly check alerted once, on the night a finding opened, in the app only. A check that stayed
  broken was silent afterwards while it went on blocking every period close. Failures inside the nightly GL jobs
  were logged but never reached the job-failure metric.
- **Reminders.** While a finding that opened on an earlier day (UTC) is still open, `LedgerIntegrityMonitor` sends
  one reminder a day to each holder of `report:accounting` (title "Ledger integrity: N check(s) … still failing";
  each check with its failure count and the day it opened). Running the check by hand
  (`POST /reports/accounting/integrity/run`) on the same day sends no second reminder. A finding opened today is
  announced by its own alert, as before.
- **E-mail.** The alert and the reminder also go to the same users by e-mail when an SMTP transport is configured
  (`SMTP_HOST`); a user who was not notified in the app that day gets no e-mail either. Without SMTP nothing is
  e-mailed and nothing claims to have been. New: `NotificationsService.alertPermission`.
- **Administrators as fallback** only when no user holds `report:accounting` (before, a repeated run on the same
  day also went to the administrators, because everyone else had already been notified).
- **Web.** A red banner on the dashboard and on the period close checklist while a finding is open, for users with
  `report:accounting`; it links to *Ledger Integrity* when that report is shown to the user's role.
- **Job failures** (`erp_job_failures_total{task}`): each recurring entry and each deferral slice that fails inside
  the nightly job (`accounting-recurring-entries`, `accounting-deferral-releases`), a failed snapshot rebuild
  (`report-snapshots`) and a failed FX rate fetch (`fx-rate-fetch`). The snapshot and FX jobs skip deleted companies.
- **Gauge** `erp.ledger.integrity.open` now includes open inventory-to-GL tie-out variances (they are recorded by
  their own monitor and no alert rule counted them).
- **Config backup.** `BACKUP_ENV_FILE` names the server's environment file on a systemd install
  (`docs/spec/backup.md`, deviation 4).
- **No migration.** Spring-only behaviour (the ledger monitor is not in NestJS).
- **Tests:** `AcctD3IT` (reminder once a day, e-mail when configured, resolved finding stops, the gauge; a failed
  deferral slice counts as a job failure), `GlAutomationJobTest`, `BackupServiceTest` (configured environment file).

### D4 — retry safety: a request sent twice posts once
- **Finding.** Some routes that post a journal accepted a request without an `Idempotency-Key`, and the web sent
  none. A double click, or a retry after a lost answer, was a second operation.
  - Store credit issue, store-credit write-off and points redemption (`/pos/loyalty/credit/issue`,
    `/credit/redeem`, `/redeem`): the second request really posted again. The journals had no posting key.
  - Payroll net pay, statutory remittance and final-settlement payment (`/hr/payroll/runs/{id}/settle`,
    `/hr/payroll/remittances/pay`, `/hr/separations/{id}/pay`): nothing was posted twice (a unique index per run and
    per period and code, and the settlement's posting key), but a retry got an error instead of the saved result, two
    payments of one settlement at once were both answered as paid, and a double approval of a settlement could write
    the gratuity-provision movement twice.
- **Fix.**
  - The six routes require an `Idempotency-Key` (400 without one; the same key replays; the same key with another
    body is refused).
  - Posting keys come from the business row: `store_credit_issue:<ledger row>`,
    `store_credit_write_off:<ledger row>`, `store_credit:loyalty_redemption:<points ledger row>`,
    `payroll_payment:<run>`, `payroll_remittance:<period>:<code>`.
  - Row locks: the payroll run, the remittance's period and code, and the separation (on approval and on payment);
    the status is read again under the lock.
  - Store-credit amounts are exact decimals.
  - The web sends these calls through `idempotentPost` (one key until the server answers).
- **Checked and left unchanged.**
  - `POST /rental/agreements/{id}/deposit/classify` moves no ledger value (an audited change of kind).
  - `POST /customer-deposits/{id}/classify` already requires a key; under its row lock a repeat is refused.
  - Approving a payroll run: two at once are stopped by the unique payslip per run item.
- **Contract.** The POS routes exist in Nest without idempotency: deviation, recorded in `docs/spec/pos.md`. The HR
  routes are our own additions: `docs/spec/hr.md`.
- **No migration and no data repair.** The D0 script lists journals of these sources without a posting key and pairs
  that look like a double post; on live DEMO (read-only, 2026-12-14) it found no double post.
- **Tests:** `StoreCreditRetryIT` (3), `HrPayrollV2IT`, `HrPeopleOpsIT`. Red before the fix.

### D5 — posting correctness (decisions S3, S4)
- **Manual journal post in one transaction.** `POST /journal-entries/{id}/post` posted and committed the draft, then
  wrote its audit row on its own; a failure there was only logged, so a posted manual entry could exist without its
  audit row. `JournalEntryService.post` is now one transaction with `audit.recordInTx`: both are written or neither.
- **A delivery loss is dated on the delivery day.** Damaged and short quantities at proof of delivery move their
  issue cost from cost of goods sold to the delivery-loss account. The entry was dated the moment the proof was
  entered (or corrected). It is now dated the trip's delivery time (`receivedAt`, stored as `deliveredAt`), through
  `PostingService.openDateOrToday`: when that day's period is closed or locked, today is used, as for other
  late-entered documents. The issue of the goods and the proof-of-delivery stock moves keep their dates.
- **A no-receipt return gives back the VAT a sale charges.** The return worked out its tax from the tax row's own
  rate. For a group tax (for example VAT and excise) that is not what its child taxes charge, so the return refunded
  and reversed the wrong amount (with a group whose own rate is 0: no tax at all). The return line is now priced by
  the tax engine a sale goes through (`DocumentBuilderService.prepareLines`): group, compound and inclusive taxes
  come out as on the sale; the split over tax accounts is unchanged (`PosTaxSplit`). The line's `taxRate` in the
  answer is the sum of the charged child rates for a group. A plain single tax gives the same figures as before.
- **A bill refunded in full or voided gives its tip back (S3).** See `docs/spec/pos.md`. A void
  (`POST /pos/sales/{id}/void`) is a refund of the whole bill, so one rule covers both. A partial refund leaves the
  tip to the manual reversal. A tip that cannot be reversed (shift closed, already paid to staff, drawer short) never
  blocks the refund; it is listed in the answer.
- **Furthest posting date ahead: default 366 days (S4)**, was 3650. Live DEMO held an entry dated a year ahead by
  mistake. A company with an explicit value keeps it; the setting is on the "Period controls" card.
- **Refund quantity is an exact decimal** from the request to the posting (it went through a `double`).
- **Left unchanged, on purpose.**
  - Rental fees, late fees, damage charges and deposit settlement were added up in `double` and written as the
    decimal Prisma would write, mirroring the NestJS code line by line (including its messages for invalid
    numbers). Converting it was left for its own PR: done in Wave D11 below, which did reproduce a wrong figure.
  - The catalogue price of a no-receipt return comes from the POS line resolver, which works in `double` like the
    rest of the POS line model; the amounts from there on are decimals.
- **No migration and no data repair.**
- **Tests:** `JournalEntryServiceTest`, `SalesReadinessR6IT.lossDatedOnDeliveryDay`, `PosRetailExtrasIT` (group tax:
  the return's tax and total equal `POST /pos/orders/quote` for the product; red before the fix),
  `PosTipsIT.fullRefundReversesTheTip`, `PeriodControlsIT` (default 366).

### D6 — controls (decision S5)
- **The close checklist is signed with its own permission.** `PUT /fiscal-periods/{id}/close-checklist/{key}` now
  needs `fiscal_period:sign_off` (deviation: NestJS gates it with `fiscal_period:update`, which also edits the periods
  and the posting controls). V860 gives the permission to every role that holds `fiscal_period:update`, so nobody
  loses the sign-off; the Finance Manager template holds it. To separate preparing the close from signing its steps,
  take it away from one role or give it to another. The web shows the sign-off controls to holders of the new
  permission.
- **Two POS write-off pairs, on for new companies (S5).** Like the pairs of 2026-12-03, an existing company is not
  changed; it switches them on under Approval controls.
  - `pos_write_off`: whoever took the order or billed a POS sale cannot write off its unpaid balance
    (`POST /pos/invoices/{id}/write-off`). Makers: the invoice's `createdBy` and `postedBy`, and the creator of each
    order on the invoice.
  - `stored_value_write_off`: whoever sold a gift card, or refunded to it, cannot write off its balance
    (`POST /pos/gift-cards/{id}/write-off`); whoever put store credit on a customer cannot write it off
    (`POST /pos/loyalty/credit/redeem`). Store-credit rows now record who made them (`StoreCreditLedger.createdBy`);
    rows written before D6 name nobody and bar nobody.
  - A refused write-off answers 403 "Separation of duties: the person who made this document cannot also clear it
    (…)" and changes nothing. Details in `docs/spec/pos.md`.
- **Bank sign-off: the auto-match counts.** The `bank_statement_signoff` pair named whoever matched or excluded a
  statement line by hand. A statement matched only by the auto-match (audited as one run, not line by line) named
  nobody, so one person could import, auto-match and sign off. Whoever ran an auto-match that matched a line of the
  statement is now a maker too.
- **Checked, no new pair.**
  - *VAT settlement.* A settlement has no single maker: it nets what many posted documents put on the tax accounts.
    What controls it today: the `tax:settle` permission, the settled period refusing further tax postings, and the
    `vat_settlement` pair on undoing it. A prepare-then-approve step for the settlement would be a new workflow; it
    was not built.
  - *Bank statement import.* An imported line moves no money and posts nothing until it is matched; matching and
    sign-off are covered by the pair above.
- **The database refuses two things the application already refused (V861).** They apply to every writer: a raw
  statement, a seeder, a code path that would skip `PostingService`. Existing rows are not checked (the nightly
  ledger checks report those).
  - *A journal line stays in its company.* A line must carry its entry's organization and use an account of that
    organization, drafts included (`journal_line_same_company`). The foreign keys only checked that both exist.
  - *No posting into closed books.* An entry that is not a draft cannot be inserted, and a draft cannot be posted,
    when its date is on or before the books lock date or inside a closed or locked period
    (`journal_entry_closed_books`). The comparison is the one `FiscalPeriodControl.assertOpen` makes, on the
    company's wall clock, so the database never refuses what the application accepts. A posted entry's date cannot
    change (V1 guard), and marking an entry reversed is not checked: the reversal is its own entry with its own date.
  - Not repeated in the database: the two rules that depend on settings (a required fiscal period, the furthest
    posting date ahead).
  - Time zones: UTC when unset; a stored fixed offset (`+03:00`) by arithmetic; an `Area/Location` name through the
    time zone database. For a zone the database cannot read the same way as the application (a name without `/`, or
    one its time zone database does not know) the closed-books guard stands aside and the application's check
    decides.
  - The supervised bypass of the other ledger guards (`app.evidence_purge` for a member of `erp_evidence_purger`,
    V513) applies to the closed-books guard too. The API role is not a member.
- **Migrations:** V860 (permission, grant), V861 (guards). No data repair.
- **Tests:** `AcctD6IT` (permission; pairs on for a new company; bank sign-off after auto-match; the two guards,
  books lock, Africa/Kampala wall clock), `PosWriteOffSodIT` (the three write-offs: maker refused, another user
  passes, pair off unchanged). All red before the fix except the catalogue test.

### D7 — evidence and performance

- **The Ledger integrity screen reads the last run instead of scanning the ledger (V862).**
  - `GET /reports/accounting/integrity` now returns the report of the last recorded run: the nightly job (03:10
    UTC) or `POST /reports/accounting/integrity/run`. It is kept per company in `LedgerIntegrityRun` (one row,
    replaced by each run). Before, every request ran all checks over the whole ledger.
  - Same shape as before. Each check keeps at most 200 rows (`rowLimit` 200); a longer one says `truncated`, and
    `failures` stays the full count.
  - Before the first run (a new company; a company without journal entries, which the nightly job skips):
    `checkedAt` and `ok` are null and `checks` is empty. Nothing is computed on a read.
  - `GET /reports/accounting/integrity/live` (new, Spring-only): the live scan the old route did, at most 5,000 rows
    per check, recording nothing. It also needs `fiscal_period:update`, like the run.
  - Web: the Ledger integrity page shows "All checks (last run)" with the time of the run, says so when no run
    exists yet, and warns when the last run is more than 36 hours old (the nightly job may not be running).
    "Check now" records a new run and refreshes the page.
- **The restore test compares the ledger with live.** Journal entries, lines and the debit and credit totals per
  company, up to a common moment; a difference fails the nightly restore test. Details in `docs/spec/backup.md`,
  deviation 5.
- **The VAT reports count POS refunds and no-receipt returns.** Found while collecting the evidence for the VAT
  tie-out: a part refund, a refund in a later period than its sale, and every no-receipt return left the VAT reports
  different from the VAT account. Details in `docs/spec/reporting.md`, "Deviations and limits".
- **Account ledger without paging: checked, no change.** The review asked for a date range of at most one year on an
  unpaged request. The request is already bounded since Wave C (C6): more than 20,000 lines in the range is refused
  with 400, and the web always pages. A one-year rule on top would refuse the plain request Nest answers and bound
  nothing the line cap does not.
- **A paged account ledger is one pass.** The page, the totals of the range and the balance the page starts from
  come from one statement. Before, they were three scans of the range, which made a late page of a busy account the
  slowest read in the volume test. Same answer (`AcctC6IT`, now also a page past the last line).
- **Volume result (2026-12-15).** `GlVolumePerfIT` with its assertion on: 100,000 entries (200,000 lines) over
  twelve months in one company, all on one cash account, five timed requests per route after a warm-up.
  Budget: p95 of 3,000 ms per read; 15,000 ms for the live integrity scan (a permissioned action, not a page read).
  Result: every route within its budget.

  | Route | p50 | p95 |
  |---|---|---|
  | Trial balance | 492 ms | 817 ms |
  | Profit and loss | 1,239 ms | 1,354 ms |
  | Balance sheet | 393 ms | 583 ms |
  | Account ledger, first page of 1,000 | 811 ms | 936 ms |
  | Account ledger, last page (page 100) | 1,609 ms | 1,748 ms |
  | Integrity, live scan | 3,574 ms | 4,058 ms |
  | Integrity, stored report | 25 ms | 36 ms |
  | Integrity run, recorded (once) | 3,971 ms | |

  - Before the one-pass change the last ledger page took 3,163 ms (p50) and 3,700 ms (p95): over the budget.
  - Where it ran: the development server (11 GB RAM, shared with the live demo stack and other containers), Postgres
    16 in a container with default settings (`work_mem` 4 MB, so the sorts went to disk). A production server should
    do better; the test is repeatable there with
    `./gradlew perfTest --tests '*GlVolumePerfIT' -Dgl.volume.assert=true`.
  - Not measured: several companies of this size at once, and concurrent users.
- **Test isolation.** `PosRetailIT` and `PosRetailExtrasIT` pin the POS stock location (`pinPosWarehouse`), like the
  sync and manufacturing suites. Two of their tests failed in any subset where another class had added a warehouse
  to the shared test company.
- **Migration:** V862 (`LedgerIntegrityRun`, standard tenant policy). No data repair.
- **Tests:** `AcctD7IT` (stored report, live route permission), `LedgerIntegrityStoredReportTest`,
  `TaxPosReturnsReportIT` (red before the fix: VAT account 9,000, "per documents" 27,000),
  `BackupRestoreIT` (equal ledger passes; a posting the backup lacks fails the restore test),
  `BackupServiceTest.ledgerComparison`.

### D8 — web and documentation (decision S7)

Web and documents only: no route, posting or migration changes.

- **Account categories are a fixed list on screen (S7).** The API has read routes only, as in the reference
  (`GET /account-categories`, `/usage`, `/:id`). The page offered New, Edit and Delete, which called routes that
  exist in neither backend. They are hidden, the page says the list is fixed, and the empty actions column is gone.
  One switch in `web/src/pages/accounting/account-categories.tsx` (`CATEGORIES_ARE_EDITABLE`) brings them back if
  such routes are ever built.
- **Finance screens use the company currency's decimals.** `money()` shows two decimals unless told otherwise, so
  a company in UGX saw `1,000.00` on some screens and `1,000` on others, and a three-decimal currency lost its last
  digit. The screens below now format through `useAccountingMoney` / `useBaseCurrencyDecimals`
  (`Currency.decimalPlaces` of the base currency, else the ISO default), like the trial balance and the statements
  already did:
  - POS and ledger reconciliation, Tax report, AR / AP tie-out, Inventory and ledger tie-out, Inventory valuation,
    Budgets and budget detail, the Analytic report, Deferrals, Recurring entries, Consolidated report, Detailed
    report, Journal entry detail, Withholding certificates, the Cash-flow report (screen, CSV and PDF), and the
    base-currency columns of Period end (FX revaluation, VAT settlement).
  - Bank reconciliation shows amounts in the bank account's own currency, so it takes that currency's decimals
    (`useCurrencyDecimalsOf`), also in the allocation dialog.
  - Left as they are: Intercompany, FX treasury, FX report and Opening balances. They mix currencies in one table;
    the base currency's decimals would be wrong for the foreign amounts. They keep two decimals.
- **No fixed fallback currency.**
  - Currency page: the default pair was "USD, or SSP when the company's currency is USD". A company in USD now
    starts from the first other currency it has; without the company's currency nothing is preselected.
  - Bank statement import: a missing currency fell back to USD, which would label the lines with a currency the
    account is not held in. The import now stops with a message instead.
  - Not changed: `web/src/lib/utils.ts` (`formatCurrency`, used across the app, falls back to UGX) and the POS
    screens. They are outside the finance screens.
- **Documents.** The sections "Phase 4 bank reconciliation", "Phase 4 period-close checklist", "INT-3 bank
  statement files" and "Branch performance" said "built, unverified". Their tests pass and run in CI; the text now
  says so. `docs/PORT_STATUS.md` has rows for Wave C and Wave D and an updated "later" row.
- **Checks:** `pnpm typecheck` and eslint on the changed files. No backend change, so no Gradle run for this step
  beyond the test classes named in the refreshed sections.

### D9 — what the close rehearsal found (till shifts)

The release gates were rehearsed on a restored copy of live before the merge
([record](../audits/2026-12-15-acct-wave-d-gate-rehearsal.md)). The ledger checks, the data checks and the screens
passed. The year-end close stopped at one place, which this step fixes.

- **A closed till shift can be reconciled on screen.** A period closes only when every shift opened up to its end
  is `reconciled` (Nest rule, unchanged). The routes exist (`PATCH /cash-sessions/:id/reconcile`,
  `POST /cash-sessions/reconcile/daily`), but neither the web nor the Android app called them, so no shift was
  ever reconciled and no company with a till could close a period.
  - Cash registers → History: **Reconcile** on a closed shift, for holders of `cash_session:reconcile`, with an
    optional note. Reconciled shifts show their own status colour.
  - Cash registers → Reconciliation: **Reconcile the day's closed shifts** (the daily route). Shifts it leaves out
    are listed with the reason (an open variance, a missing Z-report, a reconciliation difference).
  - Period close checklist: "Register shifts reconciled" links to the History tab while it is not met.
  - Rules unchanged, enforced by the server: the shift's own cashier may not reconcile it; a variance must be
    reviewed first; a reconciled shift is final, so its cash is banked before.
- **A note given on reconcile is appended (deviation from Nest).** Nest writes `notes ?? stored`. The database guard
  lets a closed shift's notes only grow, so any note that did not repeat the stored text failed as a server error
  (500), in Nest as well. Now: no note keeps the stored notes; a text that starts with the stored notes replaces
  them (as before); any other text is added on a new line.
- **The after-migrate grants skip sequences the migration owner cannot grant on.** The API role creates and owns
  the document-number sequences at run time. `GRANT … ON ALL SEQUENCES` then failed for an owner that is neither a
  superuser nor a member of the API role ("permission denied for sequence …"), and the app did not start. The
  grant now covers the sequences the owner may grant on; the API role needs none on its own. See
  `docs/OPERATIONS.md` §4b.
- **Tests:** `TreasuryIT` (3; `reconcileAppendsANote` was red before the fix with the 500), `CashSessionNotesTest`
  (3), `SyncCashCloseIT` (3), `PeriodCloseChecklistIT` (7). Web: `pnpm typecheck`, eslint, the i18n phrase check.
- **In a browser, on the restored copy, as a manager who is not the cashier:** Reconcile on a closed shift made it
  `reconciled` and added the note under the cashier's; "Reconcile the day's closed shifts" left out a shift with an
  open variance and named the register and the reason; the checklist link opened the History tab. Zero console
  errors.
- **The grants, on the restored copy:** with the owner's membership in the API role removed (111 sequences owned
  by the API role), the app started; before the change that start failed.
- **Left for the owner (DEMO data, nothing changed on live):** DEMO's shift opened on 2026-11-08 cannot be closed
  as it stands; the record above says why and what made it close in the copy.

### D11 — rental amounts are exact decimals

The last item of D5 ("remaining `double` to decimals"). Detail and the table of what changed:
[rental spec, Deviations](rental.md#deviations-autonomous-decisions-pending-owner-review).

- **A wrong figure, reproduced first:** a 7 % deposit policy on a rental of 100,000 asked for 7,001. As a double,
  100,000 × 0.07 is 7000.000000000001, and the requirement is rounded up. 7,804 of the 10,000 round totals from
  100 to 1,000,000 came out one unit too high at 7 %; none at the default 10 %.
- **Now exact:** line totals, late fees, the deposit requirement, extension and swap charges, the settlement
  (charges, deposit applied, deposit refunded), fee invoice lines, returned quantities and stock transfers, and the
  sums of the revenue report.
- **Unchanged:** how a request number is read and refused (the JavaScript way, so the same inputs get the same
  answers), durations, the customer score. No migration. Stored rows are not touched.
- **Tests:** `RentalMathTest` (red before: `expected 7000 but was 7001.0`), `RentalIT`, `RentalLifecycleIT`,
  `RentalStockLifecycleIT`, `InventoryReturnsIdentityIT`, `InventoryEngineHardeningIT`.

### D12 — a paid payroll run is not reversed (decision S8, finding N1)

Reversing an APPROVED or PAID run reversed its journal only (as Nest). Since the payroll payouts post their own
journals (net-pay settlement, statutory remittances), a run reversed after its money went out left net pay payable and
the statutory payables in debit with nothing to clear them; the nightly `payroll_net_pay` check reported the net-pay
part. The owner chose on 2026-12-18 to refuse such a reversal; the run is corrected in the next run with a one-off
earning or deduction.

- **Refused (400):** a run whose net pay went out (status PAID, a net-pay payment, a payslip marked paid, a bank file
  SENT or PAID), and a run carrying a statutory code that was remitted for its period. The messages name the reason
  and the way to correct it; detail in
  [hr spec, D12](hr.md#accounting-wave-d12-a-paid-payroll-run-is-not-reversed-owner-approved-2026-12-18).
- **Concurrency:** the run row and the period's remittance keys are locked before the check, the same keys
  `payRemittance` holds, so a payment and a reversal at the same moment cannot both pass.
- **Unchanged:** DRAFT / CALCULATED runs and APPROVED runs with nothing paid reverse as before.
- **Tests:** `HrPayrollV2IT.paidRunIsNotReversed`, `HrPayrollV2IT.engineV2Uganda`.

### D13 — a company with one user can reconcile its own till shift (decision S9)

The shift's own cashier may not reconcile it (Nest rule, in code for every company). A period closes only when every
shift up to its end is reconciled, so a company with a single user could never close a period with a till shift in it.

- **A separation-of-duties pair:** `cash_session_reconcile`, "Till shift reconciliation" (maker: works the shift;
  checker: reconciles it), listed under Approval controls → Separation of duties. Unlike the other pairs it is **on
  without a switch row**, so every company, existing or new, keeps Nest's rule until an administrator switches it off
  (`SegregationOfDutiesService.ON_WITHOUT_A_RULE`). No migration.
- **While on:** unchanged answer, 403 "The session cashier cannot reconcile their own session"; the refusal is now
  audited like every pair's (`SodCheck`, `reject`). The day's reconcile (`POST /cash-sessions/reconcile/daily`) skips
  such a shift with that reason, as before.
- **While off:** the cashier's reconcile is allowed, and its audit entry (`CashSession`, `reconcile`) carries
  `selfReconciled: true`, so every such case can be listed. Switching the pair is itself audited (`SodRule`) and goes
  through configuration approval where the company controls it.
- **Tests:** `TreasuryIT.ownShiftReconcileFollowsTheCompanySwitch`.

### D14 — the landed-cost reconciliation report measures clearing as the nightly check does (finding N5)

The report's row 2155 (Procurement → Landed cost control) counted voucher charges waiting for a supplier bill, but
left out the link mode, where the supplier bill is entered first with a line on clearing and the voucher credits
clearing later, and a reversed voucher leaves its linked bill posted. In both states the books were right and the row
showed a difference. The nightly check I26 (D2) already measured it correctly.

- **Now:** the row's sub-ledger is I26's measure: charges that credited clearing (also those naming the clearing
  account and those in link mode) less the supplier bills entered by hand on clearing, at the rate they posted at. The
  bills are listed in the row's items with a negative amount.
- **Tests:** `AcctD2IT.registersAgainstTheLedger` asserts the report row next to the check at each step (bill first,
  linked, voucher reversed, a bill line changed on purpose).

### Wave D decisions and sign-off

The owner approved the plan with these decisions on 2026-12-14. "Ships in" names the step; the PRs are stacked and
go live together.

| # | Question | Decision | Ships in | Proof |
|---|---|---|---|---|
| S1 | Unpaid supplier expenses | Supplier debts in AP aging, statements and the tie-out; postings unchanged | D1 | `ArApTieOutIT`, `ExpenseAccrualIT` |
| S2 | Go-live target | A new production server; the current server stays a demo box. **Replaced by S10** | — | — |
| S3 | Tips on a refund or void | Reversed automatically on a full refund or void; part refunds stay manual | D5 | `PosTipsIT.fullRefundReversesTheTip` |
| S4 | Far-future posting limit | 366 days by default, adjustable per company | D5 | `PeriodControlsIT` |
| S5 | New separation-of-duties pairs | On for new companies; existing companies keep them off until switched on | D6 | `AcctD6IT` |
| S6 | Ledger-check reminders | Daily while a finding is open; e-mail when mail is configured | D3 | `AcctD3IT` |
| S7 | Account-category buttons | Hidden | D8 | this section |
| S8 | Reversing a paid payroll run (2026-12-18) | Refused; corrected in the next run | D12 | `HrPayrollV2IT.paidRunIsNotReversed` |
| S9 | A company with one user and a till (2026-12-18) | A per-company switch, on (Nest's rule) until switched off; each self-reconcile audited | D13 | `TreasuryIT.ownShiftReconcileFollowsTheCompanySwitch` |
| S10 | Go-live target (2026-12-20, replaces S2) | This server is the production server, beside the other projects on it. Granite Demo keeps its known 600 stock difference; no data is cleared | checklist below | [record](../audits/2026-12-20-acct-production-gate.md) |

Still open after Wave D (none of it is code in this module's posting engine):

| Item | Who | State |
|---|---|---|
| Release gates: ledger checks clean on a fresh restored copy; D0 script returns no rows | operator | rehearsed 2026-12-15 on a local merge: passed. Repeated 2026-12-17 on `main` d56f3211 with a copy of the live database of that day: passed (29 checks clean for DEMO, the D0 script as expected); after the deploy the same result on the live server |
| Close rehearsal on the copy: close a month, reopen it, close the year | operator | rehearsed 2026-12-15: the year closed, reopened and closed again (DEMO has yearly periods only), after the D9 fixes' API steps and one DEMO data repair in the copy. Not repeated on 2026-12-17: the close code on `main` is the rehearsed code, and until 2026-12-18 DEMO could not close a period on the live server (the shift corrected below) |
| Browser pass of the finance screens on DEMO, zero console errors | operator | rehearsed 2026-12-15 on the copy: 21 screens, zero console errors. Repeated 2026-12-17 on the deployed server: 24 screens, zero console errors, no failed request |
| Volume result | — | recorded in D7: within budget |
| Point-in-time-recovery drill (`docs/runbooks/wal-pitr.md`) | operator, on the production server | drilled 2026-12-15 on a scratch copy of the live backup ([record](../audits/2026-12-15-acct-wave-d-pitr-drill.md)): recovery to the minute works, and the runbook was corrected in three places. Still to do on the production server once archiving is on there |
| Production server checklist (S10) | owner | HTTPS works on 443. Open: backups stored off the server, WAL archiving (needs a restart of a PostgreSQL that other projects share), mail settings for alerts, the demo logins |
| DEMO: the till shift opened on 2026-11-08 on the general Cash account cannot be closed, so DEMO cannot close a period | operator | corrected 2026-12-18 on the demo server through the API, after a database backup (the owner allowed DEMO corrections): the two unpaid orders left on the shift cancelled; the customer cash received outside the till, 1,122,746, moved from Cash 1100 to the bank by journal GEN/2026/00043; the shift closed with 88,180 counted (no difference) and reconciled by the manager; the two closed KRD Counter Till shifts reconciled; the Main Counter Register given its own drawer account `DRW-MAIN-REG`, as every till created in the app has, with its 88,180 moved there by GEN/2026/00044. Afterwards the 29 ledger checks were clean and the FY2026 close checklist showed ready to close ([record](../audits/2026-12-15-acct-wave-d-gate-rehearsal.md)) |
| A company with one user: the shift's own cashier may not reconcile it (Nest rule), so that user cannot make a shift final and cannot close a period with a till shift in it | owner | decided 2026-12-18 (S9), built in D13: a per-company switch |
| Reversing a paid payroll run left its payments posted (N1) | owner | decided 2026-12-18 (S8), built in D12: refused |
| Sign-off tables: `docs/spec/inventory-accounting-policy.md` (approver and date columns), ADR-S080 | owner | open |

## Bank and cash readiness (2026-12-22)

Review of money accounts, statement import and bank reconciliation. Migration V875 (reopening a lock). Tests:
`BankCashReadinessIT`, `BankReconciliationReopenIT`, `BankStatementParserTest`, `Acc0BankReconciliationIT`.

**Reconciliation proof**

- Both sides of the proof are as of the statement day. A payment or ledger entry the bank shows on a later day is
  outstanding, although it is already matched; a statement line whose payment or entry is dated later is unrecorded.
- Ledger lines without a payment (transfers, expenses, settlements) that have not reached the bank are stated by the
  person reconciling. `GET /bank-reconciliation/ledger-items?bankAccountId&asOf` lists the unreconciled ones (newest 200);
  `inTransitLineIds` on `GET` and `POST /bank-reconciliation/statement` counts them as outstanding. A line that is matched
  or dated after the day is refused (400). The ids stay in the audit record of the sign-off. They are never counted by
  themselves, because an opening balance is also an unmatched ledger line. (An opening entry with a balance date, ADR-S108,
  is no longer listed: the bank shows it as its own opening balance.)
- A sign-off dated after the company's today is refused: a lock freezes the ledger through its day.
- A lock is refused (400) while a statement line up to its day is unmatched or partly matched, although the figures prove
  (month-end trial, 2026-12-23): it would freeze the month without the missing bank charge. `openStatementLines` on
  `GET /bank-reconciliation/statement` counts them. `acceptOpenLines: true` with a note of 10 characters or more accepts them.
- A line inside the locked days can be matched by hand to a payment or ledger line dated after the lock, and that match can
  be undone. The proof of the lock does not change: the line was not in the books on its day.
- `statementDate` is a calendar day stored as its last second, not a moment. The ledger is frozen through that day; it was
  converted to the company's clock, which froze the next day too in a company ahead of UTC.
- `GET /bank-reconciliation/lines/:lineId/ledger-candidates`, and `journalLineId` instead of `paymentId` on
  `POST /bank-reconciliation/lines/:lineId/match`, match a line by hand to a ledger line of the same size and direction.

**Reopening a locked reconciliation** (owner decision 2026-12-22, deviation: Nest has no locks)

- `POST /bank-reconciliation/statements/:id/reopen {reason}` (idempotent) reopens the latest lock of an account.
  `GET /bank-reconciliation/statements?bankAccountId` (`bank_account:read`) lists the locks, newest first (at most 100),
  with who locked and who reopened them.
- It is a new event on the lock, not an edit. The row keeps what it proved and gets `reopenedAt`, `reopenedBy`,
  `reopenReason` and the approval request. A database trigger refuses every other change, a second reopening and a delete.
  Every reader of the lock ignores reopened rows, so the freeze falls back to the lock before. Locking again adds a row.
- Refused: no reason or one under 10 characters, a lock that is not the latest, one already reopened (400); a closed or
  locked fiscal period, or a books lock date, on or after its day (400: the books rest on the reconciliation, so the period
  is reopened first). A lock posts no entries, so there is nothing to reverse.
- Permissions: view `bank_account:read`, match `bank_account:update`, lock `bank_reconciliation:approve`, reopen
  `bank_reconciliation:reopen`, approve a reopening `bank_reconciliation:reopen_approve` (named in the workflow step), audit
  `audit_log:read`. V875 gives the two new ones to Administrator and to the Finance Manager template only.
- Name roles, not only the permission, in the workflow step when few people hold `bank_reconciliation:reopen_approve`: the
  requester cannot approve, so a single holder could never reopen a lock.
- Approval is optional: a workflow for `bank_reconciliation_reopen` holds the reopening until somebody other than the
  requester approves it. The request amount is the account's ledger balance on the day in the company's currency, so a
  workflow can ask for it on large accounts only. One approval opens one lock once.
- Audit: a success is written with the lock it reopened (who, when, balances). Every refused attempt that reaches the
  service is written too, also one without the permission by a user who may see the reconciliation.
- The "Bank accounts reconciled" signature of the open periods it covered is withdrawn, with an audit record.
- Report `audit.reconciliation-reopenings`: reopenings and refused attempts with reason, user and approver, the statement
  lines changed and entries posted behind the lock afterwards, and the new lock. It flags accounts still open.

**Statement import**

- camt.053: `CdtDbtInd` is the direction of the entry, also when `RvslInd` is true. Pending entries (`PDNG`) are left out
  with a warning.
- CSV: an amount column beside a debit / credit marker column, and amounts written `50.00 DR`, take their sign from it.
- Excel (`.xlsx`, `.xls`; `format=excel`) is read like CSV, from the first sheet with a heading row. The content decides, not
  the chosen format. PDF, password-protected workbooks and XML other than camt.053 are refused with the reason.
- One date order and one decimal sign hold for a whole file. A date that can only be read one way decides (08/17 means
  month first); without one the day is first, with a warning; a mixture is refused.
- The file proves itself where it can: rows against the running balance, MT940 and camt.053 lines from the opening to the
  closing balance. A difference is a warning, shown in the preview.
- Transactions the bank marks failed, pending or declined are left out with a warning. A line of zero moves nothing and is
  left out. A row with both a debit and a credit, or a figure like `1.2E+07`, is skipped with a warning.
- MT940: blank entry dates, a currency letter after the mark and amounts without a comma are read; the line's day is the
  booking date. An impossible date skips that line only.
- A file about several bank accounts is refused. One about another account number than the chosen account's is a warning
  (last four digits only). The currency in a CSV heading or column is checked like that of MT940 and camt.053.
- Equal payments under one reference on one day are both kept. A file that overlaps locked days imports its new lines;
  only an unknown line inside the locked days is refused.
- Checked against 109 public sample files of other projects (among them ABN AMRO, ASN, Citi, ING, Knab, mBank, PostFinance,
  Rabobank, Sberbank, Triodos). No file of a customer's own bank has been tried yet.
- Two lines that share a bank reference but differ in day or amount (a payment and its fee) are both kept.
- The import needs a money account of the company (404) and the currency that account is held in (400), also when the file
  itself states another currency. `match` without `bankAccountId` is a 400.
- The reconciliation page has no importer of its own any more: it opens the bank import page for its account, so one file
  always gets the same line keys.

**Money accounts and screens**

- Create, change and removal of a money account are audited; of the account number only the last four characters are kept.
  An unknown currency is refused. An empty bank name or number clears it (a missing one stays, as in Nest).
- `POST /bank-accounts` needs a cash, bank or mobile-money account of the company (Nest checks nothing).
- `/accounts/cash-flow/:id/transactions` is ordered by posting date, so the running balance is the balance after that line,
  and takes `from` / `to`. Page numbers below 1 read as the first page; a page holds at most 200 rows.
- The overview's figures for today leave out reversed entries and their reversals, as the activity page does; the activity
  page totals do the same. A method paid straight into a bank account no longer asks for a settlement.
- The activity taxonomy names the sources that fell under "Other" (customer deposits, payroll payments, petty cash, tips,
  gift cards, rental deposits, tax settlements, opening balances and others).
- The accounts screens show a foreign account's balance in its own currency beside its book value. Its ledger does too:
  `foreignAmount` and `foreignRunningBalance` on `/accounts/cash-flow/:id/transactions` (null on a company-currency account
  and on one whose foreign balance is not designated yet; a revaluation moves only the book value).

## Opening entries and the two dates (ADR-S108, step 1)

[ADR](../adr/ADR-S108-opening-balances-and-migration.md). No Nest counterpart; nothing changes for a company without a
cut-off date.

- **`JournalEntry.balanceDate`** (V877, nullable): the position an opening entry describes, 00:00 on the cut-off date in
  the company's time zone. Every other entry leaves it empty. `postingDate` keeps its meaning and decides periods, locks,
  ledger balances and the tie-outs. Reports ask for the balance date to tell an opening balance from a movement, never for
  the type of the journal.
- **`PostingService.postOpening(request, balanceDate)`** is the only writer of that field. It is `post` with these
  additions: balance sheet accounts only, not before the cut-off date is reached, and the posting time is the balance date,
  or now when that day is closed. A replay answers with the entry that exists, as always. `reverse` copies the balance date.
- **Opening Balance Equity** (mapping `opening_balance_equity`, account 3900) is refused in every entry that is not an
  opening entry or the reversal of one: "Account 3900 Opening Balance Equity only takes the balances brought from the old
  books; choose another account". The migration remembers its account, so a later change of the mapping does not matter. The
  check looks it up only when an entry uses an equity account.
- **`OpeningEntries`** gives the four services that open balances their other side: Opening Balance Equity and the journal
  `OPENING` while the migration is open, else the `retained_earnings` mapping and the journal they used before.
- **`PeriodControlsService.lockThrough(day)`** moves the books lock forward to the day before the cut-off date, never back,
  with the checks and the audit row of the period controls. While an opening entry stands, `PUT /fiscal-periods/controls`
  answers 409 to a lock that is taken away or does not reach that day.
- **Constraint trigger `journal_entry_opening_lock`** (V878, `check_journal_entry_opening_lock()`): in a company with a
  cut-off date an ordinary entry dated before it is held against the books lock again when its transaction ends. It takes
  the company's row for that (`FOR SHARE`). The first opening entry holds the same row to look for such entries and to lock
  the books (`FOR NO KEY UPDATE`), so one waits for the other. An entry that finds its day locked fails with 40001, which
  answers 409 "Please retry"; the second try says that the books are locked. Entries from the cut-off date on take no lock,
  and foreign keys to the company do not wait for the first opening entry either. Without a cut-off date the check ends
  after one look at an index.
- **Time zone:** `TimeZoneLock` also refuses a zone that would move the balance date of a standing opening entry to another
  day. A zone further east keeps the day and is allowed; entries posted from then on use the new midnight. A cut-off date is
  refused (409) while the company's zone has a name that `journal_wall_clock` does not know (without `/`, except UTC), and a
  company with a cut-off date cannot change to one: the trigger above and I30 rely on that function.
- **I30 `opening_balances`** (nightly and live): the balance date of every opening entry that stands lies on the cut-off
  date, a reversal has that of its original, and both touch balance sheet accounts only; no other entry touches
  Opening Balance Equity; while an opening entry stands, no other entry lies before the cut-off date and the books are
  locked through the day before. Skipped in a company without a migration. That an entry is never posted before its balance
  date is a CHECK of the table.
- Tests: `OpeningMigrationIT`, `OpeningBalanceEntryIT`, `OpeningBalanceApprovalIT`; nothing else changes:
  `OpeningRegressionIT`, `OpeningRegressionSwitchedOnIT`, `OpeningRegressionNeighbourIT`.

### Old balances in reports (ADR-S108, step 2a)

The rules are in [section 11 of the ADR](../adr/ADR-S108-opening-balances-and-migration.md#11-old-balances-in-reports-step-2a).
An answer gets a new field, column or row only when old balances were posted in its period; otherwise it is what it was.

| Report | Where old balances of the period are |
|---|---|
| `GET /reports/accounting/trial-balance?from&to` | apart, in `oldBalances: {rows, totals, balanced}` |
| `…/account-ledger/{id}`, `…/cash-flow` | in `openingBalance` / `openingCash`; `oldBalances` is how much of it |
| `…/detailed` | in `opening`; `accounts[].oldBalances`, `totals.oldBalances`. With `journalId` that journal is listed as it is |
| `…/consolidated?statement=tb`, `/intercompany/consolidation?statement=tb`, `/analytic-dimensions/reports/trial-balance` | apart, in `oldBalances` |
| `GET /accounts/cash-flow/report` | in `summary.openingBalance`; `summary.oldBalances` |
| `GET /petty-cash-funds/{id}/statement` | in `openingBalance`; `oldBalances` |
| Customer and supplier statements (also PDF, portal, Sales → Statements) | in `openingBalance`; `oldBalances: {total, lines}` with the old number, date and due date of each; advances in `deposits.oldBalances` |
| Report centre: trial balance, account activity, deferred revenue | columns "of which old balances" beside the opening columns |
| Report centre: general ledger, cash book, customer and supplier ledger and statement, cash flow, changes in equity | a row "of which old balances" under the opening row, with a drill-down to the entries |
| Journal lines (report centre) | listed as a figure of their own under the lines |
| Journal register, `…/general-ledger`, audit reports | listed like every entry, as before |

- **`LedgerQueries`:** `MOVEMENTS` is the condition for events of a period, `OLD_BALANCES` its opposite, and
  `oldBalances(org, from, to)` the small second query (it uses the partial index of V877). `balances(…)` with a first day
  leaves old balances out, without one it is the ledger balance.
- **`LedgerAggregator`** (report centre) takes `Entries.MOVEMENTS`, `OLD_BALANCES` or `ALL`. A report on chosen journals or
  sources lists their opening entries as lines and does not add them to its opening figure.
- **Tax:** `TaxSettlementService.preview`, the VAT part of integrity check I11, `TaxReportService` and the withholding
  report compare events of the period only.
- **Bank reconciliation:** an opening entry is never offered as the ledger side of a bank line.
- **Audit lists** keep every entry. The usual size of an entry, from which "unusual amounts" is measured, is taken without
  old balances.
- Not covered yet: stock turnover and the stock ledger reports (step 6b); duplicate checks of old supplier bills (step 6a).
- Tests: `OldBalancesInReportsIT` (every report, three companies with the same business), `OldBalancesAreOpeningIT` (the
  example of the ADR in every ledger report), `OldBalancesElsewhereIT` (documents, views, consolidation, petty cash, bank,
  withholding), `StatementPdfTest`.

## Report Center page (`/reports`, 2026-12-25; web, no new routes)

One page with till sales, sold items, expenses, purchases and cash, for one period that all tabs share.

1. The cards, the count, the total and the CSV / PDF files come from the rows listed, in the company's currency. The PDF ends
   with the line of totals, also in the POS reports, which use the same table; the CSV holds rows only. A list is read to its
   end, page by page. With more than 10,000 rows the tab asks for a shorter period, and a list that cannot be
   read to its end is an error; the tab never shows the total of a part.
2. A refused or failed request is shown as that, never as an empty report; without a connection the tab says that nothing is
   saved for it on this device. A tab names the permission its figures need.

| Tab | Source and permission | What counts |
|---|---|---|
| Sales Report, Item Sales | `GET /pos/reports/sales-report`, `/pos/reports/sold-items`; `pos:reports` | till sales, in the views of the POS reports: subtotal + tax = total, refunds in a column of their own. All sales are in Sales Reports, to which the tab links |
| Expenses | `GET /expenses`; `expense:read` | approved and posted expenses, as in the expense reports (EXP-R5). Total = paid + outstanding |
| Purchases | `GET /procurement/purchase-orders`; `purchase_order:read` | every order but drafts and cancelled ones, as on the purchase dashboards. An order in another currency counts at its own rate, rounded per order; the payment status is the one of the order list |
| Cash Flow Summary | `GET /reports/accounting/cash-flow`; `report:accounting` | opening + net cash flow + effect of exchange rate changes = closing, with the part of the opening that is an old balance (ADR-S108) |
| Cash Flow Detailed | `GET /accounts/cash-flow/report`; `account:read` | every movement in the books on the cash, bank and mobile-money accounts. Money in − money out = net cash flow + exchange rate effect of the Summary. A transfer between own accounts is in both columns and named beside them |

The server sorts `GET /expenses` and `GET /procurement/purchase-orders` by time and then by id. Rows that were brought in
together can have the same time: without the id, a page could repeat a row of the one before and leave out another.

Tests: `PagedListOrderIT`, `web/src/pages/reports/report-rows.test.ts`.
