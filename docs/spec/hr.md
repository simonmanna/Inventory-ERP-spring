# HR and payroll — `hr`

| | |
|---|---|
| Phase | P7 |
| Nest source | `reference/nest-api/src/modules/hr` |
| Routes | 140 — full table: [generated/hr.md](generated/hr.md) |
| Feature flag | `ENABLE_HR` |
| Java package | `com.inventoryerp.hr` |

## Purpose

Departments, positions, employees (lifecycle, documents, transfers, PIN/user link), shifts and assignments, attendance and logs, timesheets, leave types/balances/requests, holidays, payroll (components, tax tables/brackets, periods, runs, items, payslips, bank payments), salary advances, loans, performance reviews, training, self-service and team views, reports.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| ~140 routes | see generated table |

## Business rules to reproduce exactly

1. Payroll calculation: gross → allowances → deductions → tax by bracket → net; rounding as Nest; run states and GL posting (HR accounts backfill script exists).
2. Leave balance accrual and request approval.

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

—

## Scheduled jobs

—

## Notes and pitfalls

- Split into PRs: org structure → employees → time (shifts/attendance/timesheets) → leave → payroll → loans/advances → reviews/training → self-service → reports.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [x] DTO records with Bean Validation mirroring class-validator rules
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/hr-*.json` — zero unexplained diffs
- [ ] Web screens for this module work against Spring (no console errors)
- [x] `docs/PORT_STATUS.md` updated

## Deviations

- **Company time zone ([ADR-S105](../adr/ADR-S105-company-time-zone.md), awaiting owner approval).** Attendance days,
  leave, contracts and reminders use the company's day.
- **Employees, departments and teams ([ADR-S104](../adr/ADR-S104-performance-goals.md) PR 1, approved 2026-12-19).** See
  "Organisation teams and the attendance check list" below. `GET /hr/employees` also takes `page` and `pageSize` (the
  web sent `pageSize` and got 50 people), `branchId`, `supervisorId` and `employmentStatus`, and finds a full name
  ("first last"). `POST/PATCH /hr/employees` check the branch and the line manager.

1. HP-0 (owner-approved plan, 2026-11-02): `POST /hr/payroll/runs` and `POST /hr/payroll/runs/:id/calculate` answer
   400 `Payroll period is locked` when the period status is `LOCKED`; Nest ignored the period status. Maker-checker
   and lock-on-approval apply only after an organisation saves payroll settings.
2. HP-4: `POST /hr/leave/balances/adjust` adds the delta as a decimal (Nest concatenated strings: "2.5" + 1 = "2.51",
   negative deltas 500). Item 1 of "kept on purpose" below no longer applies.
3. HP-2: runs calculated with engine v2 store whole overtime hours, include the period's last day and fill
   `bonusAmount`-type earnings as result lines; v1 runs keep the Nest behaviour (items 2 and 6 below).
4. R12 (accounting controls): `POST /hr/payroll/runs/:id/approve` answers 400 `Payroll run cannot be posted:
   deductions without a liability or receivable account — …` naming each unmapped component, before anything posts.
   Nest credited v1 "other deductions" (deduction components whose code has no PENSION / SSF / SOCIAL / INSURANCE),
   and v2 element deductions without a GL account, tax / statutory lines and statutory employer contributions without
   a payable and payroll-input deductions without a credit account, back to salaries expense — understating cost with
   no liability. v2 lateness still credits salaries expense (pay not earned). The posting date is unchanged.
   **Currency-aware payroll rounding (owner decision, 2026-11-17)** replaces the earlier 6-dp rule: payroll maths is
   `BigDecimal` at full precision (v1 no longer uses JS doubles; rates, hourly proration and tax bands keep full
   precision), and each line that leaves the calculation — every earning, deduction and employer contribution of a
   payroll item (v1 allowance / deduction rows and item columns, v2 result lines) — is rounded **once**, `HALF_UP`, to
   the pay scale when `POST /hr/payroll/runs/:id/calculate` stores the item. The pay scale is the functional currency's
   `Currency.decimalPlaces` (`Organization.currencyCode`; UGX 0, USD 2), or the saved `roundingScale` when that is
   coarser — never finer, so a UGX organisation that saved `roundingScale = 2` still pays whole shillings. Gross, total
   deductions and net pay are sums of the stored lines (net = Σ earnings − Σ deductions, never rounded on its own), a
   line computed from other lines (percentage components, PAYE on taxable pay, recoveries within what is left) uses
   their stored amounts, and run totals are sums of items. Payslips (PDF), bank payment lines (`totalAmount` = Σ
   lines), bank / mobile-money / WPS files, net-pay settlement, statutory remittances, cost-allocation debits (shares
   rounded to the pay scale) and the approval journal read those stored values and never round again; payroll-input
   credits / redirected debits count each input at its line amount. So Σ payslip net = Σ bank lines = the net-pay
   payable credit and Dr salaries = Cr net + deduction / statutory payables exactly, with no rounding line. Approval
   answers 400 `Payroll run amounts are not rounded to the currency's N decimal place(s); recalculate the run before
   approving it` for a run calculated before this rule or before a currency / scale change. Approved and paid runs are
   history and are not recomputed (their files and payslips show the stored decimals, not re-rounded). v2 runs now
   attach the inputs they pay to the run, as v1 does, so approval credits their accounts and marks them included.

## Same as Nest, kept on purpose (owner may want these fixed after parity)

1. `POST /hr/leave/balances/adjust` adds the delta to the stored Decimal by **string concatenation** (`Decimal + number`
   in JS): `0` + `2` stores `2`, but `2.5` + `1` stores `2.51`, and a negative delta (`"0-2"`) is a 500.
2. `HrPayrollItem.overtimeHours` is an `Int` column but receives `round(h·100)/100`; any non-whole overtime makes
   `POST /hr/payroll/runs/:id/calculate` fail with a 500 (Prisma rejects the float).
3. `GET /hr/attendance/summary` starts its window **30 days before** `from`; `GET /hr/reports/attendance-register`
   starts **6 days before** `from`.
4. `POST /hr/reviews` without `employeeId` answers **404** `employeeId is required`.
5. `GET /hr/team/today` uses the server-local (UTC) day, not the organisation's attendance day.
6. Payroll `date: { gte: start, lt: end }` excludes attendance on the period's last day.

## Notes

- Untyped bodies (`dto: any`) are taken as `Map` and never validated (Nest skips `any` metatypes); only the identity /
  lifecycle DTOs are typed.
- Shared helper `HrDb` mirrors the Prisma tenancy extension: org + soft-delete scope from the entity's Hibernate filters
  (the generated `SOFT_DELETE` / `ORG_SCOPED` sets), unfiltered includes, `_count`, JS `Number()` / `take` / `skip`.
- `HrPosAttendanceSubscriber` listens for `pos.pin.login` / `pos.pin.logoff` (bean only with `ENABLE_HR=true`).

## Track C additions (not in Nest)

### HR-1 recruitment and onboarding (built, unverified)

New controller `HrRecruitmentController`, service `HrRecruitmentService`, rules `HrRecruitmentRules`, migration V90.
Permission `hr:recruitment` (hire also needs `hr:employee`). Routes (22): `/hr/recruitment/openings` (list, get, create,
patch, delete, `{id}/status`), `/hr/recruitment/applicants` (list, get, create, patch, `{id}/stage`, `{id}/hire`,
`{id}/interviews`), `/hr/recruitment/interviews/{id}`, `/hr/onboarding/templates` (list, create, patch, delete),
`/hr/onboarding/tasks` (list, create, patch), `/hr/onboarding/employees/{employeeId}/generate`.
Applicant stages: applied → screening → interview → offer → hired, or rejected / withdrawn with a reason; `hired` is
reached only by the hire route, which creates the employee through `HrOrgService.createEmployee` and copies the active
onboarding templates. Screens: `/hr/recruitment`, `/hr/onboarding`.

### HR-2 contract records (built, unverified)

`HrContractController` (9 routes on `/hr/contracts`: list, `expiring`, get, create, patch, delete, `{id}/activate`,
`{id}/terminate`, `{id}/renew`), `HrContractService`, `HrContractExpiryJob` (01:20 daily), migration V91, permission
`hr:contract`. One active contract per employee (unique partial index, activation locks the employee row).
`HrEmployee.contractEndDate` follows the active contract. Screen: `/hr/contracts`.

### HR-3 configurable overtime (built, unverified)

`HrPayrollConfigController` (`/hr/payroll/overtime-rules`, 4 routes, `hr:payroll`), `HrOvertimeService`,
`HrOvertimeCalculator`, migration V92. `HrPayrollService.calculateRun` uses the employee's rule when one applies; with no
active rule the calculation is the Nest one. `overtimeHours` is an Int column: with a rule it stores the rounded hours.

### HR-4 performance review screen (built, unverified)

Screen `/hr/reviews` over the existing `/hr/reviews` routes; no backend change. `useHrReviews` also takes `take` / `skip`.

### HR-5 payroll cost allocation (built, unverified)

`HrPayrollConfigController` adds `GET/PUT /hr/payroll/cost-allocation-rules`, `GET /hr/payroll/runs/{id}/cost-allocation`,
`GET /hr/payroll/cost-report?from&to` (`hr:payroll`). `HrPayrollCostService`, pure `HrPayrollCostAllocator`, migration
V93 (`HrCostAllocationRule`, `HrPayrollCostLine`). `HrPayrollService.approveRun` calls `salaryDebits`: with rules the
salary debit becomes one line per (cost centre, branch), summing exactly to the old amount; without rules it is the Nest
line. Reversal deletes the run's cost lines; the journal reversal copies the tags.

### HP-0 payroll foundations (built 2026-11-02, ADR-S047)

Plan: `docs/roadmap/hr-payroll-plan.md`. `HrPayrollSetupController` (14 routes, `hr:payroll` to read, lock and
generate; `hr:payroll_settings` for settings, pay group writes, members and unlock), `HrPayrollSetupService`, pure
`HrPayCalendar`, migration V241 (`HrPayrollSettings`, `HrPayGroup`, unmapped columns `HrEmployee.payGroupId`,
`HrPayrollPeriod.payGroupId / paymentDate / lockedAt / lockedBy`).

| Route | Purpose |
|---|---|
| `GET/PUT /hr/payroll/settings` | Engine, statutory pack (`NONE`/`UG`/`AE`), proration basis, weekend days, hours/day, rounding scale, maker-checker, lock on approval |
| `GET /hr/payroll/statutory-packs` | Pack catalogue (`available: false` until HP-3) |
| `GET/POST /hr/payroll/pay-groups`, `GET/PATCH/DELETE /hr/payroll/pay-groups/{id}` | Pay groups, one default |
| `GET/PUT /hr/payroll/pay-groups/{id}/members` | Members (default group includes employees without a group); PUT moves employees in |
| `POST /hr/payroll/pay-groups/{id}/periods` | Generate a year's periods (idempotent) |
| `GET /hr/payroll/calendar?payGroupId&year` | Periods with HP-0 columns and their latest run |
| `POST /hr/payroll/periods/{id}/lock`, `/unlock` | Manual lock; unlock needs `reason`, refused while an approved/paid run exists |

Engine hooks in `HrPayrollService`: run on a group period pays only its members and defaults its payment date;
create / calculate refuse a `LOCKED` period; with saved settings, approve is refused (403) to the user who calculated
the run and locks the period; reversing an approved run reopens it. Without a settings row nothing is enforced.
Screens: `/hr/payroll/settings` tabs General and Pay groups. Tests: `HrPayrollSetupIT` (5), `HrPayCalendarTest` (3).

### HP-1 … HP-10 ERP-grade HR & payroll (built 2026-11-02, ADR-S048)

New tables are JDBC rows through `HrRows` (no JPA). All behaviour is opt-in: with no saved payroll settings (or
`engine = v1`) payroll is the Nest calculation.

| Phase | Controller (routes) | Service(s) | Migration |
|---|---|---|---|
| HP-1 compensation | `HrCompensationController` `/hr/compensation` (21) | `HrCompensationService`, `HrFormula` | V242 |
| HP-2 engine v2 | `HrPayrollOpsController` `/hr/payroll/runs/{id}/lines`, `/variance`, `/hr/payroll/inputs` | `HrPayrollEngineV2`, `HrPayrollCalculator` | V243 |
| HP-3 statutory packs | `/hr/payroll/statutory-rates`, `/hr/payroll/remittances`, `/remittances/pay` | `HrStatutory` (UG, AE) | V244 |
| HP-4 leave policies | `HrLeavePolicyController` `/hr/leave/policies`, `/accruals/run`, `/year-end`, `/encashments`, `/ledger`, `/count-days`, `/calendar` (11) | `HrLeavePolicyService` | V245 |
| HP-5 time to pay | `HrTimePayController` `/hr/time` (3) | `HrTimePayService` | V246 |
| HP-6 separation | `HrSeparationController` `/hr/separations` (11) | `HrSeparationService` | V247 |
| HP-7 pay out | `/hr/payroll/runs/{id}/bank-file`, `/settle`, `/payslips/email`, `/hr/payslips/{id}/pdf`, `/hr/employees/{id}/pay-info`, `/earnings/{year}[/pdf]` | `HrPayrollOpsService`, `HrPayslipPdf` | V248 |
| HP-8 self-service | `HrEssController` `/hr/me/*`, `/hr/profile-requests`, `/hr/claims` (21) | `HrEssService` | V249 |
| HP-9 talent | `HrTalentController` `/hr/talent` (19) | `HrTalentService` | V250 |
| HP-10 reports | `HrWorkforceReportsController` `/hr/analytics` (8) | `HrWorkforceReportsService` | — |

Jobs (`HrPayrollJobs`): base-salary sync 01:30 daily; leave accrual 02:00 on the 1st (year-end rollover on 1 January);
gratuity provision 23:00 on the last day of the month. Permissions `hr:compensation_approve`, `hr:separation`,
`hr:talent`. Screens: `/hr/compensation`, `/hr/payroll/operations`, `/hr/leave/policies`, `/hr/time/review`,
`/hr/separations`, `/hr/requests`, `/hr/me/requests`, `/hr/talent`, `/hr/analytics`.
Tests: `HrPayrollEngineTest`, `HrPayrollV2IT`, `HrPeopleOpsIT`, `HrAppraisalOwnershipIT`.

Appraisal scores belong to the appraisal (owner decision 2026-12-19). `POST /hr/talent/appraisals/{id}/submit` and
`POST /hr/me/appraisals/{id}/submit` answer 400 "Scores can only be given for the goals of this appraisal" or "… for the
competencies of this review cycle" for any other id, and write nothing. A goal of the same employee and cycle that was
cancelled or deleted after a draft was saved is left out. `POST /hr/talent/goals` and `/cycles/{id}/peers` answer 404
"Employee not found" for an employee outside the company.

**Goal score from closed scorecards** (ADR-S104 PR 4, V868, [performance.md](performance.md) section 14). A review cycle has
two new optional fields: `goalScoreSource` (`manager`, the default and the behaviour of every existing cycle, or
`performance`) and `goalPeriodType` (`week`, `month`, `quarter` or `year`, required with `performance`). In a `performance`
cycle the goal score of the self and manager appraisal comes from the employee's closed scorecards and cannot be typed.
`GET /hr/talent/appraisals/{id}` answers one new field, `performance`, with the scorecards counted, their average, the rating
and the score; it is null in a `manager` cycle and for a peer. The appraisal keeps the results it was scored with.

### Accounting Wave D4: payroll payments cannot post twice (2026-12-14, branch `phase/D-acct-d4`)

These routes are Track C additions (not in Nest), so this is a contract change of our own, approved by the owner with
the Wave D plan on 2026-12-14 (step D4, "retry safety").

1. **Three routes now require an `Idempotency-Key`**: `POST /hr/payroll/runs/{id}/settle`,
   `POST /hr/payroll/remittances/pay`, `POST /hr/separations/{id}/pay`. Without the header: 400 "An Idempotency-Key
   header is required for this operation so a retry can never charge twice." The same key replays the first answer.
2. **Two submits at once: the second gets a clear refusal.** Before, the "already paid" check ran before the
   transaction, so two requests sent at the same moment both passed it. What happened next (measured on the code
   before the fix):
   - Net pay and remittance: the second request failed on the unique index of `HrPayrollPayment` (one net-pay row per
     run, one remittance per period and code) with a generic 409. Nothing was posted twice.
   - Final settlement, payment: both requests were answered 201 "PAID". The journal's key kept the ledger to one entry.
   - Final settlement, approval: the journal was posted once (by its key), but the gratuity-provision movement row
     could be written twice.

   Now:
   - Net pay: the run row is locked and its status read again under the lock. The journal is keyed
     `payroll_payment:<run>` (it was keyed on a random id). A run is paid once in its life: a reversed run is never
     recalculated, the period gets a new run.
   - Remittance: the period and statutory code are locked and the schedule is read under the lock. The journal is
     keyed `payroll_remittance:<period>:<code>`.
   - Final settlement: the separation row is locked and its status read again, on approval and on payment.
   - The second request gets the existing message ("Only an APPROVED payroll run can be paid", "<code> for this
     period is already paid", "Only an approved settlement can be paid").
   - Payments cannot be voided today. If that is ever added, the payment after a void needs a new posting key (a
     sequence suffix, as expense accruals have), or the ledger would replay the voided entry's key.
3. **Web**: the three buttons on `/hr/payroll/operations` and `/hr/separations` send `money: true` to `useHrSend`,
   which uses `idempotentPost` (one key until the server answers).

Not changed: approving a payroll run. Two approvals at once are stopped by the unique payslip per run item (the
second request fails and rolls back); the journal key `payroll_run:<run>` was already in place.

Tests: `HrPayrollV2IT` (net pay and remittance: no key refused, two at once pay once, replay) and `HrPeopleOpsIT`
(final settlement). Both were red before the fix: a request without a key was accepted, and two payments of one
settlement at once were both answered 201.

### Accounting Wave D12: a paid payroll run is not reversed (owner-approved 2026-12-18)

**Deviation from Nest.** Nest's `reverseRun` accepts an APPROVED or PAID run and reverses its journal only. Since the
Track C payouts (HP-7 settlement, statutory remittances) post their own journals, reversing a run whose money had gone
out left those payments posted: net pay payable and the statutory payables kept a debit balance with nothing to clear
them (finding N1 of the Wave D review; the nightly check `payroll_net_pay` reports the net-pay part). The owner chose
on 2026-12-18 to refuse the reversal instead of reversing the payments with it.

- `POST /hr/payroll/runs/{id}/reverse` answers 400 when the run's net pay went out: status PAID, a net-pay payment
  (`HrPayrollPayment` NET_PAY), a payslip marked paid, or a bank payment file with status SENT or PAID. Message: "A paid
  payroll run cannot be reversed: its net pay has been paid or sent to the bank. Correct it in the next payroll run
  with a one-off earning or deduction."
- It also answers 400 when a statutory code the run carries was remitted for its period: "This payroll run cannot be
  reversed: NSSF for its period has already been remitted. Correct it in the next payroll run with a one-off earning
  or deduction." (the codes are listed).
- A bank file set back to GENERATED (the bank cancelled it) no longer counts. DRAFT and CALCULATED runs, and APPROVED
  runs with nothing paid, reverse as before. The message for other statuses stays Nest's ("Only APPROVED/PAID runs can
  be reversed").
- The run row and its period's remittance keys (the advisory keys `payRemittance` holds) are locked before the check,
  so a payment and a reversal sent at the same moment cannot both pass.
- Web: `/hr/payroll` already offered Reverse on APPROVED runs only; a refusal now shows its message.

Tests: `HrPayrollV2IT.paidRunIsNotReversed` (bank file sent, payslip paid, NSSF remitted: each refused, nothing undone)
and `engineV2Uganda` (a settled and remitted run is refused; before D12 its test reversed it as clean-up).

### Organisation teams and the attendance check list (ADR-S104 PR 1, 2026-12-20, V865)

Rules: [`performance.md`](performance.md), sections 3 and 7. No NestJS counterpart.

- **Teams** (`HrTeam`, `HrTeamMember`): any department can have teams with a leader, members and their first and last
  day. `GET /hr/teams[/{id}]` (`hr:read`); `POST/PUT/DELETE /hr/teams`, `…/{id}/members[/{memberId}]` (`hr:employee`).
  Sales teams are still edited on the Sales Teams screen; their organisation team follows in the same transaction
  (`HrSalesTeamLink`) and is read-only here. Screen: Human Resource → Teams.
- **Attendance check list**: `GET /hr/attendance/performance-summary` lists every employee of a period with working
  days, leave, off days, expected, present, absent and late days and what needs HR's attention;
  `…/performance-summary/{employeeId}` shows the same day by day. `GET/PUT /hr/attendance/performance-rules` holds the
  company's two answers (is a day without a record an absence; are shifts used) with who confirmed them. All
  `hr:attendance`. Screen: Attendance & Leave → Attendance Check. `GET /hr/attendance/summary` is unchanged.
- **Employee form**: line manager and branch can be chosen. Refused: yourself as line manager, somebody who already
  reports to you, an unknown person or branch. A transfer can change the branch.
- **Departments**: the list shows the manager, and the form chooses one from all employees.
- **Lists**: screens that offer a list of employees show up to 200 people (the server's limit for one page) instead of
  50. The new employee picker searches all of them.
- Tests: `HrAttendanceFiguresTest` (the examples of ATT-6, ATT-7, ATT-9, ATT-14), `HrAttendanceCheckIT`, `HrTeamsIT`.

## Side menu (2026-12-24)

Section **HR & Payroll**, one parent per job (sub-headings in brackets). Before, everything was in one list of 33 pages.

| Parent | Pages |
|---|---|
| Human Resource | HR Dashboard, My HR, My Pay & Requests, My Team; [Employees] Employees, Contracts, Documents, Employee Requests, Separations; [Reporting] HR Reports, Workforce Analytics; [Configuration] Departments, Teams, Positions |
| Attendance & Leave | Shifts, Attendance, Attendance Check, Timesheets, Leave, Holidays, Time Review; [Configuration] Leave Policies |
| Payroll | Payroll, Payslips, Advances & Loans, Payroll Operations, Compensation; [Configuration] Payroll Settings |
| Recruitment & Talent | Recruitment, Onboarding, Training, Performance Reviews, Performance Cycles |
| Performance & Goals | see `performance.md` |

`VITE_ENABLE_HR` hides the first four. `menu-guard.test.ts` guards the grouping.

## Status

140/140 routes (`HrController`, 11 services in `com.inventoryerp.hr.application`).
Tests: `HrRulesTest` (ports `hr-dates.spec.ts`, `hr-employee-projection.spec.ts`), `HrIT` (9 scenarios: org masters,
compensation redaction, identity spine + lifecycle (covers `hr-access.service.spec.ts` rules end to end), attendance
maths in the org zone, leave balance / overlap / approval stamping, timesheets, payroll calculate → approve (balanced
GL, payslips, loan / advance balances) → bank payment → reverse, documents / training / reviews / reports, and the
140-route authorization matrix). Parity scenarios and web screens not yet run against Nest.
