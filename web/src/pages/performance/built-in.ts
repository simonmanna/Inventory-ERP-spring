import { tx } from '@/lib/i18n/tx';

/**
 * Names and descriptions the module brings along: the automatic KPIs, the rating bands and the reasons of a new company.
 * They come from the server in English and are shown with `tx(name)`; a company that renames one sees its own word. This
 * list is never called: it makes the phrase check find them, and PerfReportsIT compares it with the server.
 */
export const BUILT_IN_TEXTS = () => [
  // FinanceKpiSource
  tx('Revenue'),
  tx('Net revenue in the ledger.'),
  tx('Expenses'),
  tx('Operating expenses in the ledger.'),
  tx('Net profit'),
  tx('All income less all costs in the ledger.'),
  tx('Budget variance'),
  tx('Budget less actual on the expense accounts of a budget. With target 0 it is met or not; use "Budget used" for a graded result.'),
  tx('Budget used'),
  tx('Actual as a share of the budget on its expense accounts. The target is usually 100%.'),
  tx('Profit & Loss'),
  tx('Budget vs Actual'),
  // ExpenseKpiSource
  tx('Department spending'),
  tx('Expenses recorded for a department, tax included.'),
  tx('Expense Analysis by department'),
  // HrKpiSource
  tx('Attendance'),
  tx('Days present as a share of the days expected. Days off, holidays and approved leave are not expected.'),
  tx('Lateness'),
  tx('Days late as a share of the days present that have a shift to compare with.'),
  tx('Attendance check list'),
  tx('Confirm the two attendance rules in the performance setup first. Until then this KPI cannot be used.'),
  // InventoryKpiSource
  tx('Stock turnover'),
  tx('Cost of the goods issued for sale and production, less what came back, divided by the average of the opening and the closing stock value.'),
  tx('Inventory Valuation'),
  tx('Count accuracy'),
  tx('Lines counted without a difference as a share of all lines counted, in submitted stock counts. Opening counts are left out.'),
  tx('Stock counts'),
  // ProcurementKpiSource
  tx('Order processing time'),
  tx('Calendar days from the approval of the purchase request to sending the order. When no sending date is recorded, the day of its approval counts, or the day it was raised if it needed none. Orders without a request are left out.'),
  tx('Purchase orders'),
  tx('Supplier on time'),
  tx('Receipts on or before the expected date as a share of all receipts whose order has one.'),
  tx('Supplier Performance'),
  // ProjectKpiSource
  tx('Milestones on time'),
  tx('Milestones reached by their deadline as a share of the milestones due in the period. They count for the project manager.'),
  tx('Projects'),
  tx('Tasks on time'),
  tx('Project tasks closed by their deadline as a share of the tasks due in the period. Cancelled tasks and personal to-dos are left out.'),
  tx('Tasks'),
  // ReceivableKpiSource
  tx('Overdue debt'),
  tx('Customer invoices past their due date that are still open on the last day. An invoice without a due date is due on its own date, as in the ageing report.'),
  tx('AR Aging Summary'),
  // SalesKpiSource
  tx('Net sales'),
  tx('Posted invoices and till sales less returns, after discount and before tax.'),
  tx('Sales by Salesperson'),
  tx('Units sold'),
  tx('Quantities sold less returns, in each product\'s base unit: a carton of 12 counts as 12.'),
  tx('Gross profit'),
  tx('Net sales less the cost of the goods issued.'),
  tx('Gross Profit by Salesperson'),
  tx('Confirmed orders'),
  tx('Sales orders confirmed in the period and not cancelled.'),
  tx('Commissions & Targets: number of orders'),
  tx('New customers'),
  tx('Customers whose first invoice or till sale falls in the period. Customers taken over with an opening balance and the walk-in customer are not new.'),
  tx('Salesperson Customer Acquisition'),
  tx('Cash collected'),
  tx('Money received from customers by payment date, less refunds. Gift cards and store credit are left out, because that money came in earlier. A deposit counts when it pays an invoice.'),
  tx('Sales Collection Summary less Refund Report'),
  // rating bands
  tx('Exceeded'),
  tx('On target'),
  tx('Below target'),
  tx('Well below'),
  tx('Poor'),
  // reasons for a missed target
  tx('Stock shortage'),
  tx('Staffing'),
  tx('Price or competition'),
  tx('Customer delay or cancellation'),
  tx('Supplier delay'),
  tx('Equipment or system failure'),
  tx('Unrealistic target'),
  tx('Budget limit'),
  tx('Execution'),
  tx('Other'),
];
