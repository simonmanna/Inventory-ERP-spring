import { PERMISSIONS } from '@erp/shared';
import { tx } from '@/lib/i18n/tx';

/**
 * The business flow page (QuickBooks Desktop-style home flow, owner request 2026-12-15): every step of buying,
 * selling, payroll and banking as a tile that opens its screen, with arrows in the order the work moves. Pure data and
 * geometry; the page draws it.
 */

export type SectionId = 'vendors' | 'customers' | 'employees' | 'company' | 'banking';

/** Keys of `counts` in GET /reports/flow-summary. */
export type CountKey =
  | 'purchaseOrders' | 'goodsReceipts' | 'vendorBills' | 'billsToPay' | 'quotations' | 'salesOrders' | 'directSales'
  | 'deliveries' | 'invoices' | 'invoicesToCollect' | 'creditNotes' | 'timesheets' | 'payrollRuns' | 'payslipsToPay'
  | 'expenseClaims' | 'stockCounts' | 'bankLines';

export type Tone = 'sky' | 'violet' | 'amber' | 'emerald' | 'rose' | 'orange' | 'teal' | 'indigo' | 'slate';

export interface FlowTile {
  id: string;
  section: SectionId;
  label: string;
  to: string;
  permission: string;
  /** Lucide icon name, resolved by the page. */
  icon: string;
  tone: Tone;
  /** Grid cell inside its section on wide screens (1-based). */
  col: number;
  row: number;
  count?: CountKey;
  /** What the count means, shown as the badge's tooltip. */
  countHint?: string;
}

/**
 * How an arrow runs from one tile to the next: `h` / `v` straight, `hv` across then down or up, `vh` down or up then
 * across, `hvh` across, down or up, then across again (from one section to another).
 */
export type Route = 'h' | 'v' | 'hv' | 'vh' | 'hvh';

export interface FlowEdge { from: string; to: string; route: Route }

export const SECTIONS: Array<{ id: SectionId; label: string; cols: number; rows: number }> = [
  { id: 'vendors', label: tx('Vendors'), cols: 5, rows: 2 },
  { id: 'customers', label: tx('Customers'), cols: 5, rows: 3 },
  { id: 'employees', label: tx('Employees'), cols: 5, rows: 1 },
  { id: 'company', label: tx('Company'), cols: 2, rows: 4 },
  { id: 'banking', label: tx('Banking'), cols: 2, rows: 1 },
];

export const TILES: FlowTile[] = [
  // Vendors: request → order → receive → bill → pay
  { id: 'purchase-requests', section: 'vendors', label: tx('Purchase Requests'), to: '/procurement/purchase-requests', permission: PERMISSIONS.procurement.purchaseRequest.read, icon: 'ClipboardList', tone: 'slate', col: 1, row: 1 },
  { id: 'purchase-orders', section: 'vendors', label: tx('Purchase Orders'), to: '/procurement/purchase-orders', permission: PERMISSIONS.procurement.purchaseOrder.read, icon: 'ShoppingCart', tone: 'rose', col: 2, row: 1, count: 'purchaseOrders', countHint: tx('Open purchase orders: to approve, send or receive') },
  { id: 'goods-receipts', section: 'vendors', label: tx('Goods Receipts'), to: '/procurement/goods-receipts', permission: PERMISSIONS.procurement.goodsReceipt.read, icon: 'PackageCheck', tone: 'orange', col: 3, row: 1, count: 'goodsReceipts', countHint: tx('Receipts not posted yet') },
  { id: 'vendor-bills', section: 'vendors', label: tx('Vendor Bills'), to: '/vendor-bills', permission: PERMISSIONS.expense.read, icon: 'ReceiptText', tone: 'sky', col: 4, row: 1, count: 'vendorBills', countHint: tx('Bills not posted yet') },
  { id: 'pay-bills', section: 'vendors', label: tx('Pay Bills'), to: '/supplier-payments', permission: PERMISSIONS.payment.read, icon: 'Banknote', tone: 'emerald', col: 5, row: 1, count: 'billsToPay', countHint: tx('Posted bills not fully paid') },
  { id: 'debit-notes', section: 'vendors', label: tx('Debit Notes'), to: '/procurement/debit-notes', permission: 'debit_note:read', icon: 'FileMinus', tone: 'slate', col: 4, row: 2 },
  // Customers: quote → order → deliver → invoice → collect; a direct sale does it all at the counter
  { id: 'quotations', section: 'customers', label: tx('Quotations'), to: '/sales/quotations', permission: PERMISSIONS.sales.quotationRead, icon: 'FileText', tone: 'orange', col: 1, row: 1, count: 'quotations', countHint: tx('Open quotations: draft, sent or accepted') },
  { id: 'sales-orders', section: 'customers', label: tx('Sales Orders'), to: '/sales/orders', permission: PERMISSIONS.sales.orderRead, icon: 'ClipboardList', tone: 'rose', col: 2, row: 1, count: 'salesOrders', countHint: tx('Confirmed orders still to deliver or invoice') },
  { id: 'deliveries', section: 'customers', label: tx('Deliveries'), to: '/sales/deliveries', permission: PERMISSIONS.sales.deliveryRead, icon: 'Truck', tone: 'violet', col: 3, row: 1, count: 'deliveries', countHint: tx('Deliveries not delivered yet') },
  { id: 'invoices', section: 'customers', label: tx('Invoices'), to: '/invoices', permission: PERMISSIONS.invoice.read, icon: 'Receipt', tone: 'indigo', col: 4, row: 1, count: 'invoices', countHint: tx('Draft invoices to post') },
  { id: 'receive-payments', section: 'customers', label: tx('Receive Payments'), to: '/payments', permission: PERMISSIONS.payment.read, icon: 'HandCoins', tone: 'emerald', col: 5, row: 1, count: 'invoicesToCollect', countHint: tx('Posted invoices not fully paid') },
  { id: 'direct-sales', section: 'customers', label: tx('Direct Sales'), to: '/sales/direct', permission: PERMISSIONS.sales.orderRead, icon: 'Store', tone: 'teal', col: 2, row: 2, count: 'directSales', countHint: tx('Direct sales waiting for approval or payment') },
  { id: 'credit-notes', section: 'customers', label: tx('Credit Notes'), to: '/sales/credit-notes', permission: PERMISSIONS.sales.returnRead, icon: 'Undo2', tone: 'amber', col: 4, row: 3, count: 'creditNotes', countHint: tx('Draft credit notes') },
  { id: 'statements', section: 'customers', label: tx('Statements'), to: '/sales/statements', permission: PERMISSIONS.sales.collectionsRead, icon: 'ScrollText', tone: 'slate', col: 5, row: 3 },
  // Employees: time → payroll → pay; expense claims
  { id: 'timesheets', section: 'employees', label: tx('Timesheets'), to: '/hr/timesheets', permission: PERMISSIONS.hr.timesheet, icon: 'Clock', tone: 'indigo', col: 1, row: 1, count: 'timesheets', countHint: tx('Timesheets waiting for approval') },
  { id: 'payroll', section: 'employees', label: tx('Payroll'), to: '/hr/payroll', permission: PERMISSIONS.hr.payroll, icon: 'Calculator', tone: 'rose', col: 2, row: 1, count: 'payrollRuns', countHint: tx('Payroll runs not paid yet') },
  { id: 'pay-employees', section: 'employees', label: tx('Pay Employees'), to: '/hr/payslips', permission: PERMISSIONS.hr.payslip, icon: 'Wallet', tone: 'emerald', col: 3, row: 1, count: 'payslipsToPay', countHint: tx('Issued payslips not paid yet') },
  { id: 'expenses', section: 'employees', label: tx('Expense Claims'), to: '/expenses/claims', permission: PERMISSIONS.expense.read, icon: 'BadgeDollarSign', tone: 'amber', col: 4, row: 1, count: 'expenseClaims', countHint: tx('Claims waiting for approval') },
  { id: 'employees', section: 'employees', label: tx('Employees'), to: '/hr/employees', permission: PERMISSIONS.hr.employee, icon: 'Users', tone: 'violet', col: 5, row: 1 },
  // Company
  { id: 'accounts', section: 'company', label: tx('Chart of Accounts'), to: '/accounts', permission: PERMISSIONS.account.read, icon: 'BookOpen', tone: 'sky', col: 1, row: 1 },
  { id: 'stock', section: 'company', label: tx('Stock Levels'), to: '/inventory', permission: PERMISSIONS.inventory.read, icon: 'Boxes', tone: 'orange', col: 2, row: 1 },
  { id: 'products', section: 'company', label: tx('Products'), to: '/products', permission: PERMISSIONS.products.view, icon: 'Tag', tone: 'violet', col: 1, row: 2 },
  { id: 'stock-count', section: 'company', label: tx('Stock Count'), to: '/inventory/count', permission: PERMISSIONS.inventoryCount.read, icon: 'ClipboardCheck', tone: 'amber', col: 2, row: 2, count: 'stockCounts', countHint: tx('Stock counts in progress') },
  { id: 'customers', section: 'company', label: tx('Customers'), to: '/customers', permission: PERMISSIONS.partners.view, icon: 'Users', tone: 'teal', col: 1, row: 3 },
  { id: 'suppliers', section: 'company', label: tx('Suppliers'), to: '/suppliers', permission: PERMISSIONS.partners.view, icon: 'Building2', tone: 'indigo', col: 2, row: 3 },
  { id: 'reports', section: 'company', label: tx('Reports'), to: '/reports/library', permission: PERMISSIONS.reportLibrary.read, icon: 'BarChart3', tone: 'rose', col: 1, row: 4 },
  { id: 'insights', section: 'company', label: tx('Insights'), to: '/sales/analytics', permission: PERMISSIONS.sales.reportRead, icon: 'LineChart', tone: 'emerald', col: 2, row: 4 },
  // Banking
  { id: 'bank-cash', section: 'banking', label: tx('Cash and Banks'), to: '/accounts/cash-accounts', permission: PERMISSIONS.account.read, icon: 'Landmark', tone: 'sky', col: 1, row: 1 },
  { id: 'reconcile', section: 'banking', label: tx('Bank Reconciliation'), to: '/bank-reconciliation', permission: PERMISSIONS.bankAccount.read, icon: 'GitCompareArrows', tone: 'orange', col: 2, row: 1, count: 'bankLines', countHint: tx('Bank statement lines not matched yet') },
];

export const EDGES: FlowEdge[] = [
  { from: 'purchase-requests', to: 'purchase-orders', route: 'h' },
  { from: 'purchase-orders', to: 'goods-receipts', route: 'h' },
  { from: 'goods-receipts', to: 'vendor-bills', route: 'h' },
  { from: 'vendor-bills', to: 'pay-bills', route: 'h' },
  { from: 'vendor-bills', to: 'debit-notes', route: 'v' },
  { from: 'quotations', to: 'sales-orders', route: 'h' },
  { from: 'sales-orders', to: 'deliveries', route: 'h' },
  { from: 'deliveries', to: 'invoices', route: 'h' },
  { from: 'invoices', to: 'receive-payments', route: 'h' },
  { from: 'quotations', to: 'direct-sales', route: 'vh' },
  { from: 'direct-sales', to: 'receive-payments', route: 'hv' },
  { from: 'invoices', to: 'credit-notes', route: 'v' },
  { from: 'timesheets', to: 'payroll', route: 'h' },
  { from: 'payroll', to: 'pay-employees', route: 'h' },
  { from: 'bank-cash', to: 'reconcile', route: 'h' },
  // money in and out goes through the bank
  { from: 'receive-payments', to: 'bank-cash', route: 'hvh' },
  { from: 'pay-bills', to: 'bank-cash', route: 'hvh' },
];

/** The tiles a user sees: a section they may open nothing in is left out (its other tiles show, greyed). */
export function visibleTiles(can: (permission: string) => boolean, sectionOn: (s: SectionId) => boolean = () => true) {
  const open = new Set(TILES.filter((t) => sectionOn(t.section) && can(t.permission)).map((t) => t.section));
  return TILES.filter((t) => open.has(t.section));
}

/** Arrows whose two ends are both on the page. */
export function visibleEdges(tiles: FlowTile[]) {
  const ids = new Set(tiles.map((t) => t.id));
  return EDGES.filter((e) => ids.has(e.from) && ids.has(e.to));
}

/** A tile on screen: `x`/`w` of its icon, `y`/`h` of the whole tile (icon and name), `cy` the icon's middle. */
export interface Box { x: number; y: number; w: number; h: number; cy?: number }

const GAP = 6;

/**
 * SVG path of an arrow from box `a` to box `b` (both in the board's coordinates), leaving `GAP` pixels at each end
 * for the arrow head. Side arrows run at the icons' middle (`cy`); up and down arrows leave and enter below or above
 * the whole tile, so they never cross a name. Elbows turn at right angles; `hvh` turns halfway between the boxes.
 */
export function edgePath(a: Box, b: Box, route: Route): string {
  const acx = a.x + a.w / 2, acy = a.cy ?? a.y + a.h / 2, bcx = b.x + b.w / 2, bcy = b.cy ?? b.y + b.h / 2;
  const right = bcx >= acx, down = bcy >= acy;
  const sx = right ? a.x + a.w + GAP : a.x - GAP; // leave a from its side
  const sy = down ? a.y + a.h + GAP : a.y - GAP; // or from its top or bottom
  const ex = right ? b.x - GAP : b.x + b.w + GAP; // enter b from its side
  const ey = down ? b.y - GAP : b.y + b.h + GAP; // or from its top or bottom
  const r = (n: number) => Math.round(n * 10) / 10;
  switch (route) {
    case 'h': return `M${r(sx)},${r(acy)} H${r(ex)}`;
    case 'v': return `M${r(acx)},${r(sy)} V${r(ey)}`;
    case 'hv': return `M${r(sx)},${r(acy)} H${r(bcx)} V${r(ey)}`;
    case 'vh': return `M${r(acx)},${r(sy)} V${r(bcy)} H${r(ex)}`;
    case 'hvh': {
      const mid = (sx + ex) / 2;
      return `M${r(sx)},${r(acy)} H${r(mid)} V${r(bcy)} H${r(ex)}`;
    }
  }
}
