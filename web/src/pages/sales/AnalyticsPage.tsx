import { useMemo, useState } from 'react';
import { PERMISSIONS } from '@erp/shared';
import type { UseQueryResult } from '@tanstack/react-query';
import { Link, useNavigate } from 'react-router';
import { AlertTriangle, Info, Lightbulb, LineChart } from 'lucide-react';
import { ListPageHeader } from '@/components/list';
import {
  useAdvice, useAnalysis, useCustomerKpis, useForecast, useProfitability, useSalesFigures, type Advice, type TopCustomer,
} from '@/features/sales/analytics-api';
import { useReportCatalog, type AppliedFilter, type ReportDef, type ReportParams, type ReportResult } from '@/features/sales/report-center-api';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { ANALYSIS, analysisReport, FORECAST, forecastReport, OVERVIEW, PROFITABILITY, profitReport } from './analytics/analytics-view';
import { FigureCard, Segment, TopList, type Open } from './reports/ReportCards';
import { ReportChart } from './reports/ReportChart';
import { FilterField, ReportFilters, selectCls } from './reports/ReportFilters';
import { drillState, patched, PICKERS, reportRequest } from './reports/report-filters';
import { formatCell } from './reports/report-format';
import { reportHref } from './reports/report-pages';
import { periodOf } from './reports/report-period';
import { Answer, Freshness } from './reports/ReportStatus';
import { useReading } from './reports/ReportTable';
import { FileButtons, hasChart, KpiTiles, ReportBody, useDrill, ViewToggle, viewOf, type Tile } from './reports/ReportViewer';
import { useAddress } from './reports/use-address';

interface TabProps { state: ReportParams; onChange: (patch: ReportParams) => void; onReset: () => void }

/** Sales → Reporting → Sales Analytics: overview, analysis, profitability and forecast. The tab and its filters live in the address. */
export function AnalyticsPage() {
  const { state, write, change, reset } = useAddress();
  const seesCost = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.costRead));
  const tabs: Array<[string, string]> = [
    ['overview', tx('Overview')], ['analysis', tx('Analysis')], ...(seesCost ? [['profitability', tx('Customer profitability')] as [string, string]] : []), ['forecast', tx('Forecast')],
  ];
  const tab = tabs.some(([k]) => k === state.tab) ? state.tab : 'overview';
  const props: TabProps = { state, onChange: change, onReset: reset };
  return (
    <div className="space-y-4">
      <ListPageHeader icon={LineChart} title={tx('Sales analytics')} description={tx('Net sales and margin, customer profitability, forecast and advisories. The figures are those of the sales reports.')} />
      <div role="tablist" aria-label={tx('Sales analytics')} className="flex flex-wrap rounded-lg border bg-card p-0.5 print:hidden">
        {tabs.map(([k, l]) => (
          <button key={k} type="button" role="tab" aria-selected={tab === k} onClick={() => write((now) => patched(now, { tab: k === 'overview' ? '' : k }), true)}
            className={cn('rounded-md px-3 py-1.5 text-sm', tab === k ? 'bg-primary text-primary-foreground' : 'hover:bg-muted')}>{l}</button>
        ))}
      </div>
      {tab === 'overview' && <Overview {...props} />}
      {tab === 'analysis' && <AnalysisTab {...props} />}
      {tab === 'profitability' && <ProfitabilityTab {...props} />}
      {tab === 'forecast' && <ForecastTab {...props} />}
    </div>
  );
}

const readAt = (q: Pick<UseQueryResult, 'data' | 'dataUpdatedAt' | 'isPlaceholderData'>) => (q.data && !q.isPlaceholderData ? new Date(q.dataUpdatedAt) : null);

// ------------------------------------------------------------------ overview

function notUsed(filters: string[] | undefined): string | null {
  if (!filters?.length) return null;
  return `${tx('Not filtered by:')} ${filters.map((f) => PICKERS.find((p) => p.filter === f)?.label ?? f).join(', ')}`;
}
const words = (...parts: Array<string | null | false>) => parts.filter(Boolean).join(' · ') || null;

function Overview({ state, onChange, onReset }: TabProps) {
  const params = useMemo(() => reportRequest(OVERVIEW, state), [state]);
  // this month, the work waiting today and the twelve months are what they are, whatever the period
  const picks = useMemo(() => Object.fromEntries(Object.entries(params).filter(([k]) => k !== 'from' && k !== 'to')), [params]);
  const customers = useCustomerKpis(params);
  const figures = useSalesFigures(picks);
  const { data: catalog } = useReportCatalog();
  const navigate = useNavigate();
  const [year, setYear] = useState(false);
  const k = customers.data;
  const d = figures.data;
  const open: Open = (key, extra = {}) => navigate(reportHref(catalog, key, drillState({ ...state, period: periodOf(state) }, extra)));
  const tile = (key: string, label: string, value: number | null, type: Tile['type'], hint: string | null, more: Partial<Tile> = {}): Tile => ({ key, label, value, type, hint, ...more });
  const now = { badge: tx('Now'), title: tx('Open today, whatever the period.') };

  const period: Tile[] = !k ? [] : [
    tile('revenue', tx('Net sales'), k.revenue, 'money', null, { onClick: () => open('sales-summary') }),
    ...(k.grossProfit === undefined ? [] : [tile('grossProfit', tx('Gross profit'), k.grossProfit, 'money', null, { onClick: () => open('gross-profit') })]),
    tile('invoices', tx('Invoices'), k.invoices, 'count', null, { onClick: () => open('invoice-lines') }),
    tile('aov', tx('Average order value'), k.averageOrderValue, 'money', null, { onClick: () => open('sales-summary') }),
    tile('active', tx('Customers who bought'), k.activeCustomers, 'count', null, { onClick: () => open('customer-summary') }),
    tile('new', tx('New customers'), k.newCustomers, 'count', notUsed(k.ignores.newCustomers) ?? tx('First sale in the period'), { onClick: () => open('customer-acquisition') }),
    tile('lost', tx('Customers lost'), k.lostCustomers, 'count', words(k.churnPercent !== null && `${formatCell(k.churnPercent, 'percent')} ${tx('churn')}`, `${tx('vs')} ${date(k.compared.from)} – ${date(k.compared.to)}`),
      { title: tx('Customers of the period before who did not buy in this one.'), onClick: () => open('customer-retention') }),
    tile('lifetime', tx('Customer lifetime value'), k.lifetimeValue, 'money', tx('Average per customer since the first sale')),
    tile('badDebt', tx('Bad debt written off'), k.badDebt, 'money', notUsed(k.ignores.badDebt)),
  ];
  const today: Tile[] = !d ? [] : [
    tile('month', tx('Net sales this month'), d.revenueThisMonth, 'money', d.growthPercent === null ? tx('No sales in the same days of last month')
      : `${d.growthPercent > 0 ? '+' : ''}${formatCell(d.growthPercent, 'percent')} ${tx('vs the same days of last month')}`,
      { title: `${tx('Same days of last month')}: ${formatCell(d.revenueLastMonthToDate, 'money')} · ${tx('Whole last month')}: ${formatCell(d.revenueLastMonth, 'money')}`, onClick: () => open('sales-summary', { period: 'this_month' }) }),
    tile('quotations', tx('Quotations pending'), d.quotationsPending.count, 'count', words(formatCell(d.quotationsPending.total, 'money'), notUsed(d.ignores.quotationsPending)), { ...now, onClick: () => open('pending-quotations') }),
    tile('deliver', tx('Orders to deliver'), d.ordersToDeliver.count, 'count', words(formatCell(d.ordersToDeliver.total, 'money'), notUsed(d.ignores.ordersToDeliver)), { ...now, onClick: () => open('pending-deliveries') }),
    tile('invoice', tx('Orders to invoice'), d.ordersToInvoice, 'count', words(formatCell(d.ordersToInvoiceValue, 'money'), notUsed(d.ignores.ordersToInvoice)), { ...now, onClick: () => open('orders-to-invoice') }),
    tile('overdue', tx('Overdue receivables'), d.overdueReceivables.total, 'money', words(`${d.overdueReceivables.customers} ${d.overdueReceivables.customers === 1 ? tx('customer') : tx('customers')}`, notUsed(d.ignores.overdueReceivables)), { ...now, onClick: () => open('overdue-invoices') }),
  ];
  const margin = !!d?.chart.some((m) => m.margin !== undefined);
  const top = ((year ? d?.topCustomers12Months : d?.topCustomers) ?? []).map((c: TopCustomer) => ({
    label: c.partnerId === null ? '(none)' : c.name, revenue: c.revenue,
    _drill: { report: 'customer-history', params: { partnerId: c.partnerId ?? 'none', period: year ? 'last_12_months' : 'this_month' } },
  }));

  return (
    <div className="space-y-4">
      <ReportFilters def={OVERVIEW} state={state} onChange={onChange} onReset={onReset} applied={k?.applied ?? d?.applied} tour="sales.analytics.filters" />
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-sm font-semibold">{tx('In the period')}{k && <span className="ms-2 text-xs font-normal text-muted-foreground">{date(k.from)} – {date(k.to)}</span>}</h2>
        <Freshness at={readAt(customers)} busy={customers.isFetching || figures.isFetching} onRefresh={() => { void customers.refetch(); void figures.refetch(); }} />
      </div>
      <Answer query={customers} failed={tx('The sales figures could not be loaded.')}><KpiTiles kpis={period} wide /></Answer>
      {!(customers.isError && figures.isError) && (
        <>
          <h2 className="text-sm font-semibold">{tx('This month and now')}</h2>
          <Answer query={figures} failed={tx('The sales figures could not be loaded.')}>
            <div className="space-y-4">
              <KpiTiles kpis={today} wide />
              <div className="grid gap-4 xl:grid-cols-[minmax(0,2fr)_minmax(0,1fr)]">
                <FigureCard title={tx('Net sales, last 12 months')} action={tx('Trend analysis')} onOpen={() => open('sales-trend', { period: 'last_12_months' })}>
                  <ReportChart spec={{ kind: 'combo', x: 'month', stacked: false, series: [{ key: 'revenue', label: 'Net sales', kind: 'bar' }, ...(margin ? [{ key: 'margin', label: 'Gross profit', kind: 'line' as const }] : [])] }}
                    rows={d?.chart ?? []} columns={[{ key: 'revenue', label: 'Net sales', type: 'money' }, { key: 'margin', label: 'Gross profit', type: 'money' }]} height={280} />
                </FigureCard>
                <TopList title={tx('Top 5 customers')} rows={top} report="top-customers" onOpen={(key, extra) => open(key, { period: year ? 'last_12_months' : 'this_month', ...extra })}
                  extra={<Segment label={tx('Period')} options={[['', tx('This month')], ['year', tx('12 months')]]} value={year ? 'year' : ''} onChange={(v) => setYear(v === 'year')} />} />
              </div>
            </div>
          </Answer>
          <Advisor />
        </>
      )}
    </div>
  );
}

function Advisor() {
  const { data: advice, isError } = useAdvice();
  if (isError || !advice) return null;
  return (
    <div className="rounded-xl border bg-card p-4 shadow-sm">
      <h2 className="mb-2 flex flex-wrap items-center gap-2 text-sm font-semibold"><Lightbulb className="h-4 w-4" />{tx('Advisor')}
        <span className="text-xs font-normal text-muted-foreground">{tx('Suggestions from the sales and receivables of the whole company; the filters do not apply.')}</span></h2>
      <ul className="space-y-2">
        {advice.map((a) => (
          <li key={`${a.kind}|${a.entityType}|${a.entityId}`} className="flex gap-2 text-sm">
            {a.severity === 'info' ? <Info className="mt-0.5 h-4 w-4 shrink-0 text-sky-600" /> : <AlertTriangle className={cn('mt-0.5 h-4 w-4 shrink-0', a.severity === 'critical' ? 'text-rose-600' : 'text-amber-600')} />}
            <div className="min-w-0"><p className="font-medium">{a.title}</p><p className="text-muted-foreground">{a.detail}</p><AdviceLink advice={a} /></div>
          </li>
        ))}
        {advice.length === 0 && <li className="text-sm text-muted-foreground">{tx('Nothing needs attention.')}</li>}
      </ul>
    </div>
  );
}

const PAGE_OF: Record<string, (id: string) => string> = {
  sales_order: (id) => `/sales/orders/${id}`, sales_quotation: (id) => `/sales/quotations/${id}`, document: (id) => `/invoices/${id}`, sales_agreement: () => '/sales/agreements',
};

function AdviceLink({ advice: a }: { advice: Advice }) {
  const to = PAGE_OF[a.entityType]?.(a.entityId) ?? (a.partnerId ? `/customers/${a.partnerId}` : null);
  return to ? <Link to={to} className="text-xs text-primary hover:underline">{tx('Open')}</Link> : null;
}

// ------------------------------------------------------------------ analysis, profitability, forecast

/** A tab whose answer reads as a report. */
function ReportTab<T extends { applied: AppliedFilter[] }>({ def, query, view, state, onChange, onReset, children }: TabProps & {
  def: ReportDef; query: UseQueryResult<T>; view: (data: T) => ReportResult; children?: React.ReactNode;
}) {
  const report = useMemo(() => (query.data ? view(query.data) : undefined), [query.data, view]);
  const reading = useReading(report);
  const drill = useDrill({ ...state, period: periodOf(state) });
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <Freshness at={readAt(query)} busy={query.isFetching} onRefresh={() => { void query.refetch(); }} />
        {hasChart(report) && <ViewToggle view={viewOf(state)} onChange={onChange} />}
        <FileButtons reading={reading} disabled={query.isPlaceholderData} />
      </div>
      <ReportFilters def={def} state={state} onChange={onChange} onReset={onReset} applied={query.data?.applied} tour="sales.analytics.filters">{children}</ReportFilters>
      <Answer query={query}><ReportBody reading={reading} view={viewOf(state)} onDrill={drill} wide /></Answer>
    </div>
  );
}

function AnalysisTab(props: TabProps) {
  const params = useMemo(() => reportRequest(ANALYSIS, props.state), [props.state]);
  return <ReportTab {...props} def={ANALYSIS} query={useAnalysis(params)} view={analysisReport} />;
}

function ProfitabilityTab(props: TabProps) {
  const params = useMemo(() => reportRequest(PROFITABILITY, props.state), [props.state]);
  return <ReportTab {...props} def={PROFITABILITY} query={useProfitability(params)} view={profitReport} />;
}

const HORIZONS = ['3', '6', '12'];

function ForecastTab(props: TabProps) {
  const months = HORIZONS.includes(props.state.months) ? props.state.months : HORIZONS[0];
  const params = useMemo(() => ({ ...reportRequest(FORECAST, props.state), months }), [props.state, months]);
  return (
    <ReportTab {...props} def={FORECAST} query={useForecast(params)} view={forecastReport}>
      <FilterField label={tx('Months ahead')}>
        <select aria-label={tx('Months ahead')} className={selectCls} value={months} onChange={(e) => props.onChange({ months: e.target.value === HORIZONS[0] ? '' : e.target.value })}>
          {HORIZONS.map((m) => <option key={m} value={m}>{m} {tx('months')}</option>)}
        </select>
      </FilterField>
    </ReportTab>
  );
}
