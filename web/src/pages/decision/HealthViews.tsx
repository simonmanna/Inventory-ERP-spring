import { useState } from 'react';
import { Link } from 'react-router';
import { Loader2 } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { Button } from '@/components/ui/button';
import { apiMessage, notify } from '@/lib/notify';
import { Panel } from '@/pages/sales/dashboard/widgets';
import { useHealth, useHealthWeights, useSetHealthWeights, type HealthArea, type HealthKpi } from '@/features/decision/api';
import { monthLabel, num } from './shared';

export const AREAS = ['financial', 'sales', 'inventory', 'customer', 'operational', 'supplier', 'growth'];

export function areaLabel(a: string): string {
  switch (a) {
    case 'financial': return tx('Financial');
    case 'sales': return tx('Sales');
    case 'inventory': return tx('Inventory');
    case 'customer': return tx('Customers');
    case 'operational': return tx('Operations');
    case 'supplier': return tx('Suppliers');
    case 'growth': return tx('Growth');
    default: return a;
  }
}

export function kpiName(key: string): string {
  switch (key) {
    case 'netMargin': return tx('Net margin, last 3 months');
    case 'runwayMonths': return tx('Months of cash at the current loss');
    case 'grossMargin': return tx('Gross margin, last 3 months');
    case 'revenueGrowth': return tx('Revenue growth');
    case 'slowStockShare': return tx('Stock value not selling or slow');
    case 'stockoutShare': return tx('Main products about to run out');
    case 'overdueReceivablesShare': return tx('Receivables overdue');
    case 'riskyRevenueShare': return tx('Sales to customers at high payment risk');
    case 'lapsedCustomerShare': return tx('Customers who stopped buying');
    case 'dataQuality': return tx('Quality of the books');
    case 'opexRatio': return tx('Expenses as a share of revenue');
    case 'overduePayablesShare': return tx('Supplier bills overdue');
    case 'profitGrowth': return tx('Profit growth, 3 months on the 3 before');
    case 'newCustomerShare': return tx('New customers');
    default: return key;
  }
}

function noteText(n: string | null): string | null {
  switch (n) {
    case null: return null;
    case 'NO_DATA': return tx('No data yet');
    case 'NO_REVENUE': return tx('No revenue in the last 3 months');
    case 'SHORT_HISTORY': return tx('Not enough months yet');
    case 'BASE_NOT_POSITIVE': return tx('The earlier figure was zero or negative');
    case 'NOTHING_OWED': return tx('Nothing is owed');
    case 'NO_CASH': return tx('No cash left');
    case 'NOT_BURNING_CASH': return tx('Not losing money');
    case 'VS_LAST_YEAR': return tx('Against the same months last year');
    case 'VS_PREVIOUS_3_MONTHS': return tx('Against the 3 months before');
    default: return n.startsWith('GRADE_') ? `${tx('Grade')} ${n.slice(6)}` : n;
  }
}

function kpiValue(k: HealthKpi): string {
  if (k.value == null) return '—';
  const v = num(k.value);
  if (k.unit === 'percent') return `${v.toLocaleString(undefined, { maximumFractionDigits: 1 })} %`;
  if (k.unit === 'months') return v >= 99 ? '∞' : v.toLocaleString(undefined, { maximumFractionDigits: 1 });
  return v.toLocaleString(undefined, { maximumFractionDigits: 0 });
}

const tone = (s: number) => (s >= 70 ? 'bg-emerald-500' : s >= 40 ? 'bg-amber-500' : 'bg-red-500');

function Ring({ value }: { value: number | null }) {
  const r = 26;
  const c = 2 * Math.PI * r;
  const color = value == null ? 'text-muted-foreground' : value >= 70 ? 'text-emerald-600' : value >= 40 ? 'text-amber-600' : 'text-red-600';
  return (
    <div className={`relative h-20 w-20 shrink-0 ${color}`}>
      <svg viewBox="0 0 64 64" className="h-20 w-20 -rotate-90" aria-hidden>
        <circle cx="32" cy="32" r={r} fill="none" stroke="currentColor" strokeOpacity={0.15} strokeWidth="7" />
        {value != null && <circle cx="32" cy="32" r={r} fill="none" stroke="currentColor" strokeWidth="7" strokeLinecap="round" strokeDasharray={`${(Math.min(100, Math.max(0, value)) / 100) * c} ${c}`} />}
      </svg>
      <span className="absolute inset-0 flex items-center justify-center text-lg font-semibold tabular-nums text-foreground">{value == null ? '—' : Math.round(value)}</span>
    </div>
  );
}

function AreaRow({ a, open, onToggle, values }: { a: HealthArea; open: boolean; onToggle: () => void; values: boolean }) {
  const s = a.score == null ? null : num(a.score);
  return (
    <li>
      <button type="button" onClick={onToggle} aria-expanded={open} className="flex w-full items-center gap-3 py-1 text-start text-sm">
        <span className="w-28 shrink-0">{areaLabel(a.area)}</span>
        <span className="h-2 flex-1 overflow-hidden rounded-full bg-muted">
          {s != null && <span className={`block h-2 rounded-full ${tone(s)}`} style={{ width: `${s}%` }} />}
        </span>
        <span className="w-10 text-end tabular-nums">{s == null ? '—' : Math.round(s)}</span>
      </button>
      {open && (
        <table className="mb-2 ms-28 w-[calc(100%-7rem)] text-xs">
          <tbody>{a.kpis.map((k) => (
            <tr key={k.key} className="border-t border-border/50">
              <td className="py-1">{kpiName(k.key)}{noteText(k.note) && <span className="block text-muted-foreground">{noteText(k.note)}</span>}</td>
              {values && <td className="py-1 text-end tabular-nums">{kpiValue(k)}</td>}
              <td className="py-1 text-end tabular-nums text-muted-foreground">{`${tx('poor')} ${num(k.poor)} · ${tx('good')} ${num(k.good)}`}</td>
              <td className="w-10 py-1 text-end tabular-nums font-medium">{k.score == null ? '—' : Math.round(num(k.score))}</td>
            </tr>
          ))}</tbody>
        </table>
      )}
    </li>
  );
}

/** DC-HLT: the Business Health Scorecard panel of the overview. */
export function HealthPanel() {
  const q = useHealth();
  const [open, setOpen] = useState<string | null>(null);
  const h = q.data;
  if (q.isLoading) return <Panel title={tx('Business health')}><Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" aria-label={tx('Loading')} /></Panel>;
  if (!h || h.areas.length === 0) {
    return (
      <Panel title={tx('Business health')} hint={tx('A rule-based assessment of seven areas, worked out every night.')}>
        <p className="py-4 text-center text-sm text-muted-foreground">{tx('No scorecard yet. It appears after the first nightly run, or run the scores from Demand planning.')}</p>
      </Panel>
    );
  }
  const overall = h.overall == null ? null : num(h.overall);
  const delta = overall != null && h.previous != null ? overall - num(h.previous) : null;
  const weakest = h.weakest.map((w) => h.areas.find((a) => a.area === w)).filter((a): a is HealthArea => !!a);
  return (
    <Panel title={tx('Business health')} hint={`${tx('A rule-based assessment, not a rating.')} ${h.month ? `${tx('Month')}: ${monthLabel(h.month)}` : ''}`}>
      <div className="flex flex-col gap-4 md:flex-row">
        <div className="flex items-center gap-3 md:w-56">
          <Ring value={overall} />
          <div className="text-xs text-muted-foreground">
            <p>{`${tx('Covers')} ${Math.round(num(h.coverage) * 100)} % ${tx('of the weight')}`}</p>
            {delta != null && <p className={delta >= 0 ? 'text-emerald-700 dark:text-emerald-400' : 'text-red-700 dark:text-red-400'}>{`${delta >= 0 ? '+' : ''}${delta.toFixed(1)} ${tx('since')} ${monthLabel(h.previousMonth)}`}</p>}
          </div>
        </div>
        <ul className="flex-1">
          {h.areas.map((a) => <AreaRow key={a.area} a={a} open={open === a.area} onToggle={() => setOpen(open === a.area ? null : a.area)} values={h.valuesVisible} />)}
        </ul>
      </div>
      {weakest.length > 0 && (
        <div className="mt-3 rounded-lg bg-muted/50 p-3 text-xs">
          <p className="mb-1 font-medium">{tx('Weakest areas')}</p>
          <ul className="space-y-1">{weakest.map((a) => {
            const low = a.kpis.filter((k) => k.score != null).sort((x, y) => num(x.score) - num(y.score))[0];
            return <li key={a.area}>{`${areaLabel(a.area)}: ${low ? `${kpiName(low.key)}${h.valuesVisible ? ` (${kpiValue(low)})` : ''}` : ''}`}</li>;
          })}</ul>
          <Link to="/decision/insights" className="mt-2 inline-block text-primary hover:underline">{tx('See the findings behind them')}</Link>
        </div>
      )}
    </Panel>
  );
}

/** DC-HLT-4: the area weights, for decision:configure. */
export function HealthWeightsForm({ canEdit }: { canEdit: boolean }) {
  const q = useHealthWeights();
  const save = useSetHealthWeights();
  const [draft, setDraft] = useState<Record<string, string> | null>(null);
  if (!q.data) return <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" aria-label={tx('Loading')} />;
  const values = draft ?? Object.fromEntries(AREAS.map((a) => [a, String(q.data[a] ?? 0)]));
  const total = AREAS.reduce((s, a) => s + (Number(values[a]) || 0), 0);
  return (
    <form className="space-y-2" onSubmit={(e) => {
      e.preventDefault();
      save.mutateAsync(Object.fromEntries(AREAS.map((a) => [a, Number(values[a]) || 0]))).then(
        () => { setDraft(null); notify.success(tx('Weights saved')); },
        (err) => notify.error(apiMessage(err, tx('Could not save'))));
    }}>
      {AREAS.map((a) => (
        <label key={a} className="flex items-center justify-between gap-3 text-sm">
          <span>{areaLabel(a)}</span>
          <input type="number" min={0} max={100} step={1} inputMode="numeric" disabled={!canEdit} value={values[a]}
            onChange={(e) => setDraft({ ...values, [a]: e.target.value })} className="w-20 rounded border bg-background px-2 py-1 text-end" />
        </label>
      ))}
      <p className="text-xs text-muted-foreground">{`${tx('Total')} ${total}. ${tx('Each area counts in proportion to its weight; areas without data are left out and the coverage says so.')}`}</p>
      {canEdit && <Button size="sm" type="submit" disabled={save.isPending || total === 0 || draft == null}>{tx('Save weights')}</Button>}
    </form>
  );
}
