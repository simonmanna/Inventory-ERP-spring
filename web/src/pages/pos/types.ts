/**
 * Shared types for the Cafe POS terminal.
 *
 * Maps to the @erp/shared primitives:
 *   - Product (with category)   ← menu item
 *   - Partner (isCustomer=true) ← customer
 *   - PosHold                   ← parked order
 *   - Document (sales_invoice)  ← receipt
 *   - Payment                   ← tender
 */
import type { CartLine } from '@/features/pos/types';

export interface Category {
  id: string;
  name: string;
  color?: string | null;
  icon?: string | null;
  sortOrder?: number;
  isActive?: boolean;
}

export interface Product {
  id: string;
  code: string;
  sku: string | null;
  name: string;
  productType: 'stockable' | 'service' | 'consumable' | string;
  salesPrice: string | null;
  categoryId: string | null;
  category?: { id: string; name: string; color?: string | null } | null;
  isActive: boolean;
  /** P10: when true, the displayed price already includes tax. */
  taxInclusive?: boolean;
  /** Image URL for product/menu-item photo. */
  image?: string | null;
  /** When true, this catalog card is a combo bundle (backend expands it into
   *  component lines at checkout). Picking it adds a single combo line. */
  isCombo?: boolean;
  /** Component summary shown under a combo card, e.g. "Croissant + Latte". */
  comboSummary?: string;
  /** ADR-S113: what one costs on the price list the sale is made with, and the name of that list; only when it is on it. */
  listPrice?: number;
  listName?: string;
}

export interface Customer {
  id: string;
  code: string;
  name: string;
  phone?: string | null;
  email?: string | null;
  isCustomer?: boolean;
}

export interface HeldOrder {
  id: string;
  name: string;
  status: 'open' | 'recalled' | 'cancelled';
  totalAmount: string;
  partnerId: string | null;
  branchId: string | null;
  cashSessionId: string | null;
  notes: string | null;
  createdAt: string;
  lines: HeldOrderLine[];
}

export interface HeldOrderLine {
  id: string;
  productId: string | null;
  description: string;
  quantity: string;
  unitPrice: string;
  discountPercent: string;
  taxId: string | null;
  lineNumber: number;
  note: string | null;
}

export interface CashSession {
  id: string;
  cashRegisterId: string;
  userId: string | null;
  status: 'open' | 'closed' | 'reconciled';
  openingFloat: string;
  closingCounted?: string | null;
  closingExpected?: string | null;
  closingDifference?: string | null;
  openedAt: string | null;
  closedAt?: string | null;
  varianceReason?: string | null;
  varianceStatus?: string | null;
  bankedAmount?: string | null;
  bankName?: string | null;
  notes?: string | null;
  cashRegister?: { id: string; code: string; name: string; branchId?: string | null };
}

export interface CashRegister {
  id: string;
  code: string;
  name: string;
  isActive: boolean;
}

export interface CashMovementItem {
  id: string;
  movementType: string;
  amount: string | null;
  reason: string | null;
  paymentMethod: string | null;
  paymentReference: string | null;
  performedBy: string | null;
  createdAt: string;
  /** Null, as the amount of a sale, a refund or change, on an open shift the caller closes blind. */
  runningTotal: string | null;
}

/** ADR-S106: a movement of a drawer of another currency. `amount` is in `currency`; an adjustment is signed. */
export interface CurrencyMovementItem {
  id: string;
  currency: string;
  movementType: string;
  amount: string | null;
  baseAmount: string;
  reason: string | null;
  paymentMethod: string | null;
  paymentReference: string | null;
  performedBy: string | null;
  createdAt: string;
  /** Null, as the amount of a sale, a refund or change, on an open shift the caller closes blind. */
  runningTotal: string | null;
}

export interface SessionDetail {
  id: string;
  cashRegister: { id: string; code: string; name: string };
  status: string;
  openedAt: string;
  closedAt: string | null;
  openingFloat: string;
  closingCounted: string | null;
  closingExpected: string | null;
  closingDifference: string | null;
  notes: string | null;
  bankedAmount: string | null;
  bankName: string | null;
  varianceReason: string | null;
  varianceStatus: string | null;
  /** ADR-S106: the shift's drawers of other currencies; absent on a shift without one. */
  currencies?: import('@/features/pos/session-reconciliation').ReconCurrency[];
}

export interface MovementsResponse {
  session: SessionDetail;
  movements: CashMovementItem[];
  /** ADR-S106: the movements of the drawers of other currencies, with a running total per currency. */
  currencyMovements?: CurrencyMovementItem[];
  /**
   * ADR-S106 section 20: each drawer of the shift and every transaction, with what came in and what went out in each
   * currency. Absent on a shift with the company's own drawer only.
   */
  drawers?: import('@/features/pos/till-cash-book').BookDrawer[];
  transactions?: import('@/features/pos/till-cash-book').BookTransaction[];
}

/** ADR-S106 section 20: a shift of the list in another currency. */
export interface ShiftCurrencyFigures {
  currency: string;
  decimals: number;
  openingFloat: string;
  closingExpected: string | null;
  closingCounted: string | null;
  closingDifference: string | null;
}

/** ADR-S106 section 20: a shift of the day in another currency. Null: hidden from a caller who closes blind. */
export interface DayCurrencyFigures {
  currency: string;
  decimals: number;
  openingFloat: string;
  salesTotal: string | null;
  payInsTotal: string;
  payOutsTotal: string;
  refundsTotal: string | null;
  expectedCash: string | null;
  actualCash: string | null;
  variance: string | null;
  bankedAmount: string;
}

export interface SessionHistoryItem {
  id: string;
  cashRegister: { id: string; code: string; name: string };
  /** Whose shift it is; absent from an older API. */
  cashierName?: string | null;
  status: string;
  openedAt: string;
  closedAt: string | null;
  openingFloat: string;
  closingCounted: string | null;
  closingExpected: string | null;
  closingDifference: string | null;
  bankedAmount: string | null;
  movementCount: number;
  varianceReason: string | null;
  varianceStatus: string | null;
  notes: string | null;
  /** The shift's drawers of other currencies; absent on a shift without one. */
  currencies?: ShiftCurrencyFigures[];
}

export interface DailyReconciliationRow {
  sessionId: string;
  /** Absent from an older API. */
  cashRegisterId?: string;
  cashRegisterName: string;
  cashierName: string;
  openedAt: string;
  closedAt: string | null;
  openingFloat: string;
  salesTotal: string;
  payInsTotal: string;
  payOutsTotal: string;
  refundsTotal: string;
  expectedCash: string;
  actualCash: string | null;
  variance: string | null;
  varianceReason: string | null;
  bankedAmount: string | null;
  /** The shift's drawers of other currencies; absent on a shift without one. */
  currencies?: DayCurrencyFigures[];
}

export interface DailyReconciliationReport {
  date: string;
  sessionCount: number;
  sessions: DailyReconciliationRow[];
  totals: {
    openingFloat: string;
    salesTotal: string;
    payInsTotal: string;
    payOutsTotal: string;
    refundsTotal: string;
    bankedAmount: string;
    expectedCash: string;
  };
}

export interface CheckoutResult {
  invoiceId: string;
  invoiceNumber: string;
  paymentIds: string[];
  total: number;
  change: number;
  receiptHtml?: string;
  receiptText?: string;
  receiptId?: string;
}

export interface XReport {
  asOf: string;
  cashSession: CashSession | null;
  totals: {
    saleCount: number;
    salesTotal: string;
    /** Gross sales incl. tax, all tenders. */
    grossSales: string;
    /** Net revenue, ex-tax. */
    netRevenue: string;
    taxTotal: string;
    /** Everything taken back in this shift, incl. tax; `noReceiptReturns` is the part without a receipt (absent when none). */
    refundedTotal?: string;
    noReceiptReturns?: string;
    /** Revenue and VAT reversed by refunds rung in this shift. */
    refundedRevenue?: string;
    refundedTax?: string;
    /** Ex-tax revenue after refunds — ties to the P&L revenue account. */
    netRevenueAfterRefunds?: string;
    /** Output VAT after refunds — ties to the VAT account. */
    taxAfterRefunds?: string;
    netSalesAfterRefunds?: string;
    discountTotal: string;
    /** Of the sales of this shift: what is still owed (sold on credit); absent when nothing is. */
    unpaidTotal?: string | null;
    /** Money taken in this shift for sales of earlier ones; it is in `byMethod`, not in the sales. */
    olderDebtsPaid?: string | null;
    /** Cash actually collected into the drawer. */
    cashCollected: string;
    /** ADR-S106: change given out of the drawer for payments in other currencies (absent without any, null in a blind close). */
    changeForOtherCurrencies?: string | null;
    overridesTotal: string;
    payInsTotal: string;
    payOutsTotal: string;
    expectedCash: string;
  };
  byMethod: Array<{ method: string; count: number; total: string }>;
  byCategory: Array<{ categoryId: string | null; categoryName: string; count: number; total: string }>;
}

export interface SalesSummaryPeriod {
  periodKey: string;
  /** NET of tax. */
  revenue: string;
  grossSales: string;
  refunds: string;
  orders: number;
  avgOrderValue: string;
  discounts: string;
  taxes: string;
}

export interface SalesSummaryReport {
  fromDate: string;
  toDate: string;
  groupBy: 'day' | 'week' | 'month';
  totals: {
    /** NET of tax. */
    revenue: string;
    grossSales: string;
    netSales: string;
    refunds: string;
    orders: number;
    avgOrderValue: string;
    discounts: string;
    taxes: string;
  };
  periods: SalesSummaryPeriod[];
  byMethod: Array<{ method: string; count: number; total: string }>;
}

/** One line of figures of the profit and loss of the tills. Expenses and net profit are null without the right to them. */
export interface TillProfitFigures {
  grossSales: string; discounts: string; returns: string; netSales: string; tax: string;
  costOfSales: string; grossProfit: string; marginPercent: number | null;
  expenses: string | null; netProfit: string | null; netMarginPercent: number | null;
  quantity: number; sales: number; lines: number;
  /** Lines whose cost is the product's cost price, because no stock issue is known. */
  estimatedLines: number;
}
export type TillProfitGroup = Omit<TillProfitFigures, 'expenses' | 'netProfit' | 'netMarginPercent'>;
/** By the price list of the sale (ADR-S113). Without one: older sales, sales without a list, goods brought back without a receipt. */
export type TillProfitList = TillProfitGroup & { pricelistId: string | null; name: string | null };
export interface TillProfitAccount { accountId: string; code: string; name: string; amount: string }

export interface TillProfitReport {
  fromDate: string; toDate: string; groupBy: 'day' | 'week' | 'month';
  totals: TillProfitFigures;
  previous: { fromDate: string; toDate: string; totals: TillProfitFigures };
  /** Of the whole company, from the ledger. `stockGains`: stock taken over or found, which is not counted as profit. */
  expenses: { accounts: TillProfitAccount[]; total: string; otherIncome: TillProfitAccount[]; otherIncomeTotal: string; stockGains: string } | null;
  periods: Array<TillProfitFigures & { periodKey: string }>;
  priceLists?: TillProfitList[];
  categories: Array<TillProfitGroup & { categoryId: string | null; name: string | null }>;
  items: Array<TillProfitGroup & { itemId: string; name: string | null; categoryName: string | null }>;
  /** Items in all; the list holds the most profitable ones. */
  itemCount: number;
}

export interface SoldItem {
  orderNumber: string;
  invoiceNumber: string;
  saleDate: string;
  time?: string;
  item: string;
  unitPrice: string;
  discountPercent: string;
  quantity: string;
  totalAmount: string;
  waiterName: string | null;
  /** Who punched THIS line (the order's waiter is only the fallback). */
  servedBy?: string | null;
  categoryName: string | null;
  orderType?: string | null;
}

/** One (period × server × item) row of the Item Sales by Server report. */
export interface ItemsByServerRow {
  periodKey: string;
  periodLabel: string;
  serverId: string | null;
  serverName: string;
  item: string;
  categoryName: string | null;
  quantity: string;
  grossAmount: string;
  discountAmount: string;
  totalAmount: string;
  orderCount: number;
}

export interface ItemsByServerSummary {
  serverId: string | null;
  serverName: string;
  quantity: string;
  totalAmount: string;
  distinctItems: number;
  orderCount: number;
}

export interface ItemsByServerReport {
  groupBy: 'day' | 'shift' | 'none';
  rows: ItemsByServerRow[];
  servers: ItemsByServerSummary[];
}

export interface SalesReportRow {
  id: string;
  orderNumber: string;
  orderType: string | null;
  invoiceNumber: string;
  saleDate: string;
  time?: string;
  subtotal: string;
  discount: string;
  tax?: string;
  totalAmount: string;
  amountPaid?: string;
  /** Cumulative refunded against this sale; `netAmount` = total − refunded. */
  amountRefunded?: string;
  netAmount?: string;
  status?: string;
  paymentMethod?: string | null;
  waiterName: string | null;
}

export interface OrderReportRow {
  orderNumber: string;
  orderType: string | null;
  date: string;
  time?: string;
  tableName: string | null;
  waiterName: string | null;
  customerName: string | null;
  status: string;
  totalAmount: string;
}

export interface CashierReportRow {
  cashierName: string | null;
  orderNumber: string;
  orderType: string | null;
  invoiceNumber: string;
  salesAmount: string;
  paymentMethod: string | null;
  received: string;
  /** ISO instant — formatted client-side so the time reads in the viewer's TZ. */
  saleDate?: string;
  time?: string;
  status?: string;
  amountRefunded?: string;
  discount?: string;
}

export interface CashierShiftSummaryRow {
  shift: string;
  sessionId?: string;
  registerName?: string;
  openedAt?: string | null;
  closedAt?: string | null;
  status?: string | null;
  cashierName: string | null;
  openingCash: string;
  /** Cash into the drawer (kept for back-compat; same as `cashSales`). */
  sales: string;
  cashSales?: string;
  /** Every tender rung up on the shift — what the terminal shows. */
  totalSales?: string;
  saleCount?: number;
  cashRefunds?: string;
  payIns?: string;
  payOuts?: string;
  expectedCash: string;
  actualCash: string | null;
  difference: string | null;
}

/** A line sold below cost or below the smallest margin, with the reason and who approved it. */
export interface BelowCostRow {
  invoiceId: string;
  invoiceNumber: string;
  saleDate: string | null;
  status: string;
  registerName: string | null;
  cashierName: string | null;
  description: string | null;
  quantity: number;
  /** What the line brought in, without tax. */
  net: string;
  /** Null for who may not see what items cost. */
  cost: string | null;
  /** Also null for a line that only left too little. */
  loss: string | null;
  /** It sold above its cost, but for less than the smallest margin (percent of the price; null as the cost is). */
  belowMargin?: boolean;
  minMarginPercent?: number | null;
  reason: string | null;
  approved: boolean;
  approvedByName: string | null;
  /** What was missing on a sale a till had already made offline. */
  problem?: string | null;
}

/** What was sold with one price list, with tax. `unapproved`: sales that needed a manager and have no approval that counts. */
export interface PriceListTotal {
  pricelistId: string; pricelistName: string | null; sales: number;
  amount: string; refunded: string; net: string; unapproved: number;
}

/** A sale made with a price list (ADR-S113). */
export interface PriceListSaleRow {
  invoiceId: string;
  invoiceNumber: string;
  saleDate: string | null;
  status: string;
  registerName: string | null;
  cashierName: string | null;
  customerName: string | null;
  pricelistId: string;
  pricelistName: string | null;
  /** Chosen by hand; otherwise it is the list this customer's sales have by themselves. */
  chosen: boolean;
  amount: string;
  refunded: string;
  net: string;
  /** Null: nobody had to approve it. */
  approval: {
    approved: boolean;
    approvedByName: string | null;
    /** Who checked it: the server itself, or only the till, which had no connection. */
    source: 'server_checked' | 'till_reported' | null;
    problem: string | null;
  } | null;
}

export interface PriceListSalesReport { lists: PriceListTotal[]; rows: PriceListSaleRow[] }

/** A shift handed over in the middle of the day. */
export interface ShiftHandoverRow {
  handedOverAt: string;
  registerId: string;
  registerName: string | null;
  outgoingSessionId: string | null;
  outgoingCashierName: string | null;
  incomingSessionId: string;
  incomingCashierName: string | null;
  approvedByName: string | null;
  recordedByName: string | null;
  shiftOpenedAt: string | null;
  openingFloat: string | null;
  expected: string | null;
  counted: string | null;
  difference: string | null;
  varianceReason: string | null;
  carriedCash: string;
  carriedOpenOrders: number | null;
  currencies?: Array<{ currency: string; expected?: string | number | null; counted?: string | number | null; difference?: string | number | null }>;
}

/** ADR-S106: a day of a till in another currency. Amounts are text in `currency`; a `…Value` is in the company's. */
export interface CurrencyTakingsRow {
  date: string;
  registerId: string | null;
  registerName: string | null;
  currency: string;
  decimals: number;
  /** An open shift the caller closes blind: what it took and what the drawer holds is null. */
  blind?: boolean;
  opening: string | null;
  taken: string | null;
  takenValue: string | null;
  changeGiven: string | null;
  refunded: string | null;
  cashIn: string;
  cashOut: string;
  banked: string;
  countDifference: string;
  /** Booked on the drawer's account by no till. */
  other: string;
  closing: string | null;
  closingValue: string | null;
  /** By card, mobile money or into a bank account in the currency: never in the drawer. */
  otherwise: string;
  otherwiseValue: string;
  matches: boolean;
  problems: string[];
}

/** ADR-S106: a payment a till took without a connection at a rate that was no longer in force. */
export interface OldRateSale {
  paymentId: string;
  invoiceId: string | null;
  invoiceNumber: string | null;
  registerName: string | null;
  paidAt: string;
  currency: string;
  decimals: number;
  amount: string;
  rate: string;
  rateInForce: string | null;
  difference: string | null;
}

/** `GET /pos/reports/currency-takings`: the money the tills took in other currencies. */
export interface CurrencyTakingsReport {
  baseCurrency: string;
  rows: CurrencyTakingsRow[];
  /** What each drawer holds now, whatever days were asked for. */
  drawers: Array<{
    registerId: string | null; registerName: string | null; currency: string; decimals: number;
    holds: string | null; value: string | null; blind?: boolean;
  }>;
  oldRates: OldRateSale[];
}

export interface WaiterReportRow {
  waiterName: string | null;
  orderNumber: string;
  tableName: string | null;
  item: string;
  quantity: string;
  unitPrice: string;
  discountPercent: string;
  total: string;
  date: string;
  time?: string;
  orderType?: string | null;
}

export interface ItemsByGroupRow {
  groupId: string | null;
  groupName: string;
  totalQuantity: string;
  totalAmount: string;
  itemCount: number;
}

export interface ItemSalesRow {
  itemKey: string;
  item: string;
  categoryId: string | null;
  categoryName: string;
  quantity: string;
  unitPrice: string;
  totalAmount: string;
}

/** Shared dropdown source for every report tab (`/pos/reports/filter-options`). */
export interface ReportFilterOptions {
  fromDate: string;
  toDate: string;
  waiters: Array<{ id: string; name: string }>;
  categories: Array<{ id: string; name: string }>;
  paymentMethods: Array<{ id: string; name: string; seen: boolean }>;
  orderTypes: Array<{ id: string; name: string }>;
  orderStatuses: Array<{ id: string; name: string }>;
  registers: Array<{ id: string; name: string }>;
}

export interface ItemSalesReport {
  rows: ItemSalesRow[];
  filters: {
    items: Array<{ key: string; name: string }>;
    waiters: Array<{ id: string; name: string }>;
    categories: Array<{ id: string; name: string }>;
  };
}

export { type CartLine };
export type PaymentMethod = 'cash' | 'bank' | 'card' | 'mobile_money' | 'store_credit' | 'gift_card';

export interface PaymentTender {
  accountId?: string;
  method: PaymentMethod;
  /** What the tender pays of the bill, in the company's currency. */
  amount: number;
  reference?: string;
  /** ADR-S106: a tender in a till currency: the currency, how much of it was handed over, the buy rate row shown. */
  tenderCurrency?: string;
  /** With `tenderCurrency`: the amount in it. Alone: cash in the company's currency that is more than `amount`. */
  tenderAmount?: number;
  rateId?: string;
}

/** ADR-S106: one part of the change, as the settle routes take it (`rateId`: the sell rate row of another currency). */
export interface ChangeLegInput {
  currency: string;
  amount: number;
  rateId?: string;
}

/**
 * How a sale is settled.
 *
 * 'tender' (default) — paid now with one or more tenders.
 * 'credit'           — paid LATER: nothing is collected, the bill is booked to
 *                      the customer's account (AR) and the invoice stays unpaid.
 *
 * Deliberately not a PaymentMethod: cash/card/mobile money say HOW the customer
 * paid, credit says they haven't.
 */
export type SettleMode = 'tender' | 'credit';

/** A customer's house-account standing (GET /pos/customers/:id/credit). */
export interface CreditStatus {
  /** 0 = no limit configured. */
  creditLimit: number;
  outstanding: number;
  /** Headroom left, or null when there is no limit. */
  available: number | null;
  creditHold: boolean;
  /** Whether a customer without a limit may buy on account (absent on an older server). */
  allowUnlimited?: boolean;
  /** Owed from before the company moved to this ERP and not in `outstanding` until that move is finished; absent without any. */
  oldDebts?: number;
}

/* ============== Order → Invoice → Receipt (DDD split) ============== */

/**
 * Domain-neutral order lifecycle. Kitchen states live on the KDS ticket
 * (`ItemKitchenStatus`), not here.
 *
 * `open` / `preparing` / `ready` / `served` are LEGACY aliases of
 * `confirmed` / `in_progress` / `in_progress` / `completed`. The API emits the
 * canonical value in `status` and the old one in `legacyStatus` during the
 * Android wire-compat window; read `status` and treat the legacy members as
 * receive-only. They go away with the cleanup migration.
 */
export type OrderStatus =
  | 'draft' | 'confirmed' | 'in_progress' | 'completed' | 'closed' | 'cancelled'
  | 'open' | 'preparing' | 'ready' | 'served';
export type OrderTypeApi = 'dine_in' | 'takeaway' | 'delivery';
export type InvoicePaymentMode = 'cash' | 'card' | 'mobile_money' | 'mixed' | 'credit';
export type InvoiceSettlementStatus = 'unsettled' | 'partially_settled' | 'settled' | 'written_off';
export type ReceiptType =
  | 'payment_receipt' | 'partial_payment_receipt' | 'credit_issue_receipt'
  | 'settlement_receipt' | 'merchant_copy' | 'reprint';
export type ItemKitchenStatus = 'pending' | 'sent' | 'preparing' | 'ready' | 'served';

export interface OrderItem {
  id: string;
  productId: string | null;
  menuItemId: string | null;
  description: string;
  quantity: string;
  unitPrice: string;
  discountPercent: string;
  taxId: string | null;
  note: string | null;
  kitchenStatus: ItemKitchenStatus;
  cancelled: boolean;
  lineNumber: number;
  accompanimentNames?: string[];
  modifiers?: Array<{ id: string; name: string; priceDelta: string }>;
}

export interface Order {
  id: string;
  orderNumber: string;
  orderType: OrderTypeApi;
  status: OrderStatus;
  tableId: string | null;
  partnerId: string | null;
  waiterId: string | null;
  guestCount: number | null;
  notes: string | null;
  invoiceId: string | null;
  version: number;
  subtotal: string;
  discountTotal: string;
  taxAmount: string;
  totalAmount: string;
  transactionDiscountPercent: string;
  openedAt: string;
  closedAt: string | null;
  items: OrderItem[];
}

export interface InvoiceResult {
  id: string;
  documentNumber: string;
  totalAmount: string;
  amountResidual: string;
  amountPaid: string;
  paymentMode: InvoicePaymentMode | null;
  settlementStatus: InvoiceSettlementStatus;
  partner?: { id: string; name: string } | null;
  lines?: Array<{ id: string; description: string; quantity: string; unitPrice: string; total: string }>;
}

export interface PaymentResult {
  invoiceId: string;
  settlementStatus: InvoiceSettlementStatus;
  paymentMode: InvoicePaymentMode;
  receiptId: string;
  change: number;
}

export interface Receipt {
  id: string;
  /** Only in the list with payments: a payment taken later on a sale on account; `id` is then no sale's. */
  kind?: 'sale' | 'payment';
  /** Of a payment: the sale it was paid on, and what was handed over when that was another currency. */
  invoiceId?: string;
  invoiceNumber?: string;
  tenderCurrency?: string;
  tenderAmount?: string;
  documentNumber: string;
  issueDate: string;
  totalAmount: string;
  amountPaid: string;
  amountResidual: string;
  paymentStatus: string;
  paymentMode: string | null;
  settlementStatus: string;
  status: string;
  partnerId: string;
  partner?: { id: string; name: string } | null;
  orderType: string | null;
  // Only the detail resolver populates tableName; the list omits it.
  tableName?: string | null;
  subtotal: string;
  discountTotal: string;
  /** Absent for a payment. */
  itemCount?: number;
  /** ADR-S106 section 20: only on the detail of a sale of a till with several currencies. */
  cashLines?: ReceiptCashLine[];
  cashTotals?: ReceiptCashTotal[];
}

/** Money that changed hands for a receipt, in the currency it was in. */
export interface ReceiptCashLine {
  at: string;
  kind: 'received' | 'change' | 'refund' | 'cash_in' | 'cash_out' | string;
  currency: string;
  amount: string;
  /** Company currency per unit and what the amount came to: only for another currency. */
  rate?: string;
  value?: string;
  /** False: paid without the drawer, by `label`. */
  drawer: boolean;
  label?: string;
}

/** What a receipt did to one drawer. */
export interface ReceiptCashTotal { currency: string; decimals: number; in: string; out: string; net: string }

export interface ReceiptLine {
  id: string;
  description: string;
  quantity: string;
  unitPrice: string;
  discountPercent: string;
  total: string;
  taxAmount?: string;
  taxInclusive?: boolean;
  variantName?: string;
  modifiers?: Array<{ id: string; name: string; priceDelta: string }>;
}

/** A currency the reports can be read in. `rate`: units of the company's currency for 1 of this one. */
export interface ReportCurrency {
  code: string;
  name: string;
  decimals: number;
  rate: string;
  /** There was no rate yet when the report's last day ended: this is the one in force now. */
  current: boolean;
}

/** `GET /pos/reports/currencies` */
export interface ReportCurrencies {
  baseCurrency: string;
  currencies: ReportCurrency[];
}
