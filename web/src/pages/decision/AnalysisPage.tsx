import { useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { ArrowLeft } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import {
  useAllocate, useGoalSeek, useMonteCarlo, useRunMonteCarlo, useSensitivity,
  type AllocationResult, type AnalysisMetric, type DistKind, type GoalSeekResult, type Lever, type McResult, type McVariable, type SensitivityResult,
} from '@/features/decision/api';
import { NativeSelect, amount, driverLabel, useDecisionRights } from './shared';

const LEVERS: Lever[] = ['volume_pct', 'price_pct', 'deductions_pts', 'unit_cost_pct', 'fixed_cost_pct'];
const input = 'h-9 w-full rounded-md border bg-background px-2 text-sm';
const fmt = (v: number, d = 2) => v.toLocaleString(undefined, { maximumFractionDigits: d });

function metricName(m: AnalysisMetric): string {
  return m === 'net_profit' ? tx('Net profit') : m === 'gross_profit' ? tx('Gross profit') : tx('Net revenue');
}

function leverName(l: Lever | 'inflation_pct'): string {
  return l === 'inflation_pct' ? tx('Inflation (%): unit and fixed costs') : driverLabel(l);
}


/** A small visible caption over an input whose value would otherwise hide what it is. */
function Cap({ text, className, children }: { text: string; className?: string; children: ReactNode }) {
  return <label className={`flex flex-col gap-1 text-xs text-muted-foreground ${className ?? ''}`}><span>{text}</span>{children}</label>;
}

function Section({ title, hint, children }: { title: string; hint: string; children: ReactNode }) {
  return (
    <section className="space-y-3 rounded-xl border p-4">
      <div>
        <h2 className="font-medium">{title}</h2>
        <p className="text-sm text-muted-foreground">{hint}</p>
      </div>
      {children}
    </section>
  );
}

function Common({ metric, setMetric, horizon, setHorizon }: { metric: AnalysisMetric; setMetric: (m: AnalysisMetric) => void; horizon: number; setHorizon: (h: number) => void }) {
  return (
    <div className="flex flex-wrap gap-3">
      <NativeSelect label={tx('Figure')} value={metric} onChange={(v) => setMetric(v as AnalysisMetric)}>
        {(['net_profit', 'gross_profit', 'net_revenue'] as AnalysisMetric[]).map((m) => <option key={m} value={m}>{metricName(m)}</option>)}
      </NativeSelect>
      <NativeSelect label={tx('Horizon')} value={String(horizon)} onChange={(v) => setHorizon(Number(v))}>
        {[3, 6, 12, 24].map((h) => <option key={h} value={h}>{`${h} ${tx('months')}`}</option>)}
      </NativeSelect>
    </div>
  );
}

function LeverPicker({ picked, setPicked }: { picked: Lever[]; setPicked: (l: Lever[]) => void }) {
  return (
    <fieldset className="flex flex-wrap gap-3 text-sm">
      <legend className="sr-only">{tx('Levers')}</legend>
      {LEVERS.map((l) => (
        <label key={l} className="inline-flex items-center gap-1.5">
          <input type="checkbox" checked={picked.includes(l)} onChange={(e) => setPicked(e.target.checked ? [...picked, l] : picked.filter((x) => x !== l))} />
          {leverName(l)}
        </label>
      ))}
    </fieldset>
  );
}

function GoalSeek() {
  const run = useGoalSeek();
  const [metric, setMetric] = useState<AnalysisMetric>('net_profit');
  const [horizon, setHorizon] = useState(12);
  const [target, setTarget] = useState('');
  const [picked, setPicked] = useState<Lever[]>(['volume_pct', 'price_pct', 'fixed_cost_pct']);
  const [res, setRes] = useState<GoalSeekResult | null>(null);
  const go = () => run.mutateAsync({ metric, target: Number(target), horizonMonths: horizon, levers: picked.map((type) => ({ type })) })
    .then(setRes, (err) => notify.error(apiMessage(err, tx('Could not work it out'))));
  const pathName = (k: string) => (k === 'all' ? tx('All levers together') : k === 'revenue' ? tx('Revenue levers only') : tx('Cost levers only'));
  return (
    <Section title={tx('Goal seek')} hint={tx('What would each lever need to be to reach a target? Each lever is moved alone, then together by the same share of its range.')}>
      <Common metric={metric} setMetric={setMetric} horizon={horizon} setHorizon={setHorizon} />
      <label className="block max-w-xs space-y-1 text-sm">
        <span>{`${tx('Target')} (${metricName(metric)}, ${horizon} ${tx('months')})`}</span>
        <input type="number" step="any" className={input} value={target} onChange={(e) => setTarget(e.target.value)} />
      </label>
      <LeverPicker picked={picked} setPicked={setPicked} />
      <button type="button" className="h-9 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50" disabled={target === '' || picked.length === 0 || run.isPending} onClick={() => void go()}>{tx('Work it out')}</button>
      {res && (
        <div className="space-y-3 text-sm">
          <p className="text-muted-foreground">{`${tx('Without changes')}: ${amount(res.baseline)} · ${tx('Target')}: ${amount(res.target)}`}</p>
          <ul className="space-y-1">{res.levers.map((l) => (
            <li key={l.type} className="flex flex-wrap justify-between gap-2 rounded-md bg-muted/40 px-2 py-1">
              <span>{leverName(l.type)}</span>
              <span className="tabular-nums">
                {l.status === 'reached' ? `${fmt(l.value)}` : `${tx('Out of reach; closest')} ${fmt(l.value)} → ${amount(l.metric)}`}
                {l.roots.length > 1 && ` (${tx('also')} ${l.roots.filter((r) => r !== l.value).map((r) => fmt(r)).join(', ')})`}
              </span>
            </li>
          ))}</ul>
          <ul className="space-y-1">{res.paths.map((p) => (
            <li key={p.key} className="rounded-md border px-2 py-1">
              <span className="font-medium">{pathName(p.key)}</span>{': '}
              {Object.entries(p.values).map(([k, v]) => `${leverName(k as Lever)} ${fmt(v)}`).join(' · ')}
              {p.status === 'closest' && ` — ${tx('out of reach; closest')} ${amount(p.metric)}`}
            </li>
          ))}</ul>
        </div>
      )}
    </Section>
  );
}

function Tornado() {
  const run = useSensitivity();
  const [metric, setMetric] = useState<AnalysisMetric>('net_profit');
  const [horizon, setHorizon] = useState(12);
  const [res, setRes] = useState<SensitivityResult | null>(null);
  const go = () => run.mutateAsync({ metric, horizonMonths: horizon, levers: LEVERS.map((type) => ({ type })) })
    .then(setRes, (err) => notify.error(apiMessage(err, tx('Could not work it out'))));
  const max = res ? Math.max(1, ...res.rows.map((r) => Math.max(Math.abs(r.low - res.baseline), Math.abs(r.high - res.baseline)))) : 1;
  return (
    <Section title={tx('Sensitivity')} hint={tx('How much each lever moves the result when it goes down and up by its usual step (10 %, discounts 2 points). The longest bar matters most.')}>
      <Common metric={metric} setMetric={setMetric} horizon={horizon} setHorizon={setHorizon} />
      <button type="button" className="h-9 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50" disabled={run.isPending} onClick={() => void go()}>{tx('Work it out')}</button>
      {res && (
        <div className="space-y-2 text-sm">
          <p className="text-muted-foreground">{`${tx('Without changes')}: ${amount(res.baseline)}`}</p>
          {res.rows.map((r) => {
            const lo = ((r.low - res.baseline) / max) * 50;
            const hi = ((r.high - res.baseline) / max) * 50;
            const left = 50 + Math.min(lo, hi, 0);
            const width = Math.abs(hi - lo);
            return (
              <div key={r.type} className="space-y-0.5">
                <div className="flex justify-between gap-2 text-xs"><span>{`${leverName(r.type)} ±${fmt(r.delta, 1)}`}</span><span className="tabular-nums">{`${amount(r.low)} … ${amount(r.high)}`}</span></div>
                <div className="relative h-3 rounded bg-muted" aria-hidden>
                  <div className="absolute inset-y-0 bg-sky-500/70" style={{ insetInlineStart: `${left}%`, width: `${width}%` }} />
                  <div className="absolute inset-y-0 w-px bg-foreground/60" style={{ insetInlineStart: '50%' }} />
                </div>
              </div>
            );
          })}
        </div>
      )}
    </Section>
  );
}

interface VarRow { key: Lever | 'inflation_pct'; dist: DistKind; a: string; b: string; c: string }

function MonteCarlo() {
  const last = useMonteCarlo();
  const run = useRunMonteCarlo();
  const [metric, setMetric] = useState<AnalysisMetric>('net_profit');
  const [horizon, setHorizon] = useState(12);
  const [iterations, setIterations] = useState(2000);
  const [seed, setSeed] = useState(1);
  const [rho, setRho] = useState('0');
  const [vars, setVars] = useState<VarRow[]>([
    { key: 'volume_pct', dist: 'triangular', a: '-15', b: '0', c: '10' },
    { key: 'price_pct', dist: 'normal', a: '0', b: '3', c: '' },
  ]);
  const toVar = (v: VarRow): McVariable => {
    const n = (s: string) => (s === '' ? undefined : Number(s));
    switch (v.dist) {
      case 'triangular': return { key: v.key, dist: v.dist, min: n(v.a), mode: n(v.b), max: n(v.c) };
      case 'uniform': return { key: v.key, dist: v.dist, min: n(v.a), max: n(v.c) };
      case 'lognormal': return { key: v.key, dist: v.dist, mode: n(v.a), sd: n(v.b) };
      default: return { key: v.key, dist: 'normal', mean: n(v.a), sd: n(v.b) };
    }
  };
  const go = () => {
    const r = Number(rho);
    const correlations = vars.length === 2 && r !== 0 ? [[1, r], [r, 1]] : undefined;
    run.mutateAsync({ metric, horizonMonths: horizon, iterations, seed, variables: vars.map(toVar), correlations })
      .then(() => notify.success(tx('The simulation is running; this page updates when it is ready.')), (err) => notify.error(apiMessage(err, tx('Could not start the simulation'))));
  };
  const job = last.data;
  const res = job?.status === 'done' ? (job.result as unknown as McResult) : null;
  const peak = res ? Math.max(1, ...res.histogram) : 1;
  const labels = (d: DistKind): [string, string, string | null] =>
    d === 'triangular' ? [tx('Lowest'), tx('Most likely'), tx('Highest')] : d === 'uniform' ? [tx('Lowest'), '', tx('Highest')] : d === 'lognormal' ? [tx('Median'), tx('Spread (σ of log)'), null] : [tx('Mean'), tx('Standard deviation'), null];
  return (
    <Section title={tx('Monte Carlo')} hint={tx('Draws the uncertain levers thousands of times and shows the range of results. The same seed gives the same answer. A price change moves volume only through an elasticity you enter elsewhere; inflation raises unit and fixed costs together.')}>
      <Common metric={metric} setMetric={setMetric} horizon={horizon} setHorizon={setHorizon} />
      {vars.map((v, i) => {
        const [la, lb, lc] = labels(v.dist);
        const set = (patch: Partial<VarRow>) => setVars(vars.map((x, k) => (k === i ? { ...x, ...patch } : x)));
        return (
          <div key={i} className="grid gap-2 rounded-md bg-muted/30 p-2 sm:grid-cols-5">
            <NativeSelect label={tx('Lever')} value={v.key} onChange={(k) => set({ key: k as VarRow['key'] })}>
              {[...LEVERS, 'inflation_pct' as const].map((l) => <option key={l} value={l}>{leverName(l)}</option>)}
            </NativeSelect>
            <NativeSelect label={tx('Distribution')} value={v.dist} onChange={(d) => set({ dist: d as DistKind })}>
              <option value="triangular">{tx('Triangular')}</option>
              <option value="normal">{tx('Normal')}</option>
              <option value="uniform">{tx('Uniform')}</option>
              <option value="lognormal">{tx('Lognormal')}</option>
            </NativeSelect>
            <Cap text={la}><input type="number" step="any" className={input} aria-label={la} placeholder={la} value={v.a} onChange={(e) => set({ a: e.target.value })} /></Cap>
            {lb ? <Cap text={lb}><input type="number" step="any" className={input} aria-label={lb} placeholder={lb} value={v.b} onChange={(e) => set({ b: e.target.value })} /></Cap> : <span />}
            {lc ? <Cap text={lc}><input type="number" step="any" className={input} aria-label={lc} placeholder={lc} value={v.c} onChange={(e) => set({ c: e.target.value })} /></Cap> : <span />}
          </div>
        );
      })}
      <div className="flex flex-wrap gap-3 text-sm">
        {vars.length < 4 && <button type="button" className="text-primary hover:underline" onClick={() => setVars([...vars, { key: 'unit_cost_pct', dist: 'normal', a: '0', b: '5', c: '' }])}>{tx('Add a lever')}</button>}
        {vars.length > 1 && <button type="button" className="text-primary hover:underline" onClick={() => setVars(vars.slice(0, -1))}>{tx('Remove the last')}</button>}
      </div>
      <div className="grid gap-3 sm:grid-cols-3">
        <label className="space-y-1 text-sm"><span>{tx('Draws')}</span><input type="number" min={100} max={10000} className={input} value={iterations} onChange={(e) => setIterations(Number(e.target.value))} /></label>
        <label className="space-y-1 text-sm"><span>{tx('Seed')}</span><input type="number" className={input} value={seed} onChange={(e) => setSeed(Number(e.target.value))} /></label>
        {vars.length === 2 && <label className="space-y-1 text-sm"><span>{tx('Correlation of the two (−1 to 1)')}</span><input type="number" step="0.1" min={-1} max={1} className={input} value={rho} onChange={(e) => setRho(e.target.value)} /></label>}
      </div>
      <button type="button" className="h-9 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50" disabled={run.isPending || job?.status === 'queued' || job?.status === 'running'} onClick={go}>{tx('Run the simulation')}</button>
      {(job?.status === 'queued' || job?.status === 'running') && <p className="text-sm text-muted-foreground">{tx('Running…')}</p>}
      {job?.status === 'failed' && <p className="text-sm text-destructive">{job.error ?? tx('The simulation failed.')}</p>}
      {res && (
        <div className="space-y-2 text-sm">
          <div className="grid gap-2 sm:grid-cols-4">
            <Stat label={tx('Without changes')} value={amount(res.baseline)} />
            <Stat label={tx('Pessimistic (P10)')} value={amount(res.p10)} />
            <Stat label={tx('Median (P50)')} value={amount(res.p50)} />
            <Stat label={tx('Optimistic (P90)')} value={amount(res.p90)} />
            <Stat label={tx('Chance of a loss')} value={`${fmt(res.chanceOfLoss * 100, 1)} %`} />
            <Stat label={tx('Chance cash falls below the minimum')} value={`${fmt(res.chanceCashBelowMinimum * 100, 1)} %`} />
          </div>
          <div className="flex h-24 items-end gap-0.5" aria-label={tx('Spread of results')}>
            {res.histogram.map((h, i) => <div key={i} className="flex-1 bg-sky-500/70" style={{ height: `${(h / peak) * 100}%` }} title={`${amount(res.histogramFrom + i * res.histogramStep)}: ${h}`} />)}
          </div>
          <p className="text-xs text-muted-foreground">{`${res.iterations} ${tx('draws')} · ${tx('seed')} ${res.seed} · ${metricName(res.metric)}, ${res.horizonMonths} ${tx('months')} · ${tx('cash')}: ${tx('starting cash plus net profit month by month')}`}</p>
        </div>
      )}
    </Section>
  );
}

function Stat({ label, value }: { label: string; value: string }) {
  return <div className="rounded-md bg-muted/40 p-2"><p className="text-xs text-muted-foreground">{label}</p><p className="font-medium tabular-nums">{value}</p></div>;
}

interface OptRow { key: string; label: string; points: string; min: string; max: string; downside: string }

function Allocation() {
  const run = useAllocate();
  const [capital, setCapital] = useState('');
  const [useCash, setUseCash] = useState(true);
  const [floor, setFloor] = useState('');
  const [rows, setRows] = useState<OptRow[]>([
    { key: 'stock', label: tx('Inventory'), points: '', min: '', max: '', downside: '0.1' },
    { key: 'marketing', label: tx('Marketing'), points: '', min: '', max: '', downside: '0.5' },
  ]);
  const [res, setRes] = useState<AllocationResult | null>(null);
  const parse = (s: string): Array<[number, number]> => s.split(/[;\n]/).map((p) => p.split(/[:,]/).map((x) => Number(x.trim()))).filter((p) => p.length === 2 && p.every(Number.isFinite)) as Array<[number, number]>;
  const go = () => run.mutateAsync({
    capital: Number(capital), useCash, p10Floor: floor === '' ? undefined : Number(floor),
    options: rows.map((r) => ({ key: r.key, label: r.label, curve: parse(r.points), min: r.min === '' ? undefined : Number(r.min), max: r.max === '' ? undefined : Number(r.max), downside: r.downside === '' ? undefined : Number(r.downside) })),
  }).then(setRes, (err) => notify.error(apiMessage(err, tx('Could not work it out'))));
  return (
    <Section title={tx('Capital allocation')} hint={tx('Split money between options by the return you expect from each amount. Enter each option\'s curve as amount:return pairs, e.g. 1000:300; 5000:1200. Downside = share of the return that may not come (for the cautious P10 figure).')}>
      <div className="grid gap-3 sm:grid-cols-3">
        <label className="space-y-1 text-sm"><span>{tx('Money to invest')}</span><input type="number" min={0} className={input} value={capital} onChange={(e) => setCapital(e.target.value)} /></label>
        <label className="space-y-1 text-sm"><span>{tx('Cautious return at least (P10, optional)')}</span><input type="number" className={input} value={floor} onChange={(e) => setFloor(e.target.value)} /></label>
        <label className="inline-flex items-center gap-2 self-end pb-2 text-sm"><input type="checkbox" checked={useCash} onChange={(e) => setUseCash(e.target.checked)} />{tx('Keep the minimum cash')}</label>
      </div>
      {rows.map((r, i) => {
        const set = (patch: Partial<OptRow>) => setRows(rows.map((x, k) => (k === i ? { ...x, ...patch } : x)));
        return (
          <div key={i} className="grid gap-2 rounded-md bg-muted/30 p-2 sm:grid-cols-6">
            <Cap text={tx('Option')}><input className={input} aria-label={tx('Option')} value={r.label} onChange={(e) => set({ label: e.target.value })} /></Cap>
            <Cap text={tx('Return curve')} className="sm:col-span-2"><input className={input} aria-label={tx('Return curve')} placeholder="1000:300; 5000:1200" value={r.points} onChange={(e) => set({ points: e.target.value })} /></Cap>
            <Cap text={tx('Minimum')}><input type="number" className={input} aria-label={tx('Minimum')} placeholder={tx('Minimum')} value={r.min} onChange={(e) => set({ min: e.target.value })} /></Cap>
            <Cap text={tx('Maximum')}><input type="number" className={input} aria-label={tx('Maximum')} placeholder={tx('Maximum')} value={r.max} onChange={(e) => set({ max: e.target.value })} /></Cap>
            <Cap text={tx('Downside')}><input type="number" step="0.05" min={0} max={1} className={input} aria-label={tx('Downside')} placeholder={tx('Downside')} value={r.downside} onChange={(e) => set({ downside: e.target.value })} /></Cap>
          </div>
        );
      })}
      <div className="flex flex-wrap gap-3 text-sm">
        {rows.length < 12 && <button type="button" className="text-primary hover:underline" onClick={() => setRows([...rows, { key: `option${rows.length + 1}`, label: `${tx('Option')} ${rows.length + 1}`, points: '', min: '', max: '', downside: '0' }])}>{tx('Add an option')}</button>}
        {rows.length > 1 && <button type="button" className="text-primary hover:underline" onClick={() => setRows(rows.slice(0, -1))}>{tx('Remove the last')}</button>}
      </div>
      <button type="button" className="h-9 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50" disabled={!capital || run.isPending} onClick={() => void go()}>{tx('Work it out')}</button>
      {res && (
        <div className="space-y-2 text-sm">
          {res.result.status === 'infeasible' && <p className="text-destructive">{tx('No split meets the conditions; the most cautious split is shown.')}</p>}
          {res.available < res.capital && <p className="text-muted-foreground">{`${tx('Only')} ${amount(res.available)} ${tx('can be invested without going below the minimum cash.')}`}</p>}
          <ul className="space-y-1">{Object.entries(res.result.allocation).map(([k, v]) => (
            <li key={k} className="flex justify-between rounded-md bg-muted/40 px-2 py-1"><span>{res.labels[k] ?? k}</span><span className="tabular-nums">{amount(v)}</span></li>
          ))}</ul>
          <p>{`${tx('Expected return')}: ${amount(res.result.expected)} · ${tx('Cautious (P10)')}: ${amount(res.result.p10)} · ${tx('Not invested')}: ${amount(res.result.unallocated)}`}</p>
          <p className="text-xs text-muted-foreground">{res.result.binding === 'capital' ? tx('Limited by the money available.') : res.result.binding === 'curves' ? tx('Every option stops paying more before the money runs out.') : tx('Limited by the cautious-return condition.')}{!res.result.concave && ` ${tx('Some curves pay more per unit at higher amounts; the split was searched step by step.')}`}</p>
        </div>
      )}
    </Section>
  );
}

/** DC-GS, DC-SEN, DC-MC, DC-OPT: Goals and optimization. */
export function AnalysisPage() {
  const rights = useDecisionRights();
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex items-center gap-3">
        <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
        <div>
          <h1 className="text-xl font-semibold">{tx('Goals and optimization')}</h1>
          <p className="text-sm text-muted-foreground">{tx('Worked out on today\'s books with the simulation engine. Nothing here is saved or posted; register a decision to keep a plan.')}</p>
        </div>
      </header>
      {!rights.simulate && <p className="rounded-xl border p-3 text-sm text-muted-foreground">{tx('You need the simulate permission to work these out.')}</p>}
      {rights.simulate && (
        <>
          <GoalSeek />
          <Tornado />
          <MonteCarlo />
          <Allocation />
        </>
      )}
    </div>
  );
}
