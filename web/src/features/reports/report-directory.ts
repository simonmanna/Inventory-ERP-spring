import { useMemo } from 'react';
import {
  Boxes, Briefcase, Factory, Landmark, LineChart, type LucideIcon, ReceiptText, ShoppingCart, Store,
} from 'lucide-react';
import { PERMISSIONS, REPORT_CATALOG } from '@erp/shared';
import { useCanViewReport } from '@/features/reports/access-api';
import { useReportLibrary } from '@/features/reports/library-api';
import { useReportCatalog } from '@/features/sales/report-center-api';
import { tx } from '@/lib/i18n/tx';
import { INVENTORY_REPORTS, inventoryReportHref } from '@/pages/inventory/inventory-reports/catalog';
import { reportHref } from '@/pages/sales/reports/report-pages';
import { useAuthStore } from '@/stores/auth.store';

/** One report the signed-in user may open, wherever it lives in the app. */
export interface ReportEntry { id: string; title: string; description: string; href: string; area: string }
export interface ReportArea { key: string; title: string; icon: LucideIcon; reports: ReportEntry[] }

interface Fixed { href: string; title: string; description: string; permission: string; reportId?: string | string[] }

const ACCOUNTING = PERMISSIONS.report.accounting;

/** Reports with a page of their own; the sales, inventory and library reports come from their catalogues. */
const FIXED: Record<string, Fixed[]> = {
  purchases: [
    { href: '/procurement/analytics', title: tx('Purchasing overview'), description: tx('What was bought, from whom and at what price.'), permission: PERMISSIONS.procurement.purchaseOrder.read },
    { href: '/procurement/reports/open-orders', title: tx('Open Orders'), description: tx('Purchase orders still waiting for goods.'), permission: PERMISSIONS.procurement.purchaseOrder.read },
    { href: '/procurement/grni', title: tx('Received, not billed (GRNI)'), description: tx('Goods received without a supplier bill yet.'), permission: PERMISSIONS.procurement.goodsReceipt.read },
    { href: '/procurement/supplier-performance', title: tx('Supplier Performance'), description: tx('Delivery times and quality per supplier.'), permission: PERMISSIONS.procurement.purchaseOrder.read },
    { href: '/procurement/landed-cost-reports', title: tx('Landed Cost Reports'), description: tx('Freight, duty and other costs added to purchases.'), permission: PERMISSIONS.landedCost.read },
  ],
  money: [
    { href: '/profit-and-loss', title: tx('Profit & Loss'), description: tx('Income, costs and profit of a period.'), permission: ACCOUNTING, reportId: 'accounting.profit-and-loss' },
    { href: '/balance-sheet', title: tx('Balance Sheet'), description: tx('What the company owns and owes on a day.'), permission: ACCOUNTING, reportId: 'accounting.balance-sheet' },
    { href: '/cash-flow', title: tx('Cash Flow Statement'), description: tx('Where money came from and where it went.'), permission: ACCOUNTING, reportId: 'accounting.cash-flow-statement' },
    { href: '/trial-balance', title: tx('Trial Balance'), description: tx('Every account with its debit and credit balance.'), permission: ACCOUNTING, reportId: 'accounting.trial-balance' },
    { href: '/general-ledger', title: tx('General Ledger'), description: tx('All entries of an account.'), permission: ACCOUNTING, reportId: 'accounting.general-ledger' },
    { href: '/ar-aging', title: tx('Accounts Receivable'), description: tx('Who owes you money and since when.'), permission: PERMISSIONS.report.ar, reportId: 'sales.ar-aging' },
    { href: '/ap-aging', title: tx('Accounts Payable'), description: tx('Which suppliers you still have to pay.'), permission: PERMISSIONS.report.ar },
    { href: '/tax-report', title: tx('Tax Report'), description: tx('Tax collected and tax paid.'), permission: ACCOUNTING },
    { href: '/cash-flow/report', title: tx('Money Reports'), description: tx('Cash and bank movements per account.'), permission: PERMISSIONS.account.read, reportId: 'money.reports' },
    { href: '/statements', title: tx('Statements'), description: tx('Statement of account for a customer.'), permission: PERMISSIONS.report.ar },
    { href: '/expenses/reports', title: tx('Expense Reports'), description: tx('Expenses by category, person and period.'), permission: PERMISSIONS.expense.read, reportId: 'expenses.reports' },
    { href: '/expenses/insights', title: tx('Expense Analysis'), description: tx('How expenses develop and what stands out.'), permission: PERMISSIONS.expense.read },
    { href: '/inventory-gl-tieout', title: tx('Inventory ↔ GL'), description: tx('Stock value against the stock accounts.'), permission: ACCOUNTING, reportId: 'accounting.inventory-gl-tieout' },
    { href: '/reports/branches', title: tx('Branch Performance'), description: tx('Sales, costs and result per branch.'), permission: ACCOUNTING },
  ],
  pos: [
    { href: '/pos/reports', title: tx('POS Reports'), description: tx('Till sales, payments, shifts and items sold.'), permission: PERMISSIONS.pos.reports, reportId: REPORT_CATALOG.filter((r) => r.route === '/pos/reports').map((r) => r.id) },
  ],
  production: [
    { href: '/manufacturing/costing', title: tx('Manufacturing Costing'), description: tx('What each production order cost.'), permission: PERMISSIONS.production.report },
    { href: '/manufacturing/oee', title: tx('OEE'), description: tx('Availability, speed and quality of the machines.'), permission: PERMISSIONS.production.report },
    { href: '/quality/reports', title: tx('Quality Reports'), description: tx('Checks, failures and corrective actions.'), permission: PERMISSIONS.quality.read },
  ],
  other: [
    { href: '/crm/reports', title: tx('CRM Reports'), description: tx('Leads, deals and activities.'), permission: PERMISSIONS.crm.reportRead },
    { href: '/rental/reports', title: tx('Rental Reports'), description: tx('Rented equipment, income and use.'), permission: PERMISSIONS.rental.read, reportId: 'rental.reports' },
  ],
};

const AREAS: { key: string; title: string; icon: LucideIcon }[] = [
  { key: 'sales', title: tx('Sales'), icon: LineChart },
  { key: 'inventory', title: tx('Inventory'), icon: Boxes },
  { key: 'purchases', title: tx('Purchases'), icon: ShoppingCart },
  { key: 'money', title: tx('Money & Accounts'), icon: Landmark },
  { key: 'pos', title: tx('Point of Sale'), icon: Store },
  { key: 'production', title: tx('Production & Quality'), icon: Factory },
  { key: 'other', title: tx('Other'), icon: Briefcase },
  { key: 'library', title: tx('Report Library'), icon: ReceiptText },
];

/** The permissions that open at least one report of the directory. */
export const REPORT_DIRECTORY_PERMISSIONS: string[] = [...new Set([
  PERMISSIONS.sales.reportRead, PERMISSIONS.inventory.read, PERMISSIONS.reportLibrary.read,
  ...Object.values(FIXED).flat().map((r) => r.permission),
])];

/** Every report the signed-in user may open, grouped by area. */
export function useReportDirectory(enabled = true): { areas: ReportArea[]; isLoading: boolean; failed: boolean } {
  const has = useAuthStore((s) => s.hasPermission);
  const canView = useCanViewReport();
  const sales = has(PERMISSIONS.sales.reportRead);
  const library = has(PERMISSIONS.reportLibrary.read);
  const catalog = useReportCatalog(enabled && sales);
  const books = useReportLibrary(enabled && library);

  const areas = useMemo(() => {
    const by: Record<string, ReportEntry[]> = {};
    for (const [area, list] of Object.entries(FIXED)) {
      by[area] = list
        .filter((r) => has(r.permission) && (!r.reportId || [r.reportId].flat().some((id) => canView(id))))
        .map((r) => ({ id: r.href, title: r.title, description: r.description, href: r.href, area }));
    }
    by.sales = (catalog.data?.categories ?? []).flatMap((c) => c.reports)
      .map((r) => ({ id: `sales:${r.key}`, title: tx(r.title), description: tx(r.description), href: reportHref(catalog.data, r.key), area: 'sales' }));
    by.inventory = has(PERMISSIONS.inventory.read) && canView('inventory.reports')
      ? INVENTORY_REPORTS.map((r) => ({ id: `inventory:${r.value}`, title: r.label, description: r.description, href: inventoryReportHref(r.value), area: 'inventory' }))
      : [];
    // A library report with a page of its own is listed once, in its area.
    const known = new Set(Object.values(by).flat().map((r) => r.href.split('?')[0]));
    by.library = (books.data ?? []).flatMap((c) => c.reports)
      .filter((r) => r.engine || (r.webRoute && !known.has(r.webRoute.split('?')[0])))
      .map((r) => ({
        id: `library:${r.id}`, title: tx(r.title), description: r.description ? tx(r.description) : '',
        href: r.engine ? `/reports/library/${r.id}` : r.webRoute as string, area: 'library',
      }));
    return AREAS.map((a) => ({ ...a, reports: by[a.key] ?? [] })).filter((a) => a.reports.length > 0);
  }, [has, canView, catalog.data, books.data]);

  return { areas, isLoading: catalog.isLoading || books.isLoading, failed: catalog.isError || books.isError };
}

/** Every word of the search must be in the report's name or description. */
export function matchesReport(r: Pick<ReportEntry, 'title' | 'description'>, search: string): boolean {
  const text = `${r.title} ${r.description}`.toLowerCase();
  return search.toLowerCase().split(/\s+/).filter(Boolean).every((word) => text.includes(word));
}

/** Found reports, those with the most searched words in their name first. */
export function searchReports(reports: ReportEntry[], search: string): ReportEntry[] {
  const found = reports.filter((r) => matchesReport(r, search));
  const words = search.toLowerCase().split(/\s+/).filter(Boolean);
  const inTitle = (r: ReportEntry) => words.filter((w) => r.title.toLowerCase().includes(w)).length;
  return [...found].sort((a, b) => inTitle(b) - inTitle(a));
}
