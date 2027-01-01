# Expenses — `expenses`

| | |
|---|---|
| Phase | P3b |
| Nest source | `reference/nest-api/src/modules/expenses` |
| Routes | 18 — full table: [generated/expenses.md](generated/expenses.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.expenses` |

## Purpose

Expense categories and expenses with approval, payment (from cash drawer, bank, or petty cash), void, audit trail and stats.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| categories | CRUD |
| expenses | CRUD, stats, meta/accounts, meta/suppliers, audit, approve, reject, pay (idempotent), void (idempotent) |

## Business rules to reproduce exactly

1. Status: draft → pending approval → approved → paid; rejected; void reverses GL and cash.
2. A register's cash-drawer account cannot pay an expense (nor fund an advance or a petty cash fund): the payment is
   refused with "<action> cannot use the drawer account of register <code>. Record it from that register's shift
   (pay-in, pay-out or banking)." Cash leaves a drawer only through the shift's pay-out. Payments from bank / cash
   accounts are refused when they would overdraw the account (treasury funds check).

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

`expense.*`

## Scheduled jobs

—

## Notes and pitfalls

- Web uses `web/src/lib/api/*` for expenses.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [x] DTO records with Bean Validation mirroring class-validator rules
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/expenses-*.json` — zero unexplained diffs
- [ ] Web screens for this module work against Spring (no console errors)
- [x] `docs/PORT_STATUS.md` updated

## Deviations

- **Expense number with its year (2027-01-01, owner approved):** `EXP-{year}-00001` instead of `EXP-00001`. The counter
  `expense:{year}` restarts every year as in Nest, but the number left the year out, so the first expenses of a new year got
  numbers of the year before and were refused. Existing numbers stay. A custom format must contain `{YYYY}` or `{YY}`.

- **Company time zone ([ADR-S105](../adr/ADR-S105-company-time-zone.md), awaiting owner approval).** Expense periods,
  schedules and the pipeline's ages use the company's day.
- **ADR-S051 (EX-0, owner-approved 2026-11-02): accrual recognition + partial payments.** An approved CREDIT
  expense posts Dr expense / Cr accounts payable (supplier as partner, source `expense_accrual`); its payments post
  Dr payable / Cr cash-bank. `POST /expenses/:id/pay` takes an optional positive `amount` (default = whole residual;
  more than the residual → `Payment amount <a> exceeds the outstanding balance of <r>`). Edits re-post the accrual,
  void / delete reverse it. Expenses approved before the change keep the pay-time Dr expense posting. Nest posts
  nothing until payment and always pays the full residual. Test: `ExpenseAccrualIT`.
- **ADR-S052 (EX-1 … EX-6, owner-approved 2026-11-02): expenses to ERP grade.** Additive fields on `Expense`
  (branch / department / cost centre / project, tax, currency, receipt no., due date, paid-by, claimant, capitalise,
  prepaid months) and `ExpenseCategory` (code, default tax / cost centre, receipt / approval rules, reimbursable,
  budget control, capitalise); allocation lines; status `RETURNED` with `POST /expenses/:id/return` and `/submit`;
  payer SoD pair `expense_payment`; GL budget check and spending limits (409 `EXPENSE_BUDGET_EXCEEDED` /
  `EXPENSE_LIMIT_EXCEEDED`); employee-paid expenses accrue to 2189. 55 Spring-native routes: `/expense-limits`,
  `/expense-settings`, `/expense-claims`, `/expense-advances`, `/petty-cash-funds`, `/expense-recurrences`,
  `/expense-prepayments`, `/expense-accruals`, `/expense-schedules/run`, `/expense-reports/*`. Nest has none of
  this; the 18 Nest routes keep their contract. Tests: `ExpenseControlsIT`, `ExpenseClaimsIT`, `ExpenseTreasuryIT`.

- **EXP-R (expenses readiness audit 2026-12-03, owner approved the plan 2026-12-04; Claude took the recommended
  default for D1–D4).** Audit: `docs/audits/2026-12-03-expenses-readiness-audit.md`.
  - **D1 VAT.** Expense input tax is in the VAT return (`tax.vat-return` / `tax.vat-summary` / reconciliation) and in
    `/reports/tax/summary|pack`, read from the `tax_receivable` lines the expense postings made (reversals net out),
    on their posting date. An expense tax amount needs a `taxId`, and that tax must be a recoverable VAT / GST / sales
    tax ("Choose the tax (taxId) the tax amount is for"; "An expense can only carry a recoverable input tax (VAT, GST
    or sales tax)").
  - **D2 petty cash counts.** `PettyCashFund.countTolerance` (V829, default 0). A custodian's own count whose
    difference exceeds it is held (`PettyCashCount.status = pending`, nothing posts) until someone other than the
    custodian approves (`POST /petty-cash-funds/:id/counts/:countId/approve`, posts the recorded difference) or
    rejects (`…/reject`). One pending count per fund. An inactive fund cannot be counted, replenished or spent from.
    Replenishment is capped at float − balance and refuses another fund as the source.
  - **D3 SoD.** The `expense_payment` pair is on for new organisations (existing ones unchanged). Advance disburse
    checks employee + requester + approver; refund checks the employee; void checks `document_reversal` (creator,
    approver, payers).
  - **D4 accruals.** `POST /expense-accruals` debits an active, postable expense account only; an unknown
    `categoryId` → 400 "Expense category not found".
  - Approvals: an approved expense whose amount rises or whose category / branch / department / cost centre /
    project / claimant / payer changes goes back through approval (accrual reversed); an approvals-inbox decision
    (`approval.decided`) applies to expenses and claims; after an inbox rejection `POST /expenses/:id/approve` is
    refused. Claim lines cannot be voided or deleted through `/expenses`. `supplierId` must be a live partner of the
    organisation.
  - Category ledger account must be an expense account, the capitalisation account an asset; a category with open
    expenses or live recurring templates cannot be deleted. `PATCH /expense-limits/:id` keeps scope fields not sent.
    Budgets are checked per debit account / branch / cost centre share.
  - Schedules: `/expense-recurrences/:id/run` and `/expense-schedules/run` require `Idempotency-Key`; the manual
    run refuses a future `asOf`; templates are changed or run by their owner or an expense approver; V830 unique
    `(recurrenceId, expenseDate)`; a prepaid release or accrual reversal whose date is in a closed period posts on
    the next open date (label "(period closed)").
  - Spend reports (`/expense-reports/summary`, `/trend`, `/capital-purchases`) count approved / posted expenses
    only; `/expenses/stats` keeps the Nest filter.
  - `GET /petty-cash-funds/:id/statement` of a foreign-currency fund is stated in the fund's currency, with base
    columns and `currencyCode`; expense reports use the organization's timezone.
  - Tests: `ExpenseIntegrityIT`, `ExpenseControlsReadinessIT`, `ExpenseScheduleReadinessIT`,
    `ExpenseReplayIsolationIT`.
- **ADR-S103 (fixed-asset ledger, 2026-12-08; ⚑ awaiting owner sign-off): capitalised expenses go to asset
  clearing.** This applies while the fixed-asset module is on, to a capitalised expense whose account the asset
  register carries: the `fixed_asset_valuation` mapping or an asset category's cost account. Such an expense debits
  *asset clearing* (the `suspense` mapping) instead. Recording the asset's acquisition (Dr cost / Cr asset clearing)
  then moves the amount to cost.
  - Before, the expense debited the cost account directly. The GL then held cost with no asset behind it, and
    recording the acquisition posted the cost a second time.
  - Other capitalisation accounts, and organizations without the module, are unchanged.
  - An edit re-posts through the same rule; a void reverses what was posted.
  - Test: `ExpenseReplayIsolationIT.capitalise`.

## Status

P3b: 18/18 Nest routes, plus the Spring-native EX / EXP-R routes (75 expense routes in all, incl. the two
EXP-R2 count decision routes). Readiness (EXP-R1…R5, PRs #149–#153): built and tested; production sign-off
pending the release gates in the audit. Tests: `InvoicingIT#expenses` (categories CRUD + ledger validation, CREDIT expense →
pay from bank 1200 → void, CASH expense paid on create, SoD 403 on self-approval, reject, soft delete,
list / stats / meta / audit), `InvoicingIT#tenantIsolation`, authorization matrix = 18 routes. Money routes
(`POST /expenses`, `/:id/pay`, `/:id/void`) require `Idempotency-Key`. Parity scenario:
`contract-tests/scenarios/expenses-lifecycle.json`.
