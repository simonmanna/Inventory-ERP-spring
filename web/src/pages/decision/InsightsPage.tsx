import { useState } from 'react';
import { Link } from 'react-router';
import { AlertOctagon, AlertTriangle, ArrowLeft, Info } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { useInsights, type Insight, type InsightKind, type InsightSeverity } from '@/features/decision/api';
import { NativeSelect, amount, monthLabel, num, useDecisionRights } from './shared';
import { RunScoresButton, ScoresJobLine } from './DemandPage';

const KINDS: InsightKind[] = ['warning', 'leakage', 'anomaly'];

export function insightKindLabel(k: InsightKind): string {
  return k === 'warning' ? tx('Early warnings') : k === 'leakage' ? tx('Profit leakage') : tx('Unusual figures');
}

function period(p: string | null): string {
  if (!p) return '';
  if (p === 'now') return tx('now');
  if (p.includes('..')) return p.split('..').map((m) => monthLabel(m)).join(' – ');
  return monthLabel(p);
}

const qty = (v: unknown, d = 1) => num(v).toLocaleString(undefined, { maximumFractionDigits: d });
const pctOf = (v: unknown) => `${qty(v, 1)} %`;

/** Title and one-line explanation of a finding, in the reader's language. */
export function insightText(i: Insight): { title: string; body: string } {
  const name = i.subjectName ?? '';
  const ev = i.evidence;
  switch (i.rule) {
    case 'EXPENSE_SPIKE': return { title: `${tx('Unusually high expense')}: ${name}`, body: `${period(i.period)}: ${amount(i.value)} ${tx('against a usual')} ${amount(i.expected)} (${tx('median of')} ${String(ev.n)} ${tx('months')}).` };
    case 'DISCOUNT_SPIKE': return { title: tx('Discounts unusually high'), body: `${period(i.period)}: ${pctOf(i.value)} ${tx('of gross sales against a usual')} ${pctOf(i.expected)}; ${amount(i.impact)} ${tx('more than usual')}.` };
    case 'RETURNS_SPIKE': return { title: tx('Returns unusually high'), body: `${period(i.period)}: ${pctOf(i.value)} ${tx('of gross sales against a usual')} ${pctOf(i.expected)}; ${amount(i.impact)} ${tx('more than usual')}.` };
    case 'STOCK_LOSS_SPIKE': return { title: tx('Stock losses unusually high'), body: `${period(i.period)}: ${amount(i.value)} ${tx('written off or adjusted down against a usual')} ${amount(i.expected)}.` };
    case 'SUPPLIER_PRICE_RISE': return { title: `${tx('Supplier price rise')}: ${name}`, body: `${String(ev.supplierName ?? '')}: ${qty(i.value, 2)} ${tx('against a usual')} ${qty(i.expected, 2)} (+${qty(ev.risePct, 1)} %); ${amount(i.impact)} ${tx('more on the last bill')}.` };
    case 'MANUAL_JOURNALS': return { title: tx('More manual entries to cash or revenue'), body: `${period(i.period)}: ${qty(i.value, 0)} ${tx('entries against a usual')} ${qty(i.expected, 0)}.` };
    case 'LOW_MARGIN_PRODUCT': return { title: `${tx('Low margin')}: ${name}`, body: `${period(i.period)}: ${tx('gross margin')} ${pctOf(i.value)} ${tx('against a target of')} ${pctOf(i.expected)}; ${amount(i.impact)} ${tx('short of the target')}.` };
    case 'DISCOUNT_EXCESS_PRODUCT': return { title: `${tx('High discounts')}: ${name}`, body: `${period(i.period)}: ${pctOf(i.value)} ${tx('of gross sales given as discount, limit')} ${pctOf(i.expected)}; ${amount(i.impact)} ${tx('above the company\'s usual share')}.` };
    case 'STOCK_WRITE_OFFS': return { title: tx('Stock written off'), body: `${amount(i.value)} ${tx('written off or adjusted down in the last 3 months')}.` };
    case 'LOSS_BRANCH': return { title: `${tx('Branch losing money')}: ${name}`, body: `${period(i.period)}: ${tx('a loss in each month')}, ${amount(i.impact)} ${tx('in total')}.` };
    case 'UNPROFITABLE_CUSTOMER': return { title: `${tx('Customer not profitable')}: ${name}`, body: ev.reason === 'NO_GROSS_PROFIT' ? `${tx('Gross profit in 12 months')}: ${amount(ev.grossProfit12m)}.` : `${tx('Overdue')} ${amount(ev.overdue)} ${tx('is more than the gross profit of 12 months')} (${amount(ev.grossProfit12m)}).` };
    case 'CASH_BELOW_MINIMUM': return { title: tx('Cash below the minimum'), body: i.period === 'now' ? `${tx('Cash and bank now')}: ${amount(i.value)}; ${tx('minimum')} ${amount(i.expected)}.` : `${period(i.period)}: ${tx('forecast')} ${amount(i.value)} ${tx('(80 % range from')} ${amount(ev.lo80)}); ${tx('minimum')} ${amount(i.expected)}.` };
    case 'BUDGET_OVERRUN': return { title: `${tx('Expenses heading over budget')}: ${name}`, body: `${tx('At this month\'s pace')} ${amount(i.value)} ${tx('against a budget of')} ${amount(i.expected)}.` };
    case 'STOCKOUT_RISK': return { title: `${tx('May run out before a delivery')}: ${name}`, body: `${qty(i.value, 0)} ${tx('days of stock left, lead time')} ${qty(i.expected, 0)} ${tx('days')} (${tx('class')} ${String(ev.abcClass ?? '')}).` };
    case 'CREDIT_LIMIT_BREACH': return { title: `${tx('May pass the credit limit')}: ${name}`, body: `${tx('Owed in 30 days')} ${amount(i.value)} ${tx('against a limit of')} ${amount(i.expected)}.` };
    default: return { title: i.rule, body: '' };
  }
}

function link(i: Insight): { to: string; label: string } | null {
  switch (i.subjectType) {
    case 'account': return { to: `/accounts/${i.subjectId}`, label: tx('Open account') };
    case 'customer': return { to: `/customers/${i.subjectId}`, label: tx('Open customer') };
    case 'budget': return { to: `/budgets/${i.subjectId}`, label: tx('Open budget') };
    case 'product_supplier': return i.evidence.documentId ? { to: `/vendor-bills/${String(i.evidence.documentId)}`, label: tx('Open bill') } : null;
    default:
      if (i.rule === 'STOCKOUT_RISK') return { to: '/decision/demand', label: tx('Demand planning') };
      if (i.rule === 'MANUAL_JOURNALS') return { to: '/reports/library/audit.anomalies', label: tx('Suspicious transaction report') };
      if (i.rule === 'CASH_BELOW_MINIMUM' && i.period !== 'now') return { to: '/decision/forecasts', label: tx('Forecasts') };
      if (i.rule === 'LOSS_BRANCH') return { to: '/reports/branches', label: tx('Branch performance') };
      return null;
  }
}

function SeverityIcon({ s }: { s: InsightSeverity }) {
  if (s === 'critical') return <AlertOctagon className="mt-0.5 h-4 w-4 shrink-0 text-red-600" aria-label={tx('Critical')} />;
  if (s === 'warning') return <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" aria-label={tx('Warning')} />;
  return <Info className="mt-0.5 h-4 w-4 shrink-0 text-sky-600" aria-label={tx('Information')} />;
}

/** Insights (ADR-S107 DC-5): early warnings, profit leakage and unusual figures, each with its numbers. */
export function InsightsPage() {
  const rights = useDecisionRights();
  const [kind, setKind] = useState<InsightKind | ''>('');
  const [severity, setSeverity] = useState<InsightSeverity | ''>('');
  const q = useInsights(kind, severity);
  const job = q.data?.lastJob ?? null;
  const rows = q.data?.insights ?? [];
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Insights')}</h1>
            <p className="text-sm text-muted-foreground">{tx('What looks unusual, where profit leaks, and what needs attention soon. Things to look into, not proof of a fault.')}</p>
          </div>
        </div>
        {rights.scores && <RunScoresButton job={job} />}
      </header>
      <ScoresJobLine job={job} />
      <div className="flex flex-wrap items-end gap-3">
        <NativeSelect label={tx('Kind')} value={kind} onChange={(v) => setKind(v as InsightKind | '')}>
          <option value="">{tx('All')}</option>
          {KINDS.map((k) => <option key={k} value={k}>{`${insightKindLabel(k)} · ${q.data?.counts[k] ?? 0}`}</option>)}
        </NativeSelect>
        <NativeSelect label={tx('Severity')} value={severity} onChange={(v) => setSeverity(v as InsightSeverity | '')}>
          <option value="">{tx('All')}</option>
          <option value="critical">{tx('Critical')}</option>
          <option value="warning">{tx('Warning')}</option>
          <option value="info">{tx('Information')}</option>
        </NativeSelect>
      </div>
      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('Insights could not be loaded.'))}</p>}
      {!q.isLoading && !q.isError && rows.length === 0 && (
        <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">
          {job?.status === 'done' ? tx('Nothing to report.') : tx('No figures yet. Work them out now, or wait for tonight\'s run.')}
        </p>
      )}
      <ul className="space-y-2">{rows.map((i) => {
        const t = insightText(i);
        const l = link(i);
        return (
          <li key={i.id} className="flex gap-3 rounded-xl border p-3">
            <SeverityIcon s={i.severity} />
            <div className="min-w-0 flex-1">
              <p className="font-medium">{t.title}</p>
              <p className="text-sm text-muted-foreground">{t.body}</p>
              <p className="mt-1 flex flex-wrap gap-3 text-xs text-muted-foreground">
                <span>{insightKindLabel(i.kind)}</span>
                {l && <Link to={l.to} className="text-primary hover:underline">{l.label}</Link>}
              </p>
            </div>
          </li>
        );
      })}</ul>
      <p className="text-xs text-muted-foreground">{tx('Unusual means far from the figure\'s own median of up to 12 months (robust z above 3.5) and at least 1 % of a month\'s revenue; at least 6 months of history are needed.')}</p>
    </div>
  );
}
