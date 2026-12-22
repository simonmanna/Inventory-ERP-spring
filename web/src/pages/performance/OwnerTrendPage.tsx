import { Link, useParams, useSearchParams } from 'react-router';
import { ArrowLeft } from 'lucide-react';
import { STATUS, TrendChart } from '@/components/ops-dashboard/charts';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import { useOwnerTrend, type Level, type OwnerTrend, type TrendKpi } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { LEVEL_LABEL, figure, measures, percent, periodLabel, shortPeriod } from './perf-format';
import { Note, PeriodPicker } from './perf-ui';
import { Result, TrendTags, rulesText, trendText } from './trend-ui';
import { periodTypeOf } from './TrendsPage';

/** The closed scorecards of one owner side by side: the overall result, and every KPI with its target (TRD-4, TRD-7). */
export function OwnerTrendPage() {
  const { level = '', ownerId = '' } = useParams();
  const [params, setParams] = useSearchParams();
  const type = periodTypeOf(params.get('period'));
  const date = params.get('date') ?? undefined;
  const { data, isLoading, isError, error } = useOwnerTrend({ periodType: type, date, level, ownerId });
  const newest = data?.periodType === type ? data.periods[data.periods.length - 1] : undefined;
  return (
    <div className="space-y-4">
      <Link to={`/performance/trends?${params}`} className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground">
        <ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Trends')}
      </Link>
      {data && (
        <div>
          <h1 className="text-2xl font-bold tracking-tight">{data.owner.name}</h1>
          <p className="text-sm text-muted-foreground">{[LEVEL_LABEL[data.level as Level], data.level !== 'department' && data.department].filter(Boolean).join(' · ')}</p>
        </div>
      )}
      {!isError && (
        <PeriodPicker type={type} date={date ?? newest?.startDate} waiting={!date && !newest}
          onChange={(t, d) => setParams({ period: t, ...(t === type && d ? { date: d } : {}) }, { replace: true })} />
      )}
      {isError && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The figures could not be loaded.'))}</p>}
      {isLoading && <Skeleton className="h-96" />}
      {data && !isError && <Content data={data} />}
    </div>
  );
}

function Content({ data }: { data: OwnerTrend }) {
  const { periodType: type, periods, results, rules, kpis, trend } = data;
  if (results.every((r) => r === null)) {
    return <Note>{tx('No scorecard of these periods is closed yet. A period counts here once its evaluation is approved.')}</Note>;
  }
  const overall = results.map((r) => r?.overall ?? null);
  return (
    <div className="space-y-4">
      <Card>
        <CardHeader className="pb-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <CardTitle className="text-base">{tx('Overall result')}</CardTitle>
            <TrendTags trend={trend} />
          </div>
          <p className="text-sm text-muted-foreground">{trendText(trend, overall, periods, type, rules.averaged)}</p>
        </CardHeader>
        <CardContent className="space-y-4">
          {enough(overall) && (
            <TrendChart kind="line" gaps data={periods.map((p, i) => ({ label: shortPeriod(type, p.startDate, p.endDate), overall: overall[i] }))}
              series={[{ key: 'overall', label: tx('Overall result') }]} format={(n) => percent(n)} axisFormat={(n) => percent(n, 0)}
              reference={{ value: 100, label: tx('Target') }} />
          )}
          <ul className="grid grid-cols-2 gap-2 sm:grid-cols-4 xl:grid-cols-6">
            {periods.map((p, i) => {
              const r = results[i];
              const body = (
                <>
                  <span className="block truncate text-xs text-muted-foreground">{periodLabel(type, p.startDate, p.endDate)}</span>
                  <Result value={r?.overall ?? null} className="mt-1 text-sm" />
                  <span className="mt-0.5 block truncate text-xs text-muted-foreground" title={r?.rating ? tx(r.rating) : undefined}>
                    {r ? (r.rating ? tx(r.rating) : '—') : tx('Not closed')}
                  </span>
                </>
              );
              const box = 'block rounded-lg border p-2.5';
              return (
                <li key={p.startDate}>
                  {r ? <Link to={`/performance/scorecards/${r.scorecardId}`} className={`${box} transition-colors hover:border-primary/50`}>{body}</Link>
                    : <div className={`${box} border-dashed`}>{body}</div>}
                </li>
              );
            })}
          </ul>
          <p className="text-xs text-muted-foreground">{rulesText(rules)}</p>
        </CardContent>
      </Card>
      <div className="grid gap-4 lg:grid-cols-2">
        {kpis.map((k) => <KpiCard key={`${k.kpiId} ${measures(k)}`} kpi={k} data={data} />)}
      </div>
    </div>
  );
}

/** A line needs two points. */
const enough = (values: (number | null)[]) => values.filter((v) => v !== null).length > 1;

function KpiCard({ kpi, data }: { kpi: TrendKpi; data: OwnerTrend }) {
  const { periodType: type, periods } = data;
  const heads = periods.map((p) => shortPeriod(type, p.startDate, p.endDate));
  const achieved = kpi.points.map((p) => p?.achievement ?? null);
  return (
    <Card>
      <CardHeader className="pb-2">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <CardTitle className="text-base">{tx(kpi.name)}</CardTitle>
          <TrendTags trend={kpi.trend} />
        </div>
        <p className="text-xs text-muted-foreground">{[measures(kpi), kpi.lowerIsBetter && tx('Lower is better')].filter(Boolean).join(' · ')}</p>
      </CardHeader>
      <CardContent className="space-y-3">
        {enough(kpi.points.map((p) => p?.actual ?? null)) && (
          <TrendChart kind="line" gaps height={200} data={kpi.points.map((p, i) => ({ label: heads[i], actual: p?.actual ?? null, target: p?.target ?? null }))}
            series={[{ key: 'actual', label: tx('Actual') }, { key: 'target', label: tx('Target'), color: STATUS.neutral }]}
            format={(n) => figure(n, kpi)} axisFormat={(n) => n.toLocaleString(undefined, { notation: 'compact' })} />
        )}
        <div className="overflow-x-auto">
          <table className="w-full text-xs tabular-nums">
            <thead>
              <tr className="text-muted-foreground">
                <th scope="col" className="pb-1 pe-3 text-start font-medium">{tx('Period')}</th>
                <th scope="col" className="pb-1 pe-3 text-end font-medium">{tx('Target')}</th>
                <th scope="col" className="pb-1 pe-3 text-end font-medium">{tx('Actual')}</th>
                <th scope="col" className="pb-1 text-end font-medium">{tx('Achievement')}</th>
              </tr>
            </thead>
            <tbody>
              {kpi.points.map((p, i) => p && (
                <tr key={periods[i].startDate} className="border-t">
                  <td className="whitespace-nowrap py-1 pe-3">{heads[i]}</td>
                  <td className="py-1 pe-3 text-end">{figure(p.target, kpi)}</td>
                  <td className="py-1 pe-3 text-end">{p.actual === null ? tx('No data') : figure(p.actual, kpi)}</td>
                  <td className="py-1 text-end"><Result value={achieved[i]} /></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </CardContent>
    </Card>
  );
}
