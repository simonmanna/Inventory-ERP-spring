import { useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { Search } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { ListPageHeader } from '@/components/list';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import {
  useReportCatalog, useReportDashboard, type DashboardKpi, type ReportRow, type ReportSeries, type TrendPoint,
} from '@/features/sales/report-center-api';
import { FigureCard, Segment, TopList, type Open } from './ReportCards';
import { ReportChart } from './ReportChart';
import { ReportFilters } from './ReportFilters';
import { drillState, PERIOD_AND_BRANCH, PICKERS, reportRequest } from './report-filters';
import { formatCell } from './report-format';
import { HUB_ICON, REPORT_PAGES, reportHref } from './report-pages';
import { periodOf } from './report-period';
import { Answer, Freshness, LoadFailed } from './ReportStatus';
import { KpiTiles, type Tile } from './ReportViewer';
import { useAddress } from './use-address';

const NET: ReportSeries = { key: 'revenue', label: 'Net sales', kind: 'bar' };
const PROFIT: ReportSeries = { key: 'margin', label: 'Gross profit', kind: 'line' };
const MONEY = [{ key: 'revenue', label: 'Net sales', type: 'money' as const }, { key: 'margin', label: 'Gross profit', type: 'money' as const }];
const withMargin = (rows: Array<{ margin?: number }>) => rows.some((r) => r.margin !== undefined);

/** The line under a tile: what its second figure means. */
function hintOf(k: DashboardKpi, previous: string): string | null {
  const main = k.key === 'target' ? (k.value == null ? tx('No company target set') : `${tx('Target')} ${formatCell(k.sub, 'money')}`)
    : k.sub == null ? (k.key === 'revenue' ? tx('No previous period to compare with') : null)
      : k.key === 'revenue' ? `${Number(k.sub) > 0 ? '+' : ''}${formatCell(k.sub, 'percent')} ${tx('vs')} ${previous}`
        : k.key === 'margin' ? `${tx('Margin')} ${formatCell(k.sub, 'percent')}`
          : k.key === 'overdue' ? `${k.sub} ${tx('invoices')}` : formatCell(k.sub, 'money');
  if (!k.ignores?.length) return main;
  const names = k.ignores.map((f) => PICKERS.find((p) => p.filter === f)?.label ?? f).join(', ');
  return `${main ? `${main} · ` : ''}${tx('Not filtered by:')} ${names}`;
}

/** Sales → Reporting → Sales Reports: executive dashboard and the searchable catalog of every sales report. */
export function SalesReportsHubPage() {
  const { state, change, reset } = useAddress();
  const catalogQuery = useReportCatalog();
  const { data: catalog } = catalogQuery;
  // before the catalog is read the page asks for the period and the branch only, which every server knows
  const def = catalog?.overview ?? PERIOD_AND_BRANCH;
  const params = useMemo(() => reportRequest(def, state), [def, state]);
  const dashQuery = useReportDashboard(params);
  const { data: dash } = dashQuery;
  const navigate = useNavigate();
  const [q, setQ] = useState('');
  const open: Open = (key, extra = {}) => navigate(reportHref(catalog, key, drillState({ ...state, period: periodOf(state) }, extra)));
  const needle = q.trim().toLowerCase();
  const months = state.trend === 'months';
  const points: TrendPoint[] = (months ? dash?.trend : dash?.periodTrend.points) ?? [];
  const profit = !!dash && withMargin(dash.trend);
  const stale = dashQuery.isPlaceholderData;

  const tiles: Tile[] = (dash?.kpis ?? []).map((k) => ({
    key: k.key, label: k.label, value: k.value, type: k.type, hint: hintOf(k, `${date(dash?.previousFrom)} – ${date(dash?.previousTo)}`),
    badge: k.now ? tx('Now') : undefined, title: k.now ? tx('Open today, whatever the period.') : undefined, onClick: () => open(k.report),
  }));

  return (
    <div className="space-y-5">
      <ListPageHeader icon={HUB_ICON} title={tx('Sales reports')}
        description={`${tx('Executive overview and')} ${catalog?.count ?? '…'} ${tx('reports across sales, customers, products, orders, deliveries, billing, collections, team and profitability.')}`}
        actions={<Freshness at={stale ? null : dash?.generatedAt} busy={dashQuery.isFetching} onRefresh={() => dashQuery.refetch()} />} />

      <ReportFilters def={def} state={state} onChange={change} onReset={reset} applied={dash?.applied} tour="sales.reports.filters" />

      <Answer query={dashQuery} failed={tx('The sales figures could not be loaded.')}>
        {dash && (
          <div className="space-y-5">
            <KpiTiles kpis={tiles} wide />
            <div className="grid gap-4 xl:grid-cols-[minmax(0,2fr)_minmax(0,1fr)]">
              <FigureCard title={months ? tx('Sales trend — last 12 months') : tx('Sales trend — selected period')} action={tx('Trend analysis')}
                onOpen={() => open('sales-trend', months ? { period: 'last_12_months' } : {})}
                extra={<Segment label={tx('Trend')} options={[['', tx('Period')], ['months', tx('12 months')]]} value={months ? 'months' : ''} onChange={(v) => change({ trend: v })} />}>
                <ReportChart spec={{ kind: 'combo', x: 'label', stacked: false, series: profit ? [NET, PROFIT] : [NET] }} rows={points as unknown as ReportRow[]} columns={MONEY} height={280} />
              </FigureCard>
              <FigureCard title={tx('Sales by channel')} action={tx('Details')} onOpen={() => open('sales-by-channel')}>
                <ReportChart spec={{ kind: 'pie', x: 'label', stacked: false, series: [NET] }} rows={dash.byChannel} columns={MONEY} height={280}
                  onSelect={(r) => r._drill && open(r._drill.report, r._drill.params)} />
              </FigureCard>
            </div>
            <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
              <TopList title={tx('Top 5 customers')} rows={dash.topCustomers} report="top-customers" onOpen={open} />
              <TopList title={tx('Top 5 products')} rows={dash.topProducts} report="top-products" onOpen={open} />
              <TopList title={tx('Top 5 sales representatives')} rows={dash.topSalespeople} report="salesperson-ranking" onOpen={open} />
            </div>
            <div className="grid gap-4 lg:grid-cols-2">
              <FigureCard title={tx('Sales by branch')} action={tx('Details')} onOpen={() => open('sales-by-branch')}>
                <ReportChart spec={{ kind: 'hbar', x: 'label', stacked: false, series: withMargin(dash.byBranch) ? [NET, { ...PROFIT, kind: 'bar' }] : [NET] }} rows={dash.byBranch} columns={MONEY} height={240}
                  onSelect={(r) => r._drill && open(r._drill.report, r._drill.params)} />
              </FigureCard>
              <FigureCard title={tx('Sales by product category')} action={tx('Details')} onOpen={() => open('category-sales')}>
                <ReportChart spec={{ kind: 'hbar', x: 'label', stacked: false, series: [NET] }} rows={dash.byCategory} columns={MONEY} height={240}
                  onSelect={(r) => r._drill && open(r._drill.report, r._drill.params)} />
              </FigureCard>
            </div>
          </div>
        )}
      </Answer>

      <section data-tour="sales.reports.catalog" className="space-y-3">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <h2 className="text-lg font-semibold">{tx('All sales reports')}</h2>
          <div className="relative">
            <Search className="pointer-events-none absolute start-2.5 top-2.5 h-4 w-4 text-muted-foreground" />
            <Input type="search" className="h-9 w-72 max-w-full ps-8" aria-label={tx('Search reports…')} placeholder={tx('Search reports…')} value={q} onChange={(e) => setQ(e.target.value)} />
          </div>
        </div>
        {catalogQuery.isError && !catalog && <LoadFailed error={catalogQuery.error} onRetry={() => catalogQuery.refetch()}>{tx('Could not load the report list.')}</LoadFailed>}
        <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
          {REPORT_PAGES.map((p) => {
            const reports = (catalog?.categories ?? []).filter((c) => p.categories.includes(c.key)).flatMap((c) => c.reports)
              .filter((r) => !needle || `${r.title} ${r.description} ${tx(r.title)}`.toLowerCase().includes(needle));
            if (reports.length === 0) return null;
            const Icon = p.icon;
            return (
              <div key={p.slug} className="flex flex-col rounded-xl border bg-card p-4 shadow-sm">
                <Link to={reportHref(catalog, reports[0].key, drillState(state, {}))} data-tour={`sales.reports.page.${p.slug}`} className="group flex items-start gap-3">
                  <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary"><Icon className="h-5 w-5" /></span>
                  <span className="min-w-0">
                    <span className="flex items-center gap-1 font-semibold group-hover:text-primary">{p.title}<span className="text-xs font-normal text-muted-foreground">· {reports.length}</span></span>
                    <span className="block text-xs text-muted-foreground">{p.description}</span>
                  </span>
                </Link>
                <ul className="mt-3 flex flex-wrap gap-1.5">
                  {reports.slice(0, needle ? 50 : 8).map((r) => (
                    <li key={r.key}>
                      <button type="button" onClick={() => open(r.key)} title={tx(r.description)}
                        className="rounded-full border px-2.5 py-1 text-xs text-foreground/80 hover:border-primary/50 hover:bg-primary/5 hover:text-primary">{tx(r.title)}</button>
                    </li>
                  ))}
                  {!needle && reports.length > 8 && (
                    <li><Link to={reportHref(catalog, reports[0].key, drillState(state, {}))} className="inline-block px-2 py-1 text-xs text-primary hover:underline">+{reports.length - 8} {tx('more')}</Link></li>
                  )}
                </ul>
              </div>
            );
          })}
        </div>
        {catalog && needle && !catalog.categories.some((c) => c.reports.some((r) => `${r.title} ${r.description} ${tx(r.title)}`.toLowerCase().includes(needle))) && (
          <p className="py-8 text-center text-sm text-muted-foreground">{tx('No matches found')}</p>
        )}
      </section>
    </div>
  );
}
