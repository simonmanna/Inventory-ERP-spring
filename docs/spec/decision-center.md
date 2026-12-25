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
| DC-SEC-3 | Baselines and every figure follow the caller's branch data scope. A branch-limited user sees a baseline only when it was built for branches that all lie inside their scope; a company-wide baseline only for users without a branch limit (404 otherwise). |
| DC-SEC-4 | Administrators get all seven `decision:*` permissions (V880). |

### Screens

- `/decision` — Overview: last complete month KPIs, today's balances, revenue and profit by month, manager's brief,
  branches, actual against budget, largest changes, data quality. Without finance permission only data quality.
- `/decision/setup` — settings, baselines (freeze, check), how costs behave.

## DC-1 Scenarios and pricing

A scenario is a named set of assumptions against one frozen baseline. Every change of a draft is a new version; a run
stores the version, the baseline, the engine name and version, the result and its SHA-256, and can be verified at any
time. Nothing is written to the books.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| GET | `/decision/scenarios?status&kind` | finance | 200 | scenarios the caller may see, newest first, at most 200 |
| GET | `/decision/scenarios/templates` | view | 200 | `optimistic`, `realistic`, `pessimistic` business assumptions |
| POST | `/decision/scenarios` | simulate + finance | 201 | detail; freezes a baseline (purpose `scenario`) when none is given |
| POST | `/decision/scenarios/compare` | finance | 200 | 2–5 scenarios' latest run totals and `sameBaseline` |
| GET | `/decision/scenarios/{id}` | finance | 200 | scenario, assumptions, versions, latest run |
| PUT | `/decision/scenarios/{id}` | simulate + finance | 200 | new version (draft only) |
| POST | `/decision/scenarios/{id}/run` | simulate + finance | 201 | stored run with result |
| POST | `/decision/scenarios/{id}/preview` | simulate + finance | 200 | result of unsaved assumptions; stores nothing |
| POST | `/decision/scenarios/{id}/finalize` | approve + finance | 200 | scenario `final`, baseline pinned |
| POST | `/decision/scenarios/{id}/archive` | simulate | 200 | scenario `archived` |
| POST | `/decision/scenarios/{id}/copy` | simulate + finance | 201 | new draft with the same baseline and assumptions |
| GET | `/decision/runs/{id}` | finance | 200 | run with result |
| POST | `/decision/runs/{id}/verify` | finance | 200 | `resultIntact`, `baselineIntact`, `reproduced`, both hashes |
| GET | `/decision/pricing/products?baselineId&search&categoryId&lookbackMonths&limit` | finance | 200 | sales facts per product, best sellers first |
| GET | `/decision/pricing/products/{productId}/elasticity?baselineId&lookbackMonths` | finance | 200 | estimate with its fit statistics and the monthly history |
| GET | `/decision/pricing/elasticity-rules` | view | 200 | the estimation thresholds |

### Scenarios (DC-SCN)

| Rule | Text | Test |
|---|---|---|
| DC-SCN-1 | Business assumptions: `horizonMonths` 1–60 (default 12), `profile` `average` or `last_year`, `baseMonths` 1–24 (default 12), at most 50 drivers. Unknown fields are refused (400). | `ScenarioEngineTest.validation`, `DecisionScenarioIT.validation` |
| DC-SCN-2 | Drivers: `volume_pct`, `price_pct` (optional `elasticity` ±10), `deductions_pts` (±100 points of revenue), `unit_cost_pct`, `fixed_cost_pct`, `account_pct`, `account_amount` (an account of the baseline), `new_fixed_cost`, `new_income` (with a label). Percentages in (−100, 1000]. Each has `startMonth` and `rampMonths` (linear ramp). | `ScenarioEngineTest` |
| DC-SCN-3 | Base month: the average of the last `baseMonths` complete months that have any posting (a young company's empty months do not count; the as-of month counts only on its last day). Fewer than asked: warning `FEW_BASE_MONTHS`. `last_year` uses the same calendar month a year earlier and needs 12 such months, else `PROFILE_FALLBACK` and the average. The projection starts the month after the as-of date. | `ScenarioEngineTest.profile*`, `DecisionScenarioIT.businessFlow` |
| DC-SCN-4 | How each account moves (V = volume factor, P = price factor): revenue × V·P; `variable_unit` × V × unit cost factor; `variable_revenue` × V·P; `fixed` × fixed factor; `step_fixed` × fixed factor × ⌈100V / capacity⌉ ÷ ⌈100 / capacity⌉; other income unchanged; then account drivers. | `ScenarioEngineTest.behaviours`, `.stepFixed` |
| DC-SCN-5 | Price elasticity e on a price driver: V × ((1 + p) ^ e), computed with `StrictMath` to 12 significant digits. | `ScenarioEngineTest.elasticity` |
| DC-SCN-6 | Every month's P&L is rounded per section to 2 decimals HALF_UP; totals are sums of the rounded months. Break-even revenue and margin of safety are per average month. | `ScenarioEngineTest` |
| DC-SCN-7 | Results carry `kind: simulated`, the engine (`scenario`, `scenario-1`) and the base months used. | `DecisionScenarioIT.businessFlow` |
| DC-SCN-8 | Only a draft can be changed; each change is a new version with the assumptions' hash and an optional note. | `DecisionScenarioIT.businessFlow` |
| DC-SCN-9 | A run stores version, baseline, engine and version, assumptions hash, result and result hash. Preview stores nothing. | `DecisionScenarioIT.businessFlow` |
| DC-SCN-10 | Verify: stored result matches its hash; baseline matches its hash; recomputing from the stored baseline (business) or stored inputs (pricing) gives the same hash. | `DecisionScenarioIT.businessFlow`, `.pricing` |
| DC-SCN-11 | Finalize needs a run of the current version and pins the baseline (never purged). Archived scenarios cannot run. | `DecisionScenarioIT.businessFlow` |
| DC-SCN-12 | Copy creates a draft with the same baseline and assumptions. | `DecisionScenarioIT.businessFlow` |
| DC-SCN-13 | Compare: 2–5 scenarios that have been run, with `sameBaseline`. | `DecisionScenarioIT.businessFlow` |
| DC-SCN-14 | Templates are proposals the owner signs off (table below): optimistic volume +10, price +3, unit cost +2, fixed +3; realistic volume +3, unit cost +5, fixed +5; pessimistic volume −10, unit cost +10, fixed +8 (%). | `ScenarioEngineTest` |
| DC-SCN-15 | Scenarios, versions and runs: create, version, finalize, archive, copy are audited. Org isolation (404 for another company); list and baselines follow the caller's branch scope (DC-SEC-3). | `DecisionScenarioIT.isolation`, `BaselineScopeTest` |

### Pricing (DC-PRC)

| Rule | Text | Test |
|---|---|---|
| DC-PRC-1 | Pricing assumptions: `lookbackMonths` 1–24 (default 12), `returnsRestocked` (default true), `feePct`, `targetMarginPct`, 1–100 items (no duplicates; `newPrice` or `pricePct`, not both), optional cross effects between two items of the scenario. Rates ≥ 0 and < 100; elasticity ±10. | `PricingEngineTest.validation` |
| DC-PRC-2 | Facts per product from `SalesReportFacts.productMonths` over the complete months ending with the baseline's last complete month, in the caller's branch scope: sold, revenue, discount, tax, cost, returns (credit notes). A return's cost is the value of the goods that came back to stock; when none came back the customer kept them and their cost stays (zero return cost), as in the sales reports. | `SalesProductMonthsIT` |
| DC-PRC-3 | Today: price = (revenue + discount) ÷ sold, discount rate, return rate (cap 99 %), cost per unit, tax rate, units a month. No sales: list price and cost price, zero units, flag `NO_SALES`. Cost partly from the cost price: `ESTIMATED_COST`. | `PricingEngineTest`, `DecisionScenarioIT.pricing` |
| DC-PRC-4 | Economics: net sales S = P(1−d)·Q(1−r); fees f·S; cost c·Q(1−r) when returns are restocked, else c·Q; contribution = S − fees − cost; tax t·S shown apart, never as revenue. Default fee = variable-revenue cost accounts ÷ net revenue, last 12 complete months. | `PricingEngineTest.current` |
| DC-PRC-5 | Thresholds: minimum price = cost per kept unit ÷ ((1−d)(1−r)(1−f)); price for the target margin; maximum discount that keeps it; best discount (0–50 % in 0.5 steps) only with an elasticity. Flags `BELOW_MINIMUM_PRICE`, `TARGET_NOT_REACHABLE`, `ABOVE_COMPETITOR`. | `PricingEngineTest.thresholds`, `.flags` |
| DC-PRC-6 | Volume follows the price only with an elasticity: (paid₁ ÷ paid₀)^e, times cross effects; without one volume is held (`VOLUME_HELD`). Cross effects are user estimates (`CROSS_EFFECTS_ENTERED`). | `PricingEngineTest.elasticity`, `.crossEffects` |
| DC-PRC-7 | Elasticity estimate: log-log least squares on monthly price and volume; accepted only with ≥ 8 months, price variation (CV) ≥ 0.05, R² ≥ 0.5 and a negative slope; else the reason (`TOO_FEW_MONTHS`, `PRICE_TOO_STABLE`, `POOR_FIT`, `NOT_NEGATIVE`). Always shown with its statistics; never applied without the user choosing it. | `PricingEngineTest.estimator`, `DecisionScenarioIT.pricing` |

### Retention (DC-RET)

| Rule | Text | Test |
|---|---|---|
| DC-RET-1 | A nightly job (`app.decision.retention-cron`, default 03:40, ShedLock `decision-retention`, only where the module is on) deletes archived scenarios that were never final and not touched for `retentionDays`, then baselines older than `retentionDays` that are not pinned and that no scenario or run refers to; one audit event per purge. | `DecisionScenarioIT.retentionPurge` |

### Errors (verbatim)

`Scenario not found` · `Run not found` · `Scenario version not found` · `Baseline not found` · `Product not found` ·
`Only a draft scenario can be changed` · `Run the scenario before finalizing it` · `An archived scenario cannot be run` ·
`The scenario is already archived` · `Compare between 2 and 5 scenarios` · `Scenario <name> has not been run` ·
`kind must be business or pricing` · `Give the assumptions of the scenario's kind: business or pricing` ·
`Every product of a pricing scenario must exist` · `name is required (at most 120 characters)` ·
`horizonMonths must be between 1 and 60` · `profile must be average or last_year` · `baseMonths must be between 1 and 24`.

### Screens

- `/decision/scenarios` — list (status, kind), new scenario (business from a template, or pricing from a product),
  pick 2–5 to compare.
- `/decision/scenarios/:id` — assumptions on the left with a live preview (nothing stored), result on the right:
  totals, net profit by month (no change against the scenario), where the change comes from, break-even; pricing:
  products with today → scenario, thresholds and flags, elasticity estimate on request. Save version, run and save,
  verify, finalize, copy, archive.
- `/decision/scenarios/compare?ids=` — latest runs side by side.

### Gate evidence (DC-1)

Hand-calculated cases, all exact:

- Engine (`ScenarioEngineTest`), company with revenue 1,000, discounts −50, cost of sales 400, fixed 300, step cost 100
  (capacity 120 %), payment fees 20 (% of revenue), other income 10 a month: baseline net profit 140, break-even
  revenue 699.06, margin of safety 26.4 %. Volume +10 %, price +5 %, unit cost +2 %: revenue 1,155, discounts −57.75,
  cost of sales 448.80, opex 463.10, net profit 195.35; two months 390.70 against 280 (+110.70, +39.5 %). Volume
  +30 %: step cost 200. Ramp over 2 months: revenue 1,050 then 1,100; new cost 50 from month 3: opex 422 then 472.
  Price +10 % with elasticity −1: revenue 909.09.
- Pricing (`PricingEngineTest`): net sales 855, contribution 267.90 (31.3 %), tax 153.90; at price 11 with target
  40 %: minimum price 6.80, price for target 11.49, maximum discount 5.96 %; elasticity −1.5: volume factor 0.866784.
- API (`DecisionScenarioIT`), company with two months (revenue 1,400 and 1,750, cost 600 and 900, overhead 100 and
  300): base month net profit 625; volume +10 % → 707.50 a month, +247.50 over three months; verify reproduces;
  pricing a product without sales at cost 60 → minimum price 60.00, price for 30 % margin 85.71; books row counts
  unchanged.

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
| DEV-3 | The async job table `DcJob` comes with DC-3 (V883), not with DC-1 as the ADR first said. | DC-1 runs are synchronous and fast (tested budget < 1 s); a job table without a job would sit untested. | open |
| DEV-4 | `BusinessState.AccountLine` gained `stepCapacity` (schema version stays 1: DC-0 was never deployed). | Without it a step cost cannot be replayed from the frozen baseline, so verify could not reproduce a run. | open |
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
| Elasticity estimation thresholds (DC-PRC-7) | ≥ 8 months, price CV ≥ 0.05, R² ≥ 0.5, negative slope | open |
| Scenario templates (DC-SCN-14) | as DC-SCN-14 | open |
| Best-discount search range (DC-PRC-5) | 0–50 % in 0.5-point steps | open |
| Returned goods restocked by default (DC-PRC-4) | yes | open |
| Fee rate default (DC-PRC-4) | variable-revenue cost accounts ÷ net revenue, last 12 months | open |
| Health formulas and weights (DC-5) | proposed in DC-5 | open |
| Risk score thresholds and labels (DC-4) | proposed in DC-4 | open |
| Decision Register approval roles (DC-6) | proposed in DC-6 | open |
| Data categories allowed to an external LLM (DC-7) | aggregates only | open |
| Forecasts visible outside finance? | no | open |
| Demo history for the DC-3 gate | see DEMO data assessment | open |
