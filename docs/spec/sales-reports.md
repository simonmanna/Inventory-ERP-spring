# Sales report center (ADR-S057)

Sales → Reporting. 147 reports in 13 categories. The web shows them on 11 pages, and each page lists its reports beside
the open one. Every report has filters, KPI tiles, a Table / Chart / Both toggle, drill-down, export (Excel, CSV, PDF)
and print.

## Routes (all `GET`, `sales:report:read`)

| Route | Purpose |
|---|---|
| `/sales/report-center/catalog` | Categories and the reports the caller may run, each with its filters and their choices |
| `/sales/report-center/dashboard?from&to&branchId…` | Executive overview: KPIs, trend, top 5s, branch / category / channel |
| `/sales/report-center/lookups[?kind=customers\|products&search=]` | Filter choices; long lists are searched on the server |
| `/sales/report-center/run/{key}?…` | Runs one report |
| `/sales/report-center/export/{key}?format=xlsx\|csv&…` | Server export (PDF and print are rendered in the browser) |

## Filters

| Parameter | Meaning |
|---|---|
| `from`, `to` | Period; default the year to date, 10 years at most |
| `span` | What the period stands for: `day`, `week`, `month`, `quarter`, `year` or `days` (any days, such as the last 7). Decides what it is [compared with](#period-comparison); 400 when the period is longer |
| `asOf` | The day a balance is taken, for reports that offer it |
| `branchId`, `salespersonId`, `teamId`, `partnerId`, `customerCategoryId`, `productId`, `categoryId`, `itemType`, `channel`, `paymentMode`, `status` | One value or a comma list, 200 at most. `none` = not set (a sale without a branch, a customer without a type) |
| `search` | Words in the numbers, names and references of the report, 100 characters at most |
| `groupBy`, `dimension`, `compare`, `measure`, `threshold`, `days`, `limit` | Controls of single reports; the catalog names their choices, default and maximum |

- An unknown parameter, channel or choice returns 400. A known parameter that the report does not offer is dropped, never
  applied unseen; the answer names in `applied` what it used, and the web says "Not used by this report" for the rest.
  The web keeps such a filter in the address for the next report, and so it does with a choice that only other reports
  have (`paymentMode` of a sale and of a receipt).
- `channel`: `order`, `direct_sale`, `pos`, `fleet`, `project`, `fee`, `recurring`, `intercompany`, `counterpart`,
  `opening`, `manual`, `direct`. The older key `sales_order` still filters as `order`.
- `itemType`: `product`, `menu` (dishes of the till's menu), `charge` (service charge, a line without a product).
  `paymentMode` of a sale: `cash`, `card`, `mobile_money`, `mixed`, `credit`; of a receipt: its payment method.
- The team of a sale is the order's team, else the customer's sales team.
- The status of an order is the stage it is shown at: a draft that waits for approval is `pending_approval` and not also
  `draft`, an order partly delivered or invoiced is `in_fulfilment` and not also `confirmed`. So a row of Orders by Status
  opens the orders it counts.
- A user limited to branches sees those branches only. Reports that cannot be split by branch refuse with 403.

### Period comparison

`compare=previous` (the default where a report compares; the older name `previous_period` still works) goes by what the period
stands for, its `span`:

- a week, month, quarter or year is compared with the one before it;
- one that is still running with the same stretch of the one before, also when whole months of it have passed: 1–22 December
  with 1–22 November, 1 October – 30 November with 1 July – 31 August, 1 January – 31 October with those months a year ago;
- several whole months with as many months, any other days with as many days before.

Dates alone do not tell: 1–20 January is this month, this quarter and this year, and the last 7 days can be the first seven of
a month. So the web sends the `span` of the period that was chosen, also after it was turned into a custom range, until a day
of it is changed. For other custom ranges, and for a caller that sends none, the dates decide: from a Monday on, up to a whole
week, it is a week (unless it is the start of a month whose first week is not over); from the 1st on a month, a quarter, a year
or whole months; anything else is days. Without `from` it is the year to date. The presentation names the span it used in
`period.span` and takes its words from it ("weekly", "last quarter").

`compare=previous_year` takes the same dates a year earlier. The answer names the compared period in `compared`.

### Lists that are cut

A list sends 2,000 rows to the screen and 20,000 to a file. Its totals always cover every match, and `cut` says what was
left out (`{kind: top | latest | first, shown, of}`). "Top N" reports show N rows and total all of them, and so does
Slow-Moving Products.

Excel and CSV come from the server and hold every row. PDF, print and the CSV of tables that the web builds itself follow
the screen: the rows found with the search of the table, in the order shown, with the sum of these rows and a line that says
what was searched for. Names in letters that the PDF fonts lack (Amharic, Arabic) are printed by the browser instead.

An Excel file is built through a temporary file of its own in the temp folder of the server, never in the library's shared
folder `/tmp/poifiles`: whoever makes that folder first shuts everybody else out.

A file names its period, its filters and what it was compared with above the table. Amounts are plain digits and days are
real days (in Excel: date cells), so that a spreadsheet can add and sort them; "not set" reads "Not assigned", as on the
screen; a name that starts like a formula is written as text.

### Rows and their total

The rows of a report add up to the total under them. Where they cannot, the page says why:

- **By day, week, month, quarter or year**, down the page or across it: only the periods in which something happened are
  listed, with the line "Days without activity are not listed." The chart keeps the whole time line. Before, a company in
  its first year got hundreds of zeros, and the days that made up the total came after them. Such a list calls
  `SalesReportKit.Report.per`; `finish` shortens it last, when the figures are complete. Growth still compares with the
  period before, listed or not, and an average per day still counts every day.
- **Counted once**: a customer who bought on two days, or an invoice with two products, is in two rows and once in the total.
  The report says so in a line of its own.
- **Targets**: a target about the same sales as another (a month and its quarter, a branch and the company), and one on
  another measure than revenue, is in the table and not in the total; "In total" or a line says so. In the total of what
  remains, sales above one target make up for what is missing on another.
- **On the screen** the total is always in view, so it must not stand under a list that goes on. Rows are drawn in steps of
  200 as the reader scrolls to them, inside the list; until then a line with their number stands in their place.
- **What a figure is made of**: a period opens its sales (or its receipts, in the collection reports), and every figure of
  Sales Summary but the average opens a list with the same total, whatever the filters.

## Web pages

| Page (`/sales/reports/…`) | Categories |
|---|---|
| *(hub)* | Dashboard and a searchable catalogue |
| `performance` | Sales Performance |
| `customers` | Customer Sales |
| `products` | Product & Item Sales |
| `orders` | Sales Orders + Delivery & Fulfilment |
| `quotations` | Quotations & Pipeline |
| `billing` | Invoices & Billing + Collections & Payments |
| `discounts` | Discounts & Returns |
| `team` | Salesperson & Team |
| `profitability` | Profitability |
| `forecasting` | Forecasting & Planning |
| `reconciliation` | Ledger Reconciliation (`report:accounting`) |

- The selected report and its filters are kept in the address (`?r=<key>&period=…`), so back, reload and a shared link show
  the same figures. A change applies at once; typed text and dates apply when the typing pauses.
- While new figures load, the old ones are dimmed. A failed load says so and offers another try.
- The browser keeps answers for a day (ADR-S083) and shows them before new ones arrive, also right after an update of the app.
  When the shape of an answer changes, its query key gets another name (`KEY` in `report-center-api.ts`), so that a page
  never reads an answer stored by an earlier version.
- Sales Analytics, Sales Dashboard, Commissions & Targets, Offline payments, Unbilled Revenue Accruals and Generate
  Presentation use the same filter bar, table, tiles, export and print-out.

## Definitions

- **Net sales** = every line that posts to revenue: posted invoices and till sales, products, menu items and charges
  alike, net of discount and tax, less credit notes and till returns. It equals sales revenue in the ledger (R5a, R5b).
- **Gross sales** = net sales + discounts + returns.
- **Gross profit** = net sales − actual cost. Actual cost is the inventory issue cost of the invoice, the till sale or the
  delivery trips. When no issue exists, the product's cost price is used. A return takes cost back only for goods that
  came back into stock; goods thrown away or kept by the customer stay a cost. Goods that were invoiced but never left
  stock have no cost to keep, so the credit note for them takes it back, once.
- **Till returns without a receipt** count as returns (channel POS) on their day. No sale is known, so they carry no
  salesperson's commission.
- **Quantities** add up in the product's base unit.
- **New customer** = the first invoice or till sale falls in the period. Each is counted once, under the salesperson of
  that first sale. The walk-in customer and customers taken over with an opening balance are not new.
- **Customers** are those who bought in the period, not those who only returned something.
- **Cash collected** = receipts from customers less refunds, by payment date, cash paid back at the till without a receipt
  included. A deposit counts on the day it is received and not again when it pays an invoice (ADR-S094 M4); paying it back
  is a refund. Gift cards and store credit are left out, because that money came in earlier. The lists of receipts show
  them and say so.
- **Paid** on an invoice is the money kept: what came in less what was paid back. **Credited** is what credit notes took
  off it, **written off** what was given up as a bad debt. A write-off is a credit note in the books, but no return: net
  sales, returns and the collection rate do not change with it. The credit note register shows both.
- **Falling due** (Collection Performance) leaves out what was credited, and counts a write-off as not paid.
- **To deliver** = confirmed orders and direct sales that are not delivered in full, held ones included. **To invoice** =
  those with something billable that no posted invoice holds: an order that is invoiced in full and only waits for its
  delivery is not among them. Dashboards count both by the rules of Pending Deliveries and Orders to Invoice and open
  these reports.
- **Quotation conversion rate** = converted ÷ eligible quotations × 100. Drafts and cancelled quotations are not
  eligible.
- **Aging buckets** are measured from the due date: current, 1–30, 31–60, 61–90 and over 90 days. An invoice without a due
  date is due on its own date.
- **As of a past day** rebuilds what was open on that day: receipts, credit notes, till refunds and write-offs count from
  the day they happened. Columns named "… now" show today's balance whatever the period.
- **On time** means delivered on or before the order's commitment date. If the order has no commitment date, the
  delivery order's requested date is used, then the order's requested date.
- **Targets**: actuals cover the whole period of a target up to today, and "target to date" is the part of it that the
  days so far should have brought. A target on a product category exists for revenue and gross profit only. Two targets
  about the same sales (a salesperson's is part of the company's) are never added together: the column "In total" says
  which ones the total holds.
- **Commissions** over several months are the sum of the months, each with the rules and tiers of its own statement.
  Lines always come in the same order, because under tiers the amount of a line depends on those before it.
- **Forecast and growth** use full months only: a month that is still running is not an average month. Growth to date
  compares with the same days of the year before, and growth on last month with the same days of last month.

## Speed

Measured on 60,000 sales, 58,000 payments and 660,000 journal lines, on a server that was busy with other work: a report
over a year answers in 1 to 5 seconds with any of its filters, over a month in about one; the ledger reconciliation, which
checks every document of the year against its journal, takes 15 to 25 and a presentation 16. The first report after a start
takes longer. Before these rules many of them took 30 seconds to several minutes:

- **One read.** A table, its total and its chart come from one pass over the sales (`SalesReportFacts.read`, `split`), as
  `GROUPING SETS`. A query without cost uses `plain`, which reads no stock ledger.
- **Settings of the transaction** (`SalesDb.forReports`): no JIT, a plan of its own for each period, 32 MB for sorts and hash
  tables, no merge join. In a read-only transaction a statement ends after 60 seconds instead of the usual 10 minutes, with
  400 "There are too many records for this. Choose a shorter period or more filters.": an abandoned report must not hold
  one of the database connections that the tills use. The web client waits 120 seconds for a report instead of its usual
  30, after which it would take the server for unreachable.
- **What Postgres can estimate.** Under row-level security it uses neither the index nor the statistics of a column for an
  expression it does not know to be safe. So in these queries: an enum is compared with `=` or `IN` as the enum, but as text
  with `NOT IN`; `CASE WHEN a IS NULL THEN b ELSE a END` instead of `COALESCE(a, b)` where an index is needed; a line named in
  JSON is joined through its document as well; all parts of a `UNION ALL` have the same column types, literals included
  (`0::numeric`), or every column is worked out for every row. Period conditions use `company_between`, which V876 wrote in
  a form that can be estimated.
- **Conditions on worked-out values.** The branch, salesperson, team or channel of a sale comes from the invoice, its order
  or the invoice it corrects, so Postgres has no statistics for it and expects one row in two hundred. With two such
  conditions it expected a single bill, found 1,800 and compared each with every payment (22 seconds). Filters, the search
  and fixed conditions such as "payment status is not paid" therefore go through `SalesReportKit.workedOut`, which writes
  `CASE WHEN … THEN true ELSE false END`: it expects that in every second row. Customer and product are stored on the
  document and stay plain conditions.
- **Joined, not looked up.** The category of a bill's lines is joined (`SalesBills.TO_CATEGORY`); looked up line by line, a
  category filter took nine times as long. The cost tables of the fact are `MATERIALIZED`, or Postgres would work them out
  again for each line where it expects few.
- **Memory.** Commissions, rebates and the advisor work through the lines in Java. `SalesRevenueQuery` reads only the columns
  they use, and only the basis (invoiced or paid) that some rule pays on: a year of lines took 190 MB of the server's 1.5 GB,
  now 95.

## Data used for the catalogue requests that the schema does not support

- **Sales budget**: the monthly sales targets. Company-level targets are used. If there are none, the salesperson
  targets are summed.
- **Delivery by route**: grouped by delivery site.
- **Sales activity**: CRM activities (calls, meetings, emails, tasks).
- **Customer lifetime value / retention**: retention by salesperson, measured period over period.
- **Discount approval**: orders and quotations that carry approval reasons.

## Tests

- `SalesReportFilterIT`: every filter of every report. A value that matches nothing returns nothing, the parts of a report
  per customer and per branch add up to the whole, a search finds, an export holds the same rows, a branch-limited user
  sees their branch only. The rows of every report add up to its total, or it says why not; what a figure or a period opens
  has the same total.
- `SalesReportFiguresIT`: figures worked out by hand: money paid back, write-offs, deposits, what was owed on a past day,
  who counts as a customer, a month that is not over, list price with tax, cost of what came back, orders to invoice.
- `SalesTillReportingIT`: cost of a till refund, returns without a receipt, balances on a past day.
- `SalesReportQueriesIT`: a query reads only what it uses, filters are not taken for a single row, the fact is the same with
  and without cost, a report that runs too long is stopped. `CompanyDayFunctionsIT`: `company_between` keeps whole company
  days and can be estimated.
- `SalesReportPeriodTest`: the comparison rule, with and without a `span`. `SalesReportRowsTest`: empty periods, what counts
  once, the days a period opens. `SalesReportFileTest`: what the files say. `SalesCentralReportingIT` and
  `SalesKpiSourceIT`: figures against the ledger and the performance module. Web: `web/src/pages/sales/**/*.test.ts`.
