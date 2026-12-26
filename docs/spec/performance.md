# Performance and goals — functional specification

Module `com.inventoryerp.performance`. Spring-native (no NestJS counterpart).
Architecture and reasons: [ADR-S104](../adr/ADR-S104-performance-goals.md).

**Status: approved by the owner on 2026-12-19** as the functional baseline (section 19). All five steps of section
18 are built. Three questions wait for the client's answer; 19.5 says what starts with a default and what stays closed.

**How to use it.** Every rule has a number (`CAL-4`). Tests carry the number of the rule they prove, and each pull
request lists rule, test and result. A rule changes only by a new signed line in section 19.

| Section | Rules | Section | Rules |
|---|---|---|---|
| 3 Organisation and ownership | ORG | 10 Approvals | APR |
| 4 Periods | PER | 11 Evaluation, reasons and actions | EVA |
| 5 KPI definitions | KPI | 12 Trends | TRD |
| 6 Calculation | CAL | 13 Permissions and security | SEC |
| 7 Attendance and lateness | ATT | 14 HR appraisal | HRA |
| 8 Automatic KPIs | SRC | 15 Job, notifications, history | OPS |
| 9 Scorecard lifecycle | LIF | 17 Routes, screens and reports | REP |

## 1. Purpose

Management sets targets at the start of a period, follows progress, compares target with actual at the end, and records
why a target was beaten or missed and what will be done differently. The module answers three questions: what did we
achieve, why, and what changes next period.

Not part of this module: pay, bonus and commission; strategic objectives (OKR); performance improvement plans; figures
from production, quarry, fleet and helpdesk. These can follow later without changing the rules below.

## 2. Terms

| Term | Meaning |
|---|---|
| KPI | Something that is measured, with its method, unit and source: "Net sales", "Attendance" |
| Scorecard | The targets and results of one owner for one period |
| Goal | One KPI on a scorecard, with a target and a weight |
| Owner | Whose results are measured: the company, a department, a team or an employee |
| Responsible person | The one person who answers for the scorecard (ORG-7) |
| Manager | The person who prepares the targets and the evaluation (ORG-7) |
| Approver | The person who accepts or rejects them (section 10) |
| Achievement | How far the target was reached, in percent |

## 3. Organisation and ownership

- **ORG-1** There are four levels: company, department (`HrDepartment`), team (`HrTeam`, new) and employee
  (`HrEmployee`).
- **ORG-2** A team has a name, a code, a leader, members and a department. Without a department of its own it takes its
  leader's. Any department can have teams, and no sales team is needed.
- **ORG-3** Membership has a first and a last day. No first day means "since the beginning". A person can be in several
  teams.
- **ORG-4** Sales teams are still managed on the Sales Teams screen. Saving one updates its linked HR team in the same
  transaction: name, leader, members, department, active or not. Linked teams are read-only in HR. A sales team member
  without an employee record is left out and shown as a warning. Existing sales teams are copied once by migration.
- **ORG-5** A person counts, with all their results of the period, for the department and the teams they were in
  **last** during that period. Someone who moves from Team A to Team B on 15 December counts for Team B for all of
  December. Someone who leaves the company on 10 December still counts for their last team. Past departments come from
  the transfer history; a department changed without a transfer carries no date, so the current one is used.
- **ORG-6** A department or company figure is measured for the whole group at once, not added up from its people. Each
  record counts once per owner. A task shared by two members counts once for each of them and once for the team.
- **ORG-7** Who does what:

  | Scorecard of | Responsible person | Manager (prepares) |
  |---|---|---|
  | Employee | The employee | Line manager |
  | Team | Team leader | Team leader |
  | Department | Department manager | Department manager |
  | Company | General manager (chosen in setup) | General manager |

  The approver is in APR-2.

- **ORG-8** An employee without a login can have a scorecard. Their manager types figures and comments for them. They
  cannot prepare or approve.
- **ORG-9** "Your people" are the employees who report to you, directly or through others. Saving a line manager that
  would create a circle (A reports to B, B reports to A) is refused.

## 4. Periods

- **PER-1** A scorecard covers one week, month, quarter or year.
- **PER-2** A week is seven days from the company's first day of the week (setting, default Monday). It is named by its
  first day, so a week across New Year is not ambiguous.
- **PER-3** A month is a calendar month. The year is the financial year, from the existing setting "Fiscal Year
  Start". A quarter is three months of that year. With a July start, the first quarter is July to September.
- **PER-4** "Today" is the date in the company's time zone.
- **PER-5** An owner has at most one scorecard per period type and start date. Cancelled ones do not count.
- **PER-6** An owner may have a monthly and a yearly scorecard at the same time. They are independent and never added
  together.
- **PER-7** Targets approved after the last day of the period are allowed, but the scorecard and the reports show "Set
  after the period".

## 5. KPI definitions

- **KPI-1** A KPI records:

  | Field | Content |
  |---|---|
  | Name, description | What is measured, in plain words |
  | Unit | Money, number, percent, days, times, or a unit you type |
  | Direction | Higher is better, or lower is better |
  | Method | One of KPI-2 |
  | Data source | Automatic (section 8) or typed in |
  | Frequency | The shortest period it makes sense for |
  | Default target, default weight | Proposed when the KPI is added to a scorecard |
  | Responsible owner | The employee who looks after the definition and its data |
  | Filters allowed | Branch, product category, cost centre, project |
  | Limits | When a goal is on track, at risk or behind (CAL-9) |

- **KPI-2** Six methods. Every figure is stored as two parts:

  | Method | Figure | Example | Parts |
  |---|---|---|---|
  | Sum | total of the first part | Net sales | amount |
  | Count | number of records | New customers | number |
  | Average | first ÷ second | Days to process an order | days, orders |
  | Ratio | first ÷ second, shown in % or "times" | Attendance | present, expected |
  | Difference | first − second | Gross profit | sales, cost |
  | Closing balance | value on the last day | Overdue debt | amount |

- **KPI-3** A group figure is always rebuilt from the parts, never averaged from percentages. Buyer A handles 10 orders
  in 2 days each and buyer B handles 2 orders in 8 days each: the department takes 36 ÷ 12 = **3.0 days**, not 5.0.
- **KPI-4** For an automatic KPI the source fixes method, unit and direction. The company can change its name, default
  target, weight, limits and responsible owner, or switch it off.
- **KPI-5** For a typed-in KPI the company chooses everything. Average, ratio and difference ask for both parts.
  - Each entry has a date, a note and an optional file.
  - For a closing balance the latest entry counts. For every other method the entries add up, so you enter what was
    achieved since the last entry.
  - The responsible person, the manager and the KPI's responsible owner may enter figures. The evaluation shows who
    typed each figure.
  - An entry can be corrected until the evaluation is submitted. The earlier value stays in the history.
- **KPI-6** Once a KPI is on a submitted scorecard, its method, unit, direction and source cannot change. Create a new
  KPI instead. Switching a KPI off keeps its history.
- **KPI-7** A goal copies the KPI's definition when it is added. Later changes to the library do not touch existing
  scorecards.
- **KPI-8** Each goal says what it measures: **the owner's own people**, or **the whole company**, with optional
  filters. Sales, stock and ledger records carry no department, so this choice is always explicit. A choice the KPI
  cannot honour is refused with a message and never ignored.
- **KPI-9** The same KPI can be on a scorecard twice only with different filters.
- **KPI-10** Units sold are counted in each product's base unit. When a goal covers products with different base units,
  the screen warns that unlike units are being added and suggests a product category.
- **KPI-11** A KPI is refused on a scorecard shorter than its frequency. Budget KPIs need at least a month.
- **KPI-12** Money is in the company's base currency.
- **KPI-13** A goal can carry a text with the expected outcome, and a scorecard a text with the expectations for the
  period. A goal without a natural number, such as introducing a new stock procedure, is a typed-in KPI in percent
  complete, with the method sum: you enter the progress made since the last entry.

## 6. Calculation

- **CAL-1** Achievement:
  - higher is better: `1 + (actual − target) ÷ |target|`, which is `actual ÷ target` for a target above zero;
  - lower is better: `1 − (actual − target) ÷ |target|`, which is `2 − actual ÷ target` for a target above zero.

  | Case | Target | Actual | Achievement |
  |---|---|---|---|
  | Revenue, higher is better | 50,000 | 42,000 | 84.0% |
  | Expenses, lower is better | 20,000 | 22,000 | 90.0% |
  | Expenses, lower is better | 20,000 | 18,000 | 110.0% |
  | Planned loss, higher is better | −10,000 | −8,000 | 120.0% |
  | Planned loss, higher is better | −10,000 | −12,000 | 80.0% |

- **CAL-2** A target of zero is met (100%) or not (0%). Lower is better: met at zero or less. Higher is better: met at
  zero or more. Examples: 0 accidents is 100%, 3 accidents is 0%; a budget variance of +150 is 100%, −20 is 0%.
- **CAL-3** Achievement is never below 0%. In the overall result each goal counts for at most 120% (setting); the goal
  itself shows its real value. Example: 900 units on a target of 500 shows 180% and counts as 120%. With a second goal
  at 60% and equal weights the overall is 90.0%.
- **CAL-4** Overall = sum of (weight × achievement) ÷ 100. Weights must total exactly 100. "Equal weights" fills them in
  and gives the last goal the remainder.

  | Goal | Target | Actual | Achievement | Weight |
  |---|---|---|---|---|
  | Units sold | 500 | 380 | 76.0% | 33.33 |
  | Revenue | 50,000 | 42,000 | 84.0% | 33.33 |
  | New customers | 30 | 35 | 116.7% | 33.34 |
  | **Overall** | | | **92.2% (Below target)** | 100.00 |

- **CAL-5** A goal without data shows "No data", never 0%. It is left out of the overall, the other weights are scaled
  up, and the scorecard says so ("Based on 60% of the weight"). Example: revenue 84.0% with weight 40, new customers
  116.7% with weight 20, a third goal without data with weight 40: (84 × 40 + 116.67 × 20) ÷ 60 = 94.9%. When no goal
  has data there is no overall and no rating.
- **CAL-6** Zero and "no data" are different. No sales in the period is a real 0. An average or ratio whose second part
  is zero, a typed-in KPI without entries and a source that reports no data are "No data".
- **CAL-7** Calculation uses exact decimals. Only the result is rounded: percentages to one decimal, money to the
  currency's decimals, half up. The rating uses the rounded percentage, so what you see is what is rated: 99.95% shows
  as 100.0% and is On target.
- **CAL-8** Rating bands (setting; a band starts at its lower limit):

  | Overall | Rating | Score |
  |---|---|---|
  | 110% and above | Exceeded | 5 |
  | 100% to below 110% | On target | 4 |
  | 80% to below 100% | Below target | 3 |
  | 60% to below 80% | Well below | 2 |
  | Below 60% | Poor | 1 |

- **CAL-9** Progress during the period. Sum, count and difference build up over time, so they are compared with the
  part of the target expected by now: `target × completed days ÷ days in the period`. Average, ratio and closing
  balance are compared with the full target. Defaults, adjustable per KPI:

  | Achievement against what is expected by now | Status |
  |---|---|
  | 110% and above | Ahead |
  | 90% to below 110% | On track |
  | 70% to below 90% | At risk |
  | Below 70% | Behind |

  Target 500 units in a 30-day month, after 12 completed days (200 expected): 230 sold is 115% Ahead, 190 is 95% On
  track, 160 is 80% At risk, 130 is 65% Behind.
- **CAL-10** Until a tenth of the period has passed, the status is "Too early". The figures are shown.
- **CAL-11** Figures are calculated as the system, not as the person looking, and stored. Every viewer sees the same
  number.
- **CAL-12** Variance = actual − target, in the unit of the KPI. The direction decides whether it is favourable. While
  the period is open, the difference to the target expected by now is shown as well.

  | KPI | Target | Actual | Variance | |
  |---|---|---|---|---|
  | Units sold, higher is better | 500 | 380 | −120 | Unfavourable |
  | New customers, higher is better | 30 | 35 | +5 | Favourable |
  | Expenses, lower is better | 20,000 | 22,000 | +2,000 | Unfavourable |

## 7. Attendance and lateness

- **ATT-1** A **working day** is a day that is not a weekly day off (Payroll settings) and not a company holiday, yearly
  recurring holidays included.
- **ATT-2** An **expected day** is a working day on which the person was employed, without:
  - approved leave (ATT-3);
  - a day recorded as "Off day", for staff on a rota;
  - a day on which the person was suspended, from the status history.

  While the period is open, only completed days count.
- **ATT-3** **Approved leave** is a leave request with status Approved that covers the day, paid or unpaid. Pending,
  rejected and cancelled requests are not leave. An attendance row marked "On leave" without an approved request is not
  leave either; HR sees it in the check list of ATT-12.
- **ATT-4** **Present** is an expected day with a clock-in, or one recorded as Present, Late or Early leave. A day that
  HR marked Absent stays absent, also with a clock-in. A clock-in belongs to its calendar day, as on the attendance
  screen.
- **ATT-5** **Absent** is expected minus present. An expected day with no record at all is an absence.
- **ATT-6** **Attendance = present ÷ expected.** Approved leave is neither present nor absent. It is shown next to the
  rate.
- **ATT-7** **Lateness = late days ÷ present days that can be judged.**
  - A day is late when it is recorded as Late, has late minutes, or the clock-in is after the start of the shift plus
    its grace minutes. That also holds when the person forgot to clock out.
  - A clock-in on a day without a shift cannot be judged. It is left out of the rate and listed for HR. Example: 17 days
    present, 2 of them late and 5 without a shift: 2 ÷ 12 = 16.7%.
  - When no day can be judged, lateness is "No data".
- **ATT-8** Work on a day off, a holiday or a leave day does not raise the rate. It is shown as "extra days".
- **ATT-9** A team or department adds up the days, not the percentages:

  | | Expected | Present | Rate |
  |---|---|---|---|
  | Person A | 18 | 17 | 94.4% |
  | Person B | 21 | 21 | 100.0% |
  | Person C (joined mid-month) | 10 | 8 | 80.0% |
  | **Team** | **49** | **46** | **93.9%** (the average of the three rates would be 91.5%) |

- **ATT-10** Leave counts in whole days, because a leave request has only a first and a last day. A person who takes
  half a day off and works the other half is present.
- **ATT-11** A person without any attendance record in the period is "No data", not 0%. They are left out of the group
  and counted beside it ("3 of 12 people have no records").
- **ATT-12** HR can check every person before the figures are used: working days, leave, off days, expected, present,
  absent, late, extra days, "On leave" rows without an approved request, and days that could not be judged. The existing
  `/hr/attendance/summary` route stays unchanged.
- **ATT-13** Attendance and lateness count only under confirmed rules. Setup shows the two questions (is a day without
  any record an absence, ATT-5; are shifts and clock-ins used, ATT-7) with their defaults, and keeps who confirmed them
  and when. Until then both KPIs can be neither added to a scorecard nor handed to HR; the check list of ATT-12 works.
- **ATT-14** If the client answers that a day without any record is **not** an absence, such a day is left out of the
  expected days and listed for HR. The example month with one day without a record then gives 17 ÷ 17 = 100%. Changing
  an answer later never alters a result that is already fixed (LIF-5).

**Example.** A month with 22 weekdays and 1 holiday, and a person with 3 days of approved leave: 22 − 1 − 3 = 18
expected. Present on 17 days, all with a shift, and late on 2: attendance 17 ÷ 18 = **94.4%**, lateness 2 ÷ 17 =
**11.8%**, 1 day absent, 3 days on leave.

## 8. Automatic KPIs

- **SRC-1** Only posted or confirmed records count. Drafts and cancelled documents do not.
- **SRC-2** Each KPI must equal the report named beside it for the same dates and filters. The only differences allowed
  are the ones listed here.
- **SRC-3** A day, week, month, quarter and year begins at midnight in the company's time zone, for every KPI and for
  the report it must equal. The zone is a place from the time-zone database, such as `Africa/Juba`, never a fixed number
  of hours, because a place can change its offset. The existing reports that counted from midnight UTC were moved to
  company time before the first KPI was built ([ADR-S105](../adr/ADR-S105-company-time-zone.md)), with tests on both
  sides of a day, week and month limit.
- **SRC-4** When a source fails, the goal keeps its last figure and shows "Not updated since …". It never becomes 0 or
  "No data", and the other sources continue.
  A draft may still lack a choice its KPI cannot do without, such as the budget: until then the goal has no data, which
  is not a failure.
- **SRC-5** "Whole company" includes records that belong to nobody, such as a sale without a salesperson. The
  departments together can therefore be less than the company.

### Sales

| KPI | Method | Definition | Belongs to | Must equal |
|---|---|---|---|---|
| Net sales | Sum, money | Every line of posted invoices and POS sales that posts to revenue (products, menu items, charges) less credit notes and refunds, after discount, before tax | Salesperson of the invoice, else owner of the order, else the customer's salesperson. POS: the person who served | Sales by Salesperson |
| Units sold | Sum, units | The quantities of the same lines, in base units | Same | Sales by Salesperson |
| Gross profit | Difference, money | Net sales less the cost of the goods issued | Same | Gross Profit by Salesperson |
| Confirmed orders | Count | Sales orders confirmed in the period and not cancelled | Owner of the order | Sales target "Number of orders" on Commissions & Targets |
| New customers | Count | Customers whose first invoice or POS sale falls in the period | Salesperson of that first sale | Salesperson Customer Acquisition, see below |
| Cash collected | Sum, money | Money received from customers by payment date, less refunds paid | Salesperson of the invoice it paid, else the customer's | Sales Collection Summary less Refund Report, see below |

Filters: branch; product category for the first three.

Differences allowed:
- **New customers.** None: report and KPI count each customer once, till sales included. Both leave out the walk-in
  customer, and customers who came in with an opening balance, because they are not new.
- **Cash collected.** The KPI leaves out payments by gift card or store credit, because that money came in earlier, and
  money received back from suppliers. Example: 52,000 received, of which 2,000 by gift card, and 1,500 refunded =
  48,500. A deposit counts on the day it is received, as in the report, and not again when it pays an invoice (ADR-S094
  M4); paying it back lowers the figure. Tax that a customer withholds counts as received,
  because it settles the invoice. A refund paid on a credit note carries no branch, so it lowers the figure of the
  company and the salesperson but of no branch, as in the Refund Report. Cash that the till pays back without a receipt
  is a refund too, although it is no payment document; it counts for the branch of the till.
- **Units sold.** None: report and KPI add up base units, so two cartons of 24 are 48 in both.

### Finance

| KPI | Method | Definition | Must equal |
|---|---|---|---|
| Revenue | Sum, money | Net revenue in the ledger | Profit & Loss |
| Expenses | Sum, money, lower | Operating expenses in the ledger | Profit & Loss |
| Net profit | Difference, money | All income less all costs | Profit & Loss |
| Budget variance | Difference, money | Budget less actual on expense accounts, from the budget chosen on the goal | Budget vs Actual |
| Budget used | Ratio, %, lower | Actual ÷ budget, same source. Target usually 100% | Budget vs Actual |
| Department spending | Sum, money, lower | Expenses recorded for the department, tax included | Expense Analysis by department, Total |
| Overdue debt | Closing balance, money, lower | Customer invoices past their due date, open on the last day | AR Aging Summary for that date |

Ledger figures have no salesperson, so revenue, expenses and net profit measure the whole company or one cost centre
(which must equal the cost centre's Profit & Loss). A sales team uses Net sales. Budget KPIs follow the branch or cost
centre of the chosen budget. Overdue debt belongs to the invoice's salesperson and can be limited to a branch. While a
period is open, the current month's budget counts by completed days, and the actual up to the same day. A cost centre
includes everything below it, as on its Profit & Loss. An invoice without a due date is due on its own date, as in the
ageing report.

Budget variance with target 0 is all or nothing (CAL-2). Budget used is graded: 105% used gives 95.0%, 90% used gives
110.0%. It is the better choice for a department scorecard.

### Stock, purchasing, staff and projects

| KPI | Method | Definition | Belongs to | Must equal |
|---|---|---|---|---|
| Stock turnover | Ratio, times | Cost of goods issued for sale and production, less what came back ÷ average of opening and closing stock value | Company, branch, category | New; stock values equal Inventory Valuation |
| Count accuracy | Ratio, % | Lines counted without a difference ÷ lines counted, in submitted counts. Opening counts are left out | Company, branch, category | New |
| Order processing time | Average, days, lower | Calendar days from approval of the purchase request to sending the order. When no sending date is recorded: to its approval, or to the day it was raised if it needed none. Orders without a request are left out | Person who created the order | New |
| Supplier on time | Ratio, % | Receipts on or before the expected date ÷ receipts with an expected date | Person who created the order | Supplier Performance |
| Attendance | Ratio, % | Section 7 | The employee | HR check list (ATT-12) |
| Lateness | Ratio, %, lower | Section 7 | The employee | HR check list (ATT-12) |
| Milestones on time | Ratio, % | Milestones due in the period and reached by their deadline ÷ milestones due | Project manager | New |
| Tasks on time | Ratio, % | Project tasks due in the period and closed by their deadline ÷ project tasks due. Cancelled tasks and personal to-dos are left out | Assignees | New |

Examples: 60,000 issued with 50,000 opening and 30,000 closing stock = 1.5 times; 188 of 200 lines correct = 94.0%;
18 of 24 receipts on time = 75.0%. A new calculation is proven with a hand-worked case that the owner can repeat.

Employee productivity has no single measure. Each role gets the KPIs that describe its work, automatic or typed in.

## 9. Scorecard lifecycle

```
 Draft ──submit──▶ Submitted ──approve──▶ Active ──period ends──▶ Review ──submit──▶ Evaluated ──approve──▶ Closed
   ▲                   │                                            ▲                    │                    │
   └─reject, withdraw──┘                                            ├──reject, withdraw──┘                    │
                                                                    └──────────────reopen─────────────────────┘
```

- **LIF-1** Only these changes of state exist. Anything else is refused.

  | Change | Who | Needs |
  |---|---|---|
  | New → Draft | Manager | PER-5 |
  | Draft → Submitted | Manager | LIF-2 |
  | Submitted → Active | Approver | Every approval step done |
  | Submitted → Draft | Approver rejects, or the manager withdraws | A rejection needs a reason |
  | Active → Review | The nightly job after the last day, or the manager when the person has left | LIF-8 for the second case |
  | Review → Evaluated | Manager | EVA-2 to EVA-4, no target change waiting |
  | Evaluated → Closed | Approver | Every approval step done |
  | Evaluated → Review | Approver rejects, or the manager withdraws | A rejection needs a reason |
  | Closed → Review | Holder of `performance:approve` | A reason |
  | Draft, Submitted → Cancelled | Manager | A reason |
  | Active, Review → Cancelled | Holder of `performance:approve` | A reason |

  Cancelled is a final state, like Closed but without a result. A draft that was never submitted can be deleted.
  Everything else stays in the history.
- **LIF-2** Submitting targets checks: 1 to 20 goals, weights total 100, every goal has a target, every KPI allows the
  level, period and filters, a responsible person exists, and an approver can be found (APR-5).
- **LIF-3** While a scorecard is Active the manager can ask to change targets, weights or goals. A reason is required
  and the same approval applies. Until it is approved the old targets stay in force. Every version of a target is kept
  with who, when and why. One change can wait at a time. A change still waiting at the end of the period is decided or
  withdrawn before the evaluation is submitted.
- **LIF-4** Submitting the evaluation calculates the figures once more and fixes them. The approver decides on exactly
  those figures. After a rejection they are refreshed again until the next submission. When a figure cannot be
  calculated at that moment, submitting is refused and names the KPI, so that an old figure is never fixed by accident.
- **LIF-5** Approval makes the result final. Source data that changes later never alters it; the goal shows "now X"
  beside the fixed figure. This is checked every night for 90 days and after that with Refresh.
- **LIF-6** Reopening starts a new evaluation and keeps the earlier one with its figures, rating, approver and date.
- **LIF-7** "Copy to next period" creates a draft with the same goals. Each shows the last result and the average of the
  last three periods beside the empty target. Pressing it twice does not create two scorecards (PER-5).
- **LIF-8** When a person leaves, their scorecard can go to Review early. Figures count up to the last working day. The
  target is not reduced by itself; the manager can ask for a target change first.
- **LIF-9** When two people change the same scorecard, the second save is refused: "This scorecard was changed by
  someone else. Reload it and try again." Nothing is overwritten.
- **LIF-10** Targets can be handed down: a department goal can be split over teams or employees. The screen shows how
  much has been handed down ("450 of 500") and warns about a gap without blocking. Each scorecard has its own approval.
  A typed-in goal can take its figure from the goals handed down from it, rebuilt from the parts. An automatic goal is
  always measured on its own.
- **LIF-11** A target can be filled from an existing sales target or an approved budget. The number is copied, the
  source is named, and a later change of the source is shown as a warning.

## 10. Approvals

- **APR-1** The existing approval engine is used, so waiting items appear in the normal Approvals inbox. There are three
  document types: targets, target change and evaluation.
- **APR-2** The approval matrix. Setup shows it as a grid of level × document type, and each cell can be changed. The
  default is the same for all three document types:

  | Scorecard of | Submitted by | Default approver | When that person may not decide (APR-4) |
  |---|---|---|---|
  | Employee | Line manager | Department manager | The submitter's line manager |
  | Team | Team leader | Department manager | The submitter's line manager |
  | Department | Department manager | Holders of `performance:approve`, until a role or a person is chosen | Another holder, else APR-5 |
  | Company | General manager | The same | The same |

  A cell holds one or more steps in order, for example department manager, then general manager, then director. An
  approver is the department manager, the submitter's line manager, a role, named people, or everybody with the
  permission `performance:approve`.
- **APR-3** The last column of the matrix applies when the department manager prepared the targets as line manager, or
  is the person being evaluated. The step then goes one level up, to the line manager of whoever submitted.
- **APR-4** Nobody approves their own work, except an approver with the permission `performance:approve_own`. Without it
  the submitter, anyone who changed the targets since the last approval, and the responsible person cannot decide, and
  neither can a delegate of theirs on their behalf. The permission alone makes nobody an approver. When it is used, the
  history and the audit log say that it was their own proposal, also when a delegate decided for them. Reopening or
  cancelling a scorecard one answers for needs it as well (SEC-1). Administrators hold it at first and lose it like any
  other permission (SEC-9).
- **APR-5** When no approver can be found for a step, submitting is refused: "Nobody can approve this yet. Ask your
  administrator to choose an approver for {level} scorecards in Performance setup." A step never passes by itself, and it
  falls to nobody but the holders of `performance:approve` (APR-14).
- **APR-6** A rejection needs a reason, on every screen and through the API. This applies to performance documents;
  other document types keep their current behaviour.
- **APR-7** After a rejection the manager sees the reason, corrects and submits again. Each submission is a new
  request. The earlier ones stay visible.
- **APR-8** Delegation:
  - It has a delegate, a first and last day (at most 90 days, renewable), document types and a reason.
  - A person sets it for themselves. A holder of `approvals:manage` can set it for someone who is away.
  - Both the person and the delegate can decide; the first decision counts.
  - The history shows "B for A".
  - The delegate cannot decide when B or A is excluded by APR-4.
  - It cannot be passed on: if A delegates to B and B to C, C does not get A's approvals.
  - It can be ended early and stops by itself after the last day.
- **APR-9** When a step needs two approvals, a person and their delegate count as one.
- **APR-10** When the approval rules change while a request waits, the current rules decide who may approve. If nobody
  can, nobody does: the manager withdraws and submits again. Setup lists such requests, also those that still need more
  approvals than people are left.
- **APR-11** Every scorecard shows its approval history: who submitted, approved or rejected, when, for whom, and why.
- **APR-12** Changing the approval grid needs `performance:configure` and `approvals:manage`, because it writes the same
  rules as the Approval Workflows screen. Every change is logged.
- **APR-13** The grid starts with a rule for every level: the department manager for employees and teams, the holders of
  `performance:approve` for departments and the company, because only the client knows who stands above those. The module
  never proposes a role or a person. A cell that somebody empties shows "To be chosen", and submitting is refused (APR-5)
  until it is filled again.
- **APR-14** Holders of `performance:approve` may decide on every step of every request of this module, unless they are
  limited to branches (SEC-4): beside the approver the rule names, and in their place when the rule names nobody who can
  decide, for example in a department without a manager or for a role nobody has. Without a complete rule that is switched
  on nothing can be submitted (APR-5); a rule switched off later still decides on the requests that wait under it. The
  request is in the inbox of every holder; they are told about it only when the named approvers, without whoever
  submitted, are too few. Setup names the holders above the grid.

## 11. Evaluation, reasons and actions

- **EVA-1** The night after the last day the scorecard goes to Review and its manager is told.
- **EVA-2** Every goal below 100% needs a reason from the list and an explanation. A goal with "No data" needs an
  explanation. A goal that was beaten can record what worked.
- **EVA-3** The reason list can be changed. It starts with: stock shortage, staffing, price or competition, customer
  delay or cancellation, supplier delay, equipment or system failure, unrealistic target, budget limit, execution,
  other.
- **EVA-4** A goal below 80% (setting) needs at least one corrective action, or a note why none is needed.
- **EVA-5** An action has a title, an owner, a due date and the goal it belongs to. It is Open, Done with a note, or
  Cancelled with a reason. Actions stay open after the scorecard closes and are shown on the next one.
- **EVA-6** The responsible person can add their own comment during Review. The approver sees it.
- **EVA-7** The rating comes from the calculation and cannot be typed over. A manager who disagrees says so in the
  summary.

## 12. Trends

- **TRD-1** Beside each goal: the previous period, the same period last year and the average of the last three periods.
- **TRD-2** A past figure comes from the closed scorecard if there is one. Otherwise an automatic KPI is calculated from
  existing data and marked "calculated now", and a typed-in KPI shows "–".
- **TRD-3** Change = (now − before) ÷ |before|, or "–" when there is no earlier figure or it is zero. Averages and
  ratios over three periods are rebuilt from the parts. Revenue of 40,000, 45,000 and 38,000 averages 41,000; 42,000
  now is +2.4%. While a period is open, the earlier figures of a sum, count or difference are shown without a change,
  because part of a month against a whole month says nothing.
- **TRD-4** The trends page compares months, quarters and years for any owner you may open. It begins with the first
  closed scorecard.
- **TRD-5** **Consistently under target:** overall below 100% in the last three closed periods of the same type
  (setting). A missing period breaks the run.
- **TRD-6** **Improving or declining:** the latest achievement is at least 5 points (setting) above or below the
  average of the three before it. With 78, 82 and 80 (average 80), 86 is improving, 75 is declining and 83 is steady.
- **TRD-7** Only the same KPI with the same scope and filters is compared.
- **TRD-8** Reasons for missed goals are ranked by how often they occur, per period, level, department and KPI.

## 13. Permissions and security

- **SEC-1** Permissions:

  | Permission | Allows |
  |---|---|
  | `performance:self` | Open your own scorecards and your teams' scorecards, type your own figures, comment, update your own actions |
  | `performance:read` | Open every scorecard of the company, read only |
  | `performance:manage` | Prepare and evaluate for your people, the teams you lead and the departments you manage |
  | `performance:manage_all` | The same for everyone |
  | `performance:approve` | Approve or reject whatever waits (APR-14), reopen a closed scorecard, cancel an active one |
  | `performance:approve_own` | An approver may decide on what they prepared or answer for (APR-4), and reopen or cancel a scorecard they answer for |
  | `performance:configure` | KPI library, approvers, rating bands, reasons, settings; see who may do what |

  The approver named by the rules needs no permission. Everybody else needs `performance:approve`. At first the role
  Administrator holds all seven and no other role holds any; SEC-9 changes it.
- **SEC-2** Who may open which scorecard:

  | Person | May open |
  |---|---|
  | Employee | Their own: targets and figures from Active on, the manager's evaluation and the rating once approved. The scorecards of teams they are in, without figures of single members |
  | Team leader | The team's. Members' own scorecards only as their line manager |
  | Line manager | Those of their people (ORG-9) |
  | Department manager | The department's, its teams' and its employees' |
  | Approver, delegate, holder of `performance:approve` | Those waiting for their decision, and those they decided |
  | Holder of `performance:read` or `manage_all` | All |

- **SEC-3** Any other scorecard is "not found", in lists, details, reports and exports alike.
- **SEC-4** A person limited to certain branches keeps only what they own or manage: `performance:read`, `manage_all` and
  `approve` open nothing more for them. They decide where a rule or their position names them. Company figures are hidden
  from them, unless a rule makes them the approver of the company.
- **SEC-5** An automatic KPI can be added only by someone who may open the report it must equal. Gross profit and stock
  turnover also need the existing permission to see cost. A manager may always add attendance and lateness for their own
  people. Once approved, a figure is visible to everyone who may open that scorecard.
- **SEC-6** Every table has the company id, row-level security and a company filter in every query. Data of another
  company is never reachable.
- **SEC-7** All rules are checked in the backend. The screens only hide what would be refused.
- **SEC-8** With the module switched off for a company, its routes are refused and its data is kept.
- **SEC-9** A company changes at any time which role may do what. Setup → Permissions shows every role with its
  permissions in this module, in plain words, and how many people hold it. These are the permissions of Staff → Roles, not
  a copy; the other permissions of a role stay as they are. Only what was ticked or unticked is changed, so two people do
  not undo each other's changes. Seeing them needs `performance:configure`, changing them also `role:update`. A change
  counts as soon as it is saved, also for requests that already wait, and is logged with the role; further servers of the
  same installation follow within a minute. The menu of somebody who is signed in follows when they reload the page, at the
  latest with the next renewal of their session (15 minutes). What is taken from the administrators stays away after a
  restart or an upgrade. A permission that a later release adds to the module is given to them once, with the first start
  of that release.

## 14. HR appraisal

- **HRA-1** A review cycle has a setting "goal score from": the manager (as today) or performance. Existing cycles stay
  on the manager. It can be changed while the cycle is a draft.
- **HRA-2** With "performance", the cycle names a period type. Used are the employee's closed scorecards of that type
  whose whole period lies inside the cycle.
- **HRA-3** The goal score is the plain average of their overall results, turned into a score by the rating bands.
  Example: 92.2%, 101.5% and 88.0% average 93.9%, Below target, score 3. With a goal weight of 60% and a competency
  score of 4.00 the appraisal is 3 × 0.6 + 4 × 0.4 = **3.40**.
- **HRA-4** The appraisal shows how many scorecards were used ("10 of 12 closed"). With none, the manager scores by
  hand as today and the appraisal says so.
- **HRA-5** The score is fixed when the manager submits the appraisal. Reopening a scorecard later does not change it;
  the appraisal shows a notice.
- **HRA-6** Nothing in this module changes pay, bonus or commission.

## 15. Job, notifications and history

- **OPS-1** Once a night the job calculates every Active and Review scorecard up to yesterday, moves ended periods to
  Review and checks recently closed ones (LIF-5). It can run again without harm: each goal has one value per day.
- **OPS-2** Refresh does the same for one scorecard, at once, today's records included.
- **OPS-3** Figures for many owners are read in one query per KPI. 1,000 goals must be calculated in under two minutes
  on the test data.
- **OPS-4** Notifications, each routed and switched off like the existing ones:

  | When | To |
  |---|---|
  | Something waits for a decision | Approver and delegate |
  | Approved or rejected | Manager and responsible person |
  | A goal becomes Behind (once per change, not daily) | Responsible person and manager |
  | A typed-in goal has no new entry for 7 days (setting) | Whoever enters it |
  | Evaluation due, and still missing after 7 days | Manager; then also the approver |
  | Action due in 3 days, or overdue | Owner of the action and manager |

- **OPS-5** Logged with person and time: every change of state, target, typed-in figure, KPI definition, rating band,
  reason list, approval grid and delegation, and every export.

## 16. Data model

All tables carry `organizationId`, row-level security and created/updated stamps.

| Table | Holds | Unique |
|---|---|---|
| `HrTeam`, `HrTeamMember` (V865) | Teams; members with first and last day; link to a sales team | Team code; sales team link |
| `HrAttendanceRule` (V865) | The two answers of ATT-13, who confirmed them and when | Company |
| `ApprovalDelegation` (V865) | Who decides for whom, from, to, document types, reason | |
| `ApprovalDecision.onBehalfOfId` (V865, new column) | The person a delegate decided for | |
| `PerfKpi` (V866) | KPI library | Code |
| `PerfScorecard` (V866) | Owner, period, state, responsible person, overall, rating, version | Owner + period type + start |
| `PerfGoal` (V866) | KPI copy, scope, filters, weight, link to the goal it was handed down from | |
| `PerfGoalTarget` (V866) | Every version of a target with reason and approval | Goal + version |
| `PerfEntry` (V866, file V868) | Typed-in figures, each with its file if there is one | |
| `PerfGoalValue` (V866) | Calculated parts per day | Goal + day |
| `PerfEvaluation`, `PerfGoalResult` (V868) | Fixed results per evaluation, with the list of members counted, who typed the figures, and what the records say now | Scorecard + revision |
| `PerfAction`, `PerfReason` (V868), `PerfRatingBand` (V866) | Actions, reason list, rating bands | Reason name |
| `PerfGoal`, `PerfGoalTarget`, `PerfScorecard` (V868, new columns) | Where a target was copied from, whether it adds up the goals below, the last day of somebody who left, reminders already sent | |
| `HrReviewCycle`, `HrAppraisal` (V868, new columns) | Goal score source and period type; the closed results an appraisal was scored with | |

Parts are `NUMERIC(20,6)`. No money or quantity uses floating point.

## 17. Routes, screens and reports

| Route | Purpose |
|---|---|
| `GET/POST /performance/kpis`, `GET/PATCH /:id` | KPI library |
| `GET/POST /performance/scorecards`, `GET/PATCH/DELETE /:id` | List, create, open, edit, delete a draft |
| `POST /performance/scorecards/:id/submit · withdraw · cancel · refresh · reopen · next-period` | Lifecycle |
| `POST /performance/scorecards/:id/target-changes` | Ask for a target change |
| `PUT /performance/scorecards/:id/evaluation`, `PUT …/evaluation/comment`, `POST …/evaluation/submit` | Write the evaluation, the comment of the responsible person, submit |
| `POST /performance/scorecards/:id/end-early` | Ends the period of somebody who left (LIF-8) |
| `GET/POST /performance/goals/:goalId/hand-down` | Who is below and what they have; share a goal out (LIF-10) |
| `GET /performance/existing-targets` | Sales targets and approved budgets a goal can copy (LIF-11) |
| `GET /performance/scorecards/:id/progress` | The figures of each day for the charts; one a week for periods over 100 days |
| `GET/POST /performance/goals/:goalId/entries`, `PATCH/DELETE …/:entryId` | Typed-in figures |
| `GET/POST/DELETE …/entries/:entryId/file` | The file beside a figure. `GET` answers with a link that works for one hour |
| `GET /performance/me`, `/performance/company` | My goals, company view |
| `GET /performance/trends`, `/performance/trends/owner` | Results of every owner over the last periods and the reasons for missed goals; one owner with each KPI |
| `GET /performance/scorecards/:id/pdf` | One scorecard as a PDF (REP-6) |
| `GET /performance/period`, `/performance/owners`, `/performance/filter-options` | What a form offers: the period around a day, the owners you may prepare for, the values of a filter |
| `GET/POST /performance/actions`, `PATCH /:id`, `GET /performance/employees` | Corrective actions, and who can be given one |
| `GET/PUT /performance/settings`, `/rating-bands`, `/reasons`, `/approval-setup` | Setup |
| `GET/PATCH /performance/permissions` | Which role may do what in the module; `PATCH` takes `{roles: [{id, add, remove}]}` (SEC-9) |
| `GET/POST /hr/teams`, `GET/PUT/DELETE /hr/teams/:id`, `POST …/members`, `PUT/DELETE …/members/:memberId` | Organisation teams |
| `GET /hr/attendance/performance-summary`, `…/:employeeId` | HR check list, and its days for one person |
| `GET/PUT /hr/attendance/performance-rules` | The two answers of ATT-13 |
| `GET/POST /approvals/delegations`, `GET …/options`, `POST …/:id/end` | Delegation |

Lists use the normal page envelope. Creating answers 201, every other command 200. Decisions go through the existing
`/approvals/{id}/decide`.

### Screens

| Screen | Shows |
|---|---|
| Company | Overall and rating of the company, each department and each team for one period; goals at risk or behind; overdue actions |
| Scorecards | List by period, level, owner and state. One scorecard has the tabs Goals, Progress, Evaluation, Actions and History |
| My goals | Your scorecards, the figures you type in and your actions. Managers also see their people and what waits for them |
| Actions | Corrective actions by due date |
| Trends | Section 12: who stays under target, who improves, why goals were missed; one owner with a chart per KPI |
| Setup | KPI library, rating bands, reasons, approval matrix, settings, permissions |
| HR: Teams, attendance check list | Section 3 and ATT-12 |

All in English, Amharic and Arabic, right to left in Arabic, on desktop and phone.

While a period is running, its rating reads "So far: …", because the figures are not complete yet. Scorecards are always
read from the server and never kept on the device for the offline view: they wait for the decisions of other people, and
they say how somebody performed.

### Reports

- **REP-1** The Report centre gets these reports, on screen and as Excel, PDF or CSV:

  | Report | One line per | Shows |
  |---|---|---|
  | Target vs Actual | Goal | Owner, period, KPI, target, actual, variance, achievement, weight, status |
  | Scorecard Summary | Scorecard | Owner, level, period, state, overall, rating, goals met and missed |
  | Missed Targets and Reasons | Missed goal | Owner, period, KPI, variance, reason, explanation, action |
  | Corrective Actions | Action | Goal, owner of the action, due date, state, days late, result |
  | Performance Trend | Owner and KPI | Achievement per period, change, improving or declining |

  They are the category "Performance & Goals" of the report library (`perf.*`, see [reporting.md](reporting.md)). Running
  one needs `report_library:read` and any permission of section 13. Only the standard roles Administrator and Manager
  hold the first one by default; other people get it from whoever manages the roles.

- **REP-2** Filters: period, level, department, team, employee, KPI and state.
- **REP-3** A report shows the stored figures and never recalculates them. An open scorecard shows the date of its last
  figures, a closed one its fixed results.
- **REP-4** Figures of different KPIs are never added together. Owners are compared by achievement and overall result.
- **REP-5** A report contains only what the reader may open (SEC-2). A scheduled e-mail uses the current rights of the
  person who scheduled it, as scheduled reports do today.
- **REP-6** One scorecard can be printed as a PDF with goals, results, reasons, actions and approval history. It holds
  what its reader sees on the screen, so an evaluation that is not approved yet is missing from the employee's copy.

## 18. Acceptance gates

The evidence is in the pull request. Until 2026-12-20 work stopped after each step until the owner accepted it; since
then the steps follow each other without that stop (19.7).

| Step | Rules | Accepted when |
|---|---|---|
| **0 Contract** | all | This document and ADR-S104 are signed (done 2026-12-19) and merged |
| **PR 1 Foundation** | ORG, ATT, APR-2 to APR-10 in the engine | A Finance team works without a sales team. The attendance example gives 94.4% and 11.8%. The HR check list equals a hand count in the demo company. Delegation and rejection tests pass. Corrected sales figures are listed and accepted. The previous release starts on the new database |
| **PR 2 Engine** | PER, KPI, CAL, SRC for sales and finance, LIF-1 to LIF-3, SEC, OPS-1 to OPS-3 | Every KPI is shown beside its report with the same data and is equal. Cash collected equals a hand-worked case. Another company, a colleague and the submitter are all refused. Two people with different branch limits get the same figure. OPS-3 is measured |
| **PR 3 Screens** | TRD-1 to TRD-3, section 17 | The example month is played in the browser as manager, approver and employee, in English and Arabic, on desktop and phone, without console errors |
| **PR 4 Evaluation** | EVA, LIF-4 to LIF-11, HRA, OPS-4 | A credit note posted after closing leaves the result unchanged and shows "now X". The appraisal example gives 3.40. Cycles on "manager" give the same score as before |
| **PR 5 Rest** | SRC for the other areas, TRD-4 to TRD-8, REP, demo data | New KPIs equal their hand-worked cases. Trends equal the closed scorecards. Excel and PDF open. No translation is missing |

PR 1 also corrects what exists today: line manager and branch on the employee form, department managers in the
department list, employee pickers that stop at 50 people, the salesperson stored on invoices, and the Sales Target vs
Actual report, which compares every kind of target with revenue.

For every pull request: rule → test → result table, architecture tests, authorization test per route, tenant isolation
test, green CI.

## 19. Sign-off

### 19.1 Decided by the owner on 2026-12-19

Four levels. Automatic figures for sales, finance, stock and purchasing, staff and projects. Results feed the HR
appraisal, not pay. The manager proposes and the boss approves, never their own. Teams do not depend on sales teams.
Six calculation methods. Approvers configurable per level and document type, with delegation, reasons and resubmission.
Attendance with approved leave taken out. Trends included. Merging and deploying only on the owner's word.

### 19.2 Points that became more precise while checking the code

Each is new or different from the approved plan. Signing this document accepts them, except those named in the remarks.

| # | Point | Rule | Why |
|---|---|---|---|
| P1 | Profit and other differences are compared with the target expected by now, like sums | CAL-9 | Profit builds up over the month. Against the full target, 3,800 of 12,000 on day 10 would show 31.7% (Behind), although it is 95.0% of what is expected |
| P2 | One formula also covers targets below zero | CAL-1 | Needed for a planned loss |
| P3 | Leave counts in whole days | ATT-10 | Leave requests have no half days |
| P4 | Leave is read from approved requests, not from "On leave" rows | ATT-3 | Cancelling an approved request leaves its rows behind |
| P5 | Off days and suspended days are not expected | ATT-2 | Staff on a rota would count as absent |
| P6 | A late arrival counts even without a clock-out | ATT-7 | The clock records lateness only at clock-out |
| P7 | Figures are fixed when the evaluation is submitted, and final when approved | LIF-4 | The approver must decide on the figures the manager explained |
| P8 | People who move or leave count for their last team in the period | ORG-5 | Otherwise the results of a leaver disappear |
| P9 | "Budget used" is added | section 8 | A budget variance with target 0 can only be met or missed |
| P10 | Customers with an opening balance are not new | section 8 | At go-live every imported customer would count as new |
| P11 | Adding an automatic KPI needs access to its report | SEC-5 | Otherwise a scorecard would be a way around the cost and finance permissions |
| P12 | A goal below 80% needs an action or a note | EVA-4 | It answers "what will we do differently" |
| P13 | The rating cannot be typed over | EVA-7 | The result stays measurable |
| P14 | The approval grid also needs `approvals:manage` | APR-12 | It writes the same rules as the existing screen |
| P15 | Who may approve follows from the approval rules, not from a permission. `performance:approve` covers reopening and cancelling. **Replaced on 2026-12-20 by APR-14, see 19.7** | SEC-1 | A permission would let its holders approve everything |
| P16 | Targets can still be approved after the period has ended, and are marked as such | PER-7 | Useful in the first month; the mark keeps it honest |
| P17 | Employees see the manager's evaluation and rating only after approval | SEC-2 | Until then it can still be rejected and changed |
| P18 | Four more tables: target versions, typed-in entries, evaluations and their results | section 16 | Earlier targets and results can then never be overwritten |

Values marked "setting" can be changed by the company later without a new release.

### 19.3 Questions with a default

The default applies until it is answered.

| # | Question | Default | Answer | Approver | Date |
|---|---|---|---|---|---|
| Q1 | Who is general manager, and who is CEO or director? | Holders of `performance:approve` decide until somebody is chosen | Open, see 19.5 | Client | |
| Q2 | What if the company has one top person? | They name a second approver, for example a board member | **They may hold `performance:approve_own`** and decide on their own proposals; the history says so | Owner | 2026-12-20 |
| Q3 | Rating bands | CAL-8 | | | |
| Q4 | KPIs and weights per department | Chosen on each scorecard, equal weights | | | |
| Q5 | Is a working day without any record an absence? | Yes (ATT-5) | Open, see 19.5 | Client | |
| Q6 | Are shifts and clock-ins used? | If not, both rates come from the days HR records by hand. Clock-ins without a shift give no lateness (ATT-7) | Open, see 19.5 | Client | |
| Q7 | Should the sales report count days in company time? | No change | **Yes.** One company time zone for every report and KPI (SRC-3), in a pull request of its own | Owner | 2026-12-19 |
| Q8 | First day of the week | Monday | | | |

### 19.4 Signature

| Document | Approved by | Date | Remarks |
|---|---|---|---|
| ADR-S104 and this specification | Owner | 2026-12-19 | Approved as the architectural and functional baseline. Development may proceed in the order of section 18, with the changes of 19.6 |

### 19.5 Open questions for the client

Development goes on with the defaults. What depends on an answer stays closed until the answer is confirmed in Setup,
where the name and the date are kept.

| # | Question | Default until confirmed | Built meanwhile | Closed until confirmed | Rules |
|---|---|---|---|---|---|
| Q1 | Who approves for the company and for a department: who is general manager, who is CEO or director? If one person holds both positions, who is the second approver (Q2)? | Holders of `performance:approve`, at first the administrators | All of it | Nothing | APR-2, APR-13, APR-14 |
| Q5 | Is a working day without any record an absence? | Yes | The calculation with both answers, and the HR check list | Attendance and lateness on scorecards, in trends and in the HR appraisal | ATT-5, ATT-13, ATT-14 |
| Q6 | Are shifts and clock-ins used, and by whom? | Not assumed. Without them both rates come from the days HR records by hand, and a clock-in without a shift gives no lateness | The same | The same | ATT-7, ATT-13 |

### 19.6 Changes ordered by the owner with the approval, 2026-12-19

| Rule | Change |
|---|---|
| SRC-3 | Was: a KPI uses the day limits of its report, UTC for sales. Now: company time everywhere |
| ATT-13, ATT-14 | New: the attendance rules are confirmed before they count, and both answers to Q5 are defined |
| APR-13 | New: company and department approvers start empty and are never guessed. Changed on 2026-12-20, see 19.7 |
| Merging | Through the normal review. No bypass unless the owner authorises it for a named pull request |
| Order | PR 1 starts after this contract is merged and the approval engine change of ADR-S061 (2026-12-19) is reviewed |

### 19.7 Decided by the owner on 2026-12-20

| Subject | Decision |
|---|---|
| Order of work | The whole module is built, PR 1 to PR 5, without a stop for acceptance in between. Every gate of section 18 is still proven in its pull request |
| Merging | The administrator bypass is authorised for the pull requests of this module once all their checks have passed. It covers nothing else. Deploying needs its own word |
| Time zone | The company's time zone is a setting, see ADR-S105 |
| Approval requests | Only documents file them, and they are read by the people they concern (ADR-S061, amendment of 2026-12-20) |
| Permissions | Every permission of the module can be changed by the company at any time. To begin with, administrators have all of them (SEC-1, SEC-9) |
| Approving | Follows from the same decision: approving is a permission too, beside the approval grid, and the administrators hold it at first, for their own proposals as well (APR-4, APR-13, APR-14). This replaces "never their own" of 19.1 for whoever holds `performance:approve_own` |

### 19.8 Points that became more precise while building

| # | Point | Rule |
|---|---|---|
| B1 | The leader of a team is a member too, from the day they lead it | ORG-2 |
| B2 | The Sales Teams screen knows no dates. The people of a new sales team count since the beginning, somebody added later from that day, somebody taken off until the day before. Added and taken off on one day was never a member; back within a day, the membership goes on | ORG-3, ORG-4 |
| B3 | A deleted sales team leaves its HR team behind, inactive and no longer linked, because past periods need it | ORG-4 |
| B4 | The termination date is the last working day. The day of a suspension counts as suspended, the day of the return as employed. Somebody switched off without a termination date has no expected days | ATT-2 |
| B5 | Rows that only say "On leave" or "Off day" are no attendance record. Somebody with nothing else is "No data" | ATT-11 |
| B6 | When the company does not use shifts, lateness comes from the days HR records by hand. A day recorded as Present without a clock-in was judged on time by whoever recorded it | ATT-7 |
| B7 | Submitting is also refused when a step needs more approvals than there are people who may decide | APR-5 |
| B8 | The step goes to the submitter's line manager only when the department has a manager who may not decide. In a department without a manager the holders of `performance:approve` decide; when there is none, submitting is refused | APR-3, APR-5, APR-14 |
| B9 | A holder of `approvals:manage` cannot make themselves the delegate of somebody else. The form shows names only, no e-mail addresses | APR-8 |
| B10 | A new customer belongs to the salesperson and the branch of the first sale, and is counted once. An office invoice has a day and no time, so of two sales on one day the one entered first is the first | section 8 |
| B11 | The Refund Report listed every payment that leaves the company to somebody who is also a customer, so paying the bill of such a supplier looked like a refund. It now lists refunds to customers only, and Cash collected uses the same condition. A payment taken at a till named no branch, so the payment reports left it out when they were limited to one. It now belongs to the branch of the till, in the reports and here | SRC-2 |
| B12 | The approval grid writes ordinary rules without "different people per step". One person may therefore decide two steps when the company appoints them to both, or when they hold `performance:approve`. Their own proposal needs the permission of APR-4 all the same | APR-12 |
| B13 | A request that is cancelled outside the module (by the approval screen or an administrator) takes the scorecard back to Draft, like a withdrawal. It is not shown as a rejection, because nobody rejected it | LIF-1 |
| B14 | Setup lists the requests that are stuck because their rule can no longer be followed | APR-5 |
| B15 | The nightly job runs every hour and calculates a company once its own day has ended. Companies in different time zones are therefore each calculated after their midnight | OPS-1 |
| B16 | Until the targets are approved, earlier figures are shown only to people who may open the report behind them. Without this, a draft would show figures that the reader may not see | TRD-1, SEC-5 |
| B17 | Earlier figures are read once a day and stored. A document posted today for an earlier month changes them after the next midnight. Closing an earlier scorecard, or opening it again, renews them for the later scorecards of the same owner on the same day: at the next refresh or the next hourly run. Only periods that are over are compared | TRD-2 |
| B18 | Handing a goal down does not count as preparing the lower scorecard. The manager of a department may therefore still approve what a team leader under them submits | LIF-10, APR-3 |
| B19 | The level below is: for the company its departments and teams, for a department its teams and its people without the manager, for a team its members without the leader | LIF-10 |
| B20 | "Handed down" counts every share that exists, also one on a draft, and shows the state of each. A cancelled scorecard gives its share back. Averages and ratios do not add up, so they show no total | LIF-10 |
| B21 | Sales targets exist for the company, a sales team or a person, so a department is offered none. A budget is offered for periods of whole months that it covers completely. A budget of one branch is not offered, because the ledger figures are those of the company | LIF-11 |
| B22 | Rejected targets and a rejected evaluation are not told to the responsible person, who cannot open either yet. A rejected target change is. Nobody is told about a decision on something they submitted themselves by this event, because the approval engine tells them already | OPS-4, SEC-2 |
| B23 | Actions agreed while the evaluation is being written are shown to the person concerned when it is approved, unless the action is theirs | EVA-5, SEC-2 |
| B24 | Any active employee can be given an action. Somebody who may not open the scorecard sees what to do and until when, not the goal and not whose result it belongs to | EVA-5, SEC-3 |
| B25 | "Now X" appears as soon as one of the two parts in the records differs from the fixed one. Figures somebody typed in cannot change after closing, so only automatic KPIs are asked again | LIF-5 |
| B26 | In an appraisal a peer never sees the closed results. The person sees them with their own appraisal | HRA-4, SEC-2 |
| B27 | A typed-in figure names the person who typed it last. Whoever may open the goal may open its file, and the file can be changed as long as the figure can. A new file replaces the old one, and deleting the figure deletes it. Files lie in the file store of the company, so holders of `files:read` also find them in the list of all files | KPI-5 |
| B28 | "Issued" in stock turnover is what left for a sale or for production, less what came back from either. Transfers, adjustments, write-offs and supplier returns do not count. The figure builds up over the period, so it is paced like a sum (CAL-9) although it is a ratio | section 8, CAL-9 |
| B29 | A counted line is correct when posting the count changed no stock. Goods sold while the count was going on therefore make no line wrong | section 8 |
| B30 | An order sent on the day its request was approved, or recorded before it, took 0 days, never less | section 8 |
| B31 | Milestones and tasks that are due today are not late yet. They count from the next day on | section 8 |
| B32 | Trends are read from closed scorecards only, as TRD-2 says for the past. A period whose scorecard is still open, or was reopened, has no result. At the newest end this does not break a run; between two closed periods it does | TRD-5 |
| B33 | "Improving" and "declining" need a result in each of the three periods right before the latest one. Otherwise no direction is shown | TRD-6 |
| B34 | Two goals of one KPI with different filters or scope are two lines, named after what they are limited to | TRD-7 |
| B35 | In reports a scorecard belongs to the dates in which its period begins, so a quarter appears once and not in three months. Corrective actions follow their due date | REP-2 |
| B36 | Without a chosen state, reports show the scorecards whose targets are in force: active, waiting for or under evaluation, and closed. Drafts are shown when asked for | REP-2 |
| B37 | Missed Targets and Reasons holds approved evaluations only, because before the approval reasons and figures can still change. It opens with last month | REP-3, EVA-2 |
| B38 | A goal is ahead, on track, at risk or behind while its period runs. Afterwards reports, the printed scorecard and the screen say Met or Missed | CAL-9, REP-1 |
| B39 | A scheduled report is calculated with the rights its owner has on that day. If they may no longer open the module at all, the schedule shows "failed" with the reason and nothing is sent | REP-5, SEC-8 |
| B40 | Texts that people typed (names, explanations, results) stay text in the files: a spreadsheet never calculates them | REP-1 |
| B41 | A report shows at most 10,000 rows and says so when there are more | REP-1 |
| B42 | The names of the automatic KPIs, the rating bands and the first reasons are shown in the reader's language. A name that a company changes or adds is shown as it was typed. Files stay in English, like all files of the report centre, and the built-in fonts print no Amharic or Arabic letters | section 17 |
| B43 | A trend begins with the first closed scorecard among those shown. Empty periods before it are left out; later gaps and the newest period stay. How many periods are asked for does not change | TRD-4, REP-3 |
| B44 | A change of permissions also counts for requests that were submitted before it, like a change of the rules | APR-10, SEC-9 |
| B45 | `performance:approve_own` is of use only to somebody who may approve: a holder of `performance:approve` or an approver the rules name | APR-4 |
| B46 | Holders of `performance:approve` see a scorecard only while it waits for them and after they decided. Seeing all of them is `performance:read`. In the Approvals inbox they can also read the earlier requests of the module and what was said about them; a request carries no figures | SEC-2 |
| B47 | An administrator needs no employee record to prepare, submit, approve and close | SEC-1 |
| B48 | Somebody who stands in for several people gives one approval per step, for the first of them who has not decided yet | APR-8, APR-9 |
