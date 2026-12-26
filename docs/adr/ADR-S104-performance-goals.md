# ADR-S104 — Performance and goals: one scorecard module, figures supplied by each module

- Status: **approved** by the owner (2026-12-19), see *Sign-off*. Built in five steps, PR 1 to PR 5; what is merged stands in [`PORT_STATUS.md`](../PORT_STATUS.md).
- Functional contract: [`docs/spec/performance.md`](../spec/performance.md). This ADR says **how it is built and why**;
  the specification says **what it must do**, in numbered rules that the tests refer to.
- Builds on: ADR-S021 (alert sources, the plug-in pattern), ADR-S048 (HR talent), ADR-S057 (sales report facts),
  ADR-S061 (approval rules), ADR-S065 (notification routing).
- Migrations: **V865, V866 and V868**, recorded in [`migration-registry.md`](migration-registry.md). V864 is the company time zone
  (ADR-S105).

## Context

Management wants to set targets for a period, follow progress, compare target with actual at the end, explain the
misses, agree what to do about them and set the next targets. This must work for the company, its departments, its
teams and its employees, in every part of the business.

Three pieces exist today and do not talk to each other:

| Piece | What it does | What is missing |
|---|---|---|
| HR review cycles (`HrTalentService`, ADR-S048) | Goals per employee, scored 1–5 by a manager | Targets are free text, no measured result, employees only |
| Sales targets (`SalesTargetService`) | Real figures for six sales measures | Sales only, no approval, no evaluation |
| Analytics dashboards (ADR-S020) | Real figures for every module | No targets, no owner, no history of results |

There is no general team table either. Sales, helpdesk and quality each have their own.

## Decision

### 1. One module owns targets, each module supplies its own figures

A new module `performance` holds KPI definitions, scorecards, targets, evaluations and corrective actions. It contains
**no sales, finance, stock, purchasing, HR or project calculation**. It asks for figures through one interface:

```java
package com.inventoryerp.performance.spi;

public interface KpiSource {
    /** The automatic KPIs this module offers: key, method, unit, direction, filters, permission needed to add it. */
    List<KpiDescriptor> kpis();

    /** The two raw parts of one KPI for many owners over one period, in one query. Reads only. */
    Map<String, KpiParts> measure(KpiQuery query);
}
```

`KpiQuery` carries the KPI key, the dates, the filters and, per owner, the set of people it covers. A source counts each
record once per owner, also when two people of a team share it (spec ORG-6). The pattern is the one `AlertSource`
already uses.

| Source | Module | Reads the figures from |
|---|---|---|
| `SalesKpiSource` | sales | `SalesReportFacts` and the sales order and payment tables |
| `FinanceKpiSource` | accounting | `FinancialReportsService`, `CostCenterReportService`, `BudgetService` |
| `ExpenseKpiSource` | expenses | `ExpenseReportService` |
| `ReceivablesKpiSource` | reporting | `OpenItems`, which can rebuild open invoices for a past date |
| `InventoryKpiSource` | inventory | the stock ledger, `InventoryValuationService`, count sessions |
| `ProcurementKpiSource` | procurement | purchase requests, orders and receipts |
| `HrKpiSource` | hr | the attendance calculation of section 6 |
| `ProjectKpiSource` | projects | milestones and tasks |

### 2. Dependencies point one way

```
 sales  accounting  expenses  reporting  inventory  procurement  hr  projects
    \        \          \         |          /           /       /      /
     `--------`----------`--->  performance.spi  <------'-------'------'
                                     |
                 kernel · core · alerts · notificationrouting · dms
```

`performance` imports only the five modules on the last line. None of them reaches a module of the first line, so no
cycle appears; `ModularityTests` proves it in every pull request. `performance` reads departments, teams and employees
with plain SQL, as `crm` already does. HR reads the results of closed scorecards through `performance.spi.ClosedResults`,
the Report centre reads rows through `performance.spi.PerformanceFacts`. Both answer only with what the person asking may
open.

### 3. Organisation teams belong to HR

`HrTeam` and `HrTeamMember` are general teams for any department. `performance` never reads the sales team table. Sales
teams stay managed where they are: saving one updates its linked HR team in the same transaction, so nobody types a
team twice. The link goes one way, `crm` → `hr`.

### 4. A figure is two raw parts and a method

Every figure is stored as `part` and `whole`, never as a ready-made percentage. The method (sum, count, average, ratio,
difference, closing balance) says how to combine them. A team or department figure is rebuilt from the parts.

| | Orders | Total days | Average |
|---|---|---|---|
| Buyer A | 10 | 20 | 2.0 |
| Buyer B | 2 | 16 | 8.0 |
| **Department, from the parts** | **12** | **36** | **3.0** |
| Average of the two averages (wrong) | | | 5.0 |

### 5. Figures are calculated by the system, stored, then fixed

- A nightly job and the **Refresh** button calculate as the system, not as the person looking. Users have branch limits
  and cost permissions, so a figure calculated per viewer would differ from person to person.
- One value per goal per day is kept (`PerfGoalValue`), which gives the progress line.
- Submitting the evaluation writes the figures into an evaluation revision (`PerfEvaluation`, `PerfGoalResult`). The
  approver decides on exactly those figures. Approval makes them final.
- A closed result is never recalculated. A later change in the source data is shown beside it. Reopening creates the
  next revision and keeps the previous one.
- Days, weeks and months begin at midnight in the company's time zone, in a KPI and in the report it must equal (spec
  SRC-3). `performance` takes the zone from the one place the ledger uses (`Organization.timezone`). Moving the reports
  that still count in UTC is a pull request of its own and comes before the KPIs that read them.

### 6. Attendance gets its own calculation

`HrAttendanceService.summary` is kept as it is for parity with the NestJS reference: it counts every attendance row,
leave and absence included, and no screen uses it. Performance uses a new calculation built on the working-day function
payroll already uses (`HrPayrollCalculator.workingDays`), following rules ATT-1 to ATT-14 of the specification. Both
rates stay off the scorecards until the client's attendance rules are confirmed in Setup (ATT-13).

### 7. Approvals use the existing engine

`kernel/approvals` already has ordered steps, conditions, an inbox and a decision history. Three things are added to it:

1. **Line manager** as an approver type, next to department manager, role, named user and permission.
2. **Delegation** (`ApprovalDelegation`): a person hands their decisions to someone else between two dates. The decision
   records both people. It is offered for performance documents only in this release.
3. **A required reason on rejection**, per document type. It is switched on for performance documents; every other
   document type keeps its current behaviour.

Performance documents need an approver: the one the rule names, or a holder of `performance:approve`, who may decide
beside them and in their place (spec APR-14). When there is neither, submitting is refused with a message saying what to
set up (spec APR-5).

The stricter rules belong to document types, not to this module: a module names its types with a `StrictApprovals` bean,
and the engine then refuses a submission nobody can decide on, keeps the people in the snapshot key `makerIds` and their
delegates away from the decision, asks for a reason on a rejection and offers delegation. The bean also names the two
permissions that widen this: who decides on everything, and who may decide on their own documents. Types nobody names keep
the behaviour of ADR-S061.

### 8. HR reads the result, payroll never does

A review cycle can take its goal score from closed scorecards instead of from the manager. Existing cycles do not
change. No code path leads from `performance` to payroll, salaries, commissions or bonuses.

### 9. Security

Seven permissions, and a visibility rule based on who manages whom, both enforced in the backend (spec section 13). A
company changes at any time which role holds which of them; administrators start with all (spec SEC-9). Every table has `organizationId`, row-level security and a filter in every query. A person can only put an automatic KPI on a
scorecard when they are already allowed to see that data.

### 10. Data integrity and concurrency

| Risk | Protection |
|---|---|
| Two people edit the same scorecard | The row has a version. The second save is refused with HTTP 409 and nothing is lost |
| Figures change while the evaluation is being submitted | The job and the submit both lock the scorecard row and check its status again |
| The job runs twice | ShedLock, and one value per goal per day by unique key |
| Two scorecards for the same owner and period | Unique key on owner, period type and start date |
| An approval message arrives twice | The decision is applied only when the request is the scorecard's open request, so the second one does nothing |
| A slow figure query blocks users | Sources read before the scorecard row is locked; the lock covers only the write |
| Deadlock | One lock order: scorecard, then its goals. Linked scorecards are read, not locked |

### 11. Rollout, rollback and recovery

Performance writes to its own tables only. It posts nothing to the ledger, stock or payroll.

- **Switching on.** The module is an add-on of HR, like PLM is of manufacturing. Only administrators hold its
  permissions at first, so nobody else sees it until roles are given access.
- **Rollback, before the first scorecard is submitted.** Switch the module off or return to the previous release. The
  migrations only add tables, columns and one wider check, so the previous release runs on the new database. The gate of
  PR 1 proves this by starting the previous release on it.
- **Recovery, once scorecards are in use.** Data is never removed to undo a release. A wrong figure is corrected at its
  source and refreshed; a closed scorecard is reopened, which keeps the earlier result. Switching the module off stops
  screens, job and notifications and keeps all data.
- **PR 1 also corrects existing behaviour** (the salesperson stored on invoices, the sales target report). Those changes
  are listed with their effect on existing figures before they go live, because returning to the previous release does
  not restore a corrected row.

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Extend sales targets | Only salespeople, teams, branches and categories of sales; every other department would need a second system |
| Extend HR goals | Employees only, text targets, and HR would have to know every module's figures |
| Use the sales team table for all teams | Ties HR, finance and warehouse teams to the CRM |
| Calculate when the page opens, store nothing | Viewers would see different figures, and closed results would change |
| Store percentages and average them | Wrong for averages and ratios, see section 4 |
| Let modules push events into running totals | Back-dated and corrected documents drift out of step, and there is no figure for earlier periods |
| A separate approval flow | A second inbox and a second set of rules for the same people |

## Consequences

- One place answers what was achieved, why, and what changes next period.
- Adding a KPI area later (production, quarry, fleet, helpdesk) means one more `KpiSource`. `performance` does not
  change.
- A KPI is only as good as the report behind it. Each pull request that adds KPIs must show them equal to that report.
- HR data becomes more important: line managers, department managers, teams, holidays and leave must be kept up to date.
- Figures are up to one day old between refreshes.

## Delivery

Documents first (this ADR and the specification), then five pull requests, each with an acceptance gate (spec
section 18) whose evidence is in the pull request. On 2026-12-20 the owner asked for the whole module without a stop
between the gates and authorised merging its pull requests once all their checks have passed (spec 19.7). Deploying
needs the owner's word.

## Sign-off

| Item | Approver | Date | Remarks |
|---|---|---|---|
| Architecture (this ADR) | Owner | 2026-12-19 | Approved as the architectural baseline |
| Functional specification (`docs/spec/performance.md`) | Owner | 2026-12-19 | Approved as the functional baseline |
| Permissions that can be changed, administrators start with all of them (spec 19.7) | Owner | 2026-12-20 | Approving became a permission, also of one's own proposals |
| Defaults and changed points (spec section 19) | Owner | 2026-12-19 | Q7 answered: company time. Q1, Q5 and Q6 wait for the client (spec 19.5) |
