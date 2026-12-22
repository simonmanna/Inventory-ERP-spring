# Business flow page

Owner request 2026-12-15: a QuickBooks Desktop-style "home flow" (reference: the Odoo "QBD home page" picture), as its
own page. The home page stays the dashboard.

## Page

`/flow` (sidebar: **Business Flow**, under Dashboard). Five boxes with their steps as tiles, arrows in the order work
moves, and a snapshot:

| Box | Tiles and arrows |
|---|---|
| Vendors | Purchase Requests → Purchase Orders → Goods Receipts → Vendor Bills → Pay Bills; Vendor Bills ↓ Debit Notes |
| Customers | Quotations → Sales Orders → Deliveries → Invoices → Receive Payments; Quotations ↓ Direct Sales → Receive Payments; Invoices ↓ Credit Notes; Statements |
| Employees | Timesheets → Payroll → Pay Employees; Expense Claims; Employees (only when HR is on) |
| Company | Chart of Accounts, Stock Levels, Products, Stock Count, Customers, Suppliers, Reports, Insights |
| Banking | Cash and Banks → Bank Reconciliation; Receive Payments and Pay Bills both lead to Cash and Banks |
| Snapshot | Customer receipts today (`payment:read`); Receivables and Payables, the totals of `/reports/ar/aging` and `/reports/ap/aging` (`report:ar`) |

Each tile opens its list and needs that list's permission (the sidebar's). A tile without it is shown greyed in a box
the user can open something in; a box with nothing the user can open is left out with its arrows. Below 1024 px the
boxes stack and the arrows are dropped. Tiles, arrows and their geometry: `web/src/pages/flow/flow-map.ts`.

## `GET /reports/flow-summary`

Open to holders of any one of the counted lists' permissions (`anyOf`). Returns `counts` with one key per step the
caller may list (a missing key = no access) and, with `payment:read`, `receiptsToday {count, amount}` (posted customer
receipts dated today in the organization's zone; amount in base currency). Documents with a branch are limited to the
caller's branch scope. Read-only. `core.application.BusinessFlowService`.

| Key | Open records counted |
|---|---|
| purchaseOrders | submitted, approved, sent, acknowledged, partially received |
| goodsReceipts | draft receipts |
| vendorBills / billsToPay | draft, submitted or approved bills / posted bills with a residual |
| quotations | draft, pending approval, approved, sent, accepted |
| salesOrders / directSales | confirmed orders / direct sales in draft or confirmed |
| deliveries | sales deliveries planned, loading, weighed, dispatched or in transit |
| invoices / invoicesToCollect | draft invoices / posted invoices with a residual |
| creditNotes | draft credit notes |
| timesheets / payrollRuns / payslipsToPay | submitted / draft, calculated or approved / issued |
| expenseClaims | submitted claims |
| stockCounts | draft count sessions |
| bankLines | unmatched bank statement lines |

Tests: `BusinessFlowSummaryIT` (counts follow records, permission per step, 403 without any, branch scope);
`web/src/pages/flow/__tests__/flow-map.test.ts` (layout cells, visibility, arrow geometry).
