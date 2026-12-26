/**
 * POS Reports — shift reports, sales summaries and operational analytics.
 * Manager-gated (`pos:reports`). Navigated to from the terminal Topbar.
 *
 * Two rules hold this page together:
 *
 *  1. ONE filter state for the whole suite. The date range and the filters carry
 *     across tabs, and each tab declares which filters it supports — a control
 *     that appears is a control that reaches the API. Previously each tab kept
 *     its own dates and passed `undefined` for every non-date filter the API
 *     supported, which is why the reports "did not show the filtered ones".
 *  2. Money is summed in whole cents (`sumMoney`), and dates/times are formatted
 *     from the ISO instant in the VIEWER's timezone — never from the
 *     pre-formatted string the API host produced in its own locale.
 */
import React, { useContext, useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router';
import { BarChart3, Clock, TrendingUp, RefreshCw, Printer, CalendarDays, Eye } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Label } from '@/components/ui/label';
import { useAuthStore } from '@/stores/auth.store';
import { useCanViewReport } from '@/features/reports/access-api';

import {
  useXReport, useZReport, useSalesByHour, useTopItems, useOpenSession, useSalesSummary,
  useSoldItems, useSalesReport, useOrderReport, useCashierReport, useCashierShiftSummary,
  useWaiterReport, useItemsByGroup, useItemsByServer, useItemSales, useReportFilterOptions, useOpenTills,
  useBelowCostSales, useShiftHandovers, useCurrencyTakings, useCurrencyCheck,
} from './api';
import type {
  XReport as XReportType, SalesSummaryReport, SoldItem, SalesReportRow, OrderReportRow,
  CashierReportRow, CashierShiftSummaryRow, WaiterReportRow, ItemsByGroupRow, ItemSalesReport,
  ItemsByServerReport, ItemsByServerRow, ReportFilterOptions, BelowCostRow, ShiftHandoverRow,
  CurrencyTakingsReport, CurrencyTakingsRow, OldRateSale,
} from './types';
import { printHandoverSlip } from './HandoverSlip';
import ReportFilterBar, { emptyFilters, scopedFilters } from './ReportFilterBar';
import type { ReportFilterField, ReportFilterState } from './ReportFilterBar';
import ReportTable, { ShopReports } from './ReportTable';
import type { ReportColumn } from './ReportTable';
import { sumMoney, fmtDate, fmtDateTime, fmtTime, humanise } from './report-utils';
import './pos-pro.css';
import { ccyAmount, rateText } from '@/features/pos/till-currency';
import type { ReconCurrency } from '@/features/pos/session-reconciliation';
import { tx } from '@/lib/i18n/tx';
import { currencyDecimals, dateTime } from '@/lib/format';

import { orgCur } from '@/features/pos/currency';
import { usePosSettings } from '@/features/pos/api';
import { counterShop } from '@/features/pos/capabilities';

/** Money for display, with the decimals its currency has. Kept as a function so a currency switch re-reads the org. */
const fmt = (n: number | string | null | undefined) => {
  const digits = currencyDecimals(orgCur());
  const shown = Number(Number(n || 0).toFixed(digits)) || 0; // `|| 0`: never "-0"
  return `${orgCur()} ${shown.toLocaleString(undefined, { minimumFractionDigits: digits, maximumFractionDigits: digits })}`;
};

/** Plain 2-dp number for CSV — no currency prefix, no thousands separators. */
const num = (n: number | string | null | undefined) => Number(n || 0).toFixed(2);

/** A quantity: whole numbers as they are ("3", not "3.00"), measured goods with their decimals. */
const qty = (n: number | string | null | undefined) => Number(n || 0).toLocaleString(undefined, { maximumFractionDigits: 3 });

const salesCount = (n: number) => (n === 1 ? tx('1 sale') : tx('{{n}} sales', { n }));
const totalRows = (n: number) => `${tx('Total')} (${n})`;

type TabId =
  | 'sales' | 'items' | 'item-sales' | 'items-by-group' | 'items-by-server' | 'orders' | 'cashier'
  | 'cashier-summary' | 'waiter' | 'daily' | 'weekly' | 'monthly' | 'hourly'
  | 'top' | 'below-cost' | 'handovers' | 'currencies' | 'x' | 'z';

/**
 * Which filters each tab supports. This is the contract: a field listed here is
 * rendered AND sent; anything else is dropped before the request so a leftover
 * selection from another tab cannot silently narrow this one.
 */
const TAB_FIELDS: Record<TabId, readonly ReportFilterField[]> = {
  sales: ['waiter', 'payment', 'orderType', 'search'],
  items: ['category', 'waiter', 'orderType', 'search', 'itemSearch'],
  'item-sales': ['category', 'waiter', 'orderType', 'item', 'itemSearch'],
  'items-by-group': ['category', 'waiter', 'payment', 'orderType'],
  'items-by-server': ['category', 'waiter', 'payment', 'orderType', 'itemSearch'],
  orders: ['waiter', 'orderType', 'orderStatus', 'search', 'includeCancelled'],
  cashier: ['cashier', 'payment', 'orderType', 'search'],
  'cashier-summary': ['cashier', 'register', 'sessionStatus'],
  waiter: ['waiter', 'payment', 'orderType', 'search'],
  daily: ['waiter', 'payment', 'orderType'],
  weekly: ['waiter', 'payment', 'orderType'],
  monthly: ['waiter', 'payment', 'orderType'],
  hourly: ['waiter', 'payment', 'orderType'],
  top: ['category', 'waiter', 'payment', 'orderType'],
  'below-cost': ['cashier', 'search'],
  handovers: ['register'],
  currencies: ['register'],
  x: [],
  z: [],
};

/** A shift an X- or a Z-report can be about. */
interface ShiftChoice { id: string; label: string }

/** "22/12/2026 18:13 – 19:07"; the day of the close only when it is another one. */
const shiftTimes = (opened?: string | null, closed?: string | null) => {
  if (!opened) return '';
  const start = `${fmtDate(opened)} ${fmtTime(opened)}`;
  if (!closed) return start;
  return `${start} – ${fmtDate(closed) === fmtDate(opened) ? '' : `${fmtDate(closed)} `}${fmtTime(closed)}`;
};

const chosenShift = (shifts: ShiftChoice[], wanted?: string) => (shifts.some((s) => s.id === wanted) ? wanted : shifts[0]?.id);

const ShiftSelect: React.FC<{ shifts: ShiftChoice[]; value?: string; onChange: (id: string) => void }> = ({ shifts, value, onChange }) => (
  shifts.length === 0 ? null : (
    <div className="mb-4 max-w-xl no-print">
      <Label htmlFor="report-shift">{tx('Shift')}</Label>
      <select id="report-shift" value={value} onChange={(e) => onChange(e.target.value)}
        className="flex h-10 w-full rounded-md border border-slate-200 bg-white px-3 py-1 text-sm shadow-sm focus:outline-none focus:ring-2 focus:ring-sky-200">
        {shifts.map((s) => <option key={s.id} value={s.id}>{s.label}</option>)}
      </select>
    </div>
  )
);

/** Under the reports of sold lines: their total is higher than the Sales Report by what was brought back. */
const broughtBack = () => tx('Goods brought back are still counted here; the Sales Report takes them off as refunds.');

/** Built when drawn, in the language and the words of the business: a shop has cashiers, a café waiters. */
const tabs = (shop: boolean): Array<{ id: TabId; label: string }> => [
  { id: 'sales', label: tx('Sales Report') },
  { id: 'items', label: tx('Items Report') },
  { id: 'item-sales', label: tx('Item Sales') },
  { id: 'items-by-group', label: tx('Items by Group') },
  { id: 'items-by-server', label: shop ? tx('Item Sales by Cashier') : tx('Item Sales by Server') },
  { id: 'orders', label: tx('Order Reports') },
  { id: 'cashier', label: tx('Cashier Reports') },
  { id: 'cashier-summary', label: tx('Cashier Shift Summary') },
  { id: 'waiter', label: shop ? tx('Sold Lines by Cashier') : tx('Waiter Report') },
  { id: 'daily', label: tx('Daily Sales') },
  { id: 'weekly', label: tx('Weekly Sales') },
  { id: 'monthly', label: tx('Monthly Sales') },
  { id: 'hourly', label: tx('Sales by hour') },
  { id: 'top', label: tx('Top items') },
  { id: 'below-cost', label: tx('Sales Below Cost') },
  { id: 'handovers', label: tx('Shift Handovers') },
  { id: 'currencies', label: tx('Other Currencies') },
  { id: 'x', label: tx('X-Report') },
  { id: 'z', label: tx('Z-Report') },
];

const ReportsPage: React.FC = () => {
  const permissions = useAuthStore((s) => s.permissions);
  const business = useAuthStore((s) => s.organization?.name);
  // `?tab=x` opens a tab directly (the retail till's X report button); an unknown or hidden tab falls back below.
  const [tab, setTab] = useState<TabId>(() => {
    try { return (new URLSearchParams(window.location.search).get('tab') as TabId) || 'sales'; } catch { return 'sales'; }
  });
  // Report visibility is configurable per role (Settings → Report Permissions).
  const canViewReport = useCanViewReport();
  const shop = counterShop(usePosSettings().data?.posMode);
  const visibleTabs = useMemo(() => tabs(shop).filter((t) => canViewReport(`pos.${t.id}`)), [canViewReport, shop]);
  const [filters, setFilters] = useState<ReportFilterState>(emptyFilters());
  const [hourFilter, setHourFilter] = useState<string | undefined>();
  /* Item Sales by Server: daily is the shift-lead's view, shift (cash session)
   * is the supervisor's. Local to the tab — it is a grouping, not a filter. */
  const [serverGroupBy, setServerGroupBy] = useState<'day' | 'shift' | 'none'>('day');
  const { data: openSession } = useOpenSession();

  // A tab hidden for this role must not stay selected — fall back to the first
  // one it may see.
  useEffect(() => {
    if (visibleTabs.length > 0 && !visibleTabs.some((t) => t.id === tab)) {
      setTab(visibleTabs[0].id);
    }
  }, [visibleTabs, tab]);

  const { fromDate, toDate } = filters;
  const fields = useMemo(() => (shop ? TAB_FIELDS[tab].filter((f) => f !== 'orderType') : TAB_FIELDS[tab]), [shop, tab]);
  const scoped = useMemo(() => scopedFilters(filters, fields), [filters, fields]);
  /** About one shift, not about a period. */
  const isShiftTab = tab === 'x' || tab === 'z';
  const isDateTab = !isShiftTab;

  const { data: options } = useReportFilterOptions(fromDate, toDate, isDateTab);

  // Each query is gated on its tab so a page load fires ONE request, not fifteen.
  // X: any open till, the own shift first. Z: a finished shift of the chosen days, the newest first. It was asked for
  // the open shift, which has none: the tab could show nothing but a refusal.
  const [shiftOf, setShiftOf] = useState<{ x?: string; z?: string }>({});
  const openTills = useOpenTills(tab === 'x');
  const shiftsOfDays = useCashierShiftSummary(fromDate, toDate, {}, tab === 'z');
  const openShifts: ShiftChoice[] = (openTills.data ?? []).map((s) => ({
    id: s.id, label: [s.cashRegister.name, s.cashierName, shiftTimes(s.openedAt)].filter(Boolean).join(' · '),
  }));
  const finishedShifts: ShiftChoice[] = ((shiftsOfDays.data ?? []) as CashierShiftSummaryRow[])
    .filter((s) => s.sessionId && s.status !== 'open')
    .map((s) => ({
      id: s.sessionId!,
      label: [s.registerName, s.cashierName, shiftTimes(s.openedAt, s.closedAt)].filter(Boolean).join(' · '),
    }));
  const xShift = chosenShift(openShifts, shiftOf.x ?? openSession?.id);
  const zShift = chosenShift(finishedShifts, shiftOf.z);
  const x = useXReport(xShift, tab === 'x' && !!xShift);
  const z = useZReport(zShift, tab === 'z' && !!zShift);
  const hourly = useSalesByHour(fromDate, toDate, hourFilter, scoped, tab === 'hourly');
  const top = useTopItems(fromDate, toDate, 20, scoped, tab === 'top');
  const sales = useSalesReport(fromDate, toDate, scoped, tab === 'sales');
  const items = useSoldItems(fromDate, toDate, scoped, tab === 'items');
  const itemSales = useItemSales(fromDate, toDate, filters.itemKey, scoped, tab === 'item-sales');
  const itemsByGroup = useItemsByGroup(fromDate, toDate, scoped, tab === 'items-by-group');
  const itemsByServer = useItemsByServer(fromDate, toDate, serverGroupBy, scoped, tab === 'items-by-server');
  const orders = useOrderReport(fromDate, toDate, scoped, Boolean(filters.includeCancelled), tab === 'orders');
  const cashier = useCashierReport(fromDate, toDate, scoped, tab === 'cashier');
  const shifts = useCashierShiftSummary(fromDate, toDate, scoped, tab === 'cashier-summary');
  const waiter = useWaiterReport(fromDate, toDate, scoped, tab === 'waiter');
  const daily = useSalesSummary(fromDate, toDate, 'day', scoped, tab === 'daily');
  const weekly = useSalesSummary(fromDate, toDate, 'week', scoped, tab === 'weekly');
  const monthly = useSalesSummary(fromDate, toDate, 'month', scoped, tab === 'monthly');
  const belowCost = useBelowCostSales(fromDate, toDate, scoped, tab === 'below-cost');
  const handovers = useShiftHandovers(fromDate, toDate, scoped, tab === 'handovers');
  const currencies = useCurrencyTakings(fromDate, toDate, scoped, tab === 'currencies');

  const active: Record<TabId, { data?: any; isLoading: boolean; isFetching: boolean; refetch: () => void; error?: unknown }> = {
    x, z, hourly, top, sales, items, 'item-sales': itemSales, 'items-by-group': itemsByGroup,
    'items-by-server': itemsByServer,
    orders, cashier, 'cashier-summary': shifts, waiter, daily, weekly, monthly, 'below-cost': belowCost, handovers,
    currencies,
  } as any;
  const current = active[tab];

  const rowCount = (() => {
    const d = current?.data;
    if (Array.isArray(d)) return d.length;
    if (d && Array.isArray(d.rows)) return d.rows.length;
    if (d && Array.isArray(d.periods)) return d.periods.length;
    return undefined;
  })();

  /* Nothing has come back yet: say so, instead of a report full of zeros that reads like a day without sales. */
  const waiting = isDateTab && current?.data === undefined;

  const denied = !permissions.includes('pos:reports');
  const noneVisible = !denied && visibleTabs.length === 0;

  return (
    <div className="pos-reports-shell">
      <div className="pos-reports-header">
        <div>
          <p className="hidden text-lg font-bold print:block">{business}</p>
          <h1 className="text-2xl font-bold flex items-center gap-2">
            <BarChart3 className="h-6 w-6" /> {tx('POS Reports')}
          </h1>
        </div>
        <div className="flex gap-2 no-print">
          {tab === 'x' && (
            <Button variant="outline" onClick={() => { void openTills.refetch(); if (xShift) void x.refetch(); }}>
              <RefreshCw className="h-4 w-4 mr-1" /> {tx('Refresh')}
            </Button>
          )}
          <Button variant="outline" onClick={() => window.print()}><Printer className="h-4 w-4 mr-1" /> {tx('Print')}</Button>
        </div>
      </div>

      {denied ? (
        <div className="rounded-lg border border-rose-200 bg-rose-50 p-4 text-rose-700">
          {tx('You don\'t have')} <code>pos:reports</code> {tx('permission. Ask a manager.')}
        </div>
      ) : noneVisible ? (
        <div className="rounded-lg border border-slate-200 bg-slate-50 p-4 text-slate-700">
          {tx('No POS reports are enabled for your role. An administrator can enable them under Settings → Report Permissions.')}
        </div>
      ) : (
        <>
          <div className="pos-reports-tabs pos-reports-tabs-wide no-print">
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

          {isDateTab && (
            <div className="mb-4">
              <ReportFilterBar
                state={filters}
                onChange={setFilters}
                fields={fields}
                options={options as ReportFilterOptions | undefined}
                itemOptions={(itemSales.data as ItemSalesReport | undefined)?.filters?.items}
                onRefresh={() => current.refetch()}
                isFetching={current?.isFetching}
                resultCount={rowCount}
                retail={shop}
              />
            </div>
          )}

          {tab === 'z' && (
            <div className="mb-4 no-print">
              <ReportFilterBar state={filters} onChange={setFilters} fields={fields} retail={shop}
                onRefresh={() => { void shiftsOfDays.refetch(); if (zShift) void z.refetch(); }} isFetching={shiftsOfDays.isFetching || z.isFetching} />
            </div>
          )}
          {isShiftTab ? (
            <ShiftSelect shifts={tab === 'x' ? openShifts : finishedShifts} value={tab === 'x' ? xShift : zShift}
              onChange={(id) => setShiftOf((s) => ({ ...s, [tab]: id }))} />
          ) : null}

          {(current as any)?.error && isDateTab ? (
            <div className="mb-3 rounded-lg border border-rose-200 bg-rose-50 p-3 text-rose-700 text-sm">
              {((current as any).error?.response?.data?.message as string) || tx('Could not load this report.')}
            </div>
          ) : null}

          <ShopReports.Provider value={shop}>
          {waiting ? (
            (current as any)?.error ? null : (
              <div className="pos-report-card text-slate-500" role="status">{tx('Loading the report…')}</div>
            )
          ) : tab === 'x' ? (
            <XReportView report={xShift ? x.data as any : null} loading={openTills.isLoading || x.isLoading} error={openTills.error ?? x.error} kind="X" />
          ) : tab === 'z' ? (
            <XReportView report={zShift ? z.data as any : null} loading={shiftsOfDays.isLoading || z.isLoading} error={shiftsOfDays.error ?? z.error} kind="Z" />
          ) : tab === 'daily' ? (
            <SalesSummaryView report={daily.data as SalesSummaryReport | undefined} loading={daily.isLoading} periodLabel="Day" range={filters} />
          ) : tab === 'weekly' ? (
            <SalesSummaryView report={weekly.data as SalesSummaryReport | undefined} loading={weekly.isLoading} periodLabel="Week" range={filters} />
          ) : tab === 'monthly' ? (
            <SalesSummaryView report={monthly.data as SalesSummaryReport | undefined} loading={monthly.isLoading} periodLabel="Month" range={filters} />
          ) : tab === 'hourly' ? (
            <HourlyView data={hourly.data} loading={hourly.isLoading} hFilter={hourFilter} setHFilter={setHourFilter} range={filters} />
          ) : tab === 'sales' ? (
            <SalesReportView rows={(sales.data as SalesReportRow[]) ?? []} loading={sales.isLoading} range={filters} />
          ) : tab === 'cashier' ? (
            <CashierReportView rows={(cashier.data as CashierReportRow[]) ?? []} loading={cashier.isLoading} range={filters} />
          ) : tab === 'cashier-summary' ? (
            <CashierShiftSummaryView rows={(shifts.data as CashierShiftSummaryRow[]) ?? []} loading={shifts.isLoading} range={filters} />
          ) : tab === 'waiter' ? (
            <WaiterReportView rows={(waiter.data as WaiterReportRow[]) ?? []} loading={waiter.isLoading} range={filters} />
          ) : tab === 'items-by-group' ? (
            <ItemsByGroupView rows={(itemsByGroup.data as ItemsByGroupRow[]) ?? []} loading={itemsByGroup.isLoading} range={filters} />
          ) : tab === 'orders' ? (
            <OrderReportView rows={(orders.data as OrderReportRow[]) ?? []} loading={orders.isLoading} range={filters} />
          ) : tab === 'item-sales' ? (
            <ItemSalesView report={itemSales.data as ItemSalesReport | undefined} loading={itemSales.isLoading} range={filters} />
          ) : tab === 'items-by-server' ? (
            <ItemsByServerView
              report={itemsByServer.data as ItemsByServerReport | undefined}
              loading={itemsByServer.isLoading}
              range={filters}
              groupBy={serverGroupBy}
              onGroupBy={setServerGroupBy}
            />
          ) : tab === 'below-cost' ? (
            <BelowCostView rows={belowCost.data ?? []} loading={belowCost.isLoading} range={filters} />
          ) : tab === 'handovers' ? (
            <HandoversView rows={handovers.data ?? []} loading={handovers.isLoading} range={filters} />
          ) : tab === 'currencies' ? (
            <CurrencyTakingsView report={currencies.data} loading={currencies.isLoading} range={filters} registerId={scoped.registerId} />
          ) : tab === 'items' ? (
            <ItemsReportView items={(items.data as SoldItem[]) ?? []} loading={items.isLoading} range={filters} />
          ) : (
            <TopItemsView items={(top.data as any) ?? []} loading={top.isLoading} range={filters} />
          )}
          </ShopReports.Provider>
        </>
      )}
    </div>
  );
};

/* ============== shared bits ============== */

type Range = { fromDate: string; toDate: string };
const suffix = (r: Range) => `${r.fromDate}-${r.toDate}`;
const heading = (label: string, r: Range) => `${label} — ${r.fromDate} → ${r.toDate}`;

const ReportCard: React.FC<{ title: string; value: string; sub?: React.ReactNode; accent?: boolean }> = ({ title, value, sub, accent }) => (
  <div className="pos-report-card">
    <h3>{title}</h3>
    <div className={'big ' + (accent ? 'text-emerald-600' : '')}>{value}</div>
    {sub ? <div className="text-sm text-slate-500 mt-1">{sub}</div> : null}
  </div>
);

const money = (v: unknown) => <span className="font-mono">{fmt(v as string)}</span>;
const moneyBold = (v: unknown) => <span className="font-mono font-bold">{fmt(v as string)}</span>;

/** Footer cell that totals a money column in whole cents. */
const totalOf = <T,>(pick: (r: T) => string | number | null | undefined) =>
  (rows: T[]) => <span className="whitespace-nowrap font-mono">{fmt(sumMoney(rows, pick))}</span>;

/* ============== X / Z ============== */

const XReportView: React.FC<{ report: XReportType | null; loading: boolean; error: any; kind: 'X' | 'Z' }> = ({ report, loading, error, kind }) => {
  if (loading) return <div className="text-slate-500 p-4">{tx('Loading')} {kind}{tx('-report…')}</div>;
  if (error) {
    const msg = error?.response?.data?.message || error?.message || tx('Failed to load report');
    return <div className="rounded-lg border border-rose-200 bg-rose-50 p-4 text-rose-700">{msg}</div>;
  }
  if (!report || !report.cashSession) {
    return (
      <div className="rounded-lg border border-slate-200 bg-white p-8 text-center text-slate-500">
        <Clock className="h-10 w-10 mx-auto mb-2 opacity-50" />
        <p className="font-semibold">{kind === 'Z' ? tx('No finished shift in these days') : tx('No active cash session')}</p>
        <p className="text-sm mt-1">
          {kind === 'Z'
            ? tx('A Z-report is made when a shift is closed. Choose other days to see earlier ones.')
            : <>{tx('Open a shift to see live')} {kind}{tx('-report data.')}</>}
        </p>
      </div>
    );
  }

  const t = report.totals;
  /** W2b: on a blind close the server blanks these figures of an open shift. */
  const hidden = (n: number | string | null | undefined) => (n == null ? tx('Hidden until the count') : fmt(n));
  /** What the count at the close said; only a finished shift has it. */
  const close = report as XReportType & { closingCounted?: string | null; closingDifference?: string | null; varianceReason?: string | null };
  const maxCategory = Math.max(1, ...report.byCategory.map((c) => Number(c.total)));
  const maxMethod = Math.max(1, ...report.byMethod.map((m) => Number(m.total)));

  return (
    <div className="space-y-4">
      <div className="pos-shift-banner">
        <span className="font-semibold">
          {[kind === 'Z' ? tx('Z-Report') : tx('X-Report'), (report.cashSession as { registerName?: string }).registerName,
            (report.cashSession as { cashierName?: string }).cashierName].filter(Boolean).join(' · ')}
        </span>
        <span>
          {kind === 'Z' ? `${tx('Shift')} ${shiftTimes(report.cashSession.openedAt, report.asOf)}`
            : `${tx('Shift opened')} ${report.cashSession.openedAt ? dateTime(report.cashSession.openedAt) : '—'}`}
        </span>
        <span className="font-mono">{tx('Opening float:')} {fmt(report.cashSession.openingFloat)}</span>
      </div>

      <div className="pos-report-grid">
        <ReportCard title={tx('Gross sales')} value={hidden(t.grossSales)} sub={`${tx('incl. tax')} · ${salesCount(t.saleCount)}`} />
        {Number(t.refundedTotal ?? 0) > 0 ? (
          <ReportCard title={tx('Refunded')} value={fmt(t.refundedTotal)}
            sub={Number(t.noReceiptReturns ?? 0) > 0 ? tx('{{amount}} of it without a receipt', { amount: fmt(t.noReceiptReturns) }) : tx('incl. tax')} />
        ) : null}
        <ReportCard title={tx('Net revenue')} value={hidden(t.netRevenueAfterRefunds ?? t.netRevenue)} sub={t.refundedRevenue && Number(t.refundedRevenue) ? tx('before tax · after {{amount}} refunded', { amount: fmt(t.refundedRevenue) }) : tx('before tax')} />
        <ReportCard title={tx('Discounts')} value={fmt(t.discountTotal)} sub={tx('given this shift')} />
        {t.unpaidTotal !== undefined ? (
          <ReportCard title={tx('On credit, not paid yet')} value={hidden(t.unpaidTotal)} sub={tx('part of the sales, in no payment method')} />
        ) : null}
        {t.olderDebtsPaid !== undefined ? (
          <ReportCard title={tx('Paid on older sales')} value={hidden(t.olderDebtsPaid)} sub={tx('in the payment methods, not in the sales')} />
        ) : null}
        <ReportCard title={tx('Cash collected')} value={hidden(t.cashCollected)} sub={tx('cash taken into the drawer')} />
        {t.changeForOtherCurrencies != null ? (
          <ReportCard title={tx('Change for other currencies')} value={fmt(t.changeForOtherCurrencies)}
            sub={tx('given out of this drawer for payments in other currencies')} />
        ) : null}
        <ReportCard title={tx('Expected cash')} value={hidden(t.expectedCash)}
          sub={t.changeForOtherCurrencies != null ? tx('float + cash − change for other currencies − refunds + cash in − cash out')
            : tx('float + cash − refunds + cash in − cash out')} accent />
        {kind === 'Z' && close.closingCounted != null ? (
          <>
            <ReportCard title={tx('Counted cash')} value={fmt(close.closingCounted)} sub={tx('in the drawer at the close')} />
            <ReportCard title={tx('Difference')} value={fmt(close.closingDifference)}
              sub={close.varianceReason || (Number(close.closingDifference ?? 0) === 0 ? tx('the count agrees') : tx('counted − expected'))} />
          </>
        ) : null}
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        <div className="pos-report-card">
          <h3>{tx('By payment method')} <span className="text-sm font-normal text-slate-400">{tx('(all tenders, after refunds)')}</span></h3>
          {report.byMethod.length === 0 ? (
            <p className="text-sm text-slate-500">{tx('No sales yet this shift.')}</p>
          ) : (
            report.byMethod.map((m) => (
              <div key={m.method} className="pos-report-bar-row">
                <div className="pos-report-bar-label">{humanise(m.method)}</div>
                <div className="pos-report-bar-track">
                  <div className="pos-report-bar-fill" style={{ width: `${(Number(m.total) / maxMethod) * 100}%` }} />
                </div>
                <div className="pos-report-bar-value">{m.total == null ? hidden(null) : `${fmt(m.total)} (${m.count})`}</div>
              </div>
            ))
          )}
        </div>

        <div className="pos-report-card">
          <h3>{tx('By category')}</h3>
          {report.byCategory.length === 0 ? (
            <p className="text-sm text-slate-500">{tx('No sales yet this shift.')}</p>
          ) : (
            report.byCategory.map((c) => (
              <div key={c.categoryId ?? 'uncategorised'} className="pos-report-bar-row">
                <div className="pos-report-bar-label">{c.categoryName}</div>
                <div className="pos-report-bar-track">
                  <div className="pos-report-bar-fill" style={{ width: `${(Number(c.total) / maxCategory) * 100}%` }} />
                </div>
                <div className="pos-report-bar-value">{hidden(c.total)} ({c.count})</div>
              </div>
            ))
          )}
        </div>
      </div>

      {/* ADR-S106: the shift's drawers of other currencies, each in its own currency. Absent on a shift without one. */}
      {Array.isArray((report as any).currencies) && (report as any).currencies.length > 0 ? (
        <div className="pos-report-card" data-testid="report-currencies">
          <h3>{tx('Other currencies in the drawer')}</h3>
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead className="border-b border-slate-200 text-left text-slate-500">
                <tr>
                  <th className="py-1.5 pr-2">{tx('Currency')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Float')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Cash collected')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Change given')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Refunds')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Cash In')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Cash Out')}</th>
                  <th className="py-1.5 pr-2 text-right">{tx('Expected cash')}</th>
                  {kind === 'Z' ? <th className="py-1.5 pr-2 text-right">{tx('Counted')}</th> : null}
                  {kind === 'Z' ? <th className="py-1.5 pr-2 text-right">{tx('Difference')}</th> : null}
                </tr>
              </thead>
              <tbody>
                {((report as any).currencies as ReconCurrency[]).map((c) => {
                  const show = (v: string | number | null | undefined) => (v == null ? '—' : ccyAmount(v, '', c.decimals));
                  // Safe drops, banking and pay-outs are cash out; a signed adjustment goes to the side it moved,
                  // so that the row adds up: float + collected - change - refunds + in - out = expected.
                  const adjust = Number(c.adjustments ?? 0) || 0;
                  const cashIn = c.payInsTotal == null ? null : Number(c.payInsTotal) + Math.max(adjust, 0);
                  const cashOut = c.payOutsTotal == null ? null : Number(c.payOutsTotal) + Math.max(-adjust, 0);
                  return (
                    <tr key={c.currency} className="border-b border-slate-100" dir="ltr">
                      <td className="py-1.5 pr-2 font-bold">{c.currency}</td>
                      <td className="py-1.5 pr-2 text-right font-mono">{show(c.openingFloat)}</td>
                      <td className="py-1.5 pr-2 text-right font-mono">{show(c.cashCollected)}</td>
                      <td className="py-1.5 pr-2 text-right font-mono">{show(c.changeGiven)}</td>
                      <td className="py-1.5 pr-2 text-right font-mono">{show(c.cashRefunds)}</td>
                      <td className="py-1.5 pr-2 text-right font-mono">{show(cashIn)}</td>
                      <td className="py-1.5 pr-2 text-right font-mono">{show(cashOut)}</td>
                      <td className="py-1.5 pr-2 text-right font-mono font-bold">{show(c.closingExpected ?? c.expectedCash)}</td>
                      {kind === 'Z' ? <td className="py-1.5 pr-2 text-right font-mono">{show(c.closingCounted)}</td> : null}
                      {kind === 'Z' ? <td className="py-1.5 pr-2 text-right font-mono">{show(c.closingDifference)}</td> : null}
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </div>
      ) : null}

      <p className="text-sm text-slate-500">{tx('As of')} {dateTime(report.asOf)}</p>
    </div>
  );
};

/* ============== Hourly ============== */

const HourlyView: React.FC<{
  data: any; loading: boolean; range: Range;
  hFilter: string | undefined; setHFilter: (h: string | undefined) => void;
}> = ({ data, loading, range, hFilter, setHFilter }) => {
  const buckets: Array<{ hour: number; count: number; total: string }> = data?.buckets ?? [];
  const selectedHours = hFilter ? new Set(hFilter.split(',').map(Number)) : null;
  const visible = buckets.filter((b) => !selectedHours || selectedHours.has(b.hour));
  const max = Math.max(1, ...visible.map((b) => Number(b.total)));
  const peak = visible.reduce(
    (best, b) => (Number(b.total) > Number(best.total) ? b : best),
    visible[0] ?? { hour: 0, total: '0', count: 0 },
  );
  const total = sumMoney(visible, (b) => b.total);
  const count = visible.reduce((s, b) => s + b.count, 0);

  const toggleHour = (hour: number) => {
    const current = hFilter ? hFilter.split(',').map(Number) : [];
    const idx = current.indexOf(hour);
    if (idx >= 0) current.splice(idx, 1);
    else current.push(hour);
    setHFilter(current.length > 0 && current.length < 24 ? current.join(',') : undefined);
  };

  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Gross sales')} value={fmt(total)} sub={salesCount(count)} accent />
        <ReportCard
          title={tx('Peak hour')}
          value={peak && Number(peak.total) > 0 ? `${String(peak.hour).padStart(2, '0')}:00–${String(peak.hour + 1).padStart(2, '0')}:00` : '—'}
          sub={peak && Number(peak.total) > 0 ? `${fmt(peak.total)} · ${salesCount(peak.count)}` : tx('No sales in range')}
        />
        <ReportCard title={tx('Avg per active hour')} value={fmt(visible.filter((b) => b.count > 0).length ? total / visible.filter((b) => b.count > 0).length : 0)} />
      </div>

      <div className="flex flex-wrap gap-1 no-print">
        <Label className="w-full text-sm text-slate-500 mb-1">
          {tx('Filter by hour')} {hFilter ? <button className="underline" onClick={() => setHFilter(undefined)}>{tx('(show all)')}</button> : null}
        </Label>
        {Array.from({ length: 24 }, (_, h) => h).map((h) => {
          const on = !selectedHours || selectedHours.has(h);
          return (
            <button
              key={h}
              className={'pos-reports-tab ' + (on ? 'active' : '')}
              style={{ fontSize: 13, padding: '1px 6px' }}
              onClick={() => toggleHour(h)}
            >
              {String(h).padStart(2, '0')}:00
            </button>
          );
        })}
      </div>

      <ReportTable<{ hour: number; count: number; total: string }>
        title={heading(tx('Hourly sales'), range)}
        note={<><TrendingUp className="inline h-3.5 w-3.5 mr-1" />{tx('Gross sales incl. tax, bucketed by the hour the sale was rung up.')}</>}
        rows={visible}
        loading={loading}
        exportName={`sales-by-hour-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="hour"
        initialSortDir="asc"
        rowKey={(b) => String(b.hour)}
        columns={[
          {
            key: 'hour', header: tx('Hour'), sort: (b) => b.hour,
            cell: (b) => <span className="font-mono">{String(b.hour).padStart(2, '0')}:00</span>,
            text: (b) => `${String(b.hour).padStart(2, '0')}:00`,
            footer: () => tx('Total'),
          },
          {
            key: 'bar', header: '', cell: (b) => (
              <div className="pos-report-bar-track" style={{ minWidth: 120 }}>
                <div className="pos-report-bar-fill" style={{ width: `${(Number(b.total) / max) * 100}%` }} />
              </div>
            ),
          },
          {
            key: 'count', header: tx('Sales'), align: 'right', sort: (b) => b.count,
            cell: (b) => <span className="font-mono">{b.count}</span>, text: (b) => String(b.count),
            footer: (rows) => <span className="font-mono">{rows.reduce((s, b) => s + b.count, 0)}</span>,
          },
          {
            key: 'total', header: tx('Total'), align: 'right', sort: (b) => Number(b.total),
            cell: (b) => moneyBold(b.total), text: (b) => num(b.total), pdf: (b) => fmt(b.total),
            footer: totalOf((b: { total: string }) => b.total),
          },
          {
            key: 'share', header: tx('% of range'), align: 'right', sort: (b) => Number(b.total),
            cell: (b) => <span className="font-mono">{total > 0 ? `${((Number(b.total) / total) * 100).toFixed(1)}%` : '—'}</span>,
            text: (b) => (total > 0 ? `${((Number(b.total) / total) * 100).toFixed(1)}%` : '—'),
          },
        ]}
      />
    </div>
  );
};

/* ============== Top items ============== */

const TopItemsView: React.FC<{
  items: Array<{ productId: string; name: string; sku: string | null; quantity: number; total: string }>;
  loading: boolean; range: Range;
}> = ({ items, loading, range }) => {
  const total = sumMoney(items, (i) => i.total);
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Period total')} value={fmt(total)} sub={items.length === 1 ? tx('1 item') : tx('{{n}} items', { n: items.length })} accent />
      </div>
      <ReportTable<typeof items[number]>
        title={heading(tx('Top items'), range)}
        note={tx('Ranked by line total (incl. tax), without the goods brought back. Menu items and catalogue products are both counted.')}
        rows={items}
        loading={loading}
        exportName={`top-items-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="total"
        rowKey={(it) => it.productId || it.name}
        columns={[
          { key: 'name', header: tx('Item'), sort: (i) => i.name, cell: (i) => <span className="font-semibold">{i.name}</span>, text: (i) => i.name, footer: () => tx('Total') },
          { key: 'sku', header: 'SKU', sort: (i) => i.sku ?? '', cell: (i) => <span className="text-slate-500 font-mono text-sm">{i.sku ?? '—'}</span>, text: (i) => i.sku ?? '—' },
          {
            key: 'qty', header: tx('Qty'), align: 'right', sort: (i) => i.quantity,
            cell: (i) => <span className="font-mono">{i.quantity}</span>, text: (i) => String(i.quantity),
            footer: (rows) => <span className="font-mono">{rows.reduce((s, i) => s + Number(i.quantity), 0)}</span>,
          },
          {
            key: 'total', header: tx('Total'), align: 'right', sort: (i) => Number(i.total),
            cell: (i) => moneyBold(i.total), text: (i) => num(i.total), pdf: (i) => fmt(i.total),
            footer: totalOf((i: { total: string }) => i.total),
          },
          {
            key: 'share', header: tx('% of sales'), align: 'right', sort: (i) => Number(i.total),
            cell: (i) => <span className="font-mono">{total > 0 ? `${((Number(i.total) / total) * 100).toFixed(1)}%` : '—'}</span>,
            text: (i) => (total > 0 ? `${((Number(i.total) / total) * 100).toFixed(1)}%` : '—'),
          },
        ]}
      />
    </div>
  );
};

/* ============== Sales Report ============== */

export const SalesReportView: React.FC<{ rows: SalesReportRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  const navigate = useNavigate();
  const gross = sumMoney(rows, (r) => r.totalAmount);
  const refunded = sumMoney(rows, (r) => r.amountRefunded ?? 0);
  const net = sumMoney(rows, (r) => r.subtotal);

  const columns: Array<ReportColumn<SalesReportRow>> = [
    { key: 'order', header: tx('Order #'), sort: (r) => r.orderNumber, cell: (r) => <span className="font-mono text-sm">{r.orderNumber}</span>, text: (r) => r.orderNumber, footer: () => totalRows(rows.length) },
    { key: 'invoice', header: tx('Invoice #'), sort: (r) => r.invoiceNumber, cell: (r) => <span className="font-mono text-sm">{r.invoiceNumber}</span>, text: (r) => r.invoiceNumber },
    { key: 'date', header: tx('Sale Date'), sort: (r) => r.saleDate, cell: (r) => <span className="text-sm">{fmtDate(r.saleDate)}</span>, text: (r) => fmtDate(r.saleDate) },
    { key: 'time', header: tx('Time'), sort: (r) => r.saleDate, cell: (r) => <span className="text-sm">{fmtTime(r.saleDate)}</span>, text: (r) => fmtTime(r.saleDate) },
    { key: 'type', header: tx('Type'), sort: (r) => r.orderType ?? '', cell: (r) => <span className="text-sm">{humanise(r.orderType)}</span>, text: (r) => humanise(r.orderType) },
    { key: 'tender', header: tx('Tender'), sort: (r) => r.paymentMethod ?? '', cell: (r) => <span className="text-sm">{humanise(r.paymentMethod)}</span>, text: (r) => humanise(r.paymentMethod) },
    { key: 'subtotal', header: tx('Subtotal'), align: 'right', sort: (r) => Number(r.subtotal), cell: (r) => money(r.subtotal), text: (r) => num(r.subtotal), pdf: (r) => fmt(r.subtotal), footer: totalOf((r: SalesReportRow) => r.subtotal) },
    { key: 'discount', header: tx('Discount'), align: 'right', sort: (r) => Number(r.discount), cell: (r) => money(r.discount), text: (r) => num(r.discount), pdf: (r) => fmt(r.discount), footer: totalOf((r: SalesReportRow) => r.discount) },
    { key: 'tax', header: tx('Tax'), align: 'right', sort: (r) => Number(r.tax ?? 0), cell: (r) => money(r.tax ?? 0), text: (r) => num(r.tax ?? 0), pdf: (r) => fmt(r.tax ?? 0), footer: totalOf((r: SalesReportRow) => r.tax ?? 0) },
    { key: 'total', header: tx('Total'), align: 'right', sort: (r) => Number(r.totalAmount), cell: (r) => moneyBold(r.totalAmount), text: (r) => num(r.totalAmount), pdf: (r) => fmt(r.totalAmount), footer: totalOf((r: SalesReportRow) => r.totalAmount) },
    {
      // A fully-refunded sale still appears (it happened); this column is what
      // makes the gross figure reconcile against the bank on the same row.
      key: 'refunded', header: tx('Refunded'), align: 'right', sort: (r) => Number(r.amountRefunded ?? 0),
      cell: (r) => (Number(r.amountRefunded ?? 0) > 0 ? <span className="font-mono text-rose-600">{fmt(r.amountRefunded)}</span> : <span className="text-slate-400">—</span>),
      text: (r) => num(r.amountRefunded ?? 0), pdf: (r) => fmt(r.amountRefunded ?? 0),
      footer: totalOf((r: SalesReportRow) => r.amountRefunded ?? 0),
    },
    { key: 'waiter', header: tx('Waiter'), sort: (r) => r.waiterName ?? '', cell: (r) => <span className="text-sm">{r.waiterName ?? '—'}</span>, text: (r) => r.waiterName ?? '—' },
    {
      key: 'action', header: '', align: 'center',
      cell: (r) => (
        <Button variant="ghost" size="sm" className="h-8 w-8 p-0 no-print" onClick={() => navigate(`/invoices/${r.id}`)} title={tx('Open invoice')}>
          <Eye className="h-4 w-4" />
        </Button>
      ),
    },
  ];

  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Gross sales')} value={fmt(gross)} sub={`${tx('incl. tax')} · ${salesCount(rows.length)}`} accent />
        <ReportCard title={tx('Net revenue')} value={fmt(net)} sub={tx('before tax')} />
        <ReportCard title={tx('Refunded')} value={fmt(refunded)} sub={tx('{{amount}} after refunds', { amount: fmt(gross - refunded) })} />
        <ReportCard title={tx('Avg sale')} value={fmt(rows.length ? gross / rows.length : 0)} />
      </div>
      <ReportTable
        title={heading(tx('Sales Report'), range)}
        note={tx('One row per POS invoice. Refunded sales stay listed with the amount returned shown separately. Goods brought back without a receipt belong to no sale: they are in Daily Sales.')}
        rows={rows} loading={loading} columns={columns}
        exportName={`sales-report-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="date" initialSortDir="asc"
        rowKey={(r) => r.id}
      />
    </div>
  );
};

/* ============== Cashier Reports ============== */

const CashierReportView: React.FC<{ rows: CashierReportRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  const salesTotal = sumMoney(rows, (r) => r.salesAmount);
  const received = sumMoney(rows, (r) => r.received);
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Sales')} value={fmt(salesTotal)} sub={salesCount(rows.length)} accent />
        <ReportCard title={tx('Received')} value={fmt(received)} sub={received < salesTotal ? tx('{{amount}} outstanding', { amount: fmt(salesTotal - received) }) : tx('fully settled')} />
      </div>
      <ReportTable<CashierReportRow>
        title={heading(tx('Cashier Reports'), range)}
        note={tx('Per-sale detail for the cashier who rang it up. "Received" is the amount settled: a credit sale shows less than its total.')}
        rows={rows} loading={loading}
        exportName={`cashier-report-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="date"
        rowKey={(r, i) => `${r.invoiceNumber}-${i}`}
        columns={[
          { key: 'cashier', header: tx('Cashier'), sort: (r) => r.cashierName ?? '', cell: (r) => <span className="text-sm">{r.cashierName ?? '—'}</span>, text: (r) => r.cashierName ?? '—', footer: () => totalRows(rows.length) },
          { key: 'order', header: tx('Order'), sort: (r) => r.orderNumber, cell: (r) => <span className="font-mono text-sm">{r.orderNumber}</span>, text: (r) => r.orderNumber },
          { key: 'invoice', header: tx('Invoice'), sort: (r) => r.invoiceNumber, cell: (r) => <span className="font-mono text-sm">{r.invoiceNumber}</span>, text: (r) => r.invoiceNumber },
          { key: 'date', header: tx('Date'), sort: (r) => r.saleDate ?? '', cell: (r) => <span className="text-sm">{fmtDate(r.saleDate)}</span>, text: (r) => fmtDate(r.saleDate) },
          { key: 'time', header: tx('Time'), sort: (r) => r.saleDate ?? '', cell: (r) => <span className="text-sm">{r.saleDate ? fmtTime(r.saleDate) : (r.time ?? '—')}</span>, text: (r) => (r.saleDate ? fmtTime(r.saleDate) : (r.time ?? '—')) },
          { key: 'type', header: tx('Type'), sort: (r) => r.orderType ?? '', cell: (r) => <span className="text-sm">{humanise(r.orderType)}</span>, text: (r) => humanise(r.orderType) },
          { key: 'method', header: tx('Payment Method'), sort: (r) => r.paymentMethod ?? '', cell: (r) => <span className="text-sm">{humanise(r.paymentMethod)}</span>, text: (r) => humanise(r.paymentMethod) },
          { key: 'sales', header: tx('Sales Amount'), align: 'right', sort: (r) => Number(r.salesAmount), cell: (r) => money(r.salesAmount), text: (r) => num(r.salesAmount), pdf: (r) => fmt(r.salesAmount), footer: totalOf((r: CashierReportRow) => r.salesAmount) },
          { key: 'received', header: tx('Received'), align: 'right', sort: (r) => Number(r.received), cell: (r) => moneyBold(r.received), text: (r) => num(r.received), pdf: (r) => fmt(r.received), footer: totalOf((r: CashierReportRow) => r.received) },
          {
            key: 'refunded', header: tx('Refunded'), align: 'right', sort: (r) => Number(r.amountRefunded ?? 0),
            cell: (r) => (Number(r.amountRefunded ?? 0) > 0 ? <span className="font-mono text-rose-600">{fmt(r.amountRefunded)}</span> : <span className="text-slate-400">—</span>),
            text: (r) => num(r.amountRefunded ?? 0), pdf: (r) => fmt(r.amountRefunded ?? 0),
            footer: totalOf((r: CashierReportRow) => r.amountRefunded ?? 0),
          },
        ]}
      />
    </div>
  );
};

/* ============== Cashier Shift Summary ============== */

const CashierShiftSummaryView: React.FC<{ rows: CashierShiftSummaryRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  const variance = sumMoney(rows, (r) => r.difference ?? 0);
  const counted = rows.filter((r) => r.actualCash != null);
  const short = rows.filter((r) => Number(r.difference ?? 0) < 0).length;
  const over = rows.filter((r) => Number(r.difference ?? 0) > 0).length;

  const diffCell = (v: string | null | undefined) => {
    if (v == null) return <span className="text-slate-400">—</span>;
    const n = Number(v);
    return <span className={'font-mono ' + (n < 0 ? 'text-rose-600' : n > 0 ? 'text-emerald-600' : '')}>{fmt(v)}</span>;
  };

  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Shifts')} value={String(rows.length)} sub={tx('{{counted}} counted · {{open}} still open', { counted: counted.length, open: rows.length - counted.length })} />
        <ReportCard title={tx('Total sales')} value={fmt(sumMoney(rows, (r) => r.totalSales ?? 0))} sub={tx('all tenders')} accent />
        <ReportCard title={tx('Cash into drawer')} value={fmt(sumMoney(rows, (r) => r.cashSales ?? r.sales))} sub={tx('cash tenders only')} />
        <ReportCard title={tx('Cash variance')} value={fmt(variance)} sub={tx('{{short}} short · {{over}} over', { short, over })} />
      </div>
      <ReportTable<CashierShiftSummaryRow>
        title={heading(tx('Cashier Shift Summary'), range)}
        note={tx('"Cash sales" is what went into the drawer; "Total sales" is every tender of the shift. The variance compares the counted cash with the expected drawer balance.')}
        rows={rows} loading={loading}
        exportName={`cashier-shift-summary-${suffix(range)}`}
        emptyMessage={tx('No shifts in this date range.')}
        initialSortKey="opened"
        rowKey={(r, i) => r.sessionId ?? String(i)}
        columns={[
          // The till only: when it opened and closed has columns of its own (the server's label has the date the American way)
          { key: 'shift', header: tx('Till'), sort: (r) => r.registerName ?? r.shift, cell: (r) => <span className="text-sm">{r.registerName ?? r.shift}</span>, text: (r) => r.registerName ?? r.shift, footer: () => totalRows(rows.length) },
          { key: 'opened', header: tx('Opened'), sort: (r) => r.openedAt ?? '', cell: (r) => <span className="text-sm">{r.openedAt ? `${fmtDate(r.openedAt)} ${fmtTime(r.openedAt)}` : '—'}</span>, text: (r) => (r.openedAt ? `${fmtDate(r.openedAt)} ${fmtTime(r.openedAt)}` : '—') },
          { key: 'closed', header: tx('Closed'), sort: (r) => r.closedAt ?? '', cell: (r) => <span className="text-sm">{r.closedAt ? `${fmtDate(r.closedAt)} ${fmtTime(r.closedAt)}` : <span className="text-amber-600">{tx('open')}</span>}</span>, text: (r) => (r.closedAt ? `${fmtDate(r.closedAt)} ${fmtTime(r.closedAt)}` : tx('open')) },
          { key: 'cashier', header: tx('Cashier'), sort: (r) => r.cashierName ?? '', cell: (r) => <span className="text-sm">{r.cashierName ?? '—'}</span>, text: (r) => r.cashierName ?? '—' },
          { key: 'opening', header: tx('Opening Cash'), align: 'right', sort: (r) => Number(r.openingCash), cell: (r) => money(r.openingCash), text: (r) => num(r.openingCash), pdf: (r) => fmt(r.openingCash), footer: totalOf((r: CashierShiftSummaryRow) => r.openingCash) },
          { key: 'cashSales', header: tx('Cash Sales'), align: 'right', sort: (r) => Number(r.cashSales ?? r.sales), cell: (r) => money(r.cashSales ?? r.sales), text: (r) => num(r.cashSales ?? r.sales), pdf: (r) => fmt(r.cashSales ?? r.sales), footer: totalOf((r: CashierShiftSummaryRow) => r.cashSales ?? r.sales) },
          { key: 'totalSales', header: tx('Total Sales'), align: 'right', sort: (r) => Number(r.totalSales ?? 0), cell: (r) => moneyBold(r.totalSales ?? 0), text: (r) => num(r.totalSales ?? 0), pdf: (r) => fmt(r.totalSales ?? 0), footer: totalOf((r: CashierShiftSummaryRow) => r.totalSales ?? 0) },
          { key: 'expected', header: tx('Expected Cash'), align: 'right', sort: (r) => Number(r.expectedCash), cell: (r) => money(r.expectedCash), text: (r) => num(r.expectedCash), pdf: (r) => fmt(r.expectedCash), footer: totalOf((r: CashierShiftSummaryRow) => r.expectedCash) },
          {
            key: 'actual', header: tx('Actual Cash'), align: 'right', sort: (r) => (r.actualCash == null ? null : Number(r.actualCash)),
            cell: (r) => (r.actualCash == null ? <span className="text-slate-400">{tx('not counted')}</span> : money(r.actualCash)),
            text: (r) => (r.actualCash == null ? '—' : num(r.actualCash)), pdf: (r) => (r.actualCash == null ? '—' : fmt(r.actualCash)),
            // Only counted shifts contribute — summing an uncounted shift as 0
            // made the total read like a huge shortage.
            footer: totalOf((r: CashierShiftSummaryRow) => r.actualCash ?? 0),
          },
          {
            key: 'difference', header: tx('Difference'), align: 'right', sort: (r) => (r.difference == null ? null : Number(r.difference)),
            cell: (r) => diffCell(r.difference), text: (r) => (r.difference == null ? '—' : num(r.difference)), pdf: (r) => (r.difference == null ? '—' : fmt(r.difference)),
            footer: () => diffCell(String(variance)),
          },
        ]}
      />
    </div>
  );
};

/* ============== Sales below cost ============== */

/** What an offline till's sale came without, in words; the server's own words for anything newer. */
const belowCostProblem = (problem?: string | null) => ({
  'no manager approval': tx('Sold offline without approval'),
  'manager approval not verified': tx('Sold offline, approval could not be checked'),
  'no reason': tx('Sold offline without a reason'),
}[problem ?? ''] ?? problem ?? tx('Not approved'));

const BelowCostView: React.FC<{ rows: BelowCostRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  // What an item costs is not for everybody who may see the sales: without that right the columns are not there.
  const costs = rows.some((r) => r.cost != null);
  const open = rows.filter((r) => !r.approved).length;
  const sales = new Set(rows.map((r) => r.invoiceId)).size;
  const columns: Array<ReportColumn<BelowCostRow>> = [
    { key: 'date', header: tx('Date'), sort: (r) => r.saleDate ?? '', cell: (r) => <span className="whitespace-nowrap text-sm">{fmtDateTime(r.saleDate)}</span>, text: (r) => fmtDateTime(r.saleDate), footer: () => totalRows(rows.length) },
    { key: 'sale', header: tx('Sale'), sort: (r) => r.invoiceNumber, cell: (r) => <span className="font-mono text-sm">{r.invoiceNumber}</span>, text: (r) => r.invoiceNumber },
    { key: 'till', header: tx('Till'), sort: (r) => r.registerName ?? '', cell: (r) => <span className="text-sm">{r.registerName ?? '—'}</span>, text: (r) => r.registerName ?? '—' },
    { key: 'cashier', header: tx('Cashier'), sort: (r) => r.cashierName ?? '', cell: (r) => <span className="text-sm">{r.cashierName ?? '—'}</span>, text: (r) => r.cashierName ?? '—' },
    { key: 'item', header: tx('Item'), sort: (r) => r.description ?? '', cell: (r) => <span className="text-sm">{r.description ?? '—'}</span>, text: (r) => r.description ?? '—' },
    { key: 'qty', header: tx('Qty'), align: 'right', sort: (r) => Number(r.quantity), cell: (r) => <span className="font-mono">{qty(r.quantity)}</span>, text: (r) => qty(r.quantity) },
    { key: 'net', header: tx('Sold for (before tax)'), align: 'right', sort: (r) => Number(r.net), cell: (r) => money(r.net), text: (r) => num(r.net), pdf: (r) => fmt(r.net), footer: totalOf((r: BelowCostRow) => r.net) },
    ...(costs ? [
      { key: 'cost', header: tx('Cost'), align: 'right', sort: (r) => Number(r.cost ?? 0), cell: (r) => money(r.cost), text: (r) => num(r.cost), pdf: (r) => fmt(r.cost), footer: totalOf((r: BelowCostRow) => r.cost) },
      { key: 'loss', header: tx('Loss'), align: 'right', sort: (r) => Number(r.loss ?? 0), cell: (r) => <span className="font-mono font-bold text-rose-600">{fmt(r.loss)}</span>, text: (r) => num(r.loss), pdf: (r) => fmt(r.loss), footer: totalOf((r: BelowCostRow) => r.loss) },
    ] satisfies Array<ReportColumn<BelowCostRow>> : []),
    { key: 'reason', header: tx('Reason'), sort: (r) => r.reason ?? '', cell: (r) => <span className="text-sm">{r.reason ?? '—'}</span>, text: (r) => r.reason ?? '—' },
    {
      key: 'approved', header: tx('Approved by'), sort: (r) => (r.approved ? r.approvedByName ?? '' : ''),
      cell: (r) => (r.approved ? <span className="text-sm">{r.approvedByName ?? '—'}</span>
        : <span className="text-sm font-semibold text-rose-600">{belowCostProblem(r.problem)}</span>),
      text: (r) => (r.approved ? r.approvedByName ?? '—' : belowCostProblem(r.problem)),
    },
  ];
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Items sold below cost')} value={String(rows.length)} sub={salesCount(sales)} />
        {costs ? <ReportCard title={tx('Loss')} value={fmt(sumMoney(rows, (r) => r.loss))} sub={tx('cost less what the items brought in, before tax')} /> : null}
        <ReportCard title={tx('Without approval')} value={String(open)} sub={open ? tx('Sold while the till was offline: check these') : tx('Every one approved by a manager')} />
      </div>
      <ReportTable<BelowCostRow>
        title={heading(tx('Sales Below Cost'), range)}
        note={tx('One row for each item sold for less than it cost at that moment. A sale refunded later stays in the list.')}
        rows={rows} loading={loading}
        exportName={`sales-below-cost-${suffix(range)}`}
        emptyMessage={tx('Nothing was sold below cost in these days.')}
        initialSortKey="date"
        rowKey={(r, i) => `${r.invoiceId}-${i}`}
        columns={columns}
      />
    </div>
  );
};

/* ============== Shift handovers ============== */

const HandoversView: React.FC<{ rows: ShiftHandoverRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  /** Any of its drawers held less (-1) or more (1) than it should. */
  const off = (r: ShiftHandoverRow, sign: 1 | -1) => [r, ...(r.currencies ?? [])].some((d) => Number(d.difference ?? 0) * sign > 0);
  const short = rows.filter((r) => off(r, -1)).length;
  const over = rows.filter((r) => off(r, 1)).length;
  const person = (key: string, header: string, pick: (r: ShiftHandoverRow) => string | null): ReportColumn<ShiftHandoverRow> => ({
    key, header, sort: (r) => pick(r) ?? '', cell: (r) => <span className="text-sm">{pick(r) ?? '—'}</span>, text: (r) => pick(r) ?? '—',
  });
  const cash = (key: string, header: string, pick: (r: ShiftHandoverRow) => string | null): ReportColumn<ShiftHandoverRow> => ({
    key, header, align: 'right', sort: (r) => Number(pick(r) ?? 0), cell: (r) => (pick(r) == null ? '—' : money(pick(r))),
    text: (r) => (pick(r) == null ? '—' : num(pick(r))), pdf: (r) => (pick(r) == null ? '—' : fmt(pick(r))),
  });
  /** The drawers of other currencies, each in its own: what was counted and handed over, and by how much it was off. */
  const others = (r: ShiftHandoverRow) => (r.currencies ?? []).filter((c) => c.counted != null).map((c) => {
    const by = Number(c.difference ?? 0);
    return { currency: c.currency, counted: ccyAmount(Number(c.counted), c.currency), by, byText: by ? `${by > 0 ? '+' : ''}${ccyAmount(by, '')}` : '' };
  });
  const colour = (by: number) => (by < 0 ? 'text-rose-600' : by > 0 ? 'text-emerald-600' : '');
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Handovers')} value={String(rows.length)} />
        <ReportCard title={tx('Cash variance')} value={fmt(sumMoney(rows, (r) => r.difference))} sub={tx('{{short}} short · {{over}} over', { short, over })} />
      </div>
      <ReportTable<ShiftHandoverRow>
        title={heading(tx('Shift Handovers'), range)}
        note={tx('Who gave the till to whom, who approved it, and the cash counted at that moment. The counted cash is what the next cashier starts with.')}
        rows={rows} loading={loading}
        exportName={`shift-handovers-${suffix(range)}`}
        emptyMessage={tx('No shift was handed over in these days.')}
        initialSortKey="at"
        rowKey={(r) => r.incomingSessionId}
        columns={[
          { key: 'at', header: tx('Handed over'), sort: (r) => r.handedOverAt, cell: (r) => <span className="whitespace-nowrap text-sm">{fmtDateTime(r.handedOverAt)}</span>, text: (r) => fmtDateTime(r.handedOverAt) },
          person('till', tx('Till'), (r) => r.registerName),
          person('outgoing', tx('Outgoing cashier'), (r) => r.outgoingCashierName),
          person('incoming', tx('Incoming cashier'), (r) => r.incomingCashierName),
          person('approvedBy', tx('Approved by'), (r) => r.approvedByName),
          cash('opening', tx('Opening Cash'), (r) => r.openingFloat),
          cash('expected', tx('Expected Cash'), (r) => r.expected),
          { ...cash('counted', tx('Cash handed over'), (r) => r.counted), cell: (r) => moneyBold(r.counted) },
          {
            ...cash('difference', tx('Difference'), (r) => r.difference),
            cell: (r) => <span className={'font-mono ' + colour(Number(r.difference))}>{fmt(r.difference)}</span>,
          },
          ...(rows.some((r) => others(r).length > 0) ? [{
            key: 'others', header: tx('Other currencies'), align: 'right' as const,
            cell: (r: ShiftHandoverRow) => others(r).map((o) => (
              <div key={o.currency} className="whitespace-nowrap font-mono" dir="ltr">
                {o.counted}{o.byText ? <span className={colour(o.by)}> ({o.byText})</span> : null}
              </div>
            )),
            text: (r: ShiftHandoverRow) => others(r).map((o) => (o.byText ? `${o.counted} (${o.byText})` : o.counted)).join(', '),
          }] : []),
          person('why', tx('Reason'), (r) => r.varianceReason),
          { key: 'slip', header: '', cell: (r) => (r.outgoingSessionId ? (
            <Button size="sm" variant="outline" className="no-print px-2" title={tx('Print slip')} aria-label={tx('Print slip')}
              onClick={() => void printHandoverSlip({ ...r, outgoingSessionId: r.outgoingSessionId! })}>
              <Printer className="h-4 w-4" />
            </Button>
          ) : null) },
        ]}
      />
    </div>
  );
};

/* ============== Money in other currencies ============== */

/** Why a drawer's day does not match the books, in words; the code itself for anything newer. */
const takingsProblem = (code: string) => ({
  movements_differ: tx('The till and the books differ'),
  entry_without_till: tx('Booked outside the till'),
  below_zero: tx('Less than nothing in the drawer'),
}[code] ?? code);

const CurrencyTakingsView: React.FC<{ report?: CurrencyTakingsReport; loading: boolean; range: Range; registerId?: string }> = ({ report, loading, range, registerId }) => {
  const check = useCurrencyCheck(registerId);
  const rows = report?.rows ?? [];
  const oldRates = report?.oldRates ?? [];
  const drawers = report?.drawers ?? [];
  const hiddenText = tx('Hidden until the count');
  const plain = (r: { decimals: number }, v: string | null) => (v == null ? hiddenText : ccyAmount(v, '', r.decimals));
  /** An amount in the row's own currency; with `value`, what it is worth on the books below it. */
  const amount = (key: string, header: string, pick: (r: CurrencyTakingsRow) => string | null, value?: (r: CurrencyTakingsRow) => string | null): ReportColumn<CurrencyTakingsRow> => ({
    key, header, align: 'right', sort: (r) => (pick(r) == null ? null : Number(pick(r))),
    cell: (r) => (pick(r) == null ? <span className="text-xs text-slate-400">{hiddenText}</span> : (
      <>
        <span className={'font-mono ' + (Number(pick(r)) === 0 ? 'text-slate-300' : value ? 'font-bold' : '')}>{plain(r, pick(r))}</span>
        {value && Number(pick(r)) !== 0 ? <div className="whitespace-nowrap font-mono text-xs text-slate-500">{fmt(value(r))}</div> : null}
      </>
    )),
    text: (r) => pick(r) ?? '', pdf: (r) => plain(r, pick(r)),
  });
  /** The same as a figure on its own, for the exports: a file has no second line in a cell. */
  const worth = (key: string, header: string, pick: (r: CurrencyTakingsRow) => string | null): ReportColumn<CurrencyTakingsRow> => ({
    key, header, className: 'hidden', cell: () => null, text: (r) => (pick(r) == null ? '' : num(pick(r))), pdf: (r) => (pick(r) == null ? hiddenText : fmt(pick(r))),
  });
  /** A kind of movement that never happened in these days has no column: the table has to fit a screen. */
  const some = (pick: (r: CurrencyTakingsRow) => string | null) => rows.some((r) => pick(r) == null || Number(pick(r)) !== 0);
  const problems = (r: CurrencyTakingsRow) => r.problems.map((p) => (p === 'entry_without_till' && Number(r.other) !== 0
    ? `${takingsProblem(p)}: ${plain(r, r.other)}` : takingsProblem(p))).join(', ');
  const columns: Array<ReportColumn<CurrencyTakingsRow>> = [
    { key: 'date', header: tx('Day'), sort: (r) => r.date, cell: (r) => <span className="whitespace-nowrap font-semibold">{r.date}</span>, text: (r) => r.date, footer: () => totalRows(rows.length) },
    { key: 'till', header: tx('Till'), sort: (r) => r.registerName ?? '', cell: (r) => <span className="text-sm">{r.registerName ?? '—'}</span>, text: (r) => r.registerName ?? '—' },
    { key: 'currency', header: tx('Currency'), sort: (r) => r.currency, cell: (r) => <span className="font-semibold">{r.currency}</span>, text: (r) => r.currency },
    amount('opening', tx('At the start'), (r) => r.opening),
    {
      ...amount('taken', tx('Taken'), (r) => r.taken, (r) => r.takenValue),
      // A total that leaves out what is hidden would read as if nothing was taken.
      footer: rows.some((r) => r.takenValue == null) ? () => <span className="text-xs text-slate-400">{hiddenText}</span>
        : totalOf((r: CurrencyTakingsRow) => r.takenValue),
    },
    worth('takenValue', tx('Taken, in {{ccy}}', { ccy: report?.baseCurrency ?? '' }), (r) => r.takenValue),
    amount('changeGiven', tx('Given as change'), (r) => r.changeGiven),
    ...(some((r) => r.refunded) ? [amount('refunded', tx('Refunded'), (r) => r.refunded)] : []),
    ...(some((r) => r.cashIn) ? [amount('cashIn', tx('Cash In'), (r) => r.cashIn)] : []),
    ...(some((r) => r.cashOut) ? [amount('cashOut', tx('Cash Out'), (r) => r.cashOut)] : []),
    ...(some((r) => r.banked) ? [amount('banked', tx('Banked'), (r) => r.banked)] : []),
    ...(some((r) => r.countDifference) ? [amount('countDifference', tx('Count difference'), (r) => r.countDifference)] : []),
    amount('closing', tx('At the end'), (r) => r.closing, (r) => r.closingValue),
    worth('closingValue', tx('At the end, in {{ccy}}', { ccy: report?.baseCurrency ?? '' }), (r) => r.closingValue),
    // Money that never was in the drawer.
    ...(some((r) => r.otherwise)
      ? [amount('otherwise', tx('By mobile money or bank'), (r) => r.otherwise, (r) => r.otherwiseValue),
        worth('otherwiseValue', tx('By mobile money or bank, in {{ccy}}', { ccy: report?.baseCurrency ?? '' }), (r) => r.otherwiseValue)] : []),
    {
      key: 'books', header: tx('Books'), sort: (r) => (r.matches ? 1 : 0),
      cell: (r) => (r.matches ? <span className="whitespace-nowrap text-sm text-emerald-700">{tx('Matches')}</span>
        : <span className="text-sm font-semibold text-rose-600">{problems(r)}</span>),
      text: (r) => (r.matches ? tx('Matches') : problems(r)),
    },
  ];
  /** What the drawers hold now, per currency over the tills. */
  const held = [...new Set(drawers.map((d) => d.currency))].map((ccy) => {
    const mine = drawers.filter((d) => d.currency === ccy);
    const secret = mine.some((d) => d.holds == null);
    return {
      ccy, secret, sum: ccyAmount(sumMoney(mine, (d) => d.holds), ccy, mine[0].decimals), value: sumMoney(mine, (d) => d.value),
      tills: mine.length > 1 ? mine : [],
    };
  });
  const wrong = check.data?.issues ?? [];
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        {held.map((h) => (
          <ReportCard key={h.ccy} title={tx('{{ccy}} in the drawers now', { ccy: h.ccy })} value={h.secret ? hiddenText : h.sum}
            sub={<>
              {h.secret ? null : <div>{tx('{{amount}} on the books', { amount: fmt(h.value) })}</div>}
              {h.tills.map((d) => <div key={d.registerId}><bdi>{d.registerName ?? '—'}</bdi>: <bdi>{plain(d, d.holds)}</bdi></div>)}
            </>} />
        ))}
        <ReportCard title={tx('Matches the books')} accent={check.data?.ok === true}
          value={!check.data ? (check.isError ? '—' : tx('Checking…')) : check.data.ok ? tx('Yes') : tx('No')}
          sub={!check.data ? undefined : check.data.ok ? tx('every drawer, shift, payment and refund in another currency')
            : tx('Differences: {{n}}. See the list below.', { n: wrong.length })} />
      </div>
      {wrong.length > 0 ? (
        <div className="rounded-lg border border-rose-200 bg-rose-50 p-3 text-sm text-rose-700" data-testid="currency-issues">
          <p className="font-semibold">{tx('The money in other currencies does not match the books. Show this to the accountant.')}</p>
          <ul className="mt-1 list-disc ps-5">
            {wrong.slice(0, 20).map((w, i) => <li key={i} dir="ltr">{w}</li>)}
          </ul>
        </div>
      ) : null}
      <ReportTable<CurrencyTakingsRow>
        title={heading(tx('Other Currencies'), range)}
        note={tx('One row for each day, till and currency, in that currency. Below it in small what it is worth on the books. "At the end" is what the drawer held when the day was over.')}
        rows={rows} loading={loading}
        exportName={`other-currencies-${suffix(range)}`}
        emptyMessage={tx('No till took or gave money in another currency in these days.')}
        rowKey={(r) => `${r.date}-${r.registerId ?? ''}-${r.currency}`}
        columns={columns}
      />
      {oldRates.length > 0 ? (
        <ReportTable<OldRateSale>
          title={tx('Sold without a connection at another rate')}
          note={tx('The till did not know yet that the rate had changed. Nothing has to be corrected: the difference becomes an exchange gain or loss when the money is banked or revalued.')}
          rows={oldRates}
          exportName={`other-currencies-old-rates-${suffix(range)}`}
          initialSortKey="paidAt"
          rowKey={(r) => r.paymentId}
          columns={[
            { key: 'paidAt', header: tx('Date'), sort: (r) => r.paidAt, cell: (r) => <span className="whitespace-nowrap text-sm">{fmtDateTime(r.paidAt)}</span>, text: (r) => fmtDateTime(r.paidAt) },
            { key: 'sale', header: tx('Sale'), sort: (r) => r.invoiceNumber ?? '', cell: (r) => <span className="font-mono text-sm">{r.invoiceNumber ?? '—'}</span>, text: (r) => r.invoiceNumber ?? '—' },
            { key: 'till', header: tx('Till'), sort: (r) => r.registerName ?? '', cell: (r) => <span className="text-sm">{r.registerName ?? '—'}</span>, text: (r) => r.registerName ?? '—' },
            { key: 'amount', header: tx('Amount'), align: 'right', sort: (r) => Number(r.amount), cell: (r) => <span className="whitespace-nowrap font-mono">{ccyAmount(r.amount, r.currency, r.decimals)}</span>, text: (r) => ccyAmount(r.amount, r.currency, r.decimals) },
            { key: 'rate', header: tx('Rate used'), align: 'right', sort: (r) => Number(r.rate), cell: (r) => <span className="font-mono">{rateText(r.rate)}</span>, text: (r) => rateText(r.rate) },
            { key: 'rateInForce', header: tx('Rate in force'), align: 'right', sort: (r) => (r.rateInForce == null ? null : Number(r.rateInForce)), cell: (r) => <span className="font-mono">{r.rateInForce == null ? '—' : rateText(r.rateInForce)}</span>, text: (r) => (r.rateInForce == null ? '—' : rateText(r.rateInForce)) },
            { key: 'difference', header: tx('Difference'), align: 'right', sort: (r) => Number(r.difference ?? 0), cell: (r) => (r.difference == null ? '—' : money(r.difference)), text: (r) => (r.difference == null ? '—' : num(r.difference)), pdf: (r) => (r.difference == null ? '—' : fmt(r.difference)), footer: totalOf((r: OldRateSale) => r.difference) },
          ]}
        />
      ) : null}
    </div>
  );
};

/* ============== Waiter Report ============== */

const WaiterReportView: React.FC<{ rows: WaiterReportRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  const shop = useContext(ShopReports);
  return (
    <div className="space-y-4">
      <ReportTable<WaiterReportRow>
        title={heading(shop ? tx('Sold Lines by Cashier') : tx('Waiter Report'), range)}
        note={`${shop
          ? tx('One row per sold line, with the cashier of the sale. Totals include tax and any line discount.')
          : tx('One row per sold line, attributed to the waiter on the invoice. Totals include tax and any line discount.')} ${broughtBack()}`}
        rows={rows} loading={loading}
        exportName={`waiter-report-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="date"
        rowKey={(r, i) => `${r.orderNumber}-${r.item}-${i}`}
        columns={[
          { key: 'waiter', header: tx('Waiter'), sort: (r) => r.waiterName ?? '', cell: (r) => <span className="text-sm">{r.waiterName ?? '—'}</span>, text: (r) => r.waiterName ?? '—', footer: () => totalRows(rows.length) },
          { key: 'order', header: tx('Order #'), sort: (r) => r.orderNumber, cell: (r) => <span className="font-mono text-sm">{r.orderNumber}</span>, text: (r) => r.orderNumber },
          { key: 'table', header: tx('Table'), sort: (r) => r.tableName ?? '', cell: (r) => <span className="text-sm">{r.tableName ?? '—'}</span>, text: (r) => r.tableName ?? '—' },
          { key: 'item', header: tx('Item'), sort: (r) => r.item, cell: (r) => <span className="font-semibold">{r.item}</span>, text: (r) => r.item },
          {
            key: 'qty', header: tx('Qty'), align: 'right', sort: (r) => Number(r.quantity),
            cell: (r) => <span className="font-mono">{qty(r.quantity)}</span>, text: (r) => num(r.quantity),
            footer: (rs) => <span className="font-mono">{qty(sumMoney(rs, (r) => r.quantity))}</span>,
          },
          { key: 'unit', header: tx('Unit Price'), align: 'right', sort: (r) => Number(r.unitPrice), cell: (r) => money(r.unitPrice), text: (r) => num(r.unitPrice), pdf: (r) => fmt(r.unitPrice) },
          { key: 'disc', header: tx('Discount %'), align: 'right', sort: (r) => Number(r.discountPercent), cell: (r) => <span className="font-mono">{Number(r.discountPercent).toFixed(2)}%</span>, text: (r) => `${Number(r.discountPercent).toFixed(2)}%` },
          { key: 'total', header: tx('Total'), align: 'right', sort: (r) => Number(r.total), cell: (r) => moneyBold(r.total), text: (r) => num(r.total), pdf: (r) => fmt(r.total), footer: totalOf((r: WaiterReportRow) => r.total) },
          { key: 'date', header: tx('Date'), sort: (r) => r.date, cell: (r) => <span className="text-sm">{fmtDate(r.date)}</span>, text: (r) => fmtDate(r.date) },
          { key: 'time', header: tx('Time'), sort: (r) => r.date, cell: (r) => <span className="text-sm">{fmtTime(r.date)}</span>, text: (r) => fmtTime(r.date) },
        ]}
      />
    </div>
  );
};

/* ============== Item Sales (grouped by item) ============== */

const ItemSalesView: React.FC<{
  report: ItemSalesReport | undefined; loading: boolean; range: Range;
}> = ({ report, loading, range }) => {
  const rows = report?.rows ?? [];
  const totalAmt = sumMoney(rows, (r) => r.totalAmount);

  return (
    <div className="space-y-4">
      <ReportTable<ItemSalesReport['rows'][number]>
        title={heading(tx('Item Sales'), range)}
        note={`${tx('One row per item across the whole range. The unit price is the average actually charged (total ÷ quantity).')} ${broughtBack()}`}
        rows={rows} loading={loading}
        exportName={`item-sales-${suffix(range)}`}
        emptyMessage={tx('No items sold for these filters.')}
        initialSortKey="total"
        rowKey={(r) => r.itemKey}
        columns={[
          {
            key: 'item', header: tx('Item'), sort: (r) => r.item,
            cell: (r) => (
              <div>
                <span className="font-semibold">{r.item}</span>
                {/* Two catalogue items can share a name — the category is what
                    keeps those rows tellable apart. */}
                <span className="block text-xs font-normal text-slate-500">{r.categoryName}</span>
              </div>
            ),
            text: (r) => r.item,
            footer: () => totalRows(rows.length),
          },
          { key: 'category', header: tx('Category'), sort: (r) => r.categoryName, cell: (r) => <span className="text-sm text-slate-500">{r.categoryName}</span>, text: (r) => r.categoryName },
          {
            key: 'qty', header: tx('Qty Sold'), align: 'right', sort: (r) => Number(r.quantity),
            cell: (r) => <span className="font-mono">{qty(r.quantity)}</span>, text: (r) => num(r.quantity),
            footer: (rs) => <span className="font-mono">{qty(sumMoney(rs, (r) => r.quantity))}</span>,
          },
          { key: 'unit', header: tx('Unit Price'), align: 'right', sort: (r) => Number(r.unitPrice), cell: (r) => money(r.unitPrice), text: (r) => num(r.unitPrice), pdf: (r) => fmt(r.unitPrice), footer: () => <span className="text-slate-400">—</span> },
          { key: 'total', header: tx('Total Price'), align: 'right', sort: (r) => Number(r.totalAmount), cell: (r) => moneyBold(r.totalAmount), text: (r) => num(r.totalAmount), pdf: (r) => fmt(r.totalAmount), footer: totalOf((r: { totalAmount: string }) => r.totalAmount) },
          {
            key: 'share', header: tx('% of sales'), align: 'right', sort: (r) => Number(r.totalAmount),
            cell: (r) => <span className="font-mono">{totalAmt > 0 ? `${((Number(r.totalAmount) / totalAmt) * 100).toFixed(1)}%` : '—'}</span>,
            text: (r) => (totalAmt > 0 ? `${((Number(r.totalAmount) / totalAmt) * 100).toFixed(1)}%` : '—'),
          },
        ]}
      />
    </div>
  );
};

/* ============== Items by Group ============== */

const ItemsByGroupView: React.FC<{ rows: ItemsByGroupRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  const grandTotal = sumMoney(rows, (r) => r.totalAmount);
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Group revenue')} value={fmt(grandTotal)} sub={rows.length === 1 ? tx('1 group') : tx('{{n}} groups', { n: rows.length })} accent />
      </div>
      <ReportTable<ItemsByGroupRow>
        title={heading(tx('Items by Group'), range)}
        note={`${tx('Sold lines added up by the category of the item. An item without a category counts as "Uncategorised".')} ${broughtBack()}`}
        rows={rows} loading={loading}
        exportName={`items-by-group-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="total"
        rowKey={(r, i) => r.groupId ?? `uncat-${i}`}
        columns={[
          { key: 'group', header: tx('Item Group'), sort: (r) => r.groupName, cell: (r) => <span className="font-semibold">{r.groupName}</span>, text: (r) => r.groupName, footer: () => tx('Total') },
          {
            key: 'lines', header: tx('Lines'), align: 'right', sort: (r) => r.itemCount,
            cell: (r) => <span className="font-mono">{r.itemCount}</span>, text: (r) => String(r.itemCount),
            footer: (rs) => <span className="font-mono">{rs.reduce((s, r) => s + r.itemCount, 0)}</span>,
          },
          {
            key: 'qty', header: tx('Total Quantity'), align: 'right', sort: (r) => Number(r.totalQuantity),
            cell: (r) => <span className="font-mono">{qty(r.totalQuantity)}</span>, text: (r) => num(r.totalQuantity),
            footer: (rs) => <span className="font-mono">{qty(sumMoney(rs, (r) => r.totalQuantity))}</span>,
          },
          { key: 'total', header: tx('Total Amount'), align: 'right', sort: (r) => Number(r.totalAmount), cell: (r) => moneyBold(r.totalAmount), text: (r) => num(r.totalAmount), pdf: (r) => fmt(r.totalAmount), footer: totalOf((r: ItemsByGroupRow) => r.totalAmount) },
          {
            key: 'share', header: tx('% of sales'), align: 'right', sort: (r) => Number(r.totalAmount),
            cell: (r) => <span className="font-mono">{grandTotal > 0 ? `${((Number(r.totalAmount) / grandTotal) * 100).toFixed(1)}%` : '—'}</span>,
            text: (r) => (grandTotal > 0 ? `${((Number(r.totalAmount) / grandTotal) * 100).toFixed(1)}%` : '—'),
          },
        ]}
      />
    </div>
  );
};

/* ============== Order Reports ============== */

const ORDER_STATUS_TONE: Record<string, string> = {
  draft: 'bg-slate-100 text-slate-600',
  confirmed: 'bg-sky-100 text-sky-700',
  in_progress: 'bg-amber-100 text-amber-700',
  completed: 'bg-emerald-100 text-emerald-700',
  closed: 'bg-emerald-100 text-emerald-700',
  cancelled: 'bg-rose-100 text-rose-700',
};

const OrderReportView: React.FC<{ rows: OrderReportRow[]; loading: boolean; range: Range }> = ({ rows, loading, range }) => {
  const total = sumMoney(rows, (r) => r.totalAmount);
  const shop = useContext(ShopReports);
  const openOrders = rows.filter((r) => r.status === 'draft' || r.status === 'confirmed' || r.status === 'in_progress');
  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Order value')} value={fmt(total)} sub={rows.length === 1 ? tx('1 order') : tx('{{n}} orders', { n: rows.length })} accent />
        <ReportCard title={tx('Still open')} value={String(openOrders.length)} sub={tx('{{amount}} not billed yet', { amount: fmt(sumMoney(openOrders, (r) => r.totalAmount)) })} />
        <ReportCard title={tx('Avg order')} value={fmt(rows.length ? total / rows.length : 0)} />
      </div>
      <ReportTable<OrderReportRow>
        title={heading(tx('Order Reports'), range)}
        note={`${shop
          ? tx('Every sale and every parked sale, so this total can be higher than the Sales Report. Deleted ones are hidden unless you tick "Include cancelled".')
          : tx('Operational orders, including drafts that were never billed, so this total can be higher than the Sales Report. Cancelled orders are hidden unless you tick "Include cancelled".')} ${tx('The total of an order is before a discount given at the payment and before rounding.')}`}
        rows={rows} loading={loading}
        exportName={`order-report-${suffix(range)}`}
        emptyMessage={tx('No orders in this date range.')}
        initialSortKey="date"
        rowKey={(r, i) => `${r.orderNumber}-${i}`}
        columns={[
          { key: 'order', header: tx('Order No'), sort: (r) => r.orderNumber, cell: (r) => <span className="font-mono text-sm">{r.orderNumber}</span>, text: (r) => r.orderNumber, footer: () => totalRows(rows.length) },
          { key: 'date', header: tx('Date'), sort: (r) => r.date, cell: (r) => <span className="text-sm">{fmtDate(r.date)}</span>, text: (r) => fmtDate(r.date) },
          { key: 'time', header: tx('Time'), sort: (r) => r.date, cell: (r) => <span className="text-sm">{fmtTime(r.date)}</span>, text: (r) => fmtTime(r.date) },
          { key: 'type', header: tx('Type'), sort: (r) => r.orderType ?? '', cell: (r) => <span className="text-sm">{humanise(r.orderType)}</span>, text: (r) => humanise(r.orderType) },
          { key: 'table', header: tx('Table'), sort: (r) => r.tableName ?? '', cell: (r) => <span className="text-sm">{r.tableName ?? '—'}</span>, text: (r) => r.tableName ?? '—' },
          { key: 'waiter', header: tx('Waiter'), sort: (r) => r.waiterName ?? '', cell: (r) => <span className="text-sm">{r.waiterName ?? '—'}</span>, text: (r) => r.waiterName ?? '—' },
          { key: 'customer', header: tx('Customer'), sort: (r) => r.customerName ?? '', cell: (r) => <span className="text-sm">{r.customerName ?? '—'}</span>, text: (r) => r.customerName ?? '—' },
          {
            key: 'status', header: tx('Status'), sort: (r) => r.status,
            cell: (r) => (
              <span className={`rounded-full px-2 py-0.5 text-xs font-medium ${ORDER_STATUS_TONE[r.status] ?? 'bg-slate-100 text-slate-600'}`}>
                {humanise(r.status)}
              </span>
            ),
            text: (r) => humanise(r.status),
          },
          { key: 'total', header: tx('Total'), align: 'right', sort: (r) => Number(r.totalAmount), cell: (r) => moneyBold(r.totalAmount), text: (r) => num(r.totalAmount), pdf: (r) => fmt(r.totalAmount), footer: totalOf((r: OrderReportRow) => r.totalAmount) },
        ]}
      />
    </div>
  );
};

/* ============== Items Report ============== */

export const ItemsReportView: React.FC<{ items: SoldItem[]; loading: boolean; range: Range }> = ({ items, loading, range }) => {
  const shop = useContext(ShopReports);
  return (
    <div className="space-y-4">
      <ReportTable<SoldItem>
        title={heading(tx('Items Report'), range)}
        note={`${shop
          ? tx('Every sold line in the range. The total amount includes tax and the line discount.')
          : tx('Every sold line in the range. The total amount includes tax and the line discount. "Served By" is who punched the line; "Order Waiter" is who owns the order. On a busy floor they differ.')} ${broughtBack()}`}
        rows={items} loading={loading}
        exportName={`items-report-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="date"
        rowKey={(it, i) => `${it.invoiceNumber}-${it.item}-${i}`}
        columns={[
          { key: 'order', header: tx('Order #'), sort: (i) => i.orderNumber, cell: (i) => <span className="font-mono text-sm">{i.orderNumber}</span>, text: (i) => i.orderNumber, footer: () => totalRows(items.length) },
          { key: 'invoice', header: tx('Invoice #'), sort: (i) => i.invoiceNumber, cell: (i) => <span className="font-mono text-sm">{i.invoiceNumber}</span>, text: (i) => i.invoiceNumber },
          { key: 'date', header: tx('Sale Date'), sort: (i) => i.saleDate, cell: (i) => <span className="text-sm">{fmtDate(i.saleDate)}</span>, text: (i) => fmtDate(i.saleDate) },
          { key: 'time', header: tx('Time'), sort: (i) => i.saleDate, cell: (i) => <span className="text-sm">{fmtTime(i.saleDate)}</span>, text: (i) => fmtTime(i.saleDate) },
          { key: 'item', header: tx('Item'), sort: (i) => i.item, cell: (i) => <span className="font-semibold">{i.item}</span>, text: (i) => i.item },
          { key: 'category', header: tx('Category'), sort: (i) => i.categoryName ?? '', cell: (i) => <span className="text-sm text-slate-500">{i.categoryName ?? '—'}</span>, text: (i) => i.categoryName ?? '—' },
          { key: 'unit', header: tx('Unit Price'), align: 'right', sort: (i) => Number(i.unitPrice), cell: (i) => money(i.unitPrice), text: (i) => num(i.unitPrice), pdf: (i) => fmt(i.unitPrice) },
          { key: 'disc', header: tx('Discount %'), align: 'right', sort: (i) => Number(i.discountPercent), cell: (i) => <span className="font-mono">{Number(i.discountPercent).toFixed(2)}%</span>, text: (i) => `${Number(i.discountPercent).toFixed(2)}%` },
          {
            key: 'qty', header: tx('Qty'), align: 'right', sort: (i) => Number(i.quantity),
            cell: (i) => <span className="font-mono">{qty(i.quantity)}</span>, text: (i) => num(i.quantity),
            footer: (rs) => <span className="font-mono">{qty(sumMoney(rs, (i) => i.quantity))}</span>,
          },
          { key: 'total', header: tx('Total Amount'), align: 'right', sort: (i) => Number(i.totalAmount), cell: (i) => moneyBold(i.totalAmount), text: (i) => num(i.totalAmount), pdf: (i) => fmt(i.totalAmount), footer: totalOf((i: SoldItem) => i.totalAmount) },
          { key: 'servedBy', header: tx('Served By'), sort: (i) => i.servedBy ?? '', cell: (i) => <span className="text-sm font-semibold">{i.servedBy ?? '—'}</span>, text: (i) => i.servedBy ?? '—' },
          { key: 'waiter', header: tx('Order Waiter'), sort: (i) => i.waiterName ?? '', cell: (i) => <span className="text-sm text-slate-500">{i.waiterName ?? '—'}</span>, text: (i) => i.waiterName ?? '—' },
        ]}
      />
    </div>
  );
};

/* ============== Item Sales by Server ============== */

/**
 * Who sold what, per ITEM.
 *
 * The Waiter Report groups whole ORDERS by the waiter who owns them; on a busy
 * floor a table is rung up by whoever is nearest, so that answer is wrong at the
 * item level. This reads the per-line stamp taken when the item was punched.
 * Lines billed before per-item stamping existed fall back to the order's waiter,
 * so a range spanning that change still totals to the same money.
 */
const ItemsByServerView: React.FC<{
  report?: ItemsByServerReport;
  loading: boolean;
  range: Range;
  groupBy: 'day' | 'shift' | 'none';
  onGroupBy: (g: 'day' | 'shift' | 'none') => void;
}> = ({ report, loading, range, groupBy, onGroupBy }) => {
  const shop = useContext(ShopReports);
  const rows = report?.rows ?? [];
  const servers = report?.servers ?? [];
  const GROUPS: Array<{ key: 'day' | 'shift' | 'none'; label: string }> = [
    { key: 'day', label: tx('By day') },
    { key: 'shift', label: tx('By shift') },
    { key: 'none', label: tx('Whole range') },
  ];

  return (
    <div className="space-y-4">
      <div className="flex items-center gap-2 no-print">
        <Label className="text-xs font-semibold text-slate-500">{tx('Group by')}</Label>
        {GROUPS.map((g) => (
          <button
            key={g.key}
            type="button"
            onClick={() => onGroupBy(g.key)}
            className={
              'h-8 px-3 rounded-lg text-xs font-semibold border transition-colors ' +
              (groupBy === g.key
                ? 'bg-slate-800 text-white border-slate-800'
                : 'bg-white text-slate-600 border-slate-300 hover:border-slate-400')
            }
          >
            {g.label}
          </button>
        ))}
      </div>

      {servers.length > 0 && (
        <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
          {servers.slice(0, 4).map((sv) => (
            <ReportCard
              key={sv.serverId ?? sv.serverName}
              title={sv.serverName}
              value={fmt(sv.totalAmount)}
              sub={tx('{{items}} items · {{products}} products · {{orders}} orders', { items: qty(sv.quantity), products: sv.distinctItems, orders: sv.orderCount })}
            />
          ))}
        </div>
      )}

      <ReportTable<ItemsByServerRow>
        title={heading(shop ? tx('Item Sales by Cashier') : tx('Item Sales by Server'), range)}
        note={`${shop
          ? tx('Who rang up each item. The total includes tax and the line discount.')
          : tx('Who punched each item, not who owns the order. The total includes tax and the line discount.')} ${broughtBack()}`}
        rows={rows}
        loading={loading}
        exportName={`item-sales-by-server-${groupBy}-${suffix(range)}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="period"
        rowKey={(r, i) => `${r.periodKey}-${r.serverId ?? 'x'}-${r.item}-${i}`}
        columns={[
          {
            key: 'period',
            header: groupBy === 'shift' ? tx('Shift') : groupBy === 'day' ? tx('Day') : tx('Range'),
            sort: (r) => r.periodKey,
            cell: (r) => <span className="text-sm">{r.periodLabel}</span>,
            text: (r) => r.periodLabel,
            footer: () => totalRows(rows.length),
          },
          { key: 'server', header: tx('Served By'), sort: (r) => r.serverName, cell: (r) => <span className="font-semibold">{r.serverName}</span>, text: (r) => r.serverName },
          { key: 'item', header: tx('Item'), sort: (r) => r.item, cell: (r) => <span className="text-sm">{r.item}</span>, text: (r) => r.item },
          { key: 'category', header: tx('Category'), sort: (r) => r.categoryName ?? '', cell: (r) => <span className="text-sm text-slate-500">{r.categoryName ?? '—'}</span>, text: (r) => r.categoryName ?? '—' },
          {
            key: 'qty', header: tx('Qty'), align: 'right', sort: (r) => Number(r.quantity),
            cell: (r) => <span className="font-mono">{qty(r.quantity)}</span>, text: (r) => num(r.quantity),
            footer: (rs) => <span className="font-mono">{qty(sumMoney(rs, (r) => r.quantity))}</span>,
          },
          { key: 'discount', header: tx('Discount'), align: 'right', sort: (r) => Number(r.discountAmount), cell: (r) => money(r.discountAmount), text: (r) => num(r.discountAmount), pdf: (r) => fmt(r.discountAmount), footer: totalOf((r: ItemsByServerRow) => r.discountAmount) },
          { key: 'total', header: tx('Total'), align: 'right', sort: (r) => Number(r.totalAmount), cell: (r) => moneyBold(r.totalAmount), text: (r) => num(r.totalAmount), pdf: (r) => fmt(r.totalAmount), footer: totalOf((r: ItemsByServerRow) => r.totalAmount) },
          { key: 'orders', header: tx('Orders'), align: 'right', sort: (r) => r.orderCount, cell: (r) => <span className="font-mono">{r.orderCount}</span>, text: (r) => String(r.orderCount) },
        ]}
      />
    </div>
  );
};

/* ============== Daily / Weekly / Monthly Sales Summary ============== */

const MethodBar: React.FC<{ byMethod: SalesSummaryReport['byMethod'] }> = ({ byMethod }) => {
  const max = Math.max(1, ...byMethod.map((m) => Number(m.total)));
  return (
    <div className="pos-report-card">
      <h3>{tx('By payment method')}</h3>
      <p className="text-sm text-slate-500 mb-2">
        {tx('Money actually allocated to these invoices. A credit sale settled later shows under the tender that eventually paid it.')}
      </p>
      {byMethod.length === 0 ? (
        <p className="text-sm text-slate-500">{tx('No payments allocated in this period.')}</p>
      ) : (
        byMethod.map((m) => (
          <div key={m.method} className="pos-report-bar-row">
            <div className="pos-report-bar-label">{humanise(m.method)}</div>
            <div className="pos-report-bar-track">
              <div className="pos-report-bar-fill" style={{ width: `${(Number(m.total) / max) * 100}%` }} />
            </div>
            <div className="pos-report-bar-value">{fmt(m.total)} ({m.count})</div>
          </div>
        ))
      )}
    </div>
  );
};

const SalesSummaryView: React.FC<{
  report: SalesSummaryReport | undefined; loading: boolean; periodLabel: 'Day' | 'Week' | 'Month'; range: Range;
}> = ({ report, loading, periodLabel, range }) => {
  const periodText = { Day: tx('Day'), Week: tx('Week'), Month: tx('Month') }[periodLabel];
  if (loading) return <div className="text-slate-500 p-4">{tx('Loading')} {periodText.toLowerCase()} {tx('sales…')}</div>;
  if (!report) {
    return (
      <div className="rounded-lg border border-slate-200 bg-white p-8 text-center text-slate-500">
        <CalendarDays className="h-10 w-10 mx-auto mb-2 opacity-50" />
        <p className="font-semibold">{tx('No data for')} {range.fromDate} → {range.toDate}</p>
      </div>
    );
  }

  const t = report.totals;
  const periods = report.periods;
  const grandRevenue = sumMoney(periods, (p) => p.revenue);

  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Net revenue')} value={fmt(t.revenue)} sub={`${Number(t.refunds) ? tx('before tax, after refunds') : tx('before tax')} · ${salesCount(t.orders)}`} accent />
        <ReportCard title={tx('Gross sales')} value={fmt(t.grossSales)} sub={tx('incl. tax')} />
        <ReportCard title={tx('Avg order value')} value={fmt(t.avgOrderValue)} />
        <ReportCard title={tx('Discounts')} value={fmt(t.discounts)} />
        <ReportCard title={tx('Refunds')} value={fmt(t.refunds)} sub={tx('{{amount}} after refunds', { amount: fmt(t.netSales) })} />
      </div>

      <ReportTable<SalesSummaryReport['periods'][number]>
        title={tx('{{periodLabel}} breakdown — {{fromDate}} → {{toDate}}', { periodLabel: periodText, fromDate: range.fromDate, toDate: range.toDate })}
        note={tx('Revenue is before tax and after refunds. A period without sales is shown with zeros, so that a quiet day is not taken for a missing one.')}
        rows={periods}
        exportName={`${periodLabel.toLowerCase()}-breakdown-${suffix(range)}`}
        exportTitle={tx('{{periodLabel}} breakdown — {{fromDate}} → {{toDate}}', { periodLabel: periodText, fromDate: range.fromDate, toDate: range.toDate })}
        emptyMessage={tx('No sales in this period.')}
        initialSortKey="period" initialSortDir="asc"
        rowKey={(p) => p.periodKey}
        columns={[
          { key: 'period', header: periodText, sort: (p) => p.periodKey, cell: (p) => <span className="font-semibold">{p.periodKey}</span>, text: (p) => p.periodKey, footer: () => tx('Total') },
          {
            key: 'orders', header: tx('Orders'), align: 'right', sort: (p) => p.orders,
            cell: (p) => <span className="font-mono">{p.orders}</span>, text: (p) => String(p.orders),
            footer: (rs) => <span className="font-mono">{rs.reduce((s, p) => s + p.orders, 0)}</span>,
          },
          { key: 'revenue', header: tx('Revenue'), align: 'right', sort: (p) => Number(p.revenue), cell: (p) => moneyBold(p.revenue), text: (p) => num(p.revenue), pdf: (p) => fmt(p.revenue), footer: totalOf((p: { revenue: string }) => p.revenue) },
          { key: 'gross', header: tx('Gross'), align: 'right', sort: (p) => Number(p.grossSales), cell: (p) => money(p.grossSales), text: (p) => num(p.grossSales), pdf: (p) => fmt(p.grossSales), footer: totalOf((p: { grossSales: string }) => p.grossSales) },
          { key: 'avg', header: tx('Avg'), align: 'right', sort: (p) => Number(p.avgOrderValue), cell: (p) => money(p.avgOrderValue), text: (p) => num(p.avgOrderValue), pdf: (p) => fmt(p.avgOrderValue) },
          { key: 'discounts', header: tx('Discounts'), align: 'right', sort: (p) => Number(p.discounts), cell: (p) => money(p.discounts), text: (p) => num(p.discounts), pdf: (p) => fmt(p.discounts), footer: totalOf((p: { discounts: string }) => p.discounts) },
          {
            key: 'refunds', header: tx('Refunds'), align: 'right', sort: (p) => Number(p.refunds),
            cell: (p) => (Number(p.refunds) > 0 ? <span className="font-mono text-rose-600">{fmt(p.refunds)}</span> : <span className="text-slate-400">—</span>),
            text: (p) => num(p.refunds), pdf: (p) => fmt(p.refunds),
            footer: totalOf((p: { refunds: string }) => p.refunds),
          },
          {
            key: 'share', header: '%', align: 'right', sort: (p) => Number(p.revenue),
            cell: (p) => <span className="font-mono">{grandRevenue > 0 ? `${((Number(p.revenue) / grandRevenue) * 100).toFixed(1)}%` : '—'}</span>,
            text: (p) => (grandRevenue > 0 ? `${((Number(p.revenue) / grandRevenue) * 100).toFixed(1)}%` : '—'),
          },
        ]}
      />

      <MethodBar byMethod={report.byMethod} />
    </div>
  );
};

export default ReportsPage;
