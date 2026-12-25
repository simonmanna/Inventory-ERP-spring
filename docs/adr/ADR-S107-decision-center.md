# ADR-S107 — Decision Center: business intelligence, simulation and predictive planning

- Status: **direction approved** by the owner (2026-12-22), with the owner's reviewer's refinements (scored 9/10,
  "approve with refinements") and the long-term roadmap in the appendix. Built in eight phases, DC-0 to DC-7, **each
  ending at a review gate**: the owner reviews and gives the go before the next phase builds on it. What is built
  stands in [`PORT_STATUS.md`](../PORT_STATUS.md).
- Functional contract: [`docs/spec/decision-center.md`](../spec/decision-center.md). This ADR says **how it is built and
  why**; the specification says **what it must do**, in numbered rules that the tests refer to.
- Builds on: ADR-S020 (analytics KPIs), ADR-S021 (alert sources), ADR-S057 (sales report facts), ADR-S088
  (effective-dated ledgers), ADR-S102 (AI operations, provider layer), ADR-S104 (performance, `KpiSource`).
- Migrations: **V880–V889** reserved, recorded in [`migration-registry.md`](migration-registry.md).
- Extension: no Nest counterpart.

## Context

The ERP answers "how is my business performing?" in many places: report centre (`fs.*`, `mgmt.*`, `cash.*`),
analytics dashboards, sales planning, the costing simulator, loss-prevention risk scores. It does not answer the
question this module is for:

> **What decisions should I make today to improve the business over the next 3, 6 and 12 months?** And afterwards:
> did those decisions work?

The pieces it needs exist but are spread across modules and do not share one picture of the company:

| Piece | Where | Used for |
|---|---|---|
| Ledger aggregation, statements, open items | `reporting/application` (`ReportEngine`, `LedgerAggregator`, `OpenItems`, `BudgetFigures`) | the baseline (DC-0) |
| What-if without posting | `costing/application/SimulationEngine` + `SimulationIsolationTest` | the pattern for rule 1 |
| Forecasting | `manufacturing/.../DemandForecastCalculator`, `sales/.../SalesPlanningReports` | DC-3 shares the methods |
| Scoring and advice | `sales/.../SalesAdvisorService`, `lossprevention` `LpRiskService` | DC-4, DC-5 |
| Plug-ins | `alerts.spi.AlertSource`, `performance.spi.KpiSource`, `reporting.spi.ReportProvider` | DC-5 warnings |
| Drafts in owning modules | `BudgetService`, procurement requisitions | "adopt as budget", "draft requisition" |
| LLM providers | `lossprevention/application/assistant` | DC-7, moved to `kernel/ai` |

## Decision

### 1. One new module, read-only towards the books

New Spring Modulith module **`com.inventoryerp.decision`** ("Decision Center"). It reads the books through the
`reporting` module's `application` named interface (opened in DC-0 for read-only consumers) and other modules'
application APIs; it writes only its own `Dc*` tables. Drafts in other modules (budgets, requisitions) go through
the owning services and stay draft until approved there. The engines are **pure Java** in the ERP: no new framework,
no Python service, no external optimizer (OR-Tools only by a later ADR if a real need appears).

The module is off unless the installation switches it on: `app.modules.decision` (`ENABLE_DECISION_CENTER`,
default `false`), gated per organization by `ModuleAccess` like every optional module, and by the web feature
"Decision Center".

### 2. Rules every phase keeps (each enforced by a test)

1. **Never posts.** ArchUnit (`DecisionIsolationTest`): nothing in `decision..` depends on posting, journal, stock
   movement, costing lineage or payment write services, or on another module's repositories. ITs check that GL,
   stock-ledger and payment row counts are unchanged after every run type.
2. **Actual, forecast and simulated figures never mix.** Every figure carries `kind`; forecasts live in their own
   tables; charts draw forecasts dashed with their band.
3. **Reproducible.** A run stores the baseline id (frozen canonical JSON + SHA-256 + `schemaVersion`), assumptions,
   engine name and version, seed, result and result hash; `verify` recomputes and compares.
4. **Uncertainty shown**: intervals, backtest error, Monte Carlo percentiles. An unreliable forecast is labelled or
   withheld, never shown as a plain number.
5. **Closed periods are read-only**: projections start at the first open period.
6. **Tenancy and permissions**: `organizationId` + row security on every `Dc*` table; authorization matrix and
   organization isolation ITs.
7. **Audit**: create, change, submit, approve, adopt, archive go to `DcAuditEvent` (append-only).
8. **Explainable**: every score, insight, recommendation and health score stores its formula version, factors and
   evidence links. Scores are "risk score" / "health score", rule-based assessments, never "probability" unless
   calibrated.

### 3. One picture of the company: `BusinessState`

Every engine reads one typed, versioned `BusinessState` built by `BaselineService` and never queries tables itself:
months of P&L (company and per branch, by statement section), accounts with their monthly movement and cost class,
cash, receivables and payables with ageing and due dates, stock value. It is frozen as canonical JSON (decimals as
plain strings without trailing zeros, sorted keys) with its SHA-256 in `DcBaselineSnapshot`. A baseline can be built
for any past date. Later phases add sections (items, partners, payroll) under a new `schemaVersion`.

### 4. Data quality before figures

`DataQualityService` grades the books A–D before anything is calculated (any critical finding → D, two or more
warnings → C, one → B, else A): short history, gaps, stale books, future-dated postings, drafts, negative or uncosted
stock, outlier months, old open periods. The grade travels with every baseline and every later result; forecasts are
withheld on D.

### 5. One cost model for every simulator

`DcCostClass` says how each cost or deduction account behaves: **variable per unit**, **variable % of revenue**,
**fixed**, **step-fixed** (with a capacity), and **direct / indirect**. Defaults follow the account type (cost of sales
→ variable per unit, direct; deductions from revenue → % of revenue, direct; operating and other expenses → fixed,
indirect) and are editable. Volume moves variable costs only, price moves %-of-revenue costs and tax, fixed costs move
only by an explicit driver. The defaults are an owner sign-off item.

### 6. Permissions

`decision:view` (overview, data quality), `decision:finance` (financial figures, baselines, cost classes),
`decision:customers` (customer intelligence), `decision:simulate` (create scenarios and baselines),
`decision:approve` (finalize, approve decisions, adopt drafts — plus the target module's own permission),
`decision:advisor`, `decision:configure` (settings, cost classes, weights, AI activation). Administrators get all.
Without `decision:finance` the overview returns data quality only.

### 7. Async runs

Forecasts, Monte Carlo, optimization and nightly scoring run as `DcJob` rows with a lease token and expiry; a ShedLock
job requeues expired leases and a stale worker cannot write after a takeover (fencing on the token). Cheap what-if
runs stay synchronous with a tested time budget. `DcJob` comes with the first phase that needs it: DC-3 (V883). DC-1's
scenario and pricing runs are synchronous (budget < 1 s, `ScenarioEngineTest.timeBudget`).

### 8. AI advisor (DC-7): the AI is never a source of financial truth

The advisor answers from the same deterministic tools as the pages and works without an LLM. When an organization
activates a provider (`decision:configure`, explicit acknowledgement), the LLM only writes the narrative; a claim check
rejects any figure that is not in the tool results. Allowlisted data categories (default: aggregates only, no partner
or staff names, never credentials), pseudonymisation, provider retention/privacy attestation recorded at activation,
every outbound call logged (`DcOutboundDataLog`: categories, payload hash, size), per-organization key and daily limit.

### 9. Phases and gates

| Phase | Content | Gate (evidence the owner reviews) |
|---|---|---|
| DC-0 | Module, permissions, data quality, baseline, overview, settings, cost classes | Baseline P&L and cash equal `fs.profit-and-loss` / `fs.cash-flow` to the cent for 3 periods and 2 branches; isolation ArchUnit + IT; authorization matrix |
| DC-1 | Scenario engine, pricing and profitability simulator | Hand-calculated golden cases; verify round trip; zero ledger writes |
| DC-2 | Cash flow, working capital, expansion; adopt as draft budget | DSO/DPO/DIO equal `mgmt.ratios`; hand-checked NPV/payback/break-even; draft stays draft |
| DC-3 | Forecast engine with backtest, intervals and monitoring | Backtest report on real DEMO history; unreliable series labelled |
| DC-4 | Demand and customer intelligence; draft requisitions | Stock-out dates and score factors checked by hand; draft stays draft |
| DC-5 | Insights, early warnings, Business Health Scorecard | Each sub-score recomputed by hand; minimum samples respected |
| DC-6 | Goal-seek, sensitivity, correlated Monte Carlo, optimization, Decision Register, Action Board | Hand-checked optimization incl. infeasible; same seed same result; decision outcome on a closed period |
| DC-7 | AI advisor (off by default), executive brief | Fake-provider tests: invented figure rejected, disallowed category never sent |

### 10. Migrations

V880–V889. Each table arrives with the phase that first uses it, so no table sits empty and untested for months:
V880 baselines and audit, V881 settings and cost classes (DC-0); scenarios, versions and runs V882 (DC-1; its kind list already holds the DC-2 kinds cashflow, working_capital and expansion, so DC-2 needs no migration); jobs
and forecasts V883 (DC-3, deviation DEV-3); demand and customer scores V884; insights and health V885; decisions and recommendations V886; advisor V887;
V888–V889 spare. This differs from the first plan (which put scenarios and jobs in V880); recorded as deviation DEV-1
in the spec.

## Consequences

- One more optional module; nothing changes for organizations that do not switch it on.
- `reporting` exposes its `application` package as a named interface (read-only use); `ReportEngine.readContext`
  builds a report context without the report-permission check, because the Decision Center has its own permissions.
  Any other module that uses it must keep to reading.
- Forecast quality depends on history. Live companies had two months of postings on 2026-12-22, so DC-3 needs an owner
  decision on demo history before its gate can be met on DEMO.

## Extension points kept for the long-term roadmap

| # | Extension point | Concrete choice in DC-0…DC-7 | Serves |
|---|---|---|---|
| 1 | Unified business data model | Engines consume one typed `BusinessState` built by `BaselineService`; no engine queries tables directly | LR-1 |
| 2 | Versioned snapshots, history | `DcBaselineSnapshot` has `schemaVersion` and any past `asOf` (effective-dated ledgers, ADR-S088) | LR-1, LR-2 |
| 3 | Incremental sync | Snapshot built per section; `DcJob` + a listener hook so sections can later refresh on domain events | LR-1, LR-3 |
| 4 | Interconnected simulation | `ScenarioEngine` = ordered graph of pure driver rules with declared dependencies; Monte Carlo links use the same graph | LR-1 |
| 5 | Multi-horizon planning | Scenario horizon up to 60 months with annual roll-ups (UI offers 3/6/12/24) | LR-2 |
| 6 | One recommendation/action lifecycle | `DcRecommendation` → `DcDecision`, one state machine for insights, Action Board and advisor | LR-3 |
| 7 | Configurable monitoring | Warning rules registered through the alerts framework (`AlertSource`, thresholds, digests) | LR-3 |
| 8 | Secure approvals | Decision approval uses the existing approvals framework and permissions | LR-3 |
| 9 | Extensible prediction | `decision.spi`: versioned `ForecastMethod` and `ScoreModel` | all |
| 10 | Audit + reproducibility | Rules 3 and 7 for every engine via one engine registry (name + version) | all |

## Sign-off

| Item | Owner decision | Date |
|---|---|---|
| Direction, phases, review gate per phase | approved | 2026-12-22 |
| Pure Java engines; AI advisor built but off; drafts only via owning services | approved | 2026-12-22 |
| Long-term roadmap recorded, not authorized | approved | 2026-12-22 |
| Defaults in the spec's sign-off table | open | |

## Appendix — Long-term product roadmap (owner's text, 2026-12-22)

Recorded as given. **Not authorized for implementation** under this ADR.

## ADR-S107 — Long-Term Product Roadmap
### Phase 2: Advanced Business Intelligence & Autonomous Decision Systems

**Scope:** Future enhancements beyond DC-0 through DC-7.

**Objective:** Evolve Decision Center from a business intelligence, forecasting and simulation platform into a continuously learning business management and strategic decision-support system.

These capabilities are architectural and product roadmap commitments, not part of the initial eight implementation phases. They require separate ADRs, technical designs, acceptance criteria and explicit owner approval before implementation.

#### LR-1. Digital Business Twin

**Objective:** Maintain a continuously updated digital representation of the company's financial, operational and commercial state.

The Digital Business Twin should allow management to simulate complex business changes against a model representing the company's actual operations.

**Core functionalities:**

- Continuously updated financial and operational business model.
- Integration with sales, accounting, inventory, procurement, HR, CRM and other ERP modules.
- Representation of business relationships, dependencies and constraints.
- Historical business state reconstruction.
- Real-time or scheduled synchronization with operational data.
- Complex multi-variable business simulations.
- Branch, warehouse and departmental simulation.
- Supply chain and inventory disruption simulation.
- Financial stress testing.
- Business expansion and investment simulation.
- Scenario comparison against actual business conditions.
- Impact analysis across interconnected business functions.

**Example use cases:**

- What happens if sales increase by 30% while supplier costs increase by 15%?
- What happens if our largest supplier stops delivering?
- What happens if we open three additional branches?
- How would a 20% reduction in customer demand affect cash flow, inventory and profitability?
- What happens if we increase production capacity?

**Expected outcome:** Management can experiment with complex business decisions using a model of the company without disrupting actual operations.

#### LR-2. Strategic Planning & Long-Range Forecasting

**Objective:** Help management develop, simulate and monitor long-term business strategies.

**Core functionalities:**

- Three-year and five-year business planning.
- Long-range revenue and profitability projections.
- Strategic growth targets.
- Capital expenditure planning.
- Investment portfolio planning.
- Branch and market expansion strategies.
- Long-term workforce planning.
- Operational capacity planning.
- Long-term cash flow and capital requirements.
- Inflation and economic assumption modeling.
- Multiple strategic scenarios.
- Strategic budget allocation.
- Target-versus-actual performance tracking.
- Strategic KPI monitoring.
- Annual and multi-year investment prioritization.

**Example use cases:**

- What revenue and investment levels are required to double the business in five years?
- How much capital will we need to open five new branches?
- What is the expected financial impact of expanding into another country?
- How should we distribute available capital between expansion, equipment and working capital?
- Can the business sustain its planned growth without external financing?

**Expected outcome:** Management can translate long-term business objectives into measurable financial and operational plans, supported by continuously updated forecasts.

#### LR-3. Autonomous Business Monitoring & Intelligent Operations

**Objective:** Continuously monitor business operations, identify important changes, anticipate problems and prepare recommended actions for management approval.

**Core functionalities:**

- Continuous or scheduled monitoring of ERP transactions and KPIs.
- Automated anomaly and deviation detection.
- Early-warning notifications.
- Business risk monitoring.
- Predictive operational alerts.
- Automated recommendation generation.
- Recommendation prioritization by urgency, financial impact and confidence.
- Automated preparation of approval-ready actions.
- Escalation to responsible managers.
- Recommendation lifecycle tracking.
- Monitoring of implemented recommendations.
- Actual-versus-expected outcome measurement.
- Configurable organizational monitoring policies.
- Management notification and escalation workflows.

**Example use cases:**

- Detect that inventory for an important product will run out within seven days.
- Identify an unexpected increase in operating expenses.
- Detect a deteriorating customer payment pattern.
- Identify a branch whose profitability is declining.
- Detect a potential future cash shortage and prepare a cash management recommendation.
- Identify suppliers whose prices have increased significantly.
- Automatically prepare a draft purchase requisition when inventory replenishment is needed.

**Autonomy and control requirements:**

- Default operation is monitoring and recommendation only.
- Financial and operational actions require appropriate authorization.
- Approved actions must execute through the owning ERP module's application services.
- No direct database writes to bypass business rules.
- No autonomous general ledger posting or payment execution.
- Every recommendation and action must be auditable.
- Management must be able to configure monitoring thresholds and approval requirements.

**Expected outcome:** The ERP evolves toward proactive business management, identifying problems and preparing actions before management needs to manually investigate them.

---

#### Future Architectural Requirements

The initial DC-0 through DC-7 implementation should avoid architectural decisions that would unnecessarily prevent these future capabilities.

Consider the following extension points:

1. A unified business data model capable of representing relationships between operational and financial entities.
2. Versioned business state snapshots and historical reconstruction.
3. Event-driven or incremental data synchronization.
4. Extensible simulation engines supporting interconnected business variables.
5. A strategic planning model supporting multiple planning horizons.
6. A unified recommendation and action lifecycle.
7. Configurable monitoring rules and notification policies.
8. Secure approval workflows integrated with existing ERP permissions.
9. Extensible analytics and prediction services.
10. Auditability and reproducibility across all future decision engines.

#### Implementation Policy

These three capabilities are not authorized for implementation under the initial ADR-S107 delivery.

Each must receive:

- A separate Architecture Decision Record.
- A detailed functional specification.
- A technical architecture.
- Database and integration design.
- Security and permission analysis.
- Performance and scalability assessment.
- Testing and acceptance criteria.
- Explicit owner approval.

**Long-term product vision:**

Decision Center should evolve through four levels:

1. **Understand:** Analyze actual business performance.
2. **Predict:** Anticipate future business outcomes.
3. **Simulate and Optimize:** Evaluate possible decisions before implementation.
4. **Monitor and Adapt:** Continuously monitor business performance, recommend actions and measure their results.

The long-term goal is to create an intelligent ERP that helps businesses understand their current position, anticipate future conditions, evaluate strategic decisions and proactively improve their operations.
