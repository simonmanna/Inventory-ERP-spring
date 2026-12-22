# Decision Center — specification (ADR-S107)

Module `decision` (`com.inventoryerp.decision`), extension without Nest counterpart. How it is built and why:
[ADR-S107](../adr/ADR-S107-decision-center.md). This document says **what it must do**, in numbered rules that the
tests cite. Each phase adds its own section; a phase is done when its gate passes and the owner has given the go.

Central question: *What decisions should I make today to improve the business over the next 3, 6 and 12 months?*

## Switching it on

- Installation: `ENABLE_DECISION_CENTER=true` (`app.modules.decision`, default `false`). Off: no routes, no menu.
- Organization: like every optional module (`ModuleAccess`): on where the organization has no module rows yet, or its
  `OrganizationModule` row is active, or the installation flag is set.
- Web: feature `decision` ("Decision Center", sidebar section in the Insights zone), hidden when the server did not
  boot the module.

## General rules (DC-RULE)

| Rule | Text | Test |
|---|---|---|
| DC-RULE-1 | The Decision Center never posts, never moves stock, never records a payment and never writes another module's tables. Drafts in other modules go through their services and stay draft. | `DecisionIsolationTest` (ArchUnit), `DecisionCenterIT.reconciliation` (books row counts unchanged) |
| DC-RULE-2 | Every figure says what it is: `kind = actual` (from the books), later `forecast` or `simulated`; they are never mixed in one series. | `DecisionCenterIT` (`kind`) |
| DC-RULE-3 | A frozen state is canonical JSON (sorted keys, decimals as plain strings without trailing zeros) with its SHA-256; the same state always gives the same hash. | `DecisionMathTest` |
| DC-RULE-6 | Every `Dc*` table has `organizationId` and row security `tenant_isolation`. | V880, V881; `DecisionCenterIT.securityAndSettings` |
| DC-RULE-7 | One append-only `DcAuditEvent` row per change of a Decision Center record (settings, cost classes, baselines; later scenarios and decisions). | `DecisionCenterIT.securityAndSettings` |

## DC-0 Foundation

### Routes

All under `/api/v1`, all `@RequiresModule("decision")`.

| Verb | Path | Permission | Returns |
|---|---|---|---|
| GET | `/decision/overview` | `decision:view` | Overview (DC-OV); financial blocks only with `decision:finance` |
| GET | `/decision/data-quality` | `decision:view` | Grade and findings of the books now (DC-DQ) |
| GET | `/decision/settings` | `decision:view` | Company settings (DC-SET) |
| PUT | `/decision/settings` | `decision:configure` | Changed settings |
| GET | `/decision/cost-classes` | `decision:finance` | Cost and deduction accounts with their cost class (DC-COST) |
| PUT | `/decision/cost-classes/{accountId}` | `decision:configure` | The changed row; `behaviour: null` returns to the default |
| GET | `/decision/baselines` | `decision:finance` | Frozen baselines, newest first (summaries) |
| POST | `/decision/baselines` | `decision:simulate` + `decision:finance` | 201, the new baseline's summary |
| GET | `/decision/baselines/{id}` | `decision:finance` | Summary, frozen state, data quality |
| POST | `/decision/baselines/{id}/verify` | `decision:finance` | Verification (DC-BASE-7) |

Errors (verbatim): `Baseline not found` (404), `Account not found` (404), `asOf must not be after today`,
`purpose must be one of manual, scenario, forecast, decision`, `The baseline is larger than 8 MB; choose …`,
`Only cost and deduction accounts have a cost class`, `behaviour must be one of variable_unit, variable_revenue, fixed,
step_fixed`, `directness must be direct or indirect`, `stepCapacity is required for step_fixed and only for step_fixed`,
`stepCapacity must be greater than 0`, `minimumCash must not be negative`, `discountRate must be at least 0 and below 1`,
`historyMonths must be between 12 and 60`, `staleDays must be between 1 and 365`, `retentionDays must be between 7 and
3650` (400).

### Baseline (DC-BASE)

| Rule | Text |
|---|---|
| DC-BASE-1 | `POST /decision/baselines` freezes the state now, or at `asOf` (not after today), for the caller's branches or the `branchIds` asked for within them. Purpose `manual` (default), `scenario`, `forecast` or `decision`. |
| DC-BASE-2 | The state holds `historyMonths` months of income statements (setting, default 24) up to and including the month of `asOf`; the month of `asOf` counts only up to that day. `schemaVersion` 1. |
| DC-BASE-3 | All figures come from the books through the reporting module (`ReportEngine.readContext`, `LedgerAggregator`): posted and reversed entries, base currency, the company's time zone, the caller's branch data scope. Income is credit − debit, costs debit − credit, in the statements' sections: revenue, deductions from revenue, net revenue, other income, cost of sales, gross profit, operating expenses, other expenses, net profit. |
| DC-BASE-4 | Cash is the balance of the cash-flow statement's cash accounts at `asOf`. |
| DC-BASE-5 | Receivables and payables are the open items at `asOf`, aged by due date (current, 1–30, 31–60, 61–90, over 90). |
| DC-BASE-6 | A state larger than 8 MB is refused, not stored. |
| DC-BASE-7 | `verify`: `intact` = the stored state still hashes to the stored hash; `ledgerUnchanged` = building the same baseline from the books today gives the same hash; otherwise `changedMonths` names the months whose net revenue or net profit moved (back-dated postings, reversals). |

**Gate evidence (DC-0):** `DecisionCenterIT.reconciliation` posts in three months and two branches through
`PostingService` and checks that each month's net revenue and net profit, per company and per branch, and the cash
balance equal `fs.profit-and-loss` and `fs.cash-flow` to the cent, besides hand-checked figures (month 0: net revenue
1,400, net profit 700; month 1: net profit 550; branch A 700, branch B −150; cash 6,450).

### Data quality (DC-DQ)

Checked on the books before any figure is calculated; the grade goes with every baseline and later result.

| Rule | Code | Severity | Condition |
|---|---|---|---|
| DC-DQ-1 | `HISTORY_SHORT` | critical / warning / info | fewer than 3 / 13 / 24 months with a posted entry |
| DC-DQ-2 | `STALE` | warning | no posted entry for more than `staleDays` days (setting, default 14) |
| DC-DQ-3 | `HISTORY_GAPS` | warning | months without a posted entry between the first and the last |
| DC-DQ-4 | `FUTURE_POSTINGS` | warning | posted entries dated after today (left out of every figure until their date) |
| DC-DQ-5 | `DRAFT_ENTRIES` | warning | draft journal entries dated up to today |
| DC-DQ-6 | `NEGATIVE_STOCK` | warning | stock lines with a negative quantity |
| DC-DQ-7 | `UNCOSTED_STOCK` | info | stock lines on hand without a cost |
| DC-DQ-8 | `OUTLIER_MONTHS` | info | complete months whose net revenue is more than 5 MADs from the median (at least 6 months) |
| DC-DQ-10 | `OPEN_OLD_PERIODS` | info | fiscal periods that ended more than 60 days ago and are still open |
| DC-DQ-9 | grade | — | D with any critical finding, C with two or more warnings, B with one warning, else A |

Day bounds are the company's days (ADR-S105), not UTC days.

### Cost classes (DC-COST)

| Rule | Text |
|---|---|
| DC-COST-1 | Each cost or deduction account has a behaviour (`variable_unit`, `variable_revenue`, `fixed`, `step_fixed`) and a directness (`direct`, `indirect`); `step_fixed` needs a capacity > 0, the others none. Income accounts have no cost class. |
| DC-COST-2 | Defaults follow the statement section: cost of sales → `variable_unit`, direct; deductions from revenue → `variable_revenue`, direct; operating and other expenses → `fixed`, indirect. |
| DC-COST-3 | An override in `DcCostClass` replaces the default; `behaviour: null` removes it. |
| DC-COST-4 | Every change is audited (DC-RULE-7). |

### Overview (DC-OV)

| Rule | Text |
|---|---|
| DC-OV-1 | Every figure is actual (`kind = actual`). Comparisons use complete months, never the running month against a whole one. |
| DC-OV-2 | Last complete month: net revenue, gross profit, gross margin, operating expenses, net profit, net margin; each with the month before and the same month last year, change in % of the comparison (one decimal), null when the comparison is zero or missing. |
| DC-OV-3 | Today: cash and bank, receivables, overdue receivables, payables, stock value. |
| DC-OV-4 | Cash runway = cash / average net loss of the last three complete months, in months; null when there is no average loss. |
| DC-OV-5 | Actual against the budget covering the last complete month (net revenue, expenses, net profit), through the statements' budget figures; null without a budget. |
| DC-OV-6 | Movers: the five income-statement accounts whose amount changed most (absolute) between the two last complete months; ties by code. |
| DC-OV-7 | Trend: net revenue, gross profit and net profit per month of the history; the running month marked `partial`. Branches: net revenue, net profit and margin per branch in the last complete month. |

### Settings (DC-SET)

| Rule | Text |
|---|---|
| DC-SET-1 | One row per company, written on first use with the proposed defaults: minimum cash 0, discount rate 15 % a year, 24 months of history (12–60), stale after 14 days (1–365), baselines kept 180 days (7–3650). Changes are audited. |

### Security (DC-SEC)

| Rule | Text |
|---|---|
| DC-SEC-1 | Each route needs its permission (table above); `DecisionCenterIT.authorizationMatrix` checks 403 without it for every route. |
| DC-SEC-2 | Without `decision:finance` the overview sends `financeVisible: false` and no financial block: data quality only. |
| DC-SEC-3 | Baselines and every figure follow the caller's branch data scope. |
| DC-SEC-4 | Administrators get all seven `decision:*` permissions (V880). |

### Screens

- `/decision` — Overview: last complete month KPIs, today's balances, revenue and profit by month, manager's brief,
  branches, actual against budget, largest changes, data quality. Without finance permission only data quality.
- `/decision/setup` — settings, baselines (freeze, check), how costs behave.

## DEMO data assessment (read-only, live database, 2026-12-22)

Checked with read-only queries on the live database, company DEMO:

- Posted ledger entries in **2026-11 (253)** and **2026-12 (267)** only: two months of history. The other live demo
  companies also have November and December 2026 only.
- One posted-and-reversed entry dated **2027-12**, a year ahead: `FUTURE_POSTINGS` reports it.
- Consequence: on DEMO the grade is D (`HISTORY_SHORT` critical) until there are three months, and no comparison with
  last year exists. The DC-3 gate ("backtest on real DEMO history") cannot be met with two months; it needs an owner
  decision (seed demo history, or accept a backtest on a test company with generated history plus DEMO once it has
  enough months).

## Deviations

| # | Deviation from the approved plan | Reason | Owner |
|---|---|---|---|
| DEV-1 | Migrations: V880 holds baselines and audit only, V881 settings and cost classes; scenarios, runs, jobs and data-quality checks come with the phases that use them (scenarios V882, forecasts V883, demand/customer V884, insights/health V885, decisions V886, advisor V887). | No table sits empty and untested; data-quality findings are computed on request in DC-0, nothing to store yet. | open |
| DEV-2 | `ReportEngine.readContext` builds a report context without the report permission check. | The Decision Center has its own permissions; a user with `decision:finance` but no report-centre permission must still see the overview. Read-only. | open |

## Owner sign-off table

Developers propose; the owner decides.

| Item | Proposed | Decision |
|---|---|---|
| Default cost classes (DC-COST-2) and step capacities | as DC-COST-2; capacities entered per account | open |
| Minimum cash | 0 | open |
| Discount rate for NPV | 15 % a year | open |
| History used | 24 months | open |
| Stale after | 14 days | open |
| Baseline retention | 180 days | open |
| Licence: is the Decision Center sold as its own licence feature? | not gated by the licence in DC-0 (web `core`) | open |
| Elasticity estimation thresholds (DC-1) | min observations, price variation, R² — proposed in DC-1 | open |
| Health formulas and weights (DC-5) | proposed in DC-5 | open |
| Risk score thresholds and labels (DC-4) | proposed in DC-4 | open |
| Decision Register approval roles (DC-6) | proposed in DC-6 | open |
| Data categories allowed to an external LLM (DC-7) | aggregates only | open |
| Forecasts visible outside finance? | no | open |
| Demo history for the DC-3 gate | see DEMO data assessment | open |
