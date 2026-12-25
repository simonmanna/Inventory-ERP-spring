import { useState } from 'react';
import { Link } from 'react-router';
import { AlertOctagon, AlertTriangle, ArrowLeft, Info } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useActionBoard, useSetRecommendationStatus, type Recommendation, type RecommendationStatus } from '@/features/decision/api';
import { NativeSelect, Pill, amount, useDecisionRights } from './shared';
import { RunScoresButton, ScoresJobLine } from './DemandPage';
import { areaLabel } from './HealthViews';

/** What to do, in the reader's language (DC-ACT-2). */
export function actionText(r: Recommendation): string {
  const name = r.subjectName ?? '';
  switch (r.action) {
    case 'protect_cash': return tx('Protect cash: delay spending, collect what is owed, or arrange funding');
    case 'reorder_stock': return `${tx('Order more stock')}: ${name}`;
    case 'review_credit': return `${tx('Review credit limit and terms')}: ${name}`;
    case 'control_spend': return `${tx('Hold back spending on this budget')}: ${name}`;
    case 'investigate_expense': return `${tx('Find out why this expense rose')}: ${name}`;
    case 'tighten_discounts': return name ? `${tx('Tighten discounts')}: ${name}` : tx('Tighten discounts');
    case 'investigate_returns': return tx('Find out why returns rose');
    case 'reduce_stock_loss': return tx('Reduce stock losses and write-offs');
    case 'review_journals': return tx('Review the manual entries to cash and revenue');
    case 'renegotiate_supplier': return `${tx('Talk to the supplier about the price rise')}: ${name}`;
    case 'reprice_product': return `${tx('Review the price or cost of')}: ${name}`;
    case 'turn_around_branch': return `${tx('Plan a turnaround for the branch')}: ${name}`;
    case 'review_customer_terms': return `${tx('Review terms with the customer')}: ${name}`;
    default:
      if (r.action.startsWith('improve_')) return `${tx('Improve the weakest area')}: ${areaLabel(r.action.slice('improve_'.length))}`;
      return r.action;
  }
}

function horizonLabel(h: number): string {
  return h === 3 ? tx('Next 3 months') : h === 6 ? tx('Next 6 months') : tx('Next 12 months');
}

function confidenceLabel(c: Recommendation['confidence']): string {
  return c === 'high' ? tx('High confidence') : c === 'medium' ? tx('Medium confidence') : tx('Low confidence');
}

function statusLabel(s: RecommendationStatus): string {
  switch (s) {
    case 'proposed': return tx('Proposed');
    case 'accepted': return tx('Accepted');
    case 'dismissed': return tx('Dismissed');
    case 'registered': return tx('Decision registered');
  }
}

function UrgencyIcon({ u }: { u: Recommendation['urgency'] }) {
  if (u === 'critical') return <AlertOctagon className="mt-0.5 h-5 w-5 shrink-0 text-rose-600" aria-label={tx('Critical')} />;
  if (u === 'warning') return <AlertTriangle className="mt-0.5 h-5 w-5 shrink-0 text-amber-600" aria-label={tx('Warning')} />;
  return <Info className="mt-0.5 h-5 w-5 shrink-0 text-sky-600" aria-label={tx('Information')} />;
}

function Item({ r, canAct }: { r: Recommendation; canAct: boolean }) {
  const set = useSetRecommendationStatus();
  const [dismissing, setDismissing] = useState(false);
  const [note, setNote] = useState('');
  const change = (status: 'proposed' | 'accepted' | 'dismissed', n?: string) =>
    set.mutateAsync({ id: r.id, status, note: n }).then(
      () => { setDismissing(false); setNote(''); notify.success(tx('Saved')); },
      (err) => notify.error(apiMessage(err, tx('Could not save'))));
  const register = `/decision/decisions?new=1&recommendation=${encodeURIComponent(r.id)}&title=${encodeURIComponent(actionText(r))}`;
  return (
    <li className="flex gap-3 rounded-xl border p-3">
      <UrgencyIcon u={r.urgency} />
      <div className="min-w-0 flex-1 space-y-1">
        <p className="font-medium">{actionText(r)}</p>
        <p className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
          <span>{horizonLabel(r.horizonMonths)}</span>
          {r.impact != null && <span>{tx('Expected effect')}: {amount(r.impact)}</span>}
          <span>{confidenceLabel(r.confidence)}</span>
          <Pill tone={r.status === 'accepted' ? 'good' : r.status === 'dismissed' ? 'muted' : r.status === 'registered' ? 'info' : 'warn'}>{statusLabel(r.status)}</Pill>
        </p>
        {r.note && <p className="text-xs text-muted-foreground">{tx('Note')}: {r.note}</p>}
        <div className="flex flex-wrap gap-2 pt-1 text-sm">
          {r.source === 'insight' && <Link to="/decision/insights" className="text-primary hover:underline">{tx('See the finding')}</Link>}
          {r.source === 'health' && <Link to="/decision" className="text-primary hover:underline">{tx('See the scorecard')}</Link>}
          {r.decisionId && <Link to={`/decision/decisions/${r.decisionId}`} className="text-primary hover:underline">{tx('Open the decision')}</Link>}
          {canAct && r.status !== 'registered' && (
            <>
              <Link to="/decision/analysis" className="text-primary hover:underline">{tx('Simulate')}</Link>
              <Link to={register} className="text-primary hover:underline">{tx('Register a decision')}</Link>
              {r.status !== 'accepted' && <button type="button" className="text-primary hover:underline disabled:opacity-50" disabled={set.isPending} onClick={() => change('accepted')}>{tx('Accept')}</button>}
              {r.status !== 'dismissed' && <button type="button" className="text-primary hover:underline" onClick={() => setDismissing((v) => !v)}>{tx('Dismiss')}</button>}
              {r.status !== 'proposed' && <button type="button" className="text-primary hover:underline disabled:opacity-50" disabled={set.isPending} onClick={() => change('proposed')}>{tx('Reopen')}</button>}
            </>
          )}
        </div>
        {dismissing && (
          <form className="flex flex-wrap gap-2 pt-1" onSubmit={(e) => { e.preventDefault(); void change('dismissed', note); }}>
            <input className="h-9 min-w-[14rem] flex-1 rounded-md border bg-background px-2 text-sm" value={note} maxLength={1000}
              onChange={(e) => setNote(e.target.value)} placeholder={tx('Why is it dismissed?')} aria-label={tx('Why is it dismissed?')} />
            <button type="submit" className="h-9 rounded-md border px-3 text-sm hover:bg-muted disabled:opacity-50" disabled={!note.trim() || set.isPending}>{tx('Dismiss')}</button>
          </form>
        )}
      </div>
    </li>
  );
}

/** DC-ACT-5: what to do today, best first. */
export function ActionBoardPage() {
  const rights = useDecisionRights();
  const [status, setStatus] = useState<RecommendationStatus | ''>('');
  const [horizon, setHorizon] = useState<number | ''>('');
  const q = useActionBoard(status, horizon);
  const job = q.data?.lastJob ?? null;
  const rows = q.data?.items ?? [];
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Action Board')}</h1>
            <p className="text-sm text-muted-foreground">{tx('What to do today to improve the next 3, 6 and 12 months, most urgent first. Advice only: nothing changes until you act in the module concerned.')}</p>
          </div>
        </div>
        {rights.scores && <RunScoresButton job={job} />}
      </header>
      <ScoresJobLine job={job} />
      <div className="flex flex-wrap items-end gap-3">
        <NativeSelect label={tx('Status')} value={status} onChange={(v) => setStatus(v as RecommendationStatus | '')}>
          <option value="">{`${tx('Open')} · ${(q.data?.counts.proposed ?? 0) + (q.data?.counts.accepted ?? 0)}`}</option>
          {(['proposed', 'accepted', 'dismissed', 'registered'] as RecommendationStatus[]).map((s) => <option key={s} value={s}>{`${statusLabel(s)} · ${q.data?.counts[s] ?? 0}`}</option>)}
        </NativeSelect>
        <NativeSelect label={tx('Horizon')} value={String(horizon)} onChange={(v) => setHorizon(v ? Number(v) : '')}>
          <option value="">{tx('All horizons')}</option>
          <option value="3">{horizonLabel(3)}</option>
          <option value="6">{tx('Up to 6 months')}</option>
          <option value="12">{tx('Up to 12 months')}</option>
        </NativeSelect>
      </div>
      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('The Action Board could not be loaded.'))}</p>}
      {!q.isLoading && !q.isError && rows.length === 0 && (
        <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">
          {job?.status === 'done' ? tx('Nothing to act on.') : tx('No figures yet. Work them out now, or wait for tonight\'s run.')}
        </p>
      )}
      <ul className="space-y-2">{rows.map((r) => <Item key={r.id} r={r} canAct={rights.act} />)}</ul>
      <p className="text-xs text-muted-foreground">{tx('Order: urgency (critical 100, warning 50, information 10) times confidence (high 1, medium 0.7, low 0.4), plus 10 × log10(1 + expected effect). The effect is the finding\'s amount, spread over the horizon for leaks that repeat every month.')}</p>
    </div>
  );
}
