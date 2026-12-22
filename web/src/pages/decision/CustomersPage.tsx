import { useState } from 'react';
import { Link } from 'react-router';
import { AlertTriangle, ArrowLeft, Loader2, X } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { date } from '@/lib/format';
import { apiMessage } from '@/lib/notify';
import {
  useCustomerScore, useCustomerScores, type ChurnBand, type EvidenceDoc, type RiskBand, type Segment,
} from '@/features/decision/api';
import { NativeSelect, Pill, amount, num, useDecisionRights } from './shared';
import { RunScoresButton, ScoresJobLine } from './DemandPage';

const BANDS: RiskBand[] = ['very_high', 'high', 'medium', 'low', 'insufficient'];
const SEGMENTS: Segment[] = ['champion', 'loyal', 'new', 'regular', 'at_risk', 'lost', 'inactive'];

export function riskLabel(b: RiskBand): string {
  switch (b) {
    case 'very_high': return tx('Very high');
    case 'high': return tx('High');
    case 'medium': return tx('Medium');
    case 'low': return tx('Low');
    default: return tx('Not enough history');
  }
}

const riskTone = (b: RiskBand) => (b === 'very_high' || b === 'high' ? 'bad' : b === 'medium' ? 'warn' : b === 'low' ? 'good' : 'muted');

export function churnLabel(c: ChurnBand): string {
  switch (c) {
    case 'active': return tx('Buying as usual');
    case 'slipping': return tx('Overdue for a purchase');
    case 'lapsed': return tx('Stopped buying');
    default: return tx('Not enough history');
  }
}

const churnTone = (c: ChurnBand) => (c === 'active' ? 'good' : c === 'slipping' ? 'warn' : c === 'lapsed' ? 'bad' : 'muted');

export function segmentLabel(s: Segment): string {
  switch (s) {
    case 'champion': return tx('Best customers');
    case 'loyal': return tx('Loyal');
    case 'new': return tx('New');
    case 'at_risk': return tx('At risk');
    case 'lost': return tx('Lost');
    case 'regular': return tx('Regular');
    default: return tx('No purchase in 12 months');
  }
}

function Docs({ title, docs, paid }: { title: string; docs: EvidenceDoc[] | undefined; paid: boolean }) {
  if (!docs || docs.length === 0) return null;
  return (
    <div>
      <h4 className="mb-1 text-xs font-semibold text-muted-foreground">{title}</h4>
      <table className="w-full text-xs">
        <tbody>{docs.map((d) => (
          <tr key={d.id} className="border-t border-border/50">
            <td className="py-1">{d.kind === 'document' ? <Link className="text-primary hover:underline" to={`/invoices/${d.id}`}>{d.number ?? tx('Invoice')}</Link> : (d.number ?? tx('Invoice'))}</td>
            <td className="py-1">{`${tx('due')} ${d.due ? date(d.due) : '—'}`}</td>
            {paid && <td className="py-1">{`${tx('paid')} ${d.paid ? date(d.paid) : '—'}`}</td>}
            <td className="py-1 text-end tabular-nums">{amount(d.amount, null, 0)}</td>
            <td className="py-1 text-end tabular-nums">{`${d.days} ${tx('days late')}`}</td>
          </tr>
        ))}</tbody>
      </table>
    </div>
  );
}

function Detail({ partnerId, onClose }: { partnerId: string; onClose: () => void }) {
  const q = useCustomerScore(partnerId);
  const c = q.data;
  const f = (c?.factors ?? {}) as Record<string, unknown>;
  const pts = (k: string) => (f[k] == null ? '—' : String(f[k]));
  return (
    <section className="space-y-3 rounded-xl border p-4" aria-label={tx('Customer scores')}>
      <header className="flex items-start justify-between gap-2">
        <div>
          <h2 className="font-semibold">{c?.partnerName ?? '…'}</h2>
          {c && <Link className="text-xs text-primary hover:underline" to={`/customers/${c.partnerId}`}>{tx('Open customer')}</Link>}
        </div>
        <button type="button" onClick={onClose} className="rounded p-1 hover:bg-muted" aria-label={tx('Close')}><X className="h-4 w-4" aria-hidden /></button>
      </header>
      {q.isLoading && <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" aria-label={tx('Loading')} />}
      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('Could not load the customer.'))}</p>}
      {c && (
        <>
          <div className="space-y-1 text-sm">
            <h3 className="text-xs font-semibold text-muted-foreground">{tx('Late-payment risk points')}</h3>
            {c.riskScore == null ? (
              <p className="text-muted-foreground">{`${tx('Fewer than 3 invoices paid in the last 12 months: no score.')} (${c.paidInvoices})`}</p>
            ) : (
              <table className="w-full text-xs">
                <tbody>
                  <tr><td className="py-0.5">{`${tx('Average days late')} (${num(c.avgDaysLate).toFixed(1)})`}</td><td className="text-end tabular-nums">{pts('pointsAvgDaysLate')}</td></tr>
                  <tr><td className="py-0.5">{`${tx('Share of invoices paid late')} (${Math.round(num(f.lateShare) * 100)} %)`}</td><td className="text-end tabular-nums">{pts('pointsLateShare')}</td></tr>
                  <tr><td className="py-0.5">{`${tx('Share of the open balance overdue')} (${Math.round(num(f.overdueShare) * 100)} %)`}</td><td className="text-end tabular-nums">{pts('pointsOverdue')}</td></tr>
                  <tr><td className="py-0.5">{tx('An invoice more than 90 days overdue')}</td><td className="text-end tabular-nums">{pts('pointsOver90')}</td></tr>
                  <tr><td className="py-0.5">{tx('Paying later than before')}</td><td className="text-end tabular-nums">{pts('pointsWorsening')}</td></tr>
                  <tr className="border-t font-semibold"><td className="py-0.5">{tx('Total')}</td><td className="text-end tabular-nums">{`${c.riskScore} / 100`}</td></tr>
                </tbody>
              </table>
            )}
          </div>
          <div className="grid grid-cols-2 gap-2 text-xs">
            <div><span className="text-muted-foreground">{tx('Credit limit')}</span><p className="tabular-nums">{c.creditLimit == null || num(c.creditLimit) === 0 ? tx('None') : amount(c.creditLimit)}</p></div>
            <div><span className="text-muted-foreground">{tx('Owed now')}</span><p className="tabular-nums">{c.exposure == null ? '—' : amount(c.exposure)}</p></div>
            <div><span className="text-muted-foreground">{tx('Owed in 30 days, if they buy and pay as usual')}</span><p className="tabular-nums">{c.projectedExposure30 == null ? '—' : amount(c.projectedExposure30)}</p></div>
            <div><span className="text-muted-foreground">{tx('Days since the last purchase')}</span><p className="tabular-nums">{`${pts('recencyDays')} (${tx('usually every')} ${pts('medianIntervalDays')} ${tx('days')})`}</p></div>
          </div>
          <Docs title={tx('Paid late')} docs={c.evidence.late} paid />
          <Docs title={tx('Overdue now')} docs={c.evidence.overdue} paid={false} />
        </>
      )}
    </section>
  );
}

/** Customer intelligence (ADR-S107 DC-4): late-payment risk, credit headroom, buying rhythm, value and segment. */
export function CustomersPage() {
  const rights = useDecisionRights();
  const [band, setBand] = useState<RiskBand | ''>('');
  const [segment, setSegment] = useState<Segment | ''>('');
  const [open, setOpen] = useState<string | null>(null);
  const q = useCustomerScores(band, segment);
  const job = q.data?.lastJob ?? null;
  const rows = q.data?.customers ?? [];
  const breaches = rows.filter((r) => r.breach30).length;

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Customer intelligence')}</h1>
            <p className="text-sm text-muted-foreground">{tx('Who pays late, who is near the credit limit, who has stopped buying, and who is worth the most.')}</p>
          </div>
        </div>
        {rights.scores && <RunScoresButton job={job} />}
      </header>
      <ScoresJobLine job={job} />
      <p className="rounded-lg border border-amber-300 bg-amber-50 p-3 text-xs text-amber-900 dark:border-amber-800 dark:bg-amber-950 dark:text-amber-200">
        {tx('These are rule-based assessments from your own invoices and payments, not credit ratings or probabilities. Each score shows the points behind it.')}
      </p>

      <div className="flex flex-wrap items-end gap-3">
        <NativeSelect label={tx('Risk')} value={band} onChange={(v) => setBand(v as RiskBand | '')}>
          <option value="">{tx('All')}</option>
          {BANDS.map((b) => <option key={b} value={b}>{`${riskLabel(b)} · ${q.data?.bands[b] ?? 0}`}</option>)}
        </NativeSelect>
        <NativeSelect label={tx('Segment')} value={segment} onChange={(v) => setSegment(v as Segment | '')}>
          <option value="">{tx('All')}</option>
          {SEGMENTS.map((s) => <option key={s} value={s}>{`${segmentLabel(s)} · ${q.data?.segments[s] ?? 0}`}</option>)}
        </NativeSelect>
        {breaches > 0 && (
          <span className="flex items-center gap-1 text-sm text-destructive"><AlertTriangle className="h-4 w-4" aria-hidden />{`${breaches} ${tx('may pass their credit limit within 30 days')}`}</span>
        )}
      </div>

      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('Customers could not be loaded.'))}</p>}
      {!q.isLoading && !q.isError && rows.length === 0 && (
        <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">
          {job?.status === 'done' ? tx('No customers match.') : tx('No figures yet. Work them out now, or wait for tonight\'s run.')}
        </p>
      )}

      <div className="grid grid-cols-1 gap-4 xl:grid-cols-[1fr_24rem]">
        {rows.length > 0 && (
          <div className="overflow-x-auto rounded-xl border">
            <table className="w-full min-w-[50rem] text-sm">
              <thead className="bg-muted/50 text-xs text-muted-foreground">
                <tr>
                  <th className="p-2 text-start font-medium">{tx('Customer')}</th>
                  <th className="p-2 text-start font-medium">{tx('Late-payment risk')}</th>
                  <th className="p-2 text-end font-medium">{tx('Owed now')}</th>
                  <th className="p-2 text-start font-medium">{tx('Credit in 30 days')}</th>
                  <th className="p-2 text-start font-medium">{tx('Buying')}</th>
                  <th className="p-2 text-end font-medium">{tx('Sales, 12 months')}</th>
                  <th className="p-2 text-end font-medium">{tx('Profit expected, next 12 months')}</th>
                  <th className="p-2 text-start font-medium">{tx('Segment')}</th>
                </tr>
              </thead>
              <tbody>{rows.map((r) => (
                <tr key={r.partnerId} className={`border-t ${open === r.partnerId ? 'bg-muted/40' : ''}`}>
                  <td className="p-2">
                    <button type="button" className="text-start hover:underline" onClick={() => setOpen(r.partnerId)}>{r.partnerName}</button>
                  </td>
                  <td className="p-2"><Pill tone={riskTone(r.riskBand)}>{r.riskScore == null ? riskLabel(r.riskBand) : `${riskLabel(r.riskBand)} · ${r.riskScore}`}</Pill></td>
                  <td className="p-2 text-end tabular-nums">{r.exposure == null ? '—' : amount(r.exposure)}</td>
                  <td className="p-2">{r.breach30 ? <Pill tone="bad">{tx('Over the limit')}</Pill> : r.creditLimit == null || num(r.creditLimit) === 0 ? <span className="text-muted-foreground">{tx('No limit')}</span> : <Pill tone="good">{tx('Within the limit')}</Pill>}</td>
                  <td className="p-2"><Pill tone={churnTone(r.churnBand)}>{churnLabel(r.churnBand)}</Pill></td>
                  <td className="p-2 text-end tabular-nums">{amount(r.revenue12m)}</td>
                  <td className="p-2 text-end tabular-nums">{r.value12m == null ? '—' : amount(r.value12m)}</td>
                  <td className="p-2">{segmentLabel(r.segment)}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
        {open && <Detail partnerId={open} onClose={() => setOpen(null)} />}
      </div>

      <p className="text-xs text-muted-foreground">{tx('Profit expected is the gross profit of the last 12 months, in full for customers buying as usual, half for those overdue for a purchase, none for those who stopped.')}</p>
    </div>
  );
}
