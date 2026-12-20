import { useState } from 'react';
import { Loader2, Plus, Send } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import {
  useReasons, useSaveEvaluation, useSaveOwnerComment, useSubmitEvaluation, type CorrectiveAction, type Evaluation, type Goal, type GoalResult,
  type Reason, type Scorecard,
} from '@/features/performance/api';
import { Field, selectClass } from '@/pages/hr/hr-ui';
import { dateTime, wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { ACTION_LABEL, ActionDialog, ActionList } from './actions';
import { afterSave } from './after-save';
import { evaluationsOf, gapsOf, hasAction, judgementOf, resultTone, type Gap, type Judgement } from './evaluation';
import { figure, percent } from './perf-format';
import { AchievementBar, Fact, Note, OverallResult } from './perf-ui';

const GAP_LABEL: Record<Gap, string> = {
  reason: tx('a reason'), explanation: tx('an explanation'), action: tx('a corrective action, or why none is needed'),
};

/** Why the targets were missed or beaten, and what will be done (spec section 11). */
export function EvaluationTab({ card }: { card: Scorecard }) {
  const { current, earlier } = evaluationsOf(card);
  const visible = !!current && 'summary' in current;
  return (
    <div className="space-y-5">
      {card.actions.includes('evaluate') ? <Editor key={card.id} card={card} />
        : visible ? <Result evaluation={current} card={card} actions={card.correctiveActions} />
          : (
            <p className="py-6 text-center text-sm text-muted-foreground">
              {card.status === 'review' || card.status === 'evaluated' ? tx('The evaluation is shown here once it is approved.') : tx('The evaluation is written when the period has ended.')}
            </p>
          )}
      <OwnerComment key={`comment-${current?.revision ?? 0}`} card={card} evaluation={current} />
      {earlier.length > 0 && (
        <section className="space-y-2">
          <h2 className="text-base font-semibold">{tx('Earlier evaluations')}</h2>
          {earlier.map((e) => (
            <details key={e.id} className="rounded-xl border bg-card p-4 shadow-sm">
              <summary className="cursor-pointer text-sm font-medium">
                {tx('Evaluation {{n}}', { n: e.revision })}: {percent(e.overall)} · {tx('approved by {{name}}', { name: e.approvedBy ?? '—' })} · {dateTime(e.approvedAt)}
              </summary>
              <div className="mt-3 space-y-3">
                <Note>{tx('Opened again by {{name}} on {{at}}: {{reason}}', { name: e.reopenedBy ?? '—', at: dateTime(e.reopenedAt), reason: e.reopenReason ?? '—' })}</Note>
                <OverallResult card={{ ...e, status: card.status }} />
                <Result evaluation={e} card={card} actions={[]} />
                {e.ownerComment && <Quote by={e.ownerCommentBy} at={e.ownerCommentAt} text={e.ownerComment} />}
              </div>
            </details>
          ))}
        </section>
      )}
    </div>
  );
}

/** The manager writes; the figures are those of the scorecard and are fixed when it is submitted (LIF-4). */
function Editor({ card }: { card: Scorecard }) {
  const { current } = evaluationsOf(card);
  // the version the form was opened with: somebody else's change is then refused instead of overwritten (LIF-9)
  const [version, setVersion] = useState(card.version);
  const [summary, setSummary] = useState(current?.summary ?? '');
  const [texts, setTexts] = useState<Record<string, Judgement>>({});
  const reasons = useReasons();
  const save = useSaveEvaluation();
  const submit = useSubmitEvaluation();
  const textOf = (goalId: string) => texts[goalId] ?? judgementOf(current?.goals.find((r) => r.goalId === goalId));
  const gaps = card.goals.map((g) => ({ goal: g, gaps: gapsOf(g.achievement, textOf(g.id), hasAction(card, g.id), card.actionBelow) })).filter((x) => x.gaps.length);
  const failed = (err: unknown) => notify.error(apiMessage(err, tx('The evaluation could not be saved')));
  const send = (thenSubmit: boolean) => afterSave(save.mutateAsync({
    id: card.id, version, summary: summary.trim() || null,
    goals: card.goals.map((g) => {
      const t = textOf(g.id);
      return { goalId: g.id, reasonId: t.reasonId || null, explanation: t.explanation.trim() || null, noActionNote: t.noActionNote.trim() || null };
    }),
  }), (saved) => {
    setVersion(saved.version);
    if (!thenSubmit) {
      notify.success(tx('Evaluation saved'));
      return;
    }
    return afterSave(submit.mutateAsync({ id: card.id, version: saved.version }), () => notify.success(tx('Submitted for approval')), failed);
  }, failed);
  const busy = save.isPending || submit.isPending;
  return (
    <section className="space-y-4" aria-label={tx('Evaluation')}>
      <p className="text-sm text-muted-foreground">{tx('The figures are calculated once more and fixed when you submit. The rating follows from them and cannot be typed over.')}</p>
      <ul className="space-y-3">
        {card.goals.map((g) => (
          <li key={g.id}>
            <GoalText goal={g} card={card} text={textOf(g.id)} reasons={reasons.data ?? []} onPut={(patch) => setTexts((old) => ({ ...old, [g.id]: { ...textOf(g.id), ...patch } }))} />
          </li>
        ))}
      </ul>
      <Field label={tx('Summary of the period')} htmlFor="evaluation-summary">
        <Textarea id="evaluation-summary" rows={4} maxLength={4000} value={summary} onChange={(e) => setSummary(e.target.value)} />
      </Field>
      {gaps.length > 0 && (
        <Note tone="warning">
          <p className="font-medium">{tx('Before you can submit:')}</p>
          <ul className="list-disc ps-4">{gaps.map((x) => <li key={x.goal.id}>{tx(x.goal.name)}: {x.gaps.map((k) => GAP_LABEL[k]).join(', ')}</li>)}</ul>
        </Note>
      )}
      <div className="flex flex-wrap justify-end gap-2">
        <Button variant="outline" disabled={busy} onClick={() => send(false)}>{save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}</Button>
        <Button disabled={busy || gaps.length > 0} onClick={() => send(true)}><Send className="me-1.5 h-4 w-4 rtl:-scale-x-100" />{tx('Submit evaluation')}</Button>
      </div>
    </section>
  );
}

function GoalText({ goal, card, text, reasons, onPut }: {
  goal: Goal; card: Scorecard; text: Judgement; reasons: Reason[]; onPut: (patch: Partial<Judgement>) => void;
}) {
  const [adding, setAdding] = useState(false);
  const id = `eval-${goal.id}`;
  const missed = goal.achievement !== null && goal.achievement < 100;
  const acted = hasAction(card, goal.id);
  const farBelow = goal.achievement !== null && goal.achievement < card.actionBelow;
  const actions = card.correctiveActions.filter((a) => a.goal?.id === goal.id);
  return (
    <div className="space-y-3 rounded-xl border bg-card p-4 shadow-sm">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h3 className="font-medium">{tx(goal.name)}</h3>
        <span className="text-sm tabular-nums text-muted-foreground">{goal.achievement === null ? tx('No data') : figure(goal.actual, goal)} / {figure(goal.target, goal)}</span>
      </div>
      <AchievementBar achievement={goal.achievement} progress={resultTone(goal.achievement, card.actionBelow)} />
      <div className="grid items-start gap-3 sm:grid-cols-[minmax(0,14rem)_1fr]">
        {missed && (
          <Field label={`${tx('Reason')} *`} htmlFor={`${id}-reason`}>
            <select id={`${id}-reason`} className={cn(selectClass, 'min-w-0')} value={text.reasonId} onChange={(e) => onPut({ reasonId: e.target.value })}>
              <option value="">{tx('Choose…')}</option>
              {reasons.filter((r) => r.isActive || r.id === text.reasonId).map((r) => <option key={r.id} value={r.id}>{tx(r.name)}</option>)}
            </select>
          </Field>
        )}
        <div className={missed ? undefined : 'sm:col-span-2'}>
          <Field label={missed ? `${tx('Explanation')} *` : goal.achievement === null ? `${tx('Why is there no data?')} *` : tx('What worked well?')} htmlFor={`${id}-text`}>
            <Textarea id={`${id}-text`} rows={2} maxLength={2000} value={text.explanation} onChange={(e) => onPut({ explanation: e.target.value })} />
          </Field>
        </div>
      </div>
      {actions.length > 0 && <ActionList actions={actions} className="shadow-none" />}
      {farBelow && !acted && (
        <Field label={tx('If no action is needed, say why')} htmlFor={`${id}-none`}>
          <Textarea id={`${id}-none`} rows={2} maxLength={2000} value={text.noActionNote} onChange={(e) => onPut({ noActionNote: e.target.value })} />
        </Field>
      )}
      {(missed || goal.achievement === null || actions.length > 0) && (
        <Button type="button" size="sm" variant="outline" onClick={() => setAdding(true)}><Plus className="me-1.5 h-4 w-4" />{tx('Add corrective action')}</Button>
      )}
      {adding && <ActionDialog goal={goal} onClose={() => setAdding(false)} />}
    </div>
  );
}

/** One evaluation as it was submitted. */
function Result({ evaluation, card, actions }: { evaluation: Evaluation; card: Scorecard; actions: CorrectiveAction[] }) {
  const fixed = evaluation.state !== 'open';
  return (
    <section className="space-y-3">
      {evaluation.summary && <p className="whitespace-pre-line rounded-xl border bg-card p-4 text-sm shadow-sm">{evaluation.summary}</p>}
      {!fixed && <Note>{tx('The manager is still writing this evaluation.')}</Note>}
      <ul className="grid gap-3 lg:grid-cols-2">
        {evaluation.goals.map((g) => <li key={g.goalId}><GoalAnswer goal={g} fixed={fixed} actionBelow={card.actionBelow} actions={actions.filter((a) => a.goal?.id === g.goalId)} /></li>)}
      </ul>
      {evaluation.submittedAt && (
        <p className="text-xs text-muted-foreground">
          {tx('Submitted by {{name}}', { name: evaluation.submittedBy ?? '—' })} · {dateTime(evaluation.submittedAt)}
          {evaluation.approvedAt && ` · ${tx('approved by {{name}}', { name: evaluation.approvedBy ?? '—' })} · ${dateTime(evaluation.approvedAt)}`}
        </p>
      )}
    </section>
  );
}

function GoalAnswer({ goal, fixed, actionBelow, actions }: { goal: GoalResult; fixed: boolean; actionBelow: number; actions: CorrectiveAction[] }) {
  const achievement = goal.achievement ?? null;
  return (
    <div className="h-full space-y-2 rounded-xl border bg-card p-4 text-sm shadow-sm">
      <h3 className="font-medium">{tx(goal.name)}</h3>
      {fixed && (
        <>
          <AchievementBar achievement={achievement} progress={resultTone(achievement, actionBelow)} />
          <div className="grid grid-cols-3 gap-3">
            <Fact label={tx('Target')}>{figure(goal.target, goal)}</Fact>
            <Fact label={tx('Actual')}>{achievement === null ? tx('No data') : figure(goal.actual, goal)}</Fact>
            <Fact label={tx('Weight')}>{percent(goal.weight, 2)}</Fact>
          </div>
        </>
      )}
      {goal.now && (
        <p className="text-xs font-medium text-amber-700 dark:text-amber-400">
          {tx('The records say {{actual}} now ({{percent}}). The approved result stays as it is.', { actual: figure(goal.now.actual, goal), percent: percent(goal.now.achievement) })}
        </p>
      )}
      {goal.reason && <p><span className="text-muted-foreground">{tx('Reason')}: </span>{tx(goal.reason)}</p>}
      {goal.explanation && <p className="whitespace-pre-line break-words">{goal.explanation}</p>}
      {goal.noActionNote && <p className="break-words"><span className="text-muted-foreground">{tx('No action needed')}: </span>{goal.noActionNote}</p>}
      {actions.map((a) => (
        <div key={a.id} className="break-words">
          <span className="text-muted-foreground">{tx('Corrective action')}: </span>{a.title}
          <div className="text-xs text-muted-foreground">{a.owner.name} · {tx('due {{day}}', { day: wallDate(a.dueDate) })} · {ACTION_LABEL[a.status]}</div>
        </div>
      ))}
      {!!goal.typedBy?.length && <p className="text-xs text-muted-foreground">{tx('Figures typed in by {{names}}', { names: goal.typedBy.join(', ') })}</p>}
      {!!goal.members?.length && (
        <details className="text-xs text-muted-foreground">
          <summary className="cursor-pointer">{tx('Results of {{n}} people were counted', { n: goal.members.length })}</summary>
          <p className="mt-1">{goal.members.map((m) => m.name).join(', ')}</p>
        </details>
      )}
    </div>
  );
}

/** EVA-6: the person concerned says something too, beside the manager. */
function OwnerComment({ card, evaluation }: { card: Scorecard; evaluation: Evaluation | undefined }) {
  const [text, setText] = useState(evaluation?.ownerComment ?? '');
  const save = useSaveOwnerComment();
  if (!card.actions.includes('comment')) {
    return evaluation?.ownerComment ? <Quote by={evaluation.ownerCommentBy} at={evaluation.ownerCommentAt} text={evaluation.ownerComment} /> : null;
  }
  return (
    <section className="space-y-2 rounded-xl border bg-card p-4 shadow-sm">
      <Label htmlFor="owner-comment">{tx('Your comment on this period')}</Label>
      <Textarea id="owner-comment" rows={3} maxLength={4000} value={text} onChange={(e) => setText(e.target.value)} />
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-xs text-muted-foreground">{tx('The manager and the approver read it.')}</p>
        <Button size="sm" variant="outline" disabled={save.isPending || text.trim() === (evaluation?.ownerComment ?? '')} onClick={() => afterSave(save.mutateAsync({ id: card.id, comment: text.trim() || null }),
          () => notify.success(tx('Comment saved')), (err) => notify.error(apiMessage(err, tx('The comment could not be saved'))))}>{save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save comment')}</Button>
      </div>
    </section>
  );
}

function Quote({ by, at, text }: { by: string | null | undefined; at: string | null | undefined; text: string }) {
  return (
    <figure className="rounded-xl border bg-card p-4 text-sm shadow-sm">
      <blockquote className="whitespace-pre-line break-words border-s-2 ps-3">{text}</blockquote>
      <figcaption className="mt-1 text-xs text-muted-foreground">{tx('Comment of {{name}}', { name: by ?? '—' })}{at ? ` · ${dateTime(at)}` : ''}</figcaption>
    </figure>
  );
}
