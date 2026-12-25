import { useState } from 'react';
import { Link } from 'react-router';
import { AlertTriangle, ArrowLeft, Loader2, Play, ShieldCheck } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { dateTime } from '@/lib/format';
import { Button } from '@/components/ui/button';
import { ForecastChart, type ForecastRow } from '@/components/ops-dashboard/charts';
import { apiMessage, notify } from '@/lib/notify';
import { Panel } from '@/pages/sales/dashboard/widgets';
import {
  useForecastMonitoring, useForecastRun, useForecasts, useRunForecasts, useVerifyForecast,
  type ForecastSummary, type Reliability,
} from '@/features/decision/api';
import { NativeSelect, Pill, amount, monthLabel, num, pct, useDecisionRights } from './shared';

export function methodLabel(m: string | null | undefined): string {
  switch (m) {
    case 'naive': return tx('Last month repeated');
    case 'seasonal_naive': return tx('Same month last year');
    case 'holt': return tx('Trend (Holt)');
    case 'holt_winters_additive': return tx('Trend and season (Holt-Winters, added)');
    case 'holt_winters_multiplicative': return tx('Trend and season (Holt-Winters, in proportion)');
    default: return m ?? '—';
  }
}

export function reasonText(code: string, benchmark?: string | null): string {
  switch (code) {
    case 'INSUFFICIENT_HISTORY': return tx('Fewer than 7 months of history: no forecast is shown.');
    case 'NO_ACTIVITY': return tx('No activity in the history: no forecast is shown.');
    case 'DATA_GRADE_D': return tx('The books\' data quality is grade D: forecasts are withheld until it is fixed.');
    case 'DATA_GRADE_C': return tx('The books\' data quality is grade C: read with care.');
    case 'SHORT_HISTORY': return tx('Less than two years of history: a seasonal pattern cannot be measured.');
    case 'BENCHMARK_NOT_BEATEN': return `${tx('No method did better than the simple benchmark, so the benchmark is shown')}: ${methodLabel(benchmark)}.`;
    case 'HIGH_ERROR': return tx('In the backtest the error a month ahead was more than half of the actual figures.');
    case 'INTERVALS_TOO_NARROW': return tx('In the backtest fewer than 6 in 10 actual figures fell in the 80 % range: the ranges are probably too narrow.');
    default: return code;
  }
}

function reliabilityPill(r: Reliability) {
  return r === 'ok' ? <Pill tone="good">{tx('Usable')}</Pill>
    : r === 'low' ? <Pill tone="warn">{tx('Low reliability')}</Pill>
      : <Pill tone="muted">{tx('Withheld')}</Pill>;
}

/** The series name in the reader's language; branch, category and product names as they are. */
function seriesLabel(s: { seriesKey: string; label: string }): string {
  const rest = s.label.includes(' — ') ? s.label.split(' — ').slice(1).join(' — ') : '';
  const k = s.seriesKey;
  if (k === 'revenue') return tx('Net revenue');
  if (k === 'gross_profit') return tx('Gross profit');
  if (k === 'net_profit') return tx('Net profit');
  if (k === 'cash') return tx('Cash and bank at month end');
  if (k === 'expense:variable_unit') return tx('Costs — variable per unit');
  if (k === 'expense:variable_revenue') return tx('Costs — variable with revenue');
  if (k === 'expense:fixed') return tx('Costs — fixed');
  if (k === 'expense:step_fixed') return tx('Costs — step fixed');
  if (k.startsWith('revenue:branch:')) return `${tx('Net revenue')} — ${rest}`;
  if (k.startsWith('revenue:category:')) return `${tx('Sales')} — ${rest}`;
  if (k.startsWith('demand:')) return `${tx('Units')} — ${rest}`;
  return s.label;
}

const isUnits = (key: string) => key.startsWith('demand:');

function group(key: string): string {
  if (['revenue', 'gross_profit', 'net_profit', 'cash'].includes(key)) return tx('Company');
  if (key.startsWith('expense:')) return tx('Costs');
  if (key.startsWith('revenue:branch:')) return tx('Branches');
  if (key.startsWith('revenue:category:')) return tx('Product categories');
  return tx('Products');
}

function chartRows(s: ForecastSummary): ForecastRow[] {
  const rows: ForecastRow[] = s.historyMonths.map((m, i) => ({ label: monthLabel(m), actual: num(s.history[i]) }));
  if (rows.length > 0 && s.points.length > 0) {
    // the dashed line starts at the last actual month, so the two lines meet
    const last = rows[rows.length - 1];
    last.point = last.actual;
  }
  for (const p of s.points) {
    rows.push({ label: monthLabel(p.month), point: num(p.point), lo80: num(p.lo80), hi80: num(p.hi80), lo95: num(p.lo95), hi95: num(p.hi95) });
  }
  return rows;
}

function SeriesCard({ s }: { s: ForecastSummary }) {
  const [open, setOpen] = useState(false);
  const one = s.accuracy.find((a) => a.horizon === 1);
  const fmt = (n: number) => (isUnits(s.seriesKey) ? n.toLocaleString(undefined, { maximumFractionDigits: 0 }) : amount(n));
  return (
    <section className="rounded-xl border p-4">
      <header className="mb-2 flex flex-wrap items-start justify-between gap-2">
        <div>
          <h3 className="font-medium">{seriesLabel(s)}</h3>
          <p className="text-xs text-muted-foreground">{s.method ? methodLabel(s.method) : tx('No forecast')}</p>
        </div>
        {reliabilityPill(s.reliability)}
      </header>
      {s.reasons.length > 0 && (
        <ul className="mb-2 space-y-1 text-xs text-amber-900 dark:text-amber-200">
          {s.reasons.map((r) => <li key={r} className="flex gap-1"><AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" aria-hidden />{reasonText(r, s.benchmark)}</li>)}
        </ul>
      )}
      {s.reliability === 'withheld' ? (
        <p className="py-6 text-center text-sm text-muted-foreground">{tx('No figures are shown for this series.')}</p>
      ) : (
        <>
          <ForecastChart data={chartRows(s)} format={fmt} height={200} actualLabel={tx('Actual')} forecastLabel={tx('Forecast')} />
          {one && (
            <p className="mt-2 text-xs text-muted-foreground">
              {`${tx('Backtest, one month ahead')}: ${tx('off by')} ${one.mae == null ? '—' : fmt(num(one.mae))} ${tx('on average')}`}
              {one.wape != null && ` · WAPE ${pct(num(one.wape) * 100)}`}
              {one.mase != null && ` · MASE ${num(one.mase).toFixed(2)}`}
              {one.coverage80 != null && ` · ${tx('in the 80 % range')} ${pct(num(one.coverage80) * 100, 0)}`}
            </p>
          )}
          <button type="button" className="mt-1 text-xs text-primary hover:underline" onClick={() => setOpen((o) => !o)} aria-expanded={open}>
            {open ? tx('Hide details') : tx('How this forecast was made')}
          </button>
          {open && <SeriesDetail id={s.runId} units={isUnits(s.seriesKey)} />}
        </>
      )}
    </section>
  );
}

function SeriesDetail({ id, units }: { id: string; units: boolean }) {
  const detail = useForecastRun(id);
  const verify = useVerifyForecast();
  const [checked, setChecked] = useState<boolean | null>(null);
  const d = detail.data;
  if (detail.isLoading) return <Loader2 className="my-3 h-4 w-4 animate-spin motion-reduce:animate-none" aria-label={tx('Loading')} />;
  if (!d) return null;
  const fmt = (v: unknown) => (v == null ? '—' : units ? num(v).toLocaleString(undefined, { maximumFractionDigits: 1 }) : amount(v, null, 0));
  const chosen = d.result.accuracy.filter((a) => a.chosen);
  return (
    <div className="mt-3 space-y-3 border-t pt-3 text-xs">
      <p className="text-muted-foreground">{`${tx('Each method was tested by forecasting the past from')} ${d.result.backtestOrigins} ${tx('starting months and comparing with what happened.')}`}</p>
      <table className="w-full">
        <thead><tr className="text-muted-foreground"><th className="text-start font-medium">{tx('Method tried')}</th><th className="text-end font-medium">{tx('Average error, 1–3 months ahead')}</th></tr></thead>
        <tbody>{d.result.tried.map((t) => (
          <tr key={t.method} className={cn('border-t border-border/50', t.method === d.summary.method && 'font-medium')}>
            <td className="py-0.5">{methodLabel(t.method)}</td><td className="py-0.5 text-end tabular-nums">{fmt(t.score)}</td>
          </tr>
        ))}</tbody>
      </table>
      <div className="overflow-x-auto">
        <table className="w-full min-w-[28rem]">
          <thead><tr className="text-muted-foreground">
            <th className="text-start font-medium">{tx('Months ahead')}</th><th className="text-end font-medium">{tx('Tests')}</th>
            <th className="text-end font-medium">{tx('Average error')}</th><th className="text-end font-medium">WAPE</th>
            <th className="text-end font-medium">MASE</th><th className="text-end font-medium">{tx('In 80 % range')}</th>
          </tr></thead>
          <tbody>{chosen.map((a) => (
            <tr key={a.horizon} className="border-t border-border/50">
              <td className="py-0.5">{a.horizon}</td><td className="py-0.5 text-end tabular-nums">{a.n}</td>
              <td className="py-0.5 text-end tabular-nums">{fmt(a.mae)}</td>
              <td className="py-0.5 text-end tabular-nums">{a.wape == null ? '—' : pct(num(a.wape) * 100)}</td>
              <td className="py-0.5 text-end tabular-nums">{a.mase == null ? '—' : num(a.mase).toFixed(2)}</td>
              <td className="py-0.5 text-end tabular-nums">{a.coverage80 == null ? '—' : pct(num(a.coverage80) * 100, 0)}</td>
            </tr>
          ))}</tbody>
        </table>
      </div>
      <p className="text-muted-foreground">{tx('MASE below 1 means the method did better than repeating the past; ranges come from the errors of these tests.')}</p>
      <div className="flex flex-wrap items-center gap-2">
        <Button size="sm" variant="outline" disabled={verify.isPending} onClick={() => verify.mutateAsync(id).then((v) => setChecked(v.intact), (err) => notify.error(apiMessage(err, tx('Could not check the forecast'))))}>
          <ShieldCheck className="me-1 h-4 w-4" aria-hidden />{tx('Check it can be reproduced')}
        </Button>
        {checked === true && <span className="text-emerald-700 dark:text-emerald-400">{tx('Same result from the same inputs.')}</span>}
        {checked === false && <span className="text-destructive">{tx('The result could not be reproduced.')}</span>}
        <span className="text-muted-foreground">{`${d.engineVersion} · ${dateTime(d.summary.createdAt)}`}</span>
      </div>
    </div>
  );
}

function Monitoring() {
  const q = useForecastMonitoring();
  const rows = q.data ?? [];
  return (
    <Panel title={tx('Forecast against actual')} hint={tx('Each ended month against the forecast made last before it. Not proof of why a figure moved.')}>
      {rows.length === 0 ? <p className="py-4 text-center text-sm text-muted-foreground">{tx('No forecast month has ended yet.')}</p> : (
        <div className="overflow-x-auto">
          <table className="w-full min-w-[36rem] text-sm">
            <thead><tr className="text-xs text-muted-foreground">
              <th className="pb-1 text-start font-medium">{tx('Series')}</th><th className="pb-1 text-end font-medium">{tx('Months')}</th>
              <th className="pb-1 text-end font-medium">{tx('Average error')}</th><th className="pb-1 text-end font-medium">WAPE</th>
              <th className="pb-1 text-end font-medium">{tx('In 80 % range')}</th><th className="pb-1 text-end font-medium" />
            </tr></thead>
            <tbody>{rows.map((m) => (
              <tr key={m.seriesKey} className="border-t border-border/50">
                <td className="py-1">{seriesLabel(m)}</td>
                <td className="py-1 text-end tabular-nums">{m.months.length}</td>
                <td className="py-1 text-end tabular-nums">{m.mae == null ? '—' : isUnits(m.seriesKey) ? num(m.mae).toFixed(1) : amount(m.mae)}</td>
                <td className="py-1 text-end tabular-nums">{m.wape == null ? '—' : pct(num(m.wape) * 100)}</td>
                <td className="py-1 text-end tabular-nums">{m.coverage80 == null ? '—' : pct(num(m.coverage80) * 100, 0)}</td>
                <td className="py-1 text-end">{m.drift ? <Pill tone="bad">{tx('Off track')}</Pill> : <Pill tone="good">{tx('On track')}</Pill>}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}
    </Panel>
  );
}

/** Forecasts (ADR-S107 DC-3): every series with its range, reliability and backtest; forecast against actual. */
export function ForecastsPage() {
  const rights = useDecisionRights();
  const q = useForecasts();
  const run = useRunForecasts();
  const [horizon, setHorizon] = useState('12');
  const job = q.data?.lastJob ?? null;
  const busy = job?.status === 'queued' || job?.status === 'running';
  const series = q.data?.series ?? [];
  const groups: Array<[string, ForecastSummary[]]> = [];
  for (const s of series) {
    const g = group(s.seriesKey);
    const found = groups.find(([name]) => name === g);
    if (found) found[1].push(s); else groups.push([g, [s]]);
  }

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Forecasts')}</h1>
            <p className="text-sm text-muted-foreground">{tx('Where the figures are heading if nothing changes, with how sure we can be. Forecasts are never mixed with actual figures.')}</p>
          </div>
        </div>
        {rights.simulate && (
          <div className="flex items-center gap-2">
            <NativeSelect label={tx('Months ahead')} value={horizon} onChange={setHorizon} disabled={busy}>
              {['6', '12', '18', '24'].map((h) => <option key={h} value={h}>{`${h} ${tx('months')}`}</option>)}
            </NativeSelect>
            <Button disabled={busy || run.isPending} onClick={() => run.mutateAsync(Number(horizon)).then(
              () => notify.success(tx('Forecasts are being made; this page updates when they are ready.')),
              (err) => notify.error(apiMessage(err, tx('Could not start the forecasts'))))}>
              {busy || run.isPending ? <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" aria-hidden /> : <Play className="me-1 h-4 w-4" aria-hidden />}
              {tx('Run forecasts now')}
            </Button>
          </div>
        )}
      </header>

      <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground" aria-live="polite">
        <Pill tone="warn">{tx('Forecast')}</Pill>
        {busy && <span>{job?.status === 'queued' ? tx('Waiting to start…') : tx('Making forecasts…')}</span>}
        {job?.status === 'done' && job.finishedAt && <span>{`${tx('Last made')} ${dateTime(job.finishedAt)}`}</span>}
        {job?.status === 'failed' && <span className="text-destructive">{`${tx('The last run failed')}: ${job.error ?? ''}`}</span>}
        <span>{tx('Made again every night from complete months only.')}</span>
      </div>

      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('Forecasts could not be loaded.'))}</p>}
      {!q.isLoading && series.length === 0 && !q.isError && (
        <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">{tx('No forecasts yet. Run them now, or wait for tonight\'s run.')}</p>
      )}
      {groups.map(([name, list]) => (
        <section key={name} className="space-y-3">
          <h2 className="text-sm font-semibold text-muted-foreground">{name}</h2>
          <div className="grid grid-cols-1 gap-4 xl:grid-cols-2">{list.map((s) => <SeriesCard key={s.runId} s={s} />)}</div>
        </section>
      ))}
      {series.length > 0 && <Monitoring />}
    </div>
  );
}
