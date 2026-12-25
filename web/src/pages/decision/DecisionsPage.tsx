import { useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { ArrowLeft, Plus } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { date, dateTime } from '@/lib/format';
import { apiMessage, notify } from '@/lib/notify';
import {
  useCreateDecision, useDecision, useDecisionAction, useDecisions, useScenarios,
  type DecisionAction, type DecisionDetail, type DecisionMetricKey, type DecisionStatus,
} from '@/features/decision/api';
import { NativeSelect, Pill, amount, changeTone, monthLabel, signed, useDecisionRights } from './shared';

const STATUSES: DecisionStatus[] = ['draft', 'submitted', 'approved', 'rejected', 'implemented', 'reviewed', 'cancelled'];

export function decisionStatusLabel(s: DecisionStatus): string {
  switch (s) {
    case 'draft': return tx('Draft');
    case 'submitted': return tx('Submitted');
    case 'approved': return tx('Approved');
    case 'rejected': return tx('Rejected');
    case 'implemented': return tx('Implemented');
    case 'reviewed': return tx('Reviewed');
    case 'cancelled': return tx('Cancelled');
  }
}

function tone(s: DecisionStatus): 'muted' | 'info' | 'good' | 'warn' | 'bad' {
  return s === 'approved' || s === 'reviewed' ? 'good' : s === 'rejected' ? 'bad' : s === 'submitted' || s === 'implemented' ? 'warn' : s === 'draft' ? 'info' : 'muted';
}

export function metricLabel(m: DecisionMetricKey): string {
  switch (m) {
    case 'net_revenue': return tx('Net revenue');
    case 'gross_profit': return tx('Gross profit');
    case 'net_profit': return tx('Net profit');
    case 'operating_expense': return tx('Operating expenses');
  }
}

const input = 'h-9 w-full rounded-md border bg-background px-2 text-sm';

/** DC-DEC-1/2: a new draft, from a business scenario's last run or with figures typed in. */
function NewDecision({ onDone }: { onDone: () => void }) {
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const create = useCreateDecision();
  const scenarios = useScenarios({ kind: 'business' });
  const [title, setTitle] = useState(params.get('title') ?? '');
  const [justification, setJustification] = useState('');
  const [runId, setRunId] = useState('');
  const [implementationDate, setImplementationDate] = useState('');
  const [reviewDate, setReviewDate] = useState('');
  const [metric, setMetric] = useState<DecisionMetricKey>('net_profit');
  const [rows, setRows] = useState<Array<{ month: string; expected: string }>>([{ month: '', expected: '' }]);
  const recommendationId = params.get('recommendation') ?? undefined;
  const withRun = (scenarios.data ?? []).filter((s) => s.lastRunId);
  const submit = () => {
    const metrics = runId ? undefined : rows.filter((r) => r.month && r.expected !== '').map((r) => ({ metric, month: r.month, expected: Number(r.expected) }));
    create.mutateAsync({
      title: title.trim(), justification: justification.trim() || undefined, scenarioRunId: runId || undefined, recommendationId,
      implementationDate: implementationDate || undefined, reviewDate: reviewDate || undefined, metrics,
    }).then(
      (d) => { notify.success(tx('Decision saved as a draft')); onDone(); navigate(`/decision/decisions/${d.decision.id}`); },
      (err) => notify.error(apiMessage(err, tx('Could not save the decision'))));
  };
  return (
    <form className="space-y-3 rounded-xl border p-4" onSubmit={(e) => { e.preventDefault(); submit(); }}>
      <h2 className="font-medium">{tx('New decision')}</h2>
      <label className="block space-y-1 text-sm">
        <span>{tx('Title')}</span>
        <input className={input} value={title} maxLength={200} required onChange={(e) => setTitle(e.target.value)} />
      </label>
      <label className="block space-y-1 text-sm">
        <span>{tx('Why')}</span>
        <textarea className="min-h-[4rem] w-full rounded-md border bg-background p-2 text-sm" value={justification} maxLength={4000} onChange={(e) => setJustification(e.target.value)} />
      </label>
      <div className="grid gap-3 sm:grid-cols-2">
        <label className="block space-y-1 text-sm">
          <span>{tx('To be carried out on')}</span>
          <input type="date" className={input} value={implementationDate} onChange={(e) => setImplementationDate(e.target.value)} />
        </label>
        <label className="block space-y-1 text-sm">
          <span>{tx('Review on')}</span>
          <input type="date" className={input} value={reviewDate} onChange={(e) => setReviewDate(e.target.value)} />
        </label>
      </div>
      <label className="block space-y-1 text-sm">
        <span>{tx('Expected figures from a simulation')}</span>
        <NativeSelect label={tx('Expected figures from a simulation')} className="w-full" value={runId} onChange={setRunId}>
          <option value="">{tx('None: type the figures in')}</option>
          {withRun.map((s) => <option key={s.id} value={s.lastRunId!}>{s.name}</option>)}
        </NativeSelect>
      </label>
      {!runId && (
        <div className="space-y-2">
          <NativeSelect label={tx('Figure')} value={metric} onChange={(v) => setMetric(v as DecisionMetricKey)}>
            {(['net_profit', 'gross_profit', 'net_revenue', 'operating_expense'] as DecisionMetricKey[]).map((m) => <option key={m} value={m}>{metricLabel(m)}</option>)}
          </NativeSelect>
          {rows.map((r, i) => (
            <div key={i} className="flex gap-2">
              <input type="month" className={input} aria-label={tx('Month')} value={r.month} onChange={(e) => setRows(rows.map((x, k) => (k === i ? { ...x, month: e.target.value } : x)))} />
              <input type="number" step="any" className={input} aria-label={tx('Expected')} placeholder={tx('Expected')} value={r.expected}
                onChange={(e) => setRows(rows.map((x, k) => (k === i ? { ...x, expected: e.target.value } : x)))} />
            </div>
          ))}
          <button type="button" className="text-sm text-primary hover:underline" onClick={() => setRows([...rows, { month: '', expected: '' }])}>{tx('Add a month')}</button>
        </div>
      )}
      <div className="flex gap-2">
        <button type="submit" className="h-9 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50" disabled={!title.trim() || create.isPending}>{tx('Save as draft')}</button>
        <button type="button" className="h-9 rounded-md border px-3 text-sm hover:bg-muted" onClick={onDone}>{tx('Cancel')}</button>
      </div>
    </form>
  );
}

/** DC-DEC: the register. */
export function DecisionsPage() {
  const rights = useDecisionRights();
  const [params, setParams] = useSearchParams();
  const [status, setStatus] = useState<DecisionStatus | ''>('');
  const q = useDecisions(status);
  const creating = params.get('new') === '1';
  const close = () => setParams({});
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Decision Register')}</h1>
            <p className="text-sm text-muted-foreground">{tx('What was decided, why, what it was expected to give, and what it gave.')}</p>
          </div>
        </div>
        {rights.act && !creating && (
          <button type="button" className="inline-flex h-9 items-center gap-1 rounded-md bg-primary px-3 text-sm text-primary-foreground" onClick={() => setParams({ new: '1' })}>
            <Plus className="h-4 w-4" aria-hidden />{tx('New decision')}
          </button>
        )}
      </header>
      {creating && rights.act && <NewDecision onDone={close} />}
      <NativeSelect label={tx('Status')} value={status} onChange={(v) => setStatus(v as DecisionStatus | '')}>
        <option value="">{tx('All')}</option>
        {STATUSES.map((s) => <option key={s} value={s}>{decisionStatusLabel(s)}</option>)}
      </NativeSelect>
      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('Decisions could not be loaded.'))}</p>}
      {!q.isLoading && !q.isError && (q.data ?? []).length === 0 && <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">{tx('No decisions yet.')}</p>}
      <ul className="divide-y rounded-xl border">{(q.data ?? []).map((d) => (
        <li key={d.id}>
          <Link to={`/decision/decisions/${d.id}`} className="flex flex-wrap items-center justify-between gap-2 p-3 hover:bg-muted/50">
            <span className="font-medium">{d.title}</span>
            <span className="flex items-center gap-2 text-xs text-muted-foreground">
              {d.reviewDue && <Pill tone="warn">{tx('Review due')}</Pill>}
              {d.reviewDate && <span>{tx('Review on')} {date(d.reviewDate)}</span>}
              <Pill tone={tone(d.status)}>{decisionStatusLabel(d.status)}</Pill>
            </span>
          </Link>
        </li>
      ))}</ul>
    </div>
  );
}

function Actions({ d }: { d: DecisionDetail }) {
  const act = useDecisionAction(d.decision.id);
  const [open, setOpen] = useState<DecisionAction | null>(null);
  const [note, setNote] = useState('');
  const [lessons, setLessons] = useState('');
  const run = (action: Exclude<DecisionAction, 'update'>, body?: Record<string, unknown>) =>
    act.mutateAsync({ action, body }).then(
      () => { setOpen(null); setNote(''); setLessons(''); notify.success(tx('Saved')); },
      (err) => notify.error(apiMessage(err, tx('Could not save'))));
  const label: Record<string, string> = {
    submit: tx('Submit for approval'), approve: tx('Approve'), reject: tx('Reject'), implement: tx('Mark as carried out'),
    review: tx('Record the outcome'), cancel: tx('Cancel the decision'),
  };
  const needsText = (a: DecisionAction) => a === 'reject' || a === 'review' || a === 'approve' || a === 'cancel';
  if (d.allowed.filter((a) => a !== 'update').length === 0) return null;
  return (
    <div className="space-y-2">
      <div className="flex flex-wrap gap-2">
        {d.allowed.filter((a) => a !== 'update').map((a) => (
          <button key={a} type="button" disabled={act.isPending}
            className={a === 'approve' || a === 'submit' ? 'h-9 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50' : 'h-9 rounded-md border px-3 text-sm hover:bg-muted disabled:opacity-50'}
            onClick={() => (needsText(a) ? setOpen(open === a ? null : a) : void run(a as Exclude<DecisionAction, 'update'>))}>{label[a]}</button>
        ))}
      </div>
      {open && (
        <form className="space-y-2 rounded-xl border p-3" onSubmit={(e) => {
          e.preventDefault();
          const a = open as Exclude<DecisionAction, 'update'>;
          void run(a, a === 'review' ? { outcome: note, lessons: lessons || undefined } : { note: note || undefined });
        }}>
          <textarea className="min-h-[4rem] w-full rounded-md border bg-background p-2 text-sm" value={note} maxLength={4000} onChange={(e) => setNote(e.target.value)}
            aria-label={open === 'review' ? tx('Outcome') : tx('Note')} placeholder={open === 'review' ? tx('What happened?') : open === 'reject' ? tx('Why is it rejected?') : tx('Note (optional)')} />
          {open === 'review' && <textarea className="min-h-[3rem] w-full rounded-md border bg-background p-2 text-sm" value={lessons} maxLength={4000} onChange={(e) => setLessons(e.target.value)} aria-label={tx('Lessons learned')} placeholder={tx('Lessons learned (optional)')} />}
          <button type="submit" className="h-9 rounded-md border px-3 text-sm hover:bg-muted disabled:opacity-50" disabled={act.isPending || ((open === 'reject' || open === 'review') && !note.trim())}>{label[open]}</button>
        </form>
      )}
    </div>
  );
}

/** DC-DEC-3..6: one decision, its figures against the forecast without it and against the books. */
export function DecisionPage() {
  const { id } = useParams();
  const q = useDecision(id);
  const d = q.data;
  const me = useAuthStore((st) => st.user?.id);
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex items-center gap-3">
        <Link to="/decision/decisions" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Register')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
        <div className="min-w-0">
          <h1 className="truncate text-xl font-semibold">{d?.decision.title ?? tx('Decision')}</h1>
          {d && <p className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground"><Pill tone={tone(d.decision.status)}>{decisionStatusLabel(d.decision.status)}</Pill>{d.decision.reviewDue && <Pill tone="warn">{tx('Review due')}</Pill>}</p>}
        </div>
      </header>
      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('The decision could not be loaded.'))}</p>}
      {d && (
        <>
          {d.justification && <p className="whitespace-pre-wrap text-sm">{d.justification}</p>}
          <dl className="grid gap-x-6 gap-y-1 text-sm sm:grid-cols-2">
            {d.decision.implementationDate && <><dt className="text-muted-foreground">{tx('To be carried out on')}</dt><dd>{date(d.decision.implementationDate)}</dd></>}
            {d.decision.reviewDate && <><dt className="text-muted-foreground">{tx('Review on')}</dt><dd>{date(d.decision.reviewDate)}</dd></>}
            {d.submittedAt && <><dt className="text-muted-foreground">{tx('Submitted')}</dt><dd>{dateTime(d.submittedAt)}</dd></>}
            {d.decidedAt && <><dt className="text-muted-foreground">{tx('Decided')}</dt><dd>{dateTime(d.decidedAt)}{d.decisionNote ? ` — ${d.decisionNote}` : ''}</dd></>}
            {d.implementedAt && <><dt className="text-muted-foreground">{tx('Carried out')}</dt><dd>{dateTime(d.implementedAt)}</dd></>}
            {d.reviewedAt && <><dt className="text-muted-foreground">{tx('Reviewed')}</dt><dd>{dateTime(d.reviewedAt)}</dd></>}
          </dl>
          {d.decision.scenarioRunId && <p className="text-sm text-muted-foreground">{tx('Expected figures come from a stored simulation run.')}</p>}
          {d.decision.recommendationId && <Link to="/decision/actions?status=registered" className="text-sm text-primary hover:underline">{tx('From the Action Board')}</Link>}
          {d.approvalPending && <p className="rounded-xl border border-amber-300 bg-amber-50 p-3 text-sm dark:border-amber-500/40 dark:bg-amber-500/10">{tx('Waiting for approval in the approvals inbox. It is approved or rejected there.')} <Link to="/approvals" className="text-primary hover:underline">{tx('Open the approvals inbox')}</Link></p>}
          {d.decision.status === 'submitted' && !d.approvalPending && d.submittedBy && d.submittedBy === me && <p className="rounded-xl border border-amber-300 bg-amber-50 p-3 text-sm dark:border-amber-500/40 dark:bg-amber-500/10">{tx('Waiting for approval. Someone else with the right to approve decisions approves or rejects it; the person who submitted cannot.')}</p>}
          <Actions d={d} />
          {d.outcome && (
            <section className="space-y-1 rounded-xl border p-3 text-sm">
              <h2 className="font-medium">{tx('Outcome')}</h2>
              <p className="whitespace-pre-wrap">{d.outcome}</p>
              {d.lessons && <><h3 className="pt-1 font-medium">{tx('Lessons learned')}</h3><p className="whitespace-pre-wrap">{d.lessons}</p></>}
            </section>
          )}
          {!d.valuesVisible && <p className="rounded-xl border p-3 text-sm text-muted-foreground">{tx('The figures are shown to people with the finance permission only.')}</p>}
          {d.valuesVisible && d.totals.length > 0 && (
            <section className="space-y-2">
              <h2 className="font-medium">{tx('Expected, without the decision, and actual')}</h2>
              <div className="overflow-x-auto rounded-xl border">
                <table className="w-full text-sm">
                  <thead className="bg-muted/50 text-xs text-muted-foreground">
                    <tr>
                      <th className="p-2 text-start">{tx('Figure')}</th><th className="p-2 text-start">{tx('Month')}</th>
                      <th className="p-2 text-end">{tx('Expected')}</th><th className="p-2 text-end">{tx('Without the decision')}</th>
                      <th className="p-2 text-end">{tx('Actual')}</th><th className="p-2 text-end">{tx('Actual − expected')}</th><th className="p-2 text-end">{tx('Actual − without')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {d.metrics.map((m) => (
                      <tr key={`${m.metric}-${m.month}`} className="border-t">
                        <td className="p-2">{metricLabel(m.metric)}</td><td className="p-2">{monthLabel(m.month)}</td>
                        <td className="p-2 text-end tabular-nums">{amount(m.expected)}</td>
                        <td className="p-2 text-end tabular-nums">{amount(m.baseline)}</td>
                        <td className="p-2 text-end tabular-nums">{amount(m.actual)}{m.actual != null && !m.actualFrozen ? ' *' : ''}</td>
                        <td className={`p-2 text-end tabular-nums ${m.variance == null ? '' : changeTone(m.metric === 'operating_expense' ? -Number(m.variance) : m.variance)}`}>{m.variance == null ? '—' : signed(m.variance)}</td>
                        <td className={`p-2 text-end tabular-nums ${m.lift == null ? '' : changeTone(m.metric === 'operating_expense' ? -Number(m.lift) : m.lift)}`}>{m.lift == null ? '—' : signed(m.lift)}</td>
                      </tr>
                    ))}
                  </tbody>
                  <tfoot className="border-t font-medium">
                    {d.totals.map((t) => (
                      <tr key={t.metric}>
                        <td className="p-2">{metricLabel(t.metric)}</td><td className="p-2">{tx('Total')}</td>
                        <td className="p-2 text-end tabular-nums">{amount(t.expected)}</td><td className="p-2 text-end tabular-nums">{amount(t.baseline)}</td>
                        <td className="p-2 text-end tabular-nums">{amount(t.actual)}</td><td className="p-2" /><td className="p-2 text-end tabular-nums">{t.actualLift == null ? '—' : signed(t.actualLift)}</td>
                      </tr>
                    ))}
                  </tfoot>
                </table>
              </div>
              <p className="text-xs text-muted-foreground">{tx('"Without the decision" is the forecast frozen when the decision was approved. * = from the books today, frozen at review. A difference shows what changed, not that the decision caused it.')}</p>
            </section>
          )}
        </>
      )}
    </div>
  );
}
