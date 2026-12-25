import { Link } from 'react-router';
import { Compass, Loader2, Settings as SettingsIcon, ShieldAlert } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { money } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import { PERMISSIONS } from '@erp/shared';
import { KpiCard, Brief, num, numOrNull, pctText, type BriefItem } from '@/components/ops-dashboard/kit';
import { TrendChart, FlagPill } from '@/components/ops-dashboard/charts';
import { Panel } from '@/pages/sales/dashboard/widgets';
import { compactMoney } from '@/pages/sales/dashboard/utils';
import { HealthPanel } from './HealthViews';
import { useDecisionOverview, type DataQuality, type Finding, type Kpi, type Overview } from '@/features/decision/api';

const GRADE_CLASS: Record<DataQuality['grade'], string> = {
  A: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-500/15 dark:text-emerald-300',
  B: 'bg-sky-100 text-sky-800 dark:bg-sky-500/15 dark:text-sky-300',
  C: 'bg-amber-100 text-amber-800 dark:bg-amber-500/15 dark:text-amber-300',
  D: 'bg-rose-100 text-rose-800 dark:bg-rose-500/15 dark:text-rose-300',
};

function monthLabel(ym: string | null | undefined): string {
  if (!ym) return '—';
  const [y, m] = ym.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, 1)).toLocaleDateString(undefined, { month: 'short', year: 'numeric', timeZone: 'UTC' });
}

/** Labels by key, so every one is a fixed phrase the translations can find. */
function kpiLabel(k: Kpi): string {
  switch (k.key) {
    case 'netRevenue': return tx('Net revenue');
    case 'grossProfit': return tx('Gross profit');
    case 'grossMargin': return tx('Gross margin');
    case 'operatingExpense': return tx('Operating expenses');
    case 'netProfit': return tx('Net profit');
    case 'netMargin': return tx('Net margin');
    case 'cash': return tx('Cash and bank');
    case 'receivables': return tx('Receivables');
    case 'overdueReceivables': return tx('Overdue receivables');
    case 'payables': return tx('Payables');
    case 'stockValue': return tx('Stock value');
    case 'runwayMonths': return tx('Cash runway (months)');
    default: return k.label;
  }
}

function figure(k: Kpi, currency: string | null): string {
  if (k.value == null) return '—';
  if (k.unit === 'percent') return pctText(num(k.value));
  if (k.unit === 'months') return num(k.value).toLocaleString(undefined, { maximumFractionDigits: 1 });
  return money(k.value, currency ?? undefined, 0);
}

function changeLine(k: Kpi): string | undefined {
  const parts: string[] = [];
  const c = numOrNull(k.changePct);
  const ly = numOrNull(k.changeVsLastYearPct);
  if (k.unit === 'percent') {
    const prev = numOrNull(k.previous);
    if (prev != null && k.value != null) parts.push(`${(num(k.value) - prev).toLocaleString(undefined, { maximumFractionDigits: 1, signDisplay: 'always' })} ${tx('pts vs previous month')}`);
  } else if (c != null) {
    parts.push(`${c.toLocaleString(undefined, { maximumFractionDigits: 1, signDisplay: 'always' })}% ${tx('vs previous month')}`);
  }
  if (ly != null && k.unit !== 'percent') parts.push(`${ly.toLocaleString(undefined, { maximumFractionDigits: 1, signDisplay: 'always' })}% ${tx('vs last year')}`);
  return parts.length ? parts.join(' · ') : undefined;
}

/** DC-OV: the manager's short read, from the figures on this page only. */
function briefOf(o: Overview): BriefItem[] {
  const items: BriefItem[] = [];
  const kpi = (key: string) => o.kpis.find((k) => k.key === key);
  const bal = (key: string) => o.balances.find((k) => k.key === key);
  const np = kpi('netProfit');
  if (np && numOrNull(np.value) != null && num(np.value) < 0) items.push({ key: 'loss', tone: 'bad', text: tx('Last month closed with a net loss.') });
  else if (np && numOrNull(np.changePct) != null && num(np.changePct) <= -10) items.push({ key: 'np-down', tone: 'warn', text: tx('Net profit fell by more than 10% against the month before.') });
  else if (np && numOrNull(np.changePct) != null && num(np.changePct) >= 10) items.push({ key: 'np-up', tone: 'good', text: tx('Net profit grew by more than 10% against the month before.') });
  const ar = num(bal('receivables')?.value);
  const overdue = num(bal('overdueReceivables')?.value);
  if (ar > 0 && overdue / ar >= 0.3) items.push({ key: 'overdue', tone: 'warn', text: tx('At least 30% of receivables are overdue.'), to: '/sales/credit' });
  const runway = numOrNull(bal('runwayMonths')?.value);
  if (runway != null && runway < 3) items.push({ key: 'runway', tone: 'bad', text: tx('At the recent average loss, cash lasts less than three months.') });
  if (o.dataQuality.grade === 'C' || o.dataQuality.grade === 'D') items.push({ key: 'dq', tone: 'info', text: tx('Data quality is limited: read trends and comparisons with care.') });
  return items;
}

/** DC-DQ: the server's finding codes in the reader's language; the server's English text is the fallback. */
function findingText(f: Finding): string {
  switch (f.code) {
    case 'HISTORY_SHORT':
      return f.severity === 'critical' ? tx('Fewer than 3 months of posted history: trends and forecasts cannot be calculated')
        : f.severity === 'warning' ? tx('Fewer than 13 months of posted history: no comparison with last year and no seasonal pattern')
          : tx('Fewer than 24 months of posted history: a seasonal pattern rests on one year only');
    case 'HISTORY_GAPS': return tx('Months without any posted entry between the first and the last posting');
    case 'STALE': return `${tx('Days since the last posted entry')}: ${f.count}`;
    case 'FUTURE_POSTINGS': return tx('Posted entries dated after today; they are left out of every figure until their date');
    case 'DRAFT_ENTRIES': return tx('Draft journal entries dated up to today are not in the figures');
    case 'NEGATIVE_STOCK': return tx('Stock lines with a negative quantity');
    case 'UNCOSTED_STOCK': return tx('Stock lines on hand with no cost: stock value and cost of sales are understated');
    case 'OUTLIER_MONTHS': return tx('Months whose net revenue is far from the usual level');
    case 'OPEN_OLD_PERIODS': return tx('Fiscal periods that ended more than 60 days ago are still open: their figures can still change');
    default: return f.message;
  }
}

function DataQualityPanel({ q }: { q: DataQuality }) {
  return (
    <Panel title={tx('Data quality')} hint={tx('Checked before anything is calculated from the books.')}>
      <div className="mb-3 flex items-center gap-3">
        <span className={cn('inline-flex h-10 w-10 items-center justify-center rounded-xl text-lg font-semibold', GRADE_CLASS[q.grade])} aria-label={`${tx('Grade')} ${q.grade}`}>{q.grade}</span>
        <div className="text-sm">
          <div className="font-medium">{q.findings.length === 0 ? tx('No findings') : `${q.findings.length} ${tx('findings')}`}</div>
          <div className="text-xs text-muted-foreground">{`${q.historyMonths} ${tx('months with postings')}`}</div>
        </div>
      </div>
      <ul className="space-y-2">
        {q.findings.map((f) => (
          <li key={f.code} className="flex items-start gap-2 text-sm">
            <FlagPill tone={f.severity === 'critical' ? 'critical' : f.severity === 'warning' ? 'warning' : 'good'}>
              {f.severity === 'critical' ? tx('Critical') : f.severity === 'warning' ? tx('Warning') : tx('Note')}
            </FlagPill>
            <span className="min-w-0 flex-1">
              {findingText(f)}{f.code !== 'STALE' && f.count > 1 ? ` (${f.count})` : ''}
              {f.detail.length > 0 && <span className="block truncate text-xs text-muted-foreground" title={f.detail.join(', ')}>{f.detail.slice(0, 6).join(', ')}{f.detail.length > 6 ? ' …' : ''}</span>}
            </span>
          </li>
        ))}
      </ul>
    </Panel>
  );
}

/** Decision Center overview (ADR-S107 DC-0): where the business stands, from the books only. */
export function DecisionOverviewPage() {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const { data, isLoading, isError } = useDecisionOverview();
  const canConfigure = hasPermission(PERMISSIONS.decision.configure) || hasPermission(PERMISSIONS.decision.finance);

  if (isLoading) {
    return <div className="flex items-center gap-2 p-6 text-sm text-muted-foreground"><Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" />{tx('Loading…')}</div>;
  }
  if (isError || !data) {
    return <div className="p-6 text-sm text-destructive">{tx('The Decision Center could not be loaded.')}</div>;
  }
  const cur = data.currency;
  const trend = data.trend.map((p) => ({
    label: p.partial ? `${monthLabel(p.month)} (${tx('so far')})` : monthLabel(p.month),
    netRevenue: num(p.netRevenue), grossProfit: num(p.grossProfit), netProfit: num(p.netProfit),
  }));

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-start justify-between gap-3">
        <div className="flex items-start gap-3">
          <span className="mt-0.5 rounded-xl bg-primary/10 p-2 text-primary"><Compass className="h-5 w-5" aria-hidden /></span>
          <div>
            <h1 className="text-xl font-semibold">{tx('Decision Center')}</h1>
            <p className="text-sm text-muted-foreground">
              {tx('Where the business stands, from the books.')} {tx('Figures to')} {new Date(data.asOf + 'T00:00:00Z').toLocaleDateString(undefined, { timeZone: 'UTC' })} · {tx('Actual figures only')}
            </p>
          </div>
        </div>
        {canConfigure && (
          <Link to="/decision/setup" className="inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-sm hover:bg-muted">
            <SettingsIcon className="h-4 w-4" aria-hidden />{tx('Baselines and setup')}
          </Link>
        )}
      </header>

      {!data.financeVisible && (
        <div className="flex items-start gap-2 rounded-xl border border-amber-300/60 bg-amber-50 p-3 text-sm text-amber-900 dark:border-amber-500/30 dark:bg-amber-500/10 dark:text-amber-200">
          <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />
          {tx('Financial figures need the Decision Center finance permission. You can see the data quality of the books.')}
        </div>
      )}

      <HealthPanel />

      {data.financeVisible && (
        <>
          <section>
            <h2 className="mb-2 text-sm font-medium text-muted-foreground">{`${tx('Last complete month')}: ${monthLabel(data.lastCompleteMonth)}`}</h2>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 xl:grid-cols-3">
              {data.kpis.map((k) => <KpiCard key={k.key} label={kpiLabel(k)} value={figure(k, cur)} sub={changeLine(k)} />)}
            </div>
          </section>
          <section>
            <h2 className="mb-2 text-sm font-medium text-muted-foreground">{tx('Today')}</h2>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 2xl:grid-cols-6">
              {data.balances.map((k) => (
                <KpiCard key={k.key} label={kpiLabel(k)} value={figure(k, cur)}
                  sub={k.key === 'runwayMonths' && k.value == null ? tx('No average loss') : undefined} />
              ))}
            </div>
          </section>
          <div className="grid grid-cols-1 gap-4 xl:grid-cols-3">
            <div className="xl:col-span-2">
              <Panel title={tx('Revenue and profit by month')} hint={tx('Net revenue, gross profit and net profit as posted. The running month is not complete.')}>
                <TrendChart kind="line" data={trend} series={[
                  { key: 'netRevenue', label: tx('Net revenue') },
                  { key: 'grossProfit', label: tx('Gross profit') },
                  { key: 'netProfit', label: tx('Net profit') },
                ]} format={(n) => compactMoney(n, cur ?? undefined)} gaps />
              </Panel>
            </div>
            <Brief items={briefOf(data)} />
          </div>
          <div className="grid grid-cols-1 gap-4 xl:grid-cols-3">
            <Panel title={tx('Branches')} hint={`${tx('Last complete month')}: ${monthLabel(data.lastCompleteMonth)}`}>
              {data.branches.length === 0 ? <p className="py-6 text-center text-sm text-muted-foreground">{tx('No postings in that month.')}</p> : (
                <table className="w-full text-sm">
                  <thead><tr className="text-xs text-muted-foreground"><th className="pb-1 text-start font-medium">{tx('Branch')}</th><th className="pb-1 text-end font-medium">{tx('Net revenue')}</th><th className="pb-1 text-end font-medium">{tx('Net profit')}</th><th className="pb-1 text-end font-medium">{tx('Margin')}</th></tr></thead>
                  <tbody>
                    {data.branches.map((b) => (
                      <tr key={b.branchId ?? 'none'} className="border-t border-border/50">
                        <td className="py-1">{b.branchId ? b.name : tx('No branch')}</td>
                        <td className="py-1 text-end tabular-nums">{compactMoney(b.netRevenue, cur ?? undefined)}</td>
                        <td className={cn('py-1 text-end tabular-nums', num(b.netProfit) < 0 && 'text-rose-600 dark:text-rose-400')}>{compactMoney(b.netProfit, cur ?? undefined)}</td>
                        <td className="py-1 text-end tabular-nums">{pctText(numOrNull(b.netMarginPct))}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </Panel>
            <Panel title={tx('Actual against budget')} hint={data.budget ? `${data.budget.budgetName} · ${monthLabel(data.budget.month)}` : tx('No budget covers the last complete month.')} href={data.budget ? `/budgets/${data.budget.budgetId}` : '/budgets'} action={tx('Budgets')}>
              {data.budget && (
                <dl className="space-y-2 text-sm">
                  {([
                    [tx('Net revenue'), data.budget.actualNetRevenue, data.budget.budgetNetRevenue, false],
                    [tx('Expenses'), data.budget.actualExpenses, data.budget.budgetExpenses, true],
                    [tx('Net profit'), data.budget.actualNetProfit, data.budget.budgetNetProfit, false],
                  ] as const).map(([label, actual, budget, lowerIsBetter]) => {
                    const diff = num(actual) - num(budget);
                    const good = lowerIsBetter ? diff <= 0 : diff >= 0;
                    return (
                      <div key={label} className="flex items-baseline justify-between gap-2">
                        <dt className="text-muted-foreground">{label}</dt>
                        <dd className="text-end tabular-nums">
                          {compactMoney(actual, cur ?? undefined)} <span className="text-xs text-muted-foreground">/ {compactMoney(budget, cur ?? undefined)}</span>
                          <span className={cn('ms-2 text-xs', good ? 'text-emerald-600 dark:text-emerald-400' : 'text-rose-600 dark:text-rose-400')}>{diff >= 0 ? '+' : ''}{compactMoney(diff, cur ?? undefined)}</span>
                        </dd>
                      </div>
                    );
                  })}
                </dl>
              )}
            </Panel>
            <Panel title={tx('Largest changes')} hint={`${monthLabel(data.priorMonth)} → ${monthLabel(data.lastCompleteMonth)}`}>
              {data.movers.length === 0 ? <p className="py-6 text-center text-sm text-muted-foreground">{tx('No changes to show.')}</p> : (
                <ul className="space-y-1.5 text-sm">
                  {data.movers.map((m) => (
                    <li key={m.accountId} className="flex items-baseline justify-between gap-2">
                      <span className="min-w-0 truncate" title={`${m.code} ${m.name}`}><span className="text-xs text-muted-foreground">{m.code}</span> {m.name}</span>
                      <span className="shrink-0 tabular-nums">{num(m.change) >= 0 ? '+' : ''}{compactMoney(m.change, cur ?? undefined)}</span>
                    </li>
                  ))}
                </ul>
              )}
            </Panel>
          </div>
        </>
      )}
      <DataQualityPanel q={data.dataQuality} />
    </div>
  );
}
