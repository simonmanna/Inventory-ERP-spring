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
| DC-RULE-8 | Balances from other books (ADR-S108) are open money, never business of a period. An old invoice or bill (`"sourceType" = 'opening_balance'`, `OpeningDocument`) is no sale, no purchase, no purchase price and no payment behaviour; it stays in open receivables and payables. A journal entry with a `balanceDate` is part of the opening amount, never a movement of the month it was posted in (`LedgerQueries.MOVEMENTS`): ledger figures come through `LedgerAggregator`, which applies it, and the module's own journal queries (manual-journal insight, months of history, last posting) apply it too. An old balance without a due date is open but never overdue (DC-CF-2, DC-BASE-5, DC-CUS-2). | `DecisionInsightIT.supplierPriceRise`, `CustomerScoringTest.oldBalanceWithoutDueDate`, `PlanningEnginesTest.oldBalanceWithoutDueDate` |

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
`kind must be one of business, pricing, cashflow, working_capital, expansion` · `Give the assumptions of the scenario's kind only` ·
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

## DC-2 Cash flow, working capital, expansion

Three more scenario kinds on the same versions, runs, verify, finalize and compare as DC-1: `cashflow`,
`working_capital`, `expansion` (request field `cashflow`, `workingCapital`, `expansion`). Their runs freeze the
company settings they used (minimum cash, discount rate) as inputs, so verify still reproduces after the settings
change. A final business scenario can become a **draft** budget.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| GET | `/decision/planning/position?baselineId&lookbackMonths` | finance | 200 | cash, ratios (DC-WC-1), aging, open totals, minimum cash, discount rate |
| POST | `/decision/scenarios/{id}/adopt-budget` | approve + finance + `budget:create` | 201 | the draft budget: id, lines, months, accounts left out, driver lines not budgeted |

All scenario routes of DC-1 take the three new kinds.

### Cash flow (DC-CF)

| Rule | Text | Test |
|---|---|---|
| DC-CF-1 | Assumptions: `horizonMonths` 1–24 (default 12), optional business drivers (`business`, horizon ignored), `collectionDays` / `paymentDays` 0–730 (default today's DSO / DPO), `delay` {`sharePct` 0–100, `days` 1–365}, `overdueCollectionPct` (default 100), `over90CollectionPct` (default 0), `minimumCash` (default the company setting), at most 100 items. | `PlanningEnginesTest.cashValidation` |
| DC-CF-2 | Open receivables and payables fall in the month of their due date (the open items give an ordinary document without one its own date; only a balance from other books has none: it counts as due now and is never overdue, `cashflow-3`); overdue and as-of-month items in the first month. Receivables overdue 1–90 days are collected at `overdueCollectionPct`, over 90 days at `over90CollectionPct`; the rest is reported as doubtful. | `PlanningEnginesTest.cashFlow` |
| DC-CF-3 | The P&L month by month comes from `ScenarioEngine.project` (the same projection as a business scenario): net revenue (with extra deductions) is collected, cost of sales paid as purchases, operating and other expenses paid in the month, other income received in the month. | `PlanningEnginesTest.followsDrivers` |
| DC-CF-4 | A flow of month i paid L days later: λ = L ÷ 30; the share 1 − frac(λ) lands ⌊λ⌋ months later, frac(λ) one month after that. What falls beyond the horizon is reported apart. | `PlanningEnginesTest.cashFlow` |
| DC-CF-5 | Book entries without cash are left out and reported apart (`nonCashCosts`, `nonCashIncome`): account code 5600, or an account name with depreciation, amortisation, stock adjustment, overhead absorbed, exchange gain / loss, revaluation, disposal, write-off / written off. This holds for other income too (`cashflow-2`; walkthrough 2026-12-23: DEMO's stock-count gain of 795 M was projected as cash every month). | `PlanningEnginesTest.cashFlow`, `.bookEntriesWithoutCash`, `DecisionPlanningIT.cashFlow` |
| DC-CF-6 | Late payers: `sharePct` of every collection (open and new) arrives `days` later. | `PlanningEnginesTest.delayShock` |
| DC-CF-7 | Items outside the P&L (equipment, loans in and out, tax, owner, asset sale, other): signed amount in a month or every month to `endMonth`. | `PlanningEnginesTest.cashFlow` |
| DC-CF-8 | Each column is rounded per month to 2 decimals; net = sum of the rounded columns; closing = opening + net. Tax on sales (VAT) is not projected. | `PlanningEnginesTest.cashFlow` |
| DC-CF-9 | Summary: lowest balance and month, months below the minimum, first such month, recovery month (first month at or above the minimum after the last month below it; none when the horizon ends below). | `PlanningEnginesTest.cashFlow`, `DecisionPlanningIT.cashFlow` |

### Working capital (DC-WC)

| Rule | Text | Test |
|---|---|---|
| DC-WC-1 | Period: from the first day of the first month with postings within the last `lookbackMonths` (1–24, default 12) to the as-of date. Balances at the as-of date from the ledger (receivable, inventory + work in progress, payable categories, frozen in the baseline). DSO = receivables × days ÷ net revenue; DIO = inventory × days ÷ cost of sales; DPO = payables × days ÷ cost of sales; CCC = DSO + DIO − DPO; one decimal HALF_UP — **the same figures as `mgmt.ratios` for the same period**. | `PlanningEnginesTest.ratios`, `DecisionPlanningIT.workingCapitalEqualsRatios` |
| DC-WC-2 | Targets in days (none = keep today): target balance = daily flow × target days; released = current − target (receivables, inventory) or target − current (payables). Reached linearly over `rampMonths` (0–24, default 3), the last ramp month takes the rounding rest. Carrying value = released × the company discount rate, a year. | `PlanningEnginesTest.targets`, `DecisionPlanningIT.workingCapitalEqualsRatios` |

### Expansion (DC-EXP)

| Rule | Text | Test |
|---|---|---|
| DC-EXP-1 | One project: type (branch, warehouse, hire, equipment, product, market, other), label, investment and its month, horizon 6–120 months (default 60), full monthly revenue, gross margin −100…100 %, monthly fixed cost, start month, ramp months (default 6) and first-month share, growth a year after the ramp (−50…200 %), working capital as % of a month's revenue (0–1200), residual value, discount rate a year (default the company setting). Before tax. | `PlanningEnginesTest.expansionValidation` |
| DC-EXP-2 | Revenue = full × ramp × growth (ramp = share + (1 − share) × k ÷ ramp months; growth compounds monthly after the ramp); profit = revenue × margin − fixed cost; cash = profit − change in working capital − investment, plus residual value and the working capital back in the last month. Break-even month: first month from which profit stays ≥ 0; payback month: first month the cumulative cash is ≥ 0 after its last negative month; ROI = net cash ÷ investment. | `PlanningEnginesTest.expansion`, `.growthAndWorkingCapital`, `DecisionPlanningIT.expansion` |
| DC-EXP-3 | NPV at the monthly rate (1 + r)^(1/12) − 1: the investment at the start of its month, every other flow at the end of its month. | `PlanningEnginesTest.npvTiming` |
| DC-EXP-4 | IRR: monthly rate by bisection (−99 % … +100 % a month), annualised, to 0.1 %; none when the NPV does not change sign. | `PlanningEnginesTest.npvTiming`, `.expansion` |

### Draft budget (DC-BUD)

| Rule | Text | Test |
|---|---|---|
| DC-BUD-1 | Only a **final business** scenario. Through `BudgetService.create` (the accounting module's own service and rules): one line per account and projected month on the account's normal side (contra revenue positive), rounded to 2 decimals; summary, inactive and not-budgetable accounts and negative months are listed, not written; driver lines without an account are listed as not budgeted; branch = the baseline's only branch, else none. The budget is created **draft** and stays draft until accounting approves it; the Decision Center never calls any other `BudgetService` method (ArchUnit). Audited (`adopt_budget`). | `DecisionPlanningIT.adoptAsBudget`, `DecisionIsolationTest.draftBudgetsOnly` |

### Screens

- `/decision/planning` — Financial planning: today's cash, DSO / DIO / DPO, money tied up, open documents from a
  chosen baseline; start a cash-flow, working-capital or expansion scenario; the planning scenarios.
- `/decision/scenarios/:id` — the editors and results of the three kinds; "Adopt as draft budget" on a final
  business scenario (needs `budget:create`).
- Compare shows cash at the end, lowest balance, months below the minimum, cash released, CCC, NPV, payback and
  largest cash need.

### Gate evidence (DC-2)

- `mgmt.ratios` equality (`DecisionPlanningIT`): company with receivables 2,150, inventory 500, payables 1,200, net
  revenue 3,150, cost of sales 1,500 over the period from its first month to today: DSO, DIO, DPO and CCC equal the
  report's `CURRENT` values for the same from/to. On live DEMO the same check needs a run against the live data (not
  done: no access from tests; to be checked in the browser after deployment).
- Cash flow (`PlanningEnginesTest`, hand-worked): opening 1,500, minimum 450 → May 510, June 420 (below), July 530,
  August 840; after the horizon 1,500 to collect and 400 to pay; doubtful 100; depreciation 200 left out. API:
  4,800 → 4,425 → 5,050 → 5,675; with minimum 5,000 the new run shows a deficit in month 1 and recovery in month 2,
  while the earlier run still verifies.
- Working capital: DSO 30.0, DIO 30.0, DPO 20.0, CCC 40.0; targets DSO 20 and DPO 30 release 1,500 (1,000 + 500)
  over 3 months, 225 a year at 15 %.
- Expansion: investment 12,000, ramp 50 % → 75 % → 100 %, margin 40 %, fixed 1,200 → break-even month 2, payback
  month 17, net cash 5,700, ROI 47.5 %, largest cash need 12,200; 1,000 now and 1,120 in a year at 12 % → NPV 0.00,
  IRR 12.0 %.
- Draft budget: volume +10 % → revenue line 1,732.50, cost of sales 825 for the first month, 9 lines, depreciation
  account (not budgetable) listed, the new "Guard" cost listed as not budgeted; budget status draft.

## DC-3 Forecasts and monitoring

Forecasts run as background jobs (V883). Every night at 04:10 each company that uses the module gets a forecast of
every series; a user with `decision:simulate` can start one at any time. Forecasts live in their own tables and are
never mixed with actual figures (rule 2): the screen draws them dashed with their 80 % and 95 % ranges.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| GET | `/decision/forecasts` | finance | 200 | the last forecast job and the latest forecast of every series |
| POST | `/decision/forecasts/runs` `{horizonMonths?}` | finance + simulate | 202 | the queued job |
| GET | `/decision/forecasts/runs/{id}` | finance | 200 | one forecast: methods tried, backtest per horizon, actuals so far |
| POST | `/decision/forecasts/runs/{id}/verify` | finance | 200 | recomputed from the frozen inputs; `intact` |
| GET | `/decision/forecasts/monitoring` | finance | 200 | per series: ended months against the forecast, live error, drift |
| GET | `/decision/jobs/{id}` | finance | 200 | a job's status and result |

Errors: `horizonMonths must be between 1 and 24` (400) · `A forecast run is already queued or running` (409) ·
`Forecast not found` (404) · `Job not found` (404).

### Jobs (DC-JOB)

| Rule | Text | Test |
|---|---|---|
| DC-JOB-1 | A job is a `DcJob` row: queued → running → done / failed. One forecast job queued or running per company. | `DecisionForecastIT.forecastJob` |
| DC-JOB-2 | A worker takes the oldest queued job (`FOR UPDATE SKIP LOCKED`, so several instances can poll) with a new lease token and an expiry of 10 minutes, and runs it in the job's company; a company without the module fails its job. | `DecisionForecastIT.forecastJob` |
| DC-JOB-3 | Every minute (ShedLock) jobs whose lease expired go back to the queue; after 3 attempts the job fails with `The job did not finish in time`. | `DecisionForecastIT.leaseTakeover`, `.failsAfterThreeAttempts` |
| DC-JOB-5 | A failed job keeps a rule's own message (`ApiException`, `IllegalArgumentException`); any other error shows "The run stopped on an unexpected error. It is recorded in the server log under job {id}." and the stack trace goes to the server log. One scores run refreshes every page it feeds (demand, customers, Action Board, insights, health, overview). | `DcJobRunnerTest.userMessage` |
| DC-JOB-4 | Fencing: the forecast is computed first, then written in one transaction that first locks the job row **by its token**; a worker whose lease was taken over writes nothing. | `DecisionForecastIT.leaseTakeover` |

### Forecasts (DC-FC)

| Rule | Text | Test |
|---|---|---|
| DC-FC-1 | Monthly series of **complete months only** (the current month waits until it ends), up to 48 months; leading months without activity are dropped per series. A run freezes the history it read, the data-quality grade and the horizon (`inputs` + SHA-256); verify runs the engine again on them. | `ForecastEngineTest.deterministic`, `DecisionForecastIT.forecastJob` |
| DC-FC-2 | Series: net revenue; gross and net profit; cash and bank at month end; costs by behaviour (variable per unit, variable with revenue, fixed, step fixed — the DC-0 cost classes); net revenue per branch (when more than one); sales (net of returns) of the top 8 product categories and units (net of returns) of the top 10 products of the last 12 months. | `DecisionForecastIT.forecastJob` |
| DC-FC-3 | Methods: naive, seasonal naive (12), Holt (level + trend; start level = first value, trend 0 — the recursion of manufacturing's `DemandForecastCalculator`, which is unchanged), Holt-Winters additive and multiplicative (season 12; multiplicative only for a series above zero in every month). Smoothing parameters from a fixed grid by the lowest one-step squared error, first grid point on ties. | `ForecastEngineTest.holtMatchesManufacturing`, `.multiplicativeNeedsPositive` |
| DC-FC-4 | A method is tried only when it can be backtested from at least 6 origins (naive 7 months, Holt 10, seasonal naive 18, Holt-Winters 30). All tried methods are backtested on the same origins (from the longest training need to the last month), refitted at every origin. | `ForecastEngineTest.handWorkedAccuracy`, `.seasonalSeries` |
| DC-FC-5 | Choice: the lowest mean absolute error over 1–3 months ahead. The benchmark is seasonal naive when it can run, else naive; a method must beat it strictly, else the benchmark is shown with the reason `BENCHMARK_NOT_BEATEN`. | `ForecastEngineTest.benchmarkNotBeaten` |
| DC-FC-6 | Stored per method and horizon: number of tests, MAE, WAPE (Σ\|error\| ÷ Σ\|actual\|), MASE (MAE ÷ mean seasonal difference of the history, one-step difference under 13 months), 80 % and 95 % coverage. Coverage is out of sample: each origin's range uses only errors whose month was known at that origin (at least 5). | `ForecastEngineTest.handWorkedAccuracy` |
| DC-FC-7 | Ranges: point + the 2.5/10/90/97.5 % quantiles (type 7) of the chosen method's backtest errors at that horizon; past the last horizon with 5 errors, that horizon's quantiles × √(h ÷ h'). Series that cannot go below zero (revenue, costs, sales, units) are cut at zero. | `ForecastEngineTest.intervalWidening` |
| DC-FC-8 | Withheld (no figures): data grade D, fewer than 7 months, or no activity. Low reliability (shown with a label): less than 24 months, grade C, WAPE one month ahead above 50 %, or 80 % coverage one month ahead below 60 %. | `ForecastEngineTest.withheld`, `.systematicErrorsLabelled`, `DecisionForecastIT.withheldAndIsolated` |
| DC-FC-9 | Each night's run records the actual of every forecast month that has ended, and refreshes it for late postings while the month is one of the last 3 ended ones. Forecast against actual pairs each ended month with the forecast made most recently before it. | `DecisionForecastIT.actualsAndDrift` |
| DC-FC-10 | Drift: the actual outside the 80 % range in each of the last 3 tracked months. Alert type `forecast_drift` ("Forecasts off track", daily scan, bell + e-mail, monthly repeat, to `decision:finance`). | `ForecastEngineTest.drift`, `DecisionForecastIT.actualsAndDrift` |
| DC-RET-2 | A forecast run superseded by a newer run of the same series and first month is removed after 7 days (one run per series and month stays for DC-FC-9); finished jobs after the retention period. | (retention job; rule in `DcRetentionService`) |

### Screens

- `/decision/forecasts` — Forecasts: one card per series (company, costs, branches, categories, products) with actuals
  solid, the forecast dashed with 80 %/95 % bands, the reliability label and its reasons, backtest error a month
  ahead; details show the methods tried, accuracy per horizon and a reproducibility check; "Forecast against actual"
  lists live error, coverage and drift. Run now (months ahead 6/12/18/24) for `decision:simulate`; the page polls
  while a job runs.

### Gate evidence (DC-3)

- Hand-worked backtest (`ForecastEngineTest.handWorkedAccuracy`, series 10, 20, …, 100): naive one month ahead
  6 tests, MAE 10.00, WAPE 0.1333 (60 ÷ 450), MASE 1.0000, 80 % coverage 1.0000 (one out-of-sample check); two months
  ahead MAE 20.00, WAPE 0.2500, MASE 2.0000; three months MAE 30.00, WAPE 0.3529; Holt beats naive.
- Holt equals manufacturing's weekly Holt (α 0.3, β 0.1) to 1e-4 on the same data.
- Seasonal series (36 months, trend + season + noise): Holt-Winters chosen, beats seasonal naive, reliability ok. The
  same series without noise: Holt-Winters chosen but its errors repeat, 80 % coverage 57 % → `INTERVALS_TOO_NARROW`,
  low reliability (unreliable forecasts are labelled, not hidden as plain numbers).
- API (`DecisionForecastIT`, 30 months of postings): five methods tried, 6 backtest origins; month-end cash series
  equals capital + Σ(revenue − cost − overhead); verify intact; a stale worker writes nothing after a lease takeover;
  three ended months recorded with the ledger's revenue and drift raised as an alert; a company with two months of
  books gets every series withheld; nothing posted.
- **Not done — needs the owner:** the backtest on **real DEMO history**. Live companies have postings for Nov–Dec 2026
  only (see the DEMO assessment below): every DEMO series would be withheld (fewer than 7 months, grade D). Options:
  (a) accept the synthetic gate for now and re-run the backtest report on DEMO once it has 13+ months; (b) load a
  realistic multi-year history into a separate demo company and report on it. No demo data was loaded.

## DC-4 Demand and customer intelligence

A scoring job (V884, job kind `scores`) works out demand per product and scores per customer every night at 04:10
with the forecasts (one job of each kind per company), or when a user with `decision:view` + `decision:simulate`
starts one. The screens read the latest finished job. Nothing is posted; a reorder suggestion becomes a purchase
request only as a **draft**, through procurement's own `PurchaseRequestsService.create`.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| POST | `/decision/intelligence/runs` | view + simulate | 202 | the queued scoring job |
| GET | `/decision/demand?status=` | view | 200 | last job, as-of date, count per status, up to 1 000 products (most urgent first) |
| POST | `/decision/demand/requisition` `{lines:[{productId, quantity}], note?}` | approve + `purchase_request:create` | 201 | the draft purchase request |
| GET | `/decision/customers?band=&segment=` | customers | 200 | last job, as-of date, count per risk band and segment, up to 1 000 customers |
| GET | `/decision/customers/{partnerId}` | customers | 200 | one customer: points, factors and the documents behind them |

Errors: `A scoring run is already queued or running` (409) · `Customer score not found` (404) ·
`Choose at least one product` (400) · `Each product may appear once` (400) · `Product not found` (404); the body
rules (1–100 lines, quantity above zero, note up to 500) answer 400 as every route does.

### Demand (DC-DEM)

| Rule | Text | Test |
|---|---|---|
| DC-DEM-1 | Products: stockable and consumable, not deleted, with stock, a sale in the last 180 days, or an active replenishment rule. On hand = all non-virtual locations; reserved = active reservations; available = on hand − reserved. Per product, all warehouses together (DEV-8). | `DecisionIntelligenceIT.demandAndRequisition` |
| DC-DEM-2 | Pace = units sold less returned in the last 90 days (the sales facts of the sales reports) ÷ 90, never below 0. Cover days = available ÷ pace (0 when nothing is available); stock-out date = as-of + ⌊cover⌋. No pace → no cover and no date. | `DemandEngineTest.enoughStock`, `.stockoutRisk`, `.outToday` |
| DC-DEM-3 | With active replenishment rules: their summed min / max / reorder quantity and the inventory module's own `ReplenishmentCalculator.suggest`; reorder point = min; lead time = the longest rule lead time. Without: lead time 14 days, reorder point = pace × (lead time + 7), and at or below it order up to pace × (lead time + 30), whole units rounded up. | `DemandEngineTest.rule`, `.stockoutRisk` |
| DC-DEM-4 | Status, first that applies: runs out before a delivery (selling and cover < lead time) · order now (suggestion > 0) · not selling (stock, no sale in 180 days) · too much stock (above the rules' max, or cover > 365 days) · slow moving (cover > 180 days) · fine. | `DemandEngineTest.dead`, `.overstockAndSlow` |
| DC-DEM-5 | ABC by stock value (the valuation service's quant value) at 80 / 95 % with the inventory module's `AbcClassifier`. | (classifier tested in inventory) |
| DC-DEM-6 | "Create draft purchase request": one line per chosen product (each once), quantity in the product's base unit, delivery location and preferred supplier from its rule when the product has exactly one; `demandSource` `reorder`, `demandRef` `decision:<job>`. Only `PurchaseRequestsService.create` is called (ArchUnit: no other method of it); the request stays a draft for procurement to submit and approve. Audited `draft_requisition`. | `DecisionIntelligenceIT.demandAndRequisition`, `DecisionIsolationTest.draftRequisitionsOnly` |
| DC-RET-3 | Scoring jobs and their demand and customer rows are removed after 7 days, except the newest finished one (the one the screens show), which no retention rule removes. | `DecisionIntelligenceIT.retention` |

### Customers (DC-CUS)

Scores are **rule-based assessments**, not ratings or probabilities; the screen says so and every score keeps its
points, factors and documents.

| Rule | Text | Test |
|---|---|---|
| DC-CUS-1 | Customers with a sale in the last 24 months or an open receivable. Paid invoices = sales invoices (documents) and POS invoices paid in full, due in the last 365 days; the day paid = the latest valid payment allocated to it or deposit applied to it (DEV-9). | `DecisionIntelligenceIT.customerScore` |
| DC-CUS-2 | Late-payment risk points, 0–100, from at least 3 paid invoices (else "not enough history"): average days late weighted by amount (early = 0) 0 → 0, 1–15 → 10, 16–30 → 20, 31–60 → 30, over 60 → 40; share paid late × 20; share of today's open receivable overdue × 20; any item over 90 days overdue +10; paying later than before (invoices due in the last 90 days late on average > 10 days longer than the earlier ones, 2+ of each) +10. Bands: < 25 low, < 50 medium, < 75 high, else very high. | `CustomerScoringTest.riskPoints`, `.insufficient`, `DecisionIntelligenceIT.customerScore` |
| DC-CUS-3 | Credit in 30 days = exposure now (the credit module's own figure) + average monthly sales of the last 3 complete months − open items due within 30 days × the share paid on time; over the limit when the effective limit is above 0 and the projection exceeds it. | `CustomerScoringTest.creditProjection` |
| DC-CUS-4 | Buying rhythm (3+ purchase days in 24 months): days since the last purchase ÷ median days between purchases; ≤ 1.5 buying as usual, ≤ 3 overdue for a purchase, else stopped buying. | `CustomerScoringTest.churn`, `DecisionIntelligenceIT.customerScore` |
| DC-CUS-5 | Profit expected, next 12 months = gross profit of the last 12 months × 1 / 0.5 / 0 by buying rhythm; none without enough history. | `CustomerScoringTest.churn` |
| DC-CUS-6 | RFM among customers who bought in the last 12 months: recency, purchase days and net sales each 1–5 = 1 + ⌊5 × customers strictly worse ÷ customers⌋ (max 5). Segments, first that applies: best (all ≥ 4), loyal (F ≥ 4), new (F = 1, R ≥ 4), at risk (R ≤ 2, F ≥ 3), lost (R = 1), regular; others "no purchase in 12 months". | `CustomerScoringTest.rfm` |
| DC-CUS-7 | Evidence: the 5 latest-paid late invoices (most days late first) and the 5 oldest overdue items, each linked to its document. | `DecisionIntelligenceIT.customerScore` |

### Screens

- `/decision/demand` — Demand planning (`decision:view`): status chips with counts, a table (available, a day, days
  left, runs out, suggested order, stock value, ABC); a row opens "why" (pace, available, rule or assumed lead time,
  last sale). With `decision:approve` + `purchase_request:create`: tick products, edit quantities, "Create draft
  purchase request".
- `/decision/customers` — Customer intelligence (`decision:customers`): risk and segment filters with counts, the
  number that may pass their limit in 30 days, a table (risk, owed now, credit in 30 days, buying, sales, profit
  expected, segment) and a side panel with the points, credit figures and the documents behind the score.

### Gate evidence (DC-4)

- Stock-out by hand (`DemandEngineTest`): 180 sold in 90 days, 100 on hand, 10 reserved → 2 a day, 45 days, out on
  as-of + 45, reorder point 42, nothing to order; 20 on hand → 10 days < 14 → runs out before a delivery, order
  88 − 20 = 68; rule min 50 / max 120, 40 on hand → order 80 (inventory's own rule), lead time 5.
- API (`DecisionIntelligenceIT`): 45 units invoiced today, 10 on hand → 0.5 a day, 20 days, out on today + 20, reorder
  point 10.5, order 12; the draft purchase request is `draft` with `demandSource` `reorder` and `demandRef`
  `decision:<job>`.
- Customer score reconciled to its documents: invoices of 300 / 200 / 400 / 500 paid 10 days late, on time, not yet,
  20 days late → average 13.0 days (10 points), 2 of 3 late (13), all 400 open overdue (20), nothing over 90 days, no
  trend → **43, medium**; purchases 30, 20, 10 days apart, 40 days since → median 20, ratio 2.00, overdue for a
  purchase; evidence lists the two late invoices and the overdue one (20 days); exposure equals `CreditService`.
- Hand-worked points (`CustomerScoringTest.riskPoints`): 20 + 16 + 6 + 10 + 10 = 62, high; credit projection
  1 500 + 400 − 1 000 × 0.2 = 1 700.
- Nothing posted (journal, stock ledger, payments unchanged by a scoring run); another company sees no scores and
  cannot order DEMO's products (404); authorization matrix for every route; 409 on a second run while one is queued.

## DC-5 Insights and Business Health Scorecard

The nightly scoring job (DC-4) goes on to find insights and fill in the health scorecard (V885), from the same
baseline as the overview and the demand and customer rows of the same run. Findings are things to look into, not proof
of a fault; the scorecard is a rule-based assessment, not a rating. Nothing is posted.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| GET | `/decision/insights?kind=&severity=` | view | 200 | last job, as-of date, count per kind, the findings the caller may read (most severe first) |
| GET | `/decision/health` | view | 200 | the latest scorecard: overall (today's weights), coverage, weakest areas, last month's overall, areas with KPIs |
| GET | `/decision/health/weights` | view | 200 | area → weight |
| PUT | `/decision/health/weights` `{weights:{area: 0–100}}` | configure | 200 | the weights after the change |

Errors: `Unknown area: <area>` (400) · `Each weight must be between 0 and 100` (400) · `At least one weight must be
above 0` (400).

### Insights (DC-INS)

| Rule | Text | Test |
|---|---|---|
| DC-INS-1 | Unusual = the latest complete month against the same figure's previous up to 12 complete months (from the company's first active month): at least 6 of them; robust z = (latest − median) ÷ (1.4826 × MAD), or 1.2533 × mean absolute deviation when the MAD is 0; beyond 3.5 in the watched direction **and** a move of at least the materiality. A flat history flags any material move. | `AnomalyEngineTest`, `DecisionInsightIT.minimumSampleAndIsolation` |
| DC-INS-2 | Materiality = 1 % of the average monthly net revenue of the last 12 complete months (at least 1). Severity critical when the move is 10 × the materiality or more, else warning. | `DecisionInsightIT.insightsAndHealth` |
| DC-INS-3 | Unusual figures: expenses per operating / other expense account (`EXPENSE_SPIKE`); discount and returns shares of gross sales (`DISCOUNT_SPIKE`, `RETURNS_SPIKE`, materiality as a share of the month's gross sales); stock written off or adjusted down, net of adjustments up (`STOCK_LOSS_SPIKE`); a supplier's bill price for a product against its own earlier bills in 12 months, at least 4 earlier and a rise of at least 10 % (`SUPPLIER_PRICE_RISE`, top 10); manual entries to cash, bank or revenue — the definition of the suspicious-transaction report — per month, materiality 3 entries (`MANUAL_JOURNALS`, DEV-13). | `DecisionInsightIT.insightsAndHealth` |
| DC-INS-4 | Profit leakage over the last 3 complete months: products under a 20 % gross margin with net revenue of at least the materiality (`LOW_MARGIN_PRODUCT`, critical below 0 %, impact = shortfall to the target); products whose discount share is above twice the company's and above 10 % (`DISCOUNT_EXCESS_PRODUCT`); top 10 each by impact. Stock written off of at least 3 × the materiality in 3 months (`STOCK_WRITE_OFFS`). | (rules; engine tested) |
| DC-INS-5 | `LOSS_BRANCH`: a branch with a net loss in each of the last 3 complete months; impact = the losses. | (rule) |
| DC-INS-6 | `UNPROFITABLE_CUSTOMER` (from the DC-4 scores): sales but no gross profit in 12 months, or a high / very high payment risk with more overdue than 12 months' gross profit; top 10. | (rule) |
| DC-INS-7 | Early warnings: cash and bank now under the minimum cash, or the latest cash forecast's point (critical) or 80 % low end (warning) under it in a coming month (`CASH_BELOW_MINIMUM`); from day 7 of a month, expenses at the month's pace over 105 % of the month's budget (`BUDGET_OVERRUN`, critical over 125 %); A and B products that run out before a delivery (`STOCKOUT_RISK`, A critical, top 20); customers who may pass their limit within 30 days (`CREDIT_LIMIT_BREACH`, top 20). | `DecisionInsightIT.insightsAndHealth` |
| DC-INS-8 | Each finding has an audience: `finance` (money figures), `customers` (customer data) or `view` (stock only); a reader sees `view` plus the audiences of the permissions held. | `DecisionInsightIT.insightsAndHealth` |
| DC-INS-9 | Early warnings become alerts of type `decision_warning` ("Decision Center warnings", daily scan, bell + e-mail, weekly repeat, to `decision:finance`), one per warning, subject `rule:subject`. | `DecisionInsightIT.insightsAndHealth` |

### Health scorecard (DC-HLT)

| Rule | Text | Test |
|---|---|---|
| DC-HLT-1 | A KPI scores 0–100 on a straight line from its "poor" anchor (0) to its "good" anchor (100), clamped; an area scores the mean of its KPIs that have a value; a KPI without data is shown with the reason, never scored 0. | `HealthEngineTest.scoreLine`, `.areasAndOverall` |
| DC-HLT-2 | KPIs (poor → good): financial — net margin of the last 3 complete months 0 → 15 %, months of cash at the average loss of the last 3 months 1 → 6 (not losing money = 99); sales — gross margin 10 → 40 %, revenue growth of the last 3 months against the same months a year before (else the 3 months before) −10 → +10 %; inventory — stock value not selling, overstocked or slow 40 → 5 %, A/B products selling that may run out 30 → 0 %; customers — receivables overdue 50 → 5 %, 12-month sales to high / very high payment risk 40 → 5 %, customers who stopped buying 40 → 5 %; operations — data-quality grade (A 100, B 75, C 40, D 0) 0 → 100, expenses ÷ revenue 50 → 20 %; suppliers — payables overdue 40 → 5 %; growth — net profit of the last 3 months against the 3 before −20 → +20 % (none when the earlier profit was not positive), new customers 0 → 10 %. | `DecisionInsightIT.insightsAndHealth` |
| DC-HLT-3 | Overall = weighted mean of the scored areas; coverage = their share of the total weight; the two weakest areas are explained by their lowest KPI. | `HealthEngineTest.areasAndOverall` |
| DC-HLT-4 | Default weights: financial 25, sales 20, inventory 15, customers 15, operations 10, suppliers 5, growth 10; `decision:configure` changes them (audited `set_weights`). The overall is computed when read from the stored area scores and **today's** weights, so a change shows at once. | `HealthEngineTest`, `DecisionInsightIT.insightsAndHealth` |
| DC-HLT-5 | Trend: the overall of the newest scorecard of an earlier month, with today's weights. A scorecard outlives its job; one per month is kept (DC-RET-3). | (read rule) |
| DC-HLT-6 | Readers without `decision:finance` see the scores but not the KPI values. | `DecisionInsightIT.insightsAndHealth` |

### Screens

- `/decision` — Overview: "Business health" panel (score ring, coverage, change since last month, a bar per area that
  opens its KPIs with values, anchors and scores, the weakest areas with a link to the findings).
- `/decision/insights` — Insights (`decision:view`): kind and severity filters with counts, one card per finding with
  its numbers in words and a link to the account, customer, budget, bill, report or screen behind it.
- `/decision/setup` — "Health scorecard weights" (editable with `decision:configure`).

### Gate evidence (DC-5)

- Anomaly test by hand (`AnomalyEngineTest`): history 100, 104, 96, 102, 98, 100, 101, 99 → median 100, MAD 1.5,
  spread 2.2239; 140 → z 17.99, flagged; 107 → z 3.15, not flagged; under the materiality, the wrong direction or
  5 months of history → not flagged; MAD 0 → mean absolute deviation (spread 9.3998, z 5.32); flat history.
- Health by hand (`HealthEngineTest`): 7.5 % net margin → 50; 10 % overdue on 50 → 5 → 88.9; areas financial 50,
  sales 75, operations 75 (opex ratio unavailable, not 0) → overall (50 × 25 + 75 × 20 + 75 × 10) ÷ 55 = 63.6,
  coverage 0.55; sales weight only → 75.
- API (`DecisionInsightIT`, 14 months of postings): rent 1 000 ± noise then 3 000 → `EXPENSE_SPIKE` with median 1 000,
  impact 2 000, 12 months, materiality 100, critical; salaries and cost of sales not flagged. Cash 55 000 against a
  minimum of 60 000 → `CASH_BELOW_MINIMUM` critical and a `decision_warning` alert. Scorecard by hand: gross margin
  40 % → 100, net margin −1.67 % → 0, expenses ÷ revenue 41.67 % → 27.8, revenue growth 0 % against the 3 months before
  → 50, profit growth −133.22 %, runway 330.0 months; financial 50, sales 75, customers not scored; overall equals the
  weighted mean (coverage 0.65); sales weight 100 → overall 75, coverage 0.7407. A `decision:view` reader sees no
  finance findings and no KPI values. A company with 4 earlier months gets no spike; weights do not leak between
  companies; nothing posted; authorization matrix.

## DC-6 Goals, optimization, Action Board and Decision Register

Goal seek, sensitivity and capital allocation answer at once on today's baseline; Monte Carlo runs as a background job
(`DcJob` kind `montecarlo`, V886). The Action Board turns each nightly scoring run's findings into advice; the Decision
Register records decisions with the figures they were expected to give and compares them later with the books.
Nothing here posts, and no other module's data changes: carrying out a decision is done in the owning module.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| POST | `/decision/analysis/goal-seek` `{metric, target, horizonMonths, levers:[{type, min, max, elasticity}]}` | finance + simulate | 200 | per lever the value that reaches the target (all roots) or the closest result and its bound; combined paths |
| POST | `/decision/analysis/sensitivity` `{metric, horizonMonths, levers:[{type, delta}]}` | finance + simulate | 200 | tornado rows, largest swing first |
| POST | `/decision/analysis/monte-carlo` `{metric, horizonMonths, iterations, seed, variables, correlations}` | finance + simulate | 202 | the queued job |
| GET | `/decision/analysis/monte-carlo` | finance | 200 | the latest Monte Carlo job with its result (or null) |
| POST | `/decision/analysis/allocation` `{capital, step, useCash, p10Floor, options:[{key, label, curve, min, max, downside}]}` | finance + simulate | 200 | the split, expected and P10 return, capital left, what binds |
| GET | `/decision/actions?status=&horizon=` | view | 200 | last scoring job, counts per status, the recommendations the caller may read (best first; default open ones) |
| PUT | `/decision/actions/{id}/status` `{status, note}` | view + simulate | 200 | the recommendation (proposed / accepted / dismissed; dismissal needs a note) |
| GET | `/decision/decisions?status=` | view | 200 | decisions, newest change first (500) |
| GET | `/decision/decisions/{id}` | view | 200 | the decision, its figures per metric and month, totals, the next steps the caller may take |
| POST | `/decision/decisions` | view + simulate | 201 | a draft (from a business scenario run, or with figures typed in; optionally from a recommendation) |
| PUT | `/decision/decisions/{id}` | view + simulate | 200 | the draft after the change |
| POST | `/decision/decisions/{id}/submit` | view + simulate | 200 | submitted (an approval request when a workflow for `decision` exists) |
| POST | `/decision/decisions/{id}/approve` · `/reject` `{note}` | approve | 200 | approved (baseline frozen) / rejected |
| POST | `/decision/decisions/{id}/implement` `{date}` | approve | 200 | implemented |
| POST | `/decision/decisions/{id}/review` `{outcome, lessons}` | approve | 200 | reviewed (actuals frozen) |
| POST | `/decision/decisions/{id}/cancel` `{note}` | view + simulate | 200 | cancelled (draft or submitted only) |

Errors (verbatim): `target is required` · `metric must be one of net_profit, gross_profit, net_revenue` ·
`Choose at least one lever` · `Each lever may appear once` · `<lever>: the range must rise and stay within <floor> and
<ceiling>` · `delta must be above 0 and at most 100` · `iterations must be between 100 and 10000` · `Between 1 and 10
variables are needed` · `variable key must be a lever or inflation_pct` · `The correlation matrix must have one row per
variable` · `The correlations contradict each other (the matrix is not positive semi-definite)` · `A Monte Carlo run is
already queued or running` (409) · `capital must be above 0` · `Cash and bank are at or below the minimum cash: nothing
to invest` · `Recommendation not found` (404) · `Say why the recommendation is dismissed` · `A decision is already
registered for this recommendation` (409) · `Decision not found` (404) · `Scenario run not found` (404) · `Only a
business scenario run gives expected figures per month` · `Give either a scenario run or expected figures, not both` ·
`ownerId must be an active user of this company` · `Add the expected figures before submitting` · `The person who
submitted a decision cannot approve or reject it` (403) · `This decision is waiting in the approvals inbox; it is
approved there` (409) · `Say why the decision is rejected` · `Describe the outcome` · `Only a draft or submitted decision
can be cancelled` (409) · `The decision is <status>, not <status>` (409) · `The decision was changed by someone else:
reload it` (409).

### Goal seek and sensitivity (DC-GS, DC-SEN)

| Rule | Text | Test |
|---|---|---|
| DC-GS-1 | A lever is a business-scenario driver (volume, price, discounts and returns in points, unit cost, fixed costs) applied from the first projected month on today's baseline, in its own unit; default ranges volume −50…100, price −30…50, discounts −10…10, unit and fixed costs −50…50; the scenario engine (DC-SCN) computes the metric (net profit, gross profit or net revenue) over the horizon. | `DecisionRegisterIT.goalSeekAndSensitivity` |
| DC-GS-2 | The range is scanned on 41 points; every point meeting the target and every sign change is refined by bisection, so a result that is not monotonic gives all its roots; the root nearest 0 (the smallest change) is chosen. | `GoalSeekEngineTest.twoRoots` |
| DC-GS-3 | When no point meets the target, the closest result is given with its bound (`lower`, `upper`) or `interior` for a best value inside the range (golden-section refinement). | `GoalSeekEngineTest.closest`, `DecisionRegisterIT.goalSeekAndSensitivity` |
| DC-GS-4 | Combined paths: every lever moves towards the target by the same share of its range (all levers; revenue levers; cost levers when both kinds are chosen). | `DecisionRegisterIT.goalSeekAndSensitivity` |
| DC-SEN-1 | Tornado: each lever alone at −delta and +delta (default 10, discounts 2 points); rows by swing. | `DecisionRegisterIT.goalSeekAndSensitivity` |

### Monte Carlo (DC-MC)

| Rule | Text | Test |
|---|---|---|
| DC-MC-1 | A background job (one at a time per company, 100–10 000 draws, seed default 1); up to 10 variables: the five levers and `inflation_pct`. | `DecisionRegisterIT.monteCarlo` |
| DC-MC-2 | Distributions: triangular (min, mode, max), normal (mean, sd; cut to min/max when given), uniform (min, max), lognormal (median, σ of the log), discrete (values, probabilities summing to 1). | `MonteCarloEngineTest.quantiles` |
| DC-MC-3 | Correlation by Gaussian copula: the user's matrix must be symmetric with 1 on the diagonal and positive semi-definite (Cholesky); the same seed, inputs and draws give the same result. | `MonteCarloEngineTest`, `DecisionRegisterIT.monteCarlo` |
| DC-MC-4 | Structural links live in the model, not the matrix: price moves volume by the elasticity entered on the price variable; inflation raises unit and fixed costs by the same percentage. | (model) |
| DC-MC-5 | Result: mean, P10/P50/P90 (type-7 quantiles), min, max, chance of a loss (metric < 0), chance that cash — today's cash and bank plus net profit month by month — goes under the minimum cash in any month, a 20-bin histogram, the baseline. | `MonteCarloEngineTest.summary`, `DecisionRegisterIT.monteCarlo` |

### Capital allocation (DC-OPT)

| Rule | Text | Test |
|---|---|---|
| DC-OPT-1 | Each option has a return curve (amount → return over the horizon, straight lines through (0, 0) and the points, flat after the last), a minimum, a maximum and a downside share (P10 return = return × (1 − downside)); up to 12 options, 400 steps. | `CapitalSplitEngineTest` |
| DC-OPT-2 | Dynamic programming over equal steps finds the best split exactly on the step grid whether or not the curves have diminishing returns; money no option pays for stays as cash (`curves`). | `CapitalSplitEngineTest.concave`, `.nonConcave`, `.leftover` |
| DC-OPT-3 | With a P10 floor the objective is (1 − λ) × expected + λ × P10 for the smallest λ in 0, 0.05 … 1 that meets it; none → `infeasible` with the most cautious split. | `CapitalSplitEngineTest.riskAndMinimums` |
| DC-OPT-4 | "Keep the minimum cash" caps the capital at cash and bank less the minimum cash. | `DecisionRegisterIT.allocation` |

### Action Board (DC-ACT)

| Rule | Text | Test |
|---|---|---|
| DC-ACT-1 | Each scoring run turns its findings, and the scorecard's weakest areas scoring under 60, into recommendations, one row per source (`insight:<rule>:<subject>`, `health:<area>`), kept across runs: status and note stay; a source the run no longer produces becomes inactive. | `DecisionRegisterIT.actionBoard` |
| DC-ACT-2 | What each rule recommends, its horizon and confidence: cash → protect cash (3 months, high); stock-out → order (3, high); credit breach → review credit (3, medium); budget overrun → hold back spending (3, medium); expense / discount / returns / stock-loss spikes → find out why (3, medium); manual entries → review them (3, low); supplier price rise → talk to the supplier (6, low); write-offs → reduce losses (6, medium); low margin → review price or cost (6, medium); discount excess → tighten discounts (6, medium); loss branch → turnaround plan (12, medium); unprofitable customer → review terms (6, low); weak health area → improve it (12, low). | `DcActionRulesTest` |
| DC-ACT-3 | Expected effect = the finding's amount; for leaks measured over 3 months (low margin, discount excess, write-offs, loss branch) or 12 months (unprofitable customer by profit) it is spread over the horizon (amount × horizon ÷ window); one-off figures count once; none when the finding has no amount. | `DcActionRulesTest.impact` |
| DC-ACT-4 | Rank = urgency points (critical 100, warning 50, information 10) × confidence (high 1, medium 0.7, low 0.4) + 10 × log10(1 + expected effect). | `DcActionRulesTest.rank`, `DecisionRegisterIT.actionBoard` |
| DC-ACT-5 | Audiences as DC-INS-8. A reader sees the open ones (proposed, accepted) by default; filter by status and horizon. | `DecisionRegisterIT.actionBoard` |
| DC-ACT-6 | Accept, dismiss (with a reason) or reopen; "Register a decision" opens a draft linked to it, which closes it (`registered`, once). | `DecisionRegisterIT.actionBoard` |

### Decision Register (DC-DEC)

| Rule | Text | Test |
|---|---|---|
| DC-DEC-1 | A decision has a title, a reason, an owner (an active user of the company, default the creator), dates to carry out and review, and expected figures per metric (net revenue, gross profit, net profit, operating expenses) and month. | `DecisionRegisterIT.decisionRegister` |
| DC-DEC-2 | Expected figures come from a stored business scenario run (its scenario side, every month, all four metrics) or are typed in (at most 240 rows, `YYYY-MM`, each metric once a month); a draft can be edited. | `DecisionRegisterIT.decisionRegister` |
| DC-DEC-3 | Life: draft → submitted → approved / rejected → implemented → reviewed; cancelled from draft or submitted. With an approval workflow for entity type `decision` the submit raises an approval request (snapshot amount = expected net profit) and the approvals inbox decides (`approval.decided` applies it); without one, a holder of `decision:approve` who did not submit it decides. | `DecisionRegisterIT.decisionRegister`, `.approvalsInbox` |
| DC-DEC-4 | At approval the forecast without the decision is frozen per metric and month: the scenario run's baseline side, else the latest stored forecast (not withheld) of net revenue, gross profit and net profit (`baselineSource`). | `DecisionRegisterIT.decisionRegister` |
| DC-DEC-5 | Actuals are the income statement of each complete month from the books (the caller's branch scope); shown live while approved or implemented, frozen at review with the outcome and lessons. | `DecisionRegisterIT.decisionRegister` |
| DC-DEC-6 | Per month: variance = actual − expected, lift = actual − without; totals per metric with lifts over months that have both figures. The page says a difference shows what changed, not that the decision caused it. | `DcActionRulesTest.totals`, `DecisionRegisterIT.decisionRegister` |
| DC-DEC-7 | Implemented decisions whose review date has come raise alerts of type `decision_review_due` ("Decisions due for review", daily, bell + e-mail, weekly repeat, to `decision:approve`). | `DecisionRegisterIT.decisionRegister` |
| DC-DEC-8 | Readers without `decision:finance` see the decision but not its figures. Every change is audited (`DcAuditEvent`). | `DecisionRegisterIT.decisionRegister` |

### Retention (DC-RET-4)

Recommendations no run has produced for the retention period (`DcSetting.retentionDays`) are deleted unless a decision
was registered from them; Monte Carlo jobs go with the other finished jobs (DC-RET-3). A decision keeps its expected
figures when its scenario is archived and purged (the run link becomes empty).

### Screens

- `/decision/actions` — Action Board (`decision:view`): status and horizon filters with counts, one card per
  recommendation with its effect, horizon, confidence and links (finding, scorecard, simulate, register a decision).
- `/decision/analysis` — Goals and optimization (`decision:finance`; working needs `decision:simulate`): goal seek, tornado,
  Monte Carlo (variables, correlation of two, seed, histogram), capital allocation.
- `/decision/decisions` and `/decision/decisions/:id` — Decision Register: list with status filter and "review due",
  new-decision form (from a simulation or typed in), detail with the next steps the reader may take, the table of
  expected, without and actual figures, outcome and lessons; a notice while the approvals inbox decides.
- Settings → Approval workflows lists "Decision Center decisions" (entity type `decision`).

### Gate evidence (DC-6)

- Engines by hand: goal seek 1 000 + 50x = 2 000 → 20; 1 000 − (x − 10)² = 900 → roots 0 and 20, 0 chosen; out of
  reach → upper bound; hump → interior 12.3. Monte Carlo: same seed same draws; correlation 0.7 recovered within 0.02 on
  10 000 draws with marginal means and deviations kept; a contradictory 3 × 3 matrix refused; Cholesky [[1, .6], [.6, 1]]
  → 0.6 / 0.8; Φ⁻¹(0.975) = 1.95996; uniform −10…30 → P50 ≈ 10, chance of loss ≈ 25 %. Allocation: stock 0.5 then 0.2
  a unit after 40, marketing 0.3 → 40 / 60, return 38, P10 27; equipment paying only from 60 → 60 / 40, return 52 (greedy
  would miss it); P10 floor 30 → all to the safe option, floor 50 infeasible; minimum 30 respected; flat curves leave 70.
- API (`DecisionRegisterIT`, 12 months: revenue 10 000, cost of sales 6 000, salaries 2 000; cash 74 000): target net
  profit 36 000 over 12 months from 24 000 → volume +25 %, price +10 %, unit cost −16.67 %, fixed costs −50 %; all
  levers together reach 36 000; 1 000 000 is out of reach → volume 100 % gives 72 000 (upper). Tornado: price ±10 %
  → 12 000…36 000 first; volume ±10 % → 19 200…28 800. Monte Carlo (2 000 draws, ~0.6 s): same seed → same P10/P50;
  P50 23 735 around the baseline 24 000; correlation 0.9 widens P10–P90 from 18 087 to 24 542. Allocation by hand
  40 / 60; minimum cash 70 000 → only 4 000 can be invested; 80 000 → refused. Action Board: cash 74 000 under a minimum
  of 80 000 → "protect cash", effect 6 000, critical, high, rank 137.7822; dismissal needs a reason and survives the next
  run; registered once; stale advice purged. Decision from a "volume +10 %" run: 3 months × 4 metrics, net profit
  expected 2 400; submitter cannot approve (403); approver approves → baseline 2 000 from the run, expected lift 1 200;
  implemented → review-due alert; reviewed. A decision on the last two closed months: actual 2 000 each against 2 500
  (variance −500), frozen at review, total 4 000. With a workflow for `decision`: request at submit, the route refuses,
  the inbox approves with its comment. A `decision:view` reader sees no figures and cannot analyse; another company
  sees nothing; nothing posted (journal, stock ledger, payments, budgets); authorization matrices.

## DC-7 AI Business Advisor and executive brief

A question is routed by fixed rules to one of the read-only tools the pages use; the **answer card** (answer, figures,
effect, assumptions, recommendation, confidence, links) comes from those tools alone and is complete without any
model. A company may switch on an **AI narrative**: an external model then also writes a short text about the card's
figures. The model never sees the question, record ids, or names the company did not allow, and any narrative with a
figure that is not in what it was sent is refused. The advisor writes, posts and approves nothing; the books stay the
only source of financial truth. Off by default; nothing is switched on anywhere by this phase. V887.

The provider layer (`AiProvider`, `AiHttp`, `AiProviderException`, `AnthropicAiProvider`, `OpenAiCompatibleProvider`)
moved from `lossprevention.application.assistant` to `kernel.ai` (named interface `ai`), unchanged; the loss-prevention
assistant keeps its own settings, key, checks and logs and uses it from there.

### Routes

| Verb | Path | Permission | Status | Answer |
|---|---|---|---|---|
| POST | `/decision/advisor/ask` `{question}` | view + advisor | 200 | the answer card; `narrativeStatus` off / ok / rejected / refused / error / limit |
| GET | `/decision/advisor/settings` | configure | 200 | the settings, never the key (only `keyConfigured`) |
| PUT | `/decision/advisor/settings` `{enabled, provider, baseUrl, model, apiKey, categories, retentionNote, acknowledge, dailyLimit}` | configure | 200 | the settings after the change (blank `apiKey` removes the key and switches off) |
| GET | `/decision/advisor/outbound` | configure | 200 | the latest 200 outbound records: provider, host, model, categories, payload SHA-256 and size, intent, result |
| GET | `/decision/brief` | view + finance | 200 | the six cards of the executive brief |
| GET | `/decision/brief/pdf` | view + finance | 200 | the executive brief as a PDF (audited) |

Errors (verbatim): `question is required (at most 500 characters)` · `provider must be one of: anthropic,
openai_compatible` · `model is not a valid model name` · `An OpenAI-compatible provider needs an https base URL` · `An
OpenAI-compatible provider needs a model` · `categories must include aggregates and may add products and customers` ·
`retentionNote is at most 1000 characters` · `dailyLimit must be between 1 and 1000` · `apiKey is too long` · `Store an
API key before switching the advisor on` · `Record the provider's data retention and privacy terms before switching the
advisor on` · `Confirm that the listed data may be sent to the provider to switch the advisor on` · `The stored API key
can no longer be read; store the key again` · `The stored API key does not belong to this company; store the key again`.

### Advisor (DC-ADV)

- **DC-ADV-1 Routing.** Keyword rules, first match wins: actions ("what should", "today", "recommend", "priorit…",
  "action", "next step") → cash ("cash", "runway", "liquidity", "bank") → forecast ("forecast", "predict", "next month",
  "expect") → stock ("stock", "inventory", "reorder", "run out", "product") → customers ("customer", "credit", "debtor",
  "churn", "pay late") → decisions ("decision", "register") → profit ("profit", "margin", "revenue", "sales", "expense",
  "cost") → health ("health", "how are we", "doing", "score", "overall"); anything else → the help card. No model routes.
- **DC-ADV-2 Tools.** health = DC-5 scorecard; cash = DC-0 overview balances + stored cash forecast (lowest point in 3
  months) against the minimum cash; profit = last complete month's KPIs and change; actions = top 5 of the Action Board;
  forecast = stored revenue forecast, 3 months with the 80 % range (withheld forecasts are not shown); stock = DC-4
  demand counts and the 5 most urgent items; customers = DC-4 risk bands and the 5 riskiest; decisions = counts per
  status and review due. Each tool keeps its page's permission (cash, profit, forecast: `decision:finance`; customers:
  `decision:customers`); without it the card says so and carries no figures.
- **DC-ADV-3 What may leave.** The payload holds the topic, the as-of date and the facts (label, value, unit). Facts are
  tagged aggregates / products / customers; names of a category the company did not allow become aliases (product-1,
  customer-1) and the deterministic sentences are then not sent either. Record ids, the question, the company's name and
  staff names are never sent. Aggregates are always allowed.
- **DC-ADV-4 Figure check.** Every number in the narrative must be a number of the payload as sent, or that number
  rounded to 0, 1 or 2 decimals (thousands separators and a sign ignored). Anything else, including a figure the model
  worked out itself, refuses the narrative (`rejected`, the first unsupported number in the log). Empty answers are
  refused; a provider refusal is final; a transient failure (timeout, 408, 429, 5xx, 529) is tried once more; the card
  is shown in every case.
- **DC-ADV-5 Switching on.** By `decision:configure` only. Needs a stored key, the provider's data retention and privacy
  terms written down, and `acknowledge: true` in the call that switches it on (who and when are recorded). The key is
  encrypted together with the company id and refused in any other company. Removing the key switches it off. Every
  change is audited (`DcAuditEvent`, without the key).
- **DC-ADV-6 Outbound log.** Before a call, a `DcOutboundDataLog` row records provider, host, model, categories, the
  SHA-256 and byte size of the exact payload; the payload itself is not stored.
- **DC-ADV-7 Log and limits.** Every question is logged in `DcAdvisorLog` (intent, status, reason, SHA-256 of the card,
  tokens, duration). At most `dailyLimit` narratives a company a day (default 50, company day); past it the card alone
  (`limit`), no call.
- **DC-ADV-8 Executive brief.** The cards health, profit, cash, forecast, actions and decisions, as JSON or one A4 PDF
  (OpenPDF), from the tools only, never from a model; each PDF export is audited.
- **DC-ADV-9 Tenancy.** All three tables under row security; another company sees no settings, logs or outbound
  records, and a key copied from another company is refused before any call.

### Screens

- `/decision/advisor` — Business Advisor (`decision:view`; asking needs `decision:advisor`): question box with suggested
  questions, the answer card (figures table, effect, recommendation, assumptions, confidence, links), the narrative box
  with its check result; "Executive brief (PDF)" for `decision:finance`. For `decision:configure`: the AI narrative
  settings (provider, model, base URL, key, data categories, provider terms, daily limit, acknowledgement, switch on /
  off) and the outbound-data log. The settings and log query keys are `never` in the offline cache policy.

### Gate evidence (DC-7)

- Unit: routing of 9 questions; payload with only aggregates allowed contains no customer or product name, no id and no
  deterministic sentence, with aliases customer-1 / product-1; products allowed → product names only; the figure check
  accepts 74,000 / 12.35 / 2,500 from 74000.00 / 12.3456 / −2500 and refuses a computed margin (20) and an invented 2 400;
  the brief PDF renders (`%PDF-`).
- API (`DecisionAdvisorIT`, 6 months: revenue 10 000, cost of sales 6 000, salaries 2 000; cash 62 000): with the advisor
  off, "How is cash?" → card "Cash and bank are 30000…" from the books, no outbound record, no provider call, both
  questions logged; switching on refused without key, without terms, without acknowledgement, with a non-aggregate-only
  category list or an http base URL, nothing stored; after switching on, the key is not in the row or the audit trail;
  removing the key switches off. A narrative quoting 10,000 and 2,000 is shown; the provider received no question, id or
  company name; the outbound record's SHA-256 and size equal the facts block the provider received. "will reach 2,400" →
  rejected ("states 2400, which is not in the data"), card unchanged. 503 then an answer → shown after 2 calls; a
  refusal → refused; 401 → error after 1 call; the 6th narrative of the day → limit without a call. A key copied into
  another company → refused before any call, nothing logged there. Advisor permission alone → cash and customer cards
  without figures; `decision:view` alone → 403 on ask and brief; authorization matrix. Brief: 6 cards (profit 10 000,
  cash 62 000) and a PDF, export audited. Nothing posted (journal, stock ledger, payments, budgets).
- Loss prevention unchanged: `LpAssistantIT` and `LpAssistantProvidersTest` green after the move to `kernel.ai`.

## Browser walkthrough on a copy of live (2026-12-23)

DC-7 jar and web on a scratch copy of the live database (restored from a read-only dump; V880–V887 applied in 1.4 s),
company DEMO, administrator login, `ENABLE_DECISION_CENTER=true`. Fixes are on `phase/DC8-walkthrough` (stacked on DC-7).

| # | Found | Fix |
|---|---|---|
| W-1 | The nightly scores job failed on DEMO data (`ClassCastException`: a vendor-bill date read as `java.sql.Date`), so Action Board, insights, health and both DC-4 pages stayed empty. No IT had two vendor bills for one product. | Date read as either type; `DecisionInsightIT.supplierPriceRise` reproduces it. On the copy the run then finished and the Action Board showed 3 recommendations. |
| W-2 | "Work out now" refreshed only Demand planning and Customer intelligence: the Action Board never showed the run starting, failing or finishing. | The run refreshes every page it feeds (DC-JOB-5). |
| W-3 | A failed job showed the Java exception text to the user; the log had no stack trace. | DC-JOB-5. |
| W-4 | The cash projection counted DEMO's stock-count gain (4200 Stock Adjustment Income, 795 M in November) as cash received every month. | DC-CF-5 extended to income and more non-cash accounts (`cashflow-2`). |
| W-5 | Cash table showed "−-UGX 1,764,000" for a cost line that is a net credit. | Outflow columns carry one sign. |
| W-6 | Advisor and brief sentences showed raw numbers ("31312068.01"); stock, customer and action cards said "0 products may run out" / "Nothing on the Action Board" when the figures had never been worked out; "1 decisions are registered"; the brief named no currency. | Amounts as on the pages ("31,312,068"); "These figures have not been worked out yet" card (confidence none); singular; "amounts in UGX". `DecisionAdvisorIT.deterministicWhenOff`, `DcAdvisorRulesTest.answerAmountsReadLikeThePages`. |
| W-7 | Overview "Today" cards cut the amounts at 1440 px ("UGX 31,31…"). | Three columns up to 1536 px. |
| W-8 | Monte Carlo and capital-allocation fields had no visible caption once filled. | Small captions over each field. |
| W-9 | The person who submitted a decision saw no Approve button and no reason. | Note: someone else with the right to approve decides. |

Left for the owner (not changed):

- **Run-rate of one-off income.** Scenarios and goal seek carry November's 795 M stock-count gain forward every month
  (other income 9.5 bn over 12 months). Proposal: a cost class "one-off / leave out of projections" with stock
  adjustment, disposal and revaluation accounts on it by default.
- **Absorbed overhead.** 5350 Manufacturing Overhead Absorbed (a credit) defaults to "fixed", so "+5 % fixed costs"
  raises profit and break-even shows 0. Proposal: default it to "moves with volume", or leave it out of the fixed-cost
  lever.
- **Switching it on.** Live's settings have no `ENABLE_DECISION_CENTER`; with it off the menu is hidden, and a direct
  link to `/decision` shows "could not be loaded" instead of "not switched on".
- Data on DEMO: grade D (2 months of postings, entries dated 2027-12-01, negative stock lines); every figure on the
  screens agreed with the books.

## Main merged in, balances from other books (2026-12-24)

Main (with ADR-S108 opening balances step 2a, #284–#291, and CRM marketing ADR-S109) was merged into every branch of the
stack, bottom up, so each pull request still builds on the one before. Migration numbers unchanged: main has V877–V879,
V879_0_1, V879_1 and V879_2, all below V880. Fixes on `phase/DC9-opening-balances` and in the branch that brought the
code:

| # | Found | Fix |
|---|---|---|
| OB-1 | Main reworked the sales report filter (#259): `SalesReportFacts.productMonths` (DC-1) and `customerDays` (DC-4) no longer compiled. | Built with `Filter.of().with(…)`, read on the report connection settings; product months leave out fact lines without a product (menu items, service charge). On `phase/DC1-scenarios` and `phase/DC4-demand`. |
| OB-2 | `customerDays` negated a credit note's revenue and cost, which the fact already holds as negative: a return raised a customer's sales, CLV and churn value. | Added as they are; `DecisionIntelligenceIT.customerScore` has a customer who returned half (sales 100, not 300). On `phase/DC4-demand`. |
| OB-3 | An old supplier bill from other books counted as a purchase price (supplier price rise insight); an old paid invoice counted in a customer's payment behaviour. | DC-RULE-8: both queries leave out `OpeningDocument`. |
| OB-4 | Opening journal entries counted as manual journals of the month, as a month of history and as the last posting. | DC-RULE-8: `LedgerQueries.movements`. |
| OB-5 | An old balance without a due date fell back to the old invoice's own date, so it showed as overdue (aging, customer risk, doubtful receivables in the cash projection). | Never overdue (DC-RULE-8); cash projection `cashflow-3`. |
| OB-6 | Nine shared phrases (for example "Insights", "Switch on") had a Decision Center translation that differed from main's. | Main's translation kept. |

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
| DEV-6 | Forecast runs freeze the series they read in their own `inputs` instead of naming a baseline snapshot. | A forecast needs complete months, 48 of them, month-end cash and sales units that a baseline does not hold; the run stays reproducible (verify recomputes from the frozen inputs). | open |
| DEV-7 | The Decision Center has its own Holt (same recursion and start, optimised parameters, doubles) instead of calling manufacturing's `DemandForecastCalculator`. | Module boundary: manufacturing is not a dependency of decision; a test pins both to the same result, and manufacturing is unchanged. | open |
| DEV-5 | Working capital is a stored scenario kind and the baseline also freezes the ledger's receivable and payable balances (`BusinessState.ledger`). | So working-capital runs are versioned and verifiable like the others, and the ratios equal `mgmt.ratios` (open documents can differ from the ledger). | open |
| DEV-8 | Demand is per product over all warehouses, not per item and warehouse as the ADR first said. | The sales facts carry the branch, not the location the goods left from, so a per-warehouse pace would be invented; replenishment rules per location are summed. | open |
| DEV-9 | A paid invoice's payment day is derived (latest valid allocated payment or applied deposit). | Neither `Document` nor `Invoice` stores the day it was paid in full. | open |
| DEV-10 | Insights and the scorecard are part of the nightly scoring job (no job kind of their own). | They read the demand and customer rows of the same run; one job keeps them consistent and fenced together. | open |
| DEV-11 | One alert type `decision_warning` for all early warnings, not one per warning. | The subject key names the warning; one type keeps the alert settings page short. | open |
| DEV-12 | The overall health score is computed when read, from the stored area scores and today's weights. | A weight change shows at once and the trend compares like with like. | open |
| DEV-13 | `audit.anomalies` is not run by the Decision Center; it counts manual entries to cash, bank or revenue per month by the same definition and links to the report. | The report needs the report-centre permission and a request object; the count is what the anomaly test needs. | open |
| DEV-14 | Decision approval uses the approvals engine only when the company adds a workflow for entity type `decision`; otherwise the register's own rule applies (a holder of `decision:approve` who did not submit it). | The ADR's extension point 8 asks for the existing approvals framework; a company without a workflow still needs a separation-of-duties rule, and quarry/expense documents follow the same "workflow if configured" pattern. | open |
| DEV-15 | Capital allocation uses exact dynamic programming on a step grid for every curve shape instead of greedy marginal allocation for concave curves plus a bounded search otherwise. | One method is simpler to test and is exact on the grid in both cases (equal to greedy for concave curves); 12 options × 400 steps stay well under a second. | open |
| DEV-16 | Monte Carlo draws levers of the business scenario engine; sales → receivables / stock links through DSO / DIO are not drawn (cash = today's cash plus monthly net profit). | The cash-flow engine is a separate model (DC-CF); drawing it per iteration is a later step if the owner wants it. | open |
| DEV-17 | Optimization of discounts or prices per product under margin limits is not a separate DC-6 optimizer; DC-1's pricing simulator already finds the best discount and the price for a target margin (DC-PRC-5/6). | No duplicate engine. | open |
| DEV-18 | The advisor's answer cards, assumptions and recommendations are English sentences built on the server; the screen around them is translated (am/ar). | One wording that the figure check and the PDF share; translated cards are a later step if the owner wants them. | open |
| DEV-19 | Questions are routed by fixed keyword rules to 8 tools, not by a model choosing tools. | A model choosing tools would make the deterministic answer depend on the model; the plan requires the card to work without one. | open |
| DEV-20 | The executive brief is a download (JSON and PDF); it is not e-mailed on a monthly schedule. | A scheduled send is a small later step on the existing mail service once the owner wants it. | open |
| DEV-2 | `ReportEngine.readContext` builds a report context without the report permission check. | The Decision Center has its own permissions; a user with `decision:finance` but no report-centre permission must still see the overview. Read-only. | open |

## Owner sign-off table

Developers propose; the owner decides.

| Item | Proposed | Decision |
|---|---|---|
| Default cost classes (DC-COST-2) and step capacities | as DC-COST-2; capacities entered per account | open |
| Minimum cash | 0 | open |
| Discount rate for NPV | 15 % a year | open |
| Cash-flow defaults (DC-CF-1) | collect / pay in today's DSO / DPO; overdue 1–90 days collected 100 %, over 90 days 0 %; 30-day month | open |
| Working-capital ramp (DC-WC-2) | 3 months | open |
| Expansion defaults (DC-EXP-1) | 60 months, 6-month ramp from 0 %, before tax | open |
| Who sees forecasts (DC-3) | `decision:finance` only | open |
| Forecast reliability thresholds (DC-FC-8) | withheld under 7 months or grade D; low under 24 months, grade C, WAPE > 50 %, 80 % coverage < 60 % | open |
| Forecast monitoring (DC-FC-9/10) | actuals refreshed for 3 months; drift = 3 months in a row outside the 80 % range; nightly run 04:10 | open |
| Who may adopt a scenario as budget (DC-BUD-1) | `decision:approve` + `decision:finance` + `budget:create` | open |
| History used | 24 months | open |
| Stale after | 14 days | open |
| Baseline retention | 180 days | open |
| Licence: is the Decision Center sold as its own licence feature? | not gated by the licence in DC-0 (web `core`) | open |
| Elasticity estimation thresholds (DC-PRC-7) | ≥ 8 months, price CV ≥ 0.05, R² ≥ 0.5, negative slope | open |
| Scenario templates (DC-SCN-14) | as DC-SCN-14 | open |
| Best-discount search range (DC-PRC-5) | 0–50 % in 0.5-point steps | open |
| Returned goods restocked by default (DC-PRC-4) | yes | open |
| Fee rate default (DC-PRC-4) | variable-revenue cost accounts ÷ net revenue, last 12 months | open |
| Health KPIs, anchors and weights (DC-HLT-2/4) | as DC-HLT-2 and DC-HLT-4 | open |
| Anomaly test (DC-INS-1/2) | ≥ 6 months, robust z > 3.5, materiality 1 % of monthly revenue, critical at 10 × | open |
| Leakage thresholds (DC-INS-4) | target gross margin 20 %; discount above 2 × the company's share and 10 %; supplier price rise 10 % with ≥ 4 earlier bills | open |
| Early-warning thresholds (DC-INS-7) | budget pace 105 % / 125 % from day 7; cash point / 80 % low end under the minimum | open |
| Who receives Decision Center warnings (DC-INS-9) | `decision:finance` | open |
| Risk points and bands (DC-CUS-2) | as DC-CUS-2; at least 3 paid invoices | open |
| Credit projection (DC-CUS-3) | 3-month average sales; open items due in 30 days × on-time share | open |
| Buying rhythm and value (DC-CUS-4/5) | ratios 1.5 / 3; value factors 1 / 0.5 / 0 | open |
| Demand defaults (DC-DEM-2/3/4) | 90-day pace; lead time 14 days without a rule; safety 7 days; order up to 30 days; dead 180 days; slow 180, overstock 365 days of cover | open |
| Who sees demand planning (DC-4) | `decision:view` (stock values included) | open |
| Who may draft a purchase request (DC-DEM-6) | `decision:approve` + `purchase_request:create` | open |
| Decision Register approval roles (DC-DEC-3) | submit with `decision:simulate`; approve, carry out and review with `decision:approve`, never by the submitter; or an approval workflow for `decision` | open |
| Goal-seek ranges and sensitivity steps (DC-GS-1, DC-SEN-1) | volume −50…100, price −30…50, discounts ±10 points, costs ±50; steps 10 % / 2 points | open |
| Monte Carlo limits (DC-MC-1) | 100–10 000 draws, 10 variables, default seed 1 | open |
| Action Board rules, effect and rank (DC-ACT-2/3/4) | as DC-ACT-2..4 | open |
| Who receives "decisions due for review" (DC-DEC-7) | `decision:approve` | open |
| Data categories allowed to an external LLM (DC-ADV-3) | aggregates only by default; products and customers only when the company ticks them | open |
| AI narrative provider and activation (DC-ADV-5) | none chosen; off for every company until the owner picks a provider | open |
| Advisor daily limit (DC-ADV-7) | 50 narratives a company a day | open |
| Executive brief sections (DC-ADV-8) | health, profit, cash, forecast, actions, decisions; `decision:finance` | open |
| Forecasts visible outside finance? | no | open |
| Demo history for the DC-3 gate | see DEMO data assessment | open |
