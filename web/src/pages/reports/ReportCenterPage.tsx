/**
 * Report Center: one page with the reports a manager looks at first.
 * Tabs: Sales · Item Sales · Expenses · Purchases · Cash Flow Summary · Cash Flow Detailed
 *
 * In every tab the cards, the count, the total and the files come from the rows listed, in the company's currency. A period with
 * more rows than a page can show is refused instead of half counted. See docs/spec/accounting.md, "Report Center page".
 *
 * Gated by `report:accounting`; a tab whose figures need another permission says so when it is missing.
 */
import React, { useEffect, useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import {
  BarChart3, ArrowLeft, TrendingUp, TrendingDown, Wallet, Receipt, ShoppingCart, DollarSign,
} from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { ofWhichOld } from '@/components/accounting/old-balances';
import type { CashMovementRow } from '@/features/accounting/api';
import { useAuthStore } from '@/stores/auth.store';
import { useCanViewReport } from '@/features/reports/access-api';
import { usePosSettings } from '@/features/pos/api';
import { counterShop } from '@/features/pos/capabilities';
import { expenseCategoriesApi } from '@/lib/api/expenseCategories';
import { apiErrorMessage } from '@/lib/api-error';
import { currencyDecimals, useOrgCurrency } from '@/lib/format';
import { dayFromToday, localDay, localDayOf } from '@/lib/dates';
import { formatCurrency as fmt } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { useSalesReport, useSoldItems, useCategories } from '../pos/api';
import type { SoldItem, SalesReportRow } from '../pos/types';
import { ItemsReportView, SalesReportView } from '../pos/ReportsPage';
import ReportTable, { ShopReports, type ReportColumn } from '../pos/ReportTable';
import { sumMoney, weekStartFromDay } from '../pos/report-utils';
import { PO_PAYMENT_STATUS_LABELS, PO_STATUS_LABELS } from '../procurement/po-ui';
import {
  useCashFlowSummary, useCashMovements, useExpensesReport, usePurchasesReport, type ExpenseRow, type ReportRange,
} from './api';
import { isOrdered, isSpent, orderValue } from './report-rows';
import '../pos/pos-pro.css';

const selectCls = 'flex h-9 rounded-md border border-slate-200 bg-white px-3 py-1 text-sm shadow-sm';

const period = (r: ReportRange) => `${r.fromDate} → ${r.toDate}`;
const fileName = (name: string, r: ReportRange) => `${name}-${r.fromDate}-${r.toDate}`;

/* ───── Filters ───── */

/** The period, one for all tabs, with the filters of the tab beside it. */
const PeriodBar: React.FC<{ range: ReportRange; onRange: (r: ReportRange) => void; children?: React.ReactNode }> = ({ range, onRange, children }) => {
  const today = localDay();
  const presets = [
    { label: tx('Today'), fromDate: today, toDate: today },
    { label: tx('Yesterday'), fromDate: dayFromToday(-1), toDate: dayFromToday(-1) },
    { label: tx('This Week'), fromDate: weekStartFromDay(today), toDate: today },
    { label: tx('This Month'), fromDate: `${today.slice(0, 7)}-01`, toDate: today },
    { label: tx('Last 7 Days'), fromDate: dayFromToday(-6), toDate: today },
    { label: tx('Last 30 Days'), fromDate: dayFromToday(-29), toDate: today },
    { label: tx('This Year'), fromDate: `${today.slice(0, 4)}-01-01`, toDate: today },
  ];
  return (
    <>
      <div className="flex items-end gap-2 flex-wrap">
        <div>
          <Label htmlFor="report-from">{tx('From')}</Label>
          <Input id="report-from" type="date" value={range.fromDate} onChange={(e) => onRange({ ...range, fromDate: e.target.value })} />
        </div>
        <div>
          <Label htmlFor="report-to">{tx('To')}</Label>
          <Input id="report-to" type="date" value={range.toDate} onChange={(e) => onRange({ ...range, toDate: e.target.value })} />
        </div>
        {children}
      </div>
      <div className="flex flex-wrap gap-1.5">
        {presets.map(({ label, ...r }) => (
          <button
            key={label}
            className={'pos-reports-tab ' + (range.fromDate === r.fromDate && range.toDate === r.toDate ? 'active' : '')}
            style={{ fontSize: 12, padding: '2px 8px' }}
            onClick={() => onRange(r)}
          >{label}</button>
        ))}
      </div>
      {!(range.fromDate && range.fromDate <= range.toDate) && (
        <p className="text-sm text-rose-700">{tx('Choose a period whose start is on or before its end.')}</p>
      )}
    </>
  );
};

const Choice: React.FC<{
  id: string; label: string; all: string; value: string; onChange: (v: string) => void; options: Array<{ id: string; name: string }>;
}> = ({ id, label, all, value, onChange, options }) => (
  <div>
    <Label htmlFor={id}>{label}</Label>
    <select id={id} className={selectCls} value={value} onChange={(e) => onChange(e.target.value)}>
      <option value="">{all}</option>
      {options.map((o) => <option key={o.id} value={o.id}>{o.name}</option>)}
    </select>
  </div>
);

const ORDER_TYPES = [
  { id: 'dine_in', name: tx('Dine In') },
  { id: 'takeaway', name: tx('Takeaway') },
  { id: 'delivery', name: tx('Delivery') },
];

/** A shop has no order types, as in the POS reports. */
const OrderTypeChoice: React.FC<{ value: string; onChange: (v: string) => void }> = ({ value, onChange }) => (
  React.useContext(ShopReports) ? null
    : <Choice id="report-order-type" label={tx('Order Type')} all={tx('All Types')} value={value} onChange={onChange} options={ORDER_TYPES} />
);

/* ───── Shared pieces ───── */

const Refusal: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <div role="alert" className="rounded-lg border border-rose-200 bg-rose-50 p-4 text-rose-700">{children}</div>
);

const NoPermission: React.FC<{ permission: string }> = ({ permission }) => (
  <Refusal>{tx('You don\'t have')} <code>{permission}</code> {tx('permission.')}</Refusal>
);

interface Asked<T> {
  data: T | undefined;
  error: unknown;
  /** Without an answer: `idle` = nothing was asked, because the period is not complete; `paused` = the server cannot be reached. */
  fetchStatus: 'fetching' | 'paused' | 'idle';
}

/** The report once it has come; until then that it is being read, or why it cannot be shown. Never an empty report instead. */
function Answer<T>({ query, children }: { query: Asked<T>; children: (data: T) => React.ReactNode }) {
  const waiting = { fetching: tx('Loading the report…'), paused: tx('Offline: no saved data for this screen.'), idle: null }[query.fetchStatus];
  return (
    <>
      {query.error ? <Refusal>{apiErrorMessage(query.error, tx('Could not load this report.'))}</Refusal> : null}
      {query.data !== undefined ? children(query.data)
        : query.error || !waiting ? null
          : <div className="pos-report-card text-slate-500" role="status">{waiting}</div>}
    </>
  );
}

const TooMany: React.FC<{ rows: number }> = ({ rows }) => (
  <div className="rounded-lg border border-amber-200 bg-amber-50 p-3 text-amber-700 text-sm">
    {tx('This period has {{n}} entries, too many for one list. Choose a shorter period.', { n: rows.toLocaleString() })}
  </div>
);

const StatCard: React.FC<{
  title: string; value: string; sub?: string; icon: typeof DollarSign; accent?: boolean;
}> = ({ title, value, sub, icon: Icon, accent }) => (
  <div className="pos-report-card">
    <div className="flex items-center gap-2 mb-1">
      <div className={`rounded-lg p-1.5 ${accent ? 'bg-emerald-100 text-emerald-700' : 'bg-blue-100 text-blue-700'}`}>
        <Icon className="h-4 w-4" />
      </div>
      <h3 className="text-sm font-semibold uppercase tracking-wide text-slate-500">{title}</h3>
    </div>
    <div className={`text-lg font-bold ${accent ? 'text-emerald-600' : 'text-slate-800'}`}>{value}</div>
    {sub && <p className="text-sm text-slate-500 mt-0.5">{sub}</p>}
  </div>
);

/** A column of text, the same on the screen and in the files. */
function words<T>(key: string, header: string, pick: (row: T) => string | null | undefined, className = ''): ReportColumn<T> {
  return {
    key, header, sort: (r) => pick(r) ?? '', text: (r) => pick(r) || '—',
    cell: (r) => <span className={`text-sm ${className}`}>{pick(r) || '—'}</span>,
  };
}

/** The first column, which counts the rows in the line of totals. */
function numbered<T>(key: string, header: string, pick: (row: T) => string): ReportColumn<T> {
  return { ...words(key, header, pick, 'font-mono whitespace-nowrap'), footer: (rows) => `${tx('Total')} (${rows.length})` };
}

/** A column of amounts with its total below. */
function amounts<T>(key: string, header: string, pick: (row: T) => string | number, className = ''): ReportColumn<T> {
  const shown = (v: string | number) => <span className={`font-mono whitespace-nowrap ${className}`}>{fmt(v)}</span>;
  return {
    key, header, align: 'right', sort: (r) => Number(pick(r)),
    cell: (r) => (Number(pick(r)) ? shown(pick(r)) : <span className="text-slate-400">—</span>),
    text: (r) => Number(pick(r)).toFixed(2), pdf: (r) => fmt(pick(r)),
    footer: (rows) => shown(sumMoney(rows, pick)),
  };
}

/* ───── Sales Report and Item Sales: the views of the POS reports ───── */

interface TabProps {
  range: ReportRange;
  onRange: (r: ReportRange) => void;
}

const TillSalesOnly: React.FC = () => {
  const allSales = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.reportRead));
  return (
    <p className="text-sm text-slate-500">
      {tx('Sales at the tills only.')}
      {allSales && <> {tx('All sales, with orders and invoices:')} <Link to="/sales/reports" className="font-medium text-blue-700 hover:underline">{tx('Sales Reports')}</Link></>}
    </p>
  );
};

const SalesReportTab: React.FC<TabProps & { orderType: string; onOrderType: (v: string) => void }> = ({ range, onRange, orderType, onOrderType }) => {
  const query = useSalesReport(range.fromDate, range.toDate, { orderType });
  return (
    <div className="space-y-4">
      <PeriodBar range={range} onRange={onRange}><OrderTypeChoice value={orderType} onChange={onOrderType} /></PeriodBar>
      <TillSalesOnly />
      <Answer query={query}>{(rows: SalesReportRow[]) => <SalesReportView rows={rows} loading={false} range={range} />}</Answer>
    </div>
  );
};

const ItemsReportTab: React.FC<TabProps & {
  orderType: string; onOrderType: (v: string) => void; categoryId: string; onCategory: (v: string) => void;
}> = ({ range, onRange, orderType, onOrderType, categoryId, onCategory }) => {
  const query = useSoldItems(range.fromDate, range.toDate, { categoryId, orderType });
  const { data: categories } = useCategories();
  return (
    <div className="space-y-4">
      <PeriodBar range={range} onRange={onRange}>
        <Choice id="report-item-category" label={tx('Category')} all={tx('All Categories')} value={categoryId} onChange={onCategory} options={categories ?? []} />
        <OrderTypeChoice value={orderType} onChange={onOrderType} />
      </PeriodBar>
      <TillSalesOnly />
      <Answer query={query}>{(items: SoldItem[]) => <ItemsReportView items={items} loading={false} range={range} />}</Answer>
    </div>
  );
};

/* ───── Expenses ───── */

const EXPENSE_COLUMNS: Array<ReportColumn<ExpenseRow>> = [
  numbered('code', tx('Code'), (r) => r.expenseCode),
  words('date', tx('Date'), (r) => localDayOf(r.expenseDate), 'whitespace-nowrap'),
  words('title', tx('Title'), (r) => r.title, 'font-semibold'),
  words('category', tx('Category'), (r) => r.categoryName ?? r.category?.name),
  words('status', tx('Status'), (r) => (r.status === 'POSTED' ? tx('Posted') : tx('Approved'))),
  amounts('amount', tx('Amount'), (r) => r.amount, 'font-bold'),
  amounts('paid', tx('Paid'), (r) => r.amountPaid),
  amounts('outstanding', tx('Outstanding'), (r) => r.amount - r.amountPaid),
  words('paidAt', tx('Paid At'), (r) => localDayOf(r.paidAt), 'whitespace-nowrap'),
  words('createdBy', tx('Created By'), (r) => (r.createdBy?.staff ? `${r.createdBy.staff.firstName} ${r.createdBy.staff.lastName}` : null)),
  words('notes', tx('Notes'), (r) => r.notes),
];

const ExpensesReportTab: React.FC<TabProps & { categoryId: string; onCategory: (v: string) => void }> = ({ range, onRange, categoryId, onCategory }) => {
  const query = useExpensesReport(range, categoryId);
  const { data: categories } = useQuery({ queryKey: ['reports', 'expense-categories'], queryFn: expenseCategoriesApi.list });
  return (
    <div className="space-y-4">
      <PeriodBar range={range} onRange={onRange}>
        <Choice id="report-expense-category" label={tx('Category')} all={tx('All categories')} value={categoryId} onChange={onCategory} options={categories ?? []} />
      </PeriodBar>
      <Answer query={query}>{(all) => {
        if (all.tooMany) return <TooMany rows={all.tooMany} />;
        const rows = all.rows.filter(isSpent);
        const leftOut = all.rows.length - rows.length;
        const total = sumMoney(rows, (r) => r.amount);
        const paid = sumMoney(rows, (r) => r.amountPaid);
        const open = rows.filter((r) => r.amount > r.amountPaid).length;
        return (
          <>
            <div className="grid grid-cols-1 sm:grid-cols-3 gap-4">
              <StatCard title={tx('Total Expenses')} value={fmt(total)} sub={tx('{{n}} expenses', { n: rows.length })} icon={Receipt} />
              <StatCard title={tx('Total Paid')} value={fmt(paid)} icon={DollarSign} accent />
              <StatCard title={tx('Outstanding')} value={fmt(total - paid)} sub={tx('{{n}} not paid in full', { n: open })} icon={Wallet} />
            </div>
            <ReportTable<ExpenseRow>
              title={`${tx('Expenses Report —')} ${period(range)}`}
              note={leftOut > 0 ? tx('{{n}} not counted: drafts, and expenses that were returned, rejected, cancelled or voided.', { n: leftOut }) : undefined}
              rows={rows} columns={EXPENSE_COLUMNS} rowKey={(r) => r.id} initialSortKey="date"
              exportName={fileName('expenses-report', range)} emptyMessage={tx('No expenses in this date range.')}
            />
          </>
        );
      }}</Answer>
    </div>
  );
};

/* ───── Purchases ───── */

const PurchasesReportTab: React.FC<TabProps> = ({ range, onRange }) => {
  const query = usePurchasesReport(range);
  const currency = useOrgCurrency();
  return (
    <div className="space-y-4">
      <PeriodBar range={range} onRange={onRange} />
      <Answer query={query}>{(all) => {
        if (all.tooMany) return <TooMany rows={all.tooMany} />;
        const rows = all.rows.filter(isOrdered).map((o) => ({ ...o, ...orderValue(o, currency, currencyDecimals(currency)) }));
        const leftOut = all.rows.length - rows.length;
        const foreign = rows.some((r) => r.currencyCode !== currency);
        const columns: Array<ReportColumn<typeof rows[number]>> = [
          numbered('order', tx('PO #'), (r) => r.orderNumber),
          words('date', tx('Date'), (r) => localDayOf(r.orderDate), 'whitespace-nowrap'),
          words('supplier', tx('Supplier'), (r) => r.partner?.name),
          words('status', tx('Status'), (r) => PO_STATUS_LABELS[r.status] ?? r.status),
          words('paymentType', tx('Payment Type'), (r) => (r.paymentType === 'cash' ? tx('Cash') : tx('Credit'))),
          words('payment', tx('Payment Status'), (r) => PO_PAYMENT_STATUS_LABELS[r.paymentState] ?? r.paymentState),
          ...(foreign ? [words<typeof rows[number]>('ordered', tx('Order value'), (r) => (r.currencyCode === currency ? null : `${r.currencyCode} ${Number(r.totalAmount).toLocaleString('en', { minimumFractionDigits: 2 })}`), 'whitespace-nowrap')] : []),
          amounts('subtotal', tx('Subtotal'), (r) => r.subtotal),
          amounts('tax', tx('Tax'), (r) => r.tax),
          amounts('total', tx('Total'), (r) => r.total, 'font-bold'),
        ];
        return (
          <>
            <div className="grid grid-cols-1 sm:grid-cols-3 gap-4">
              <StatCard title={tx('PO Subtotal')} value={fmt(sumMoney(rows, (r) => r.subtotal))} sub={tx('{{n}} orders', { n: rows.length })} icon={ShoppingCart} />
              <StatCard title={tx('Tax')} value={fmt(sumMoney(rows, (r) => r.tax))} sub={tx('Total tax')} icon={Receipt} />
              <StatCard title={tx('Grand Total')} value={fmt(sumMoney(rows, (r) => r.total))} sub={tx('Total purchase value')} icon={DollarSign} accent />
            </div>
            <ReportTable
              title={`${tx('Purchases Report —')} ${period(range)}`}
              note={[
                foreign && tx('Orders in another currency are counted at the rate on the order.'),
                leftOut > 0 && tx('{{n}} not counted: drafts and cancelled orders.', { n: leftOut }),
              ].filter(Boolean).join(' ')}
              rows={rows} columns={columns} rowKey={(r) => r.id} initialSortKey="date"
              exportName={fileName('purchases-report', range)} emptyMessage={tx('No purchases in this date range.')}
            />
          </>
        );
      }}</Answer>
    </div>
  );
};

/* ───── Cash Flow Summary ───── */

interface CashLine { label: string; value: string; sub?: string; accent?: boolean }

const CashFlowSummaryTab: React.FC<TabProps> = ({ range, onRange }) => {
  const query = useCashFlowSummary(range);
  return (
    <div className="space-y-4">
      <PeriodBar range={range} onRange={onRange} />
      <Answer query={query}>{(cf) => {
        const lines: CashLine[] = [
          { label: tx('Opening Cash'), value: cf.openingCash, sub: ofWhichOld(cf.oldBalances, fmt) },
          { label: tx('Operating'), value: cf.operating },
          { label: tx('Investing'), value: cf.investing },
          { label: tx('Financing'), value: cf.financing },
          { label: tx('Net Cash Flow'), value: cf.netCashFlow, accent: true },
          ...(Number(cf.effectOfExchangeRateChanges ?? 0) ? [{ label: tx('Effect of exchange rate changes'), value: cf.effectOfExchangeRateChanges! }] : []),
          { label: tx('Closing Cash'), value: cf.closingCash, accent: true },
        ];
        return (
          <>
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-4">
              {lines.map((l) => <StatCard key={l.label} title={l.label} value={fmt(l.value)} sub={l.sub} icon={Wallet} accent={l.accent} />)}
            </div>
            {!cf.reconciled && (
              <div className="rounded-lg border border-amber-200 bg-amber-50 p-3 text-amber-700 text-sm">
                {tx('Reconciliation check failed. The closing balance may not match the ledger.')}
              </div>
            )}
            <ReportTable<CashLine>
              title={`${tx('Cash Flow Statement (Direct Method) —')} ${period(range)}`}
              note={`${tx('Source: Accounting GL · reconciled =')} ${cf.reconciled ? tx('Yes') : tx('No')}`}
              rows={lines} rowKey={(l) => l.label} exportName={fileName('cash-flow-summary', range)}
              columns={[
                { key: 'metric', header: tx('Metric'), cell: (l) => <span className={l.accent ? 'font-semibold' : ''}>{l.label}</span>, text: (l) => l.label },
                {
                  key: 'amount', header: tx('Amount'), align: 'right',
                  cell: (l) => <span className={`font-mono ${l.accent ? 'font-semibold' : ''}`}>{fmt(l.value)}</span>,
                  text: (l) => Number(l.value).toFixed(2), pdf: (l) => fmt(l.value),
                },
              ]}
            />
          </>
        );
      }}</Answer>
    </div>
  );
};

/* ───── Cash Flow Detailed ───── */

const MOVEMENT_COLUMNS: Array<ReportColumn<CashMovementRow>> = [
  numbered('entry', tx('Entry #'), (r) => r.entryNumber),
  words('date', tx('Date'), (r) => localDayOf(r.date), 'whitespace-nowrap'),
  words('description', tx('Description'), (r) => r.description),
  words('counterparty', tx('Counterparty'), (r) => r.counterparties.map((c) => c.name).join(', ')),
  words('account', tx('Account'), (r) => `${r.accountCode} ${r.accountName}`),
  words('category', tx('Category'), (r) => r.categoryLabel),
  amounts('in', tx('Money in'), (r) => r.inflow, 'text-emerald-600'),
  amounts('out', tx('Money out'), (r) => r.outflow, 'text-rose-600'),
];

const CashFlowDetailedTab: React.FC<TabProps> = ({ range, onRange }) => {
  const query = useCashMovements(range);
  const [side, setSide] = useState<'all' | 'in' | 'out'>('all');
  return (
    <div className="space-y-4">
      <PeriodBar range={range} onRange={onRange} />
      <Answer query={query}>{({ rows, summary, tooMany }) => {
        const moved = Number(summary.internalMoved ?? 0) ? `${tx('Moved between your accounts:')} ${fmt(summary.internalMoved)}` : undefined;
        const sides = [
          { id: 'all' as const, label: tx('All'), count: summary.movementCount },
          { id: 'in' as const, label: tx('Money in'), count: summary.inflowCount },
          { id: 'out' as const, label: tx('Money out'), count: summary.outflowCount },
        ];
        return (
          <>
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
              <StatCard title={tx('Opening Cash')} value={fmt(summary.openingBalance)} sub={ofWhichOld(summary.oldBalances, fmt)} icon={Wallet} />
              <StatCard title={tx('Money in')} value={fmt(summary.cashIn)} sub={moved} icon={TrendingUp} />
              <StatCard title={tx('Money out')} value={fmt(summary.cashOut)} sub={moved} icon={TrendingDown} />
              <StatCard title={tx('Closing Cash')} value={fmt(summary.closingBalance)} sub={`${tx('Net Change')}: ${fmt(summary.netChange)}`} icon={Wallet} accent />
            </div>
            {tooMany ? <TooMany rows={tooMany} /> : (
              <>
                <div className="flex items-center gap-2 flex-wrap">
                  {sides.map((s) => (
                    <button key={s.id} className={'pos-reports-tab ' + (side === s.id ? 'active' : '')} onClick={() => setSide(s.id)}>
                      {s.label} ({s.count})
                    </button>
                  ))}
                </div>
                <ReportTable<CashMovementRow>
                  title={`${tx('Cash Movements')} — ${period(range)}`}
                  note={tx('Every movement of money in your cash, bank and mobile-money accounts — what it was, where it went and why.')}
                  rows={side === 'all' ? rows : rows.filter((r) => r.direction === side)}
                  columns={MOVEMENT_COLUMNS} rowKey={(r) => r.id} initialSortKey="date"
                  exportName={fileName('cash-movements', range)} emptyMessage={tx('No cash movements match these filters')}
                />
              </>
            )}
          </>
        );
      }}</Answer>
    </div>
  );
};

/* ───── Page Shell ───── */

type ReportTab = 'sales' | 'items' | 'expenses' | 'purchases' | 'cf-summary' | 'cf-detailed';

/** Tab order, with the catalog id each one is configured under and the permission its figures need. */
const CENTER_TABS: Array<{ id: ReportTab; label: string; permission: string }> = [
  { id: 'sales', label: tx('Sales Report'), permission: 'pos:reports' },
  { id: 'items', label: tx('Item Sales'), permission: 'pos:reports' },
  { id: 'expenses', label: tx('Expenses'), permission: 'expense:read' },
  { id: 'purchases', label: tx('Purchases'), permission: 'purchase_order:read' },
  { id: 'cf-summary', label: tx('Cash Flow Summary'), permission: 'report:accounting' },
  { id: 'cf-detailed', label: tx('Cash Flow Detailed'), permission: 'account:read' },
];

const ReportCenterPage: React.FC = () => {
  const navigate = useNavigate();
  const permissions = useAuthStore((s) => s.permissions);
  const [tab, setTab] = useState<ReportTab>('sales');
  const denied = !permissions.includes('report:accounting');
  // Report visibility is configurable per role (Settings → Report Permissions).
  const canViewReport = useCanViewReport();
  const visibleTabs = useMemo(
    () => CENTER_TABS.filter((t) => canViewReport(`center.${t.id}`)),
    [canViewReport],
  );
  const noneVisible = !denied && visibleTabs.length === 0;

  // A tab hidden for this role must not stay selected.
  useEffect(() => {
    if (visibleTabs.length > 0 && !visibleTabs.some((t) => t.id === tab)) {
      setTab(visibleTabs[0].id);
    }
  }, [visibleTabs, tab]);

  // One period for all tabs: figures side by side are of the same days.
  const [range, setRange] = useState<ReportRange>({ fromDate: localDay(), toDate: localDay() });
  const [orderType, setOrderType] = useState('');
  const [itemCategory, setItemCategory] = useState('');
  const [expenseCategory, setExpenseCategory] = useState('');
  const shop = counterShop(usePosSettings().data?.posMode);
  const chosen = { range, onRange: setRange };
  const needed = CENTER_TABS.find((t) => t.id === tab)!.permission;

  return (
    <div className="pos-reports-shell">
      <div className="pos-reports-header">
        <div>
          <Button variant="outline" size="sm" onClick={() => navigate(-1)}>
            <ArrowLeft className="h-4 w-4 mr-1" /> {tx('Back')}
          </Button>
          <h1 className="text-2xl font-bold mt-2 flex items-center gap-2">
            <BarChart3 className="h-6 w-6" /> {tx('Reports')}
          </h1>
          <p className="text-sm text-slate-600">{tx('Sales, expenses, purchases, and cash flow overview.')}</p>
        </div>
      </div>
      {denied ? (
        <NoPermission permission="report:accounting" />
      ) : noneVisible ? (
        <div className="rounded-lg border border-slate-200 bg-slate-50 p-4 text-slate-700">
          {tx('No reports are enabled for your role. An administrator can enable them under Settings → Report Permissions.')}
        </div>
      ) : (
        <ShopReports.Provider value={shop}>
          <div className="pos-reports-tabs pos-reports-tabs-wide">
            {visibleTabs.map((t) => (
              <button
                key={t.id}
                className={'pos-reports-tab' + (tab === t.id ? ' active' : '')}
                onClick={() => setTab(t.id)}
              >
                {t.label}
              </button>
            ))}
          </div>
          {!permissions.includes(needed) ? <NoPermission permission={needed} />
            : tab === 'sales' ? <SalesReportTab {...chosen} orderType={orderType} onOrderType={setOrderType} />
            : tab === 'items' ? <ItemsReportTab {...chosen} orderType={orderType} onOrderType={setOrderType} categoryId={itemCategory} onCategory={setItemCategory} />
            : tab === 'expenses' ? <ExpensesReportTab {...chosen} categoryId={expenseCategory} onCategory={setExpenseCategory} />
            : tab === 'purchases' ? <PurchasesReportTab {...chosen} />
            : tab === 'cf-summary' ? <CashFlowSummaryTab {...chosen} />
            : <CashFlowDetailedTab {...chosen} />}
        </ShopReports.Provider>
      )}
    </div>
  );
};

export default ReportCenterPage;
