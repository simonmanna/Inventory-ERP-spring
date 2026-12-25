import { useState } from 'react';
import { Link, useSearchParams } from 'react-router';
import { LineChart } from 'lucide-react';
import { FilterSelect, ListCard, ListPageHeader, SearchInput } from '@/components/list';
import { DataDetails, RankedBars } from '@/components/ops-dashboard/charts';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import { useTrends, type Level, type PeriodType, type TrendOwner, type Trends } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { LEVEL_LABEL, PERIOD_LABEL, periodLabel, shortPeriod } from './perf-format';
import { PeriodPicker } from './perf-ui';
import { MARKS, Result, TrendTags, points, rulesText, trendText, type Mark } from './trend-ui';

/** As many owners as are drawn at once; the rest on request. */
const FIRST = 50;

/** The choices of a filter, with the chosen one even when these periods know nothing of it. */
const withChosen = (options: { value: string; label: string }[], chosen: string, label: string) =>
  !chosen || options.some((o) => o.value === chosen) ? options : [...options, { value: chosen, label }];

export const periodTypeOf = (asked: string | null): PeriodType => (asked && asked in PERIOD_LABEL ? asked as PeriodType : 'month');

/**
 * Closed scorecards side by side: who stays under target, who improves or declines, and why goals were missed
 * (TRD-4 to TRD-8). Everything in the address, so a view can be sent to somebody else.
 */
export function TrendsPage() {
  const [params, setParams] = useSearchParams();
  const type = periodTypeOf(params.get('period'));
  const date = params.get('date') ?? undefined;
  const level = params.get('level') ?? '';
  const department = params.get('department') ?? '';
  const kpi = params.get('kpi') ?? '';
  const set = (changes: Record<string, string | undefined>) => {
    const next = new URLSearchParams(params);
    Object.entries(changes).forEach(([key, value]) => (value ? next.set(key, value) : next.delete(key)));
    setParams(next, { replace: true });
  };
  const { data, isLoading, isError, error } = useTrends({
    periodType: type, date, level: level || undefined, departmentId: department || undefined, kpiId: kpi || undefined,
  });
  const newest = data?.periodType === type ? data.periods[data.periods.length - 1] : undefined;
  return (
    <div className="space-y-4">
      <ListPageHeader icon={LineChart} title={tx('Trends')} description={tx('Closed scorecards from period to period: who stays under target, who improves, and why goals were missed.')} />
      <div className="flex flex-wrap items-center gap-2">
        <PeriodPicker type={type} date={date ?? newest?.startDate} waiting={!date && !newest} onChange={(t, d) => set({ period: t, date: t === type ? d : undefined })} />
        <FilterSelect value={level} onChange={(v) => set({ level: v })} allLabel={tx('Every level')}
          options={Object.entries(LEVEL_LABEL).map(([value, label]) => ({ value, label }))} />
        {(!!department || (data?.departments.length ?? 0) > 1) && (
          <FilterSelect value={department} onChange={(v) => set({ department: v })} allLabel={tx('Every department')}
            options={withChosen((data?.departments ?? []).map((d) => ({ value: d.id, label: d.name })), department, tx('Department'))} />
        )}
      </div>
      {isError && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The figures could not be loaded.'))}</p>}
      {isLoading && <Skeleton className="h-96" />}
      {data && !isError && (
        data.owners.length === 0 ? (
          <p className="rounded-xl border bg-card px-4 py-10 text-center text-sm text-muted-foreground shadow-sm">
            {tx('No scorecard of these periods is closed yet. A period counts here once its evaluation is approved.')}
          </p>
        ) : (
          <>
            <Owners data={data} date={date} show={params.get('show') as Mark | null} onShow={(m) => set({ show: m })} />
            <Reasons data={data} kpi={kpi} onKpi={(v) => set({ kpi: v })} />
          </>
        )
      )}
    </div>
  );
}

const address = (o: TrendOwner, type: PeriodType, date?: string) =>
  `/performance/trends/${o.level}/${o.owner.id}?period=${type}${date ? `&date=${date}` : ''}`;

function Owners({ data, date, show, onShow }: { data: Trends; date?: string; show: Mark | null; onShow: (m?: Mark) => void }) {
  const [search, setSearch] = useState('');
  const [all, setAll] = useState(false);
  const mark = show && show in MARKS ? show : null;
  const wanted = search.trim().toLowerCase();
  const found = data.owners.filter((o) => (!mark || MARKS[mark].of(o.trend))
    && (!wanted || `${o.owner.name} ${o.owner.code ?? ''}`.toLowerCase().includes(wanted)));
  const rows = all ? found : found.slice(0, FIRST);
  return (
    <section className="space-y-3">
      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4" role="group" aria-label={tx('Show only')}>
        {(Object.keys(MARKS) as Mark[]).map((m) => {
          const { label, tone, icon: Icon, of } = MARKS[m];
          const n = data.owners.filter((o) => of(o.trend)).length;
          return (
            <button key={m} type="button" aria-pressed={mark === m} disabled={!n && mark !== m} onClick={() => onShow(mark === m ? undefined : m)}
              className={cn('flex items-center gap-3 rounded-xl border bg-card p-3 text-start shadow-sm transition-colors enabled:hover:border-primary/50 sm:p-4', mark === m && 'border-primary ring-1 ring-primary')}>
              <span className={cn('flex h-9 w-9 shrink-0 items-center justify-center rounded-lg', TINT[tone])}><Icon className="h-4 w-4" aria-hidden /></span>
              <span className="min-w-0">
                <span className="block text-2xl font-semibold leading-tight tabular-nums">{n}</span>
                <span className="block text-xs text-muted-foreground">{label}</span>
              </span>
            </button>
          );
        })}
      </div>
      <p className="text-xs text-muted-foreground">{rulesText(data.rules)}</p>
      <div className="flex flex-wrap items-center gap-2">
        <SearchInput value={search} onChange={setSearch} placeholder={tx('Search by name or code…')} />
        {mark && <Button variant="ghost" size="sm" onClick={() => onShow()}>{tx('Show everybody')}</Button>}
      </div>
      <ListCard>
        {rows.length === 0 && <p className="py-10 text-center text-sm text-muted-foreground">{tx('Nobody matches.')}</p>}
        {rows.length > 0 && <Wide rows={rows} data={data} date={date} />}
        {rows.length > 0 && <Narrow rows={rows} data={data} date={date} />}
        {found.length > rows.length && (
          <div className="border-t p-2 text-center">
            <Button variant="ghost" size="sm" onClick={() => setAll(true)}>{tx('Show all {{n}}', { n: found.length })}</Button>
          </div>
        )}
      </ListCard>
    </section>
  );
}

const TINT: Record<string, string> = {
  danger: 'bg-rose-500/10 text-rose-700 dark:text-rose-300', success: 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-300',
  warning: 'bg-amber-500/10 text-amber-700 dark:text-amber-300', neutral: 'bg-muted text-muted-foreground',
};

const underName = (o: TrendOwner) => [LEVEL_LABEL[o.level as Level], o.level !== 'department' && o.department].filter(Boolean).join(' · ');

/** A column for every period; the names stay in place while the periods scroll. */
function Wide({ rows, data, date }: { rows: TrendOwner[]; data: Trends; date?: string }) {
  const { periodType: type, periods, rules } = data;
  return (
    <div className="hidden overflow-x-auto sm:block">
      <table className="w-full border-separate border-spacing-0 text-sm">
        <thead>
          <tr>
            <th scope="col" className="sticky start-0 z-10 min-w-44 border-b bg-muted px-4 py-2 text-start">{tx('Owner')}</th>
            {periods.map((p) => (
              <th key={p.startDate} scope="col" title={periodLabel(type, p.startDate, p.endDate)} className="whitespace-nowrap border-b px-1 py-2 text-end text-xs">{shortPeriod(type, p.startDate, p.endDate)}</th>
            ))}
            <th scope="col" className="border-b px-3 py-2 text-start">{tx('Trend')}</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((o) => (
            <tr key={`${o.level} ${o.owner.id}`} className="group">
              <th scope="row" className="sticky start-0 z-10 border-b bg-card px-4 py-2 text-start font-normal group-hover:bg-muted">
                <Link to={address(o, type, date)} className="font-medium hover:underline">{o.owner.name}</Link>
                <span className="block text-xs text-muted-foreground">{underName(o)}</span>
              </th>
              {o.results.map((r, i) => <td key={periods[i].startDate} className="border-b px-0.5 py-2 text-end"><Result value={r} className="min-w-12 px-1" /></td>)}
              <td className="border-b px-3 py-2" title={trendText(o.trend, o.results, periods, type, rules.averaged) ?? undefined}>
                <span className="flex flex-wrap items-center gap-x-2 gap-y-1">
                  {o.trend.change !== null && <span className="whitespace-nowrap tabular-nums">{points(o.trend.change)}</span>}
                  <TrendTags trend={o.trend} />
                </span>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

/** On a phone the last six periods under each name; the owner's own page has them all. */
function Narrow({ rows, data, date }: { rows: TrendOwner[]; data: Trends; date?: string }) {
  const { periodType: type, periods } = data;
  const from = Math.max(0, periods.length - 6);
  return (
    <ul className="divide-y sm:hidden">
      {rows.map((o) => (
        <li key={`${o.level} ${o.owner.id}`}>
          <Link to={address(o, type, date)} className="block space-y-2 px-4 py-3">
            <span className="flex items-start justify-between gap-2">
              <span className="min-w-0">
                <span className="block truncate text-sm font-medium">{o.owner.name}</span>
                <span className="block truncate text-xs text-muted-foreground">{underName(o)}</span>
              </span>
              {o.trend.change !== null && <span className="whitespace-nowrap text-sm tabular-nums">{points(o.trend.change)}</span>}
            </span>
            <TrendTags trend={o.trend} />
            <span className="grid grid-cols-6 gap-1">
              {o.results.slice(from).map((r, i) => {
                const p = periods[from + i];
                return (
                  <span key={p.startDate} className="min-w-0 text-center">
                    <span className="block truncate text-[10px] text-muted-foreground">{shortPeriod(type, p.startDate, p.endDate)}</span>
                    <Result value={r} className="w-full min-w-0 px-0.5 text-center text-[11px]" />
                  </span>
                );
              })}
            </span>
          </Link>
        </li>
      ))}
    </ul>
  );
}

/** Why goals were missed, the most frequent reason first (TRD-8). */
function Reasons({ data, kpi, onKpi }: { data: Trends; kpi: string; onKpi: (id?: string) => void }) {
  const { periodType: type, periods, reasons, kpis, missed } = data;
  return (
    <Card>
      <CardHeader className="flex flex-row flex-wrap items-start justify-between gap-2 space-y-0 pb-3">
        <div>
          <CardTitle className="text-base">{tx('Why goals were missed')}</CardTitle>
          <p className="text-xs text-muted-foreground">{tx('{{n}} goals were missed in these periods. Each has one main reason.', { n: missed })}</p>
        </div>
        {(!!kpi || kpis.length > 1) && (
          <FilterSelect value={kpi} onChange={(v) => onKpi(v || undefined)} allLabel={tx('Every KPI')} className="w-56 max-w-full"
            options={withChosen(kpis.map((k) => ({ value: k.id, label: `${tx(k.name)} (${k.count})` })), kpi, tx('KPI'))} />
        )}
      </CardHeader>
      <CardContent>
        <RankedBars limit={12} emptyText={tx('No goal was missed in these periods.')}
          rows={reasons.map((r) => ({
            key: r.id, label: tx(r.name), value: r.count, display: String(r.count),
            sub: r.kpis.slice(0, 3).map((k) => `${tx(k.name)} (${k.count})`).join(' · '),
          }))} />
        <DataDetails heads={[tx('Reason'), ...periods.map((p) => shortPeriod(type, p.startDate, p.endDate))]}
          rows={reasons.map((r) => [tx(r.name), ...r.byPeriod])} />
      </CardContent>
    </Card>
  );
}
