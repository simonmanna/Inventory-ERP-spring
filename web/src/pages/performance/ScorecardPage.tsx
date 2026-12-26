import { useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import {
  ArrowLeft, CalendarPlus, Check, ChevronDown, FileDown, GitFork, Loader2, LockOpen, Pencil, Plus, RefreshCw, Send, SlidersHorizontal, Trash2, Undo2, UserX, X,
} from 'lucide-react';
import { ConfirmDialog } from '@/components/confirm-dialog';
import { StatusPill } from '@/components/list';
import { TrendChart } from '@/components/ops-dashboard/charts';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
  downloadScorecardPdf, useDecideScorecard, useDeleteScorecard, useNextPeriod, useScorecard, useScorecardCommand, useScorecardProgress,
  type Goal, type Scorecard, type ScorecardCommand, type TargetChange,
} from '@/features/performance/api';
import { selectClass } from '@/pages/hr/hr-ui';
import { localDay } from '@/lib/dates';
import { dateTime, wallDate, wallDay } from '@/lib/format';
import { currentLang, tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { EvaluationTab } from './EvaluationTab';
import { periodOf } from './GoalsEditor';
import { HandDownDialog } from './HandDownDialog';
import { ActionDialog, ActionList } from './actions';
import { EntriesDialog, ReasonDialog } from './dialogs';
import {
  DOCUMENT_LABEL, LEVEL_LABEL, METHOD_LABEL, SOURCE_LABEL, TARGET_STATE, dayRange, figure, measures, percent, twoParts,
} from './perf-format';
import { comparedPeriods } from './perf-periods';
import { AchievementBar, CompareLink, EarlierFigures, Fact, FiguresNote, GoalFacts, Note, OverallResult, ProgressTag, ResultTag, StatusTag, isOver } from './perf-ui';

/** One scorecard: its goals, how they ran day by day, and the history of targets and approvals. */
export function ScorecardPage() {
  const { id } = useParams();
  const [params, setParams] = useSearchParams();
  const { data: card, isLoading, error } = useScorecard(id);
  if (isLoading) return <Skeleton className="h-96" />;
  if (!card) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('This scorecard could not be opened.'))}</p>;
  const evaluated = isOver(card.status) || card.evaluations.length > 0;
  const openActions = card.correctiveActions.filter((a) => a.status === 'open').length + card.earlierActions.length;
  const tabs = ['goals', ...(evaluated ? ['evaluation'] : []), 'actions', 'progress', 'history'];
  const asked = params.get('tab') ?? (card.actions.includes('evaluate') ? 'evaluation' : 'goals');
  return (
    <div className="space-y-4">
      <Header card={card} />
      <Notices card={card} />
      <Tabs value={tabs.includes(asked) ? asked : 'goals'} onValueChange={(tab) => setParams({ tab }, { replace: true })}>
        <TabsList className="h-auto flex-wrap">
          <TabsTrigger value="goals">{tx('Goals')}</TabsTrigger>
          {evaluated && <TabsTrigger value="evaluation">{tx('Evaluation')}</TabsTrigger>}
          <TabsTrigger value="actions">{tx('Actions')}{openActions > 0 && ` (${openActions})`}</TabsTrigger>
          <TabsTrigger value="progress">{tx('Progress')}</TabsTrigger>
          <TabsTrigger value="history">{tx('History')}</TabsTrigger>
        </TabsList>
        <TabsContent value="goals"><Goals card={card} /></TabsContent>
        {evaluated && <TabsContent value="evaluation"><EvaluationTab card={card} /></TabsContent>}
        <TabsContent value="actions"><ActionsTab card={card} /></TabsContent>
        <TabsContent value="progress"><ProgressTab card={card} /></TabsContent>
        <TabsContent value="history"><History card={card} /></TabsContent>
      </Tabs>
    </div>
  );
}


type Asking = 'submit' | 'delete' | 'withdraw' | 'cancel' | 'reject' | 'reopen' | 'end';

function Header({ card }: { card: Scorecard }) {
  const navigate = useNavigate();
  const command = useScorecardCommand();
  const remove = useDeleteScorecard();
  const decide = useDecideScorecard();
  const nextPeriod = useNextPeriod();
  const [asking, setAsking] = useState<Asking | null>(null);
  const [printing, setPrinting] = useState(false);
  const can = (a: Scorecard['actions'][number]) => card.actions.includes(a);
  const busy = command.isPending || decide.isPending || remove.isPending || nextPeriod.isPending;
  const failed = (err: unknown) => notify.error(apiMessage(err, tx('The action failed')));
  const run = (c: ScorecardCommand, done: string, reason?: string) =>
    command.mutate({ id: card.id, command: c, version: card.version, reason }, {
      onSuccess: () => { notify.success(done); setAsking(null); },
      onError: failed,
    });
  const answer = (status: 'approved' | 'rejected', comment?: string) =>
    card.requestId && decide.mutate({ requestId: card.requestId, status, comment }, {
      onSuccess: () => { notify.success(status === 'approved' ? tx('Approved') : tx('Sent back')); setAsking(null); },
      onError: failed,
    });
  const copyOn = () => nextPeriod.mutate(card.id, {
    onSuccess: (n) => {
      if (n.created) notify.success(tx('Goals copied to the next period. Set the new targets.'));
      else notify.info(tx('The next period has a scorecard already.'));
      n.skipped.forEach((s) => notify.warning(tx('{{name}} was not copied', { name: s.name }), s.reason));
      navigate(`/performance/scorecards/${n.id}${n.created ? '/edit' : ''}`);
    },
    onError: failed,
  });
  const print = async () => {
    setPrinting(true);
    try {
      await downloadScorecardPdf(card.id);
    } catch (err) {
      notify.error(apiMessage(err, tx('The PDF could not be made')));
    } finally {
      setPrinting(false);
    }
  };
  return (
    <div className="space-y-3">
      <Link to="/performance/scorecards" className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground">
        <ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Scorecards')}
      </Link>
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div className="min-w-0">
          <h1 className="text-2xl font-bold tracking-tight">{card.owner.name}</h1>
          <p className="text-sm text-muted-foreground">
            {[LEVEL_LABEL[card.level], card.level !== 'department' && card.department, periodOf(card)].filter(Boolean).join(' · ')}
          </p>
          <div className="mt-2 flex flex-wrap items-center gap-2">
            <StatusTag status={card.status} />
            {card.responsible && <span className="text-sm text-muted-foreground">{tx('Responsible: {{name}}', { name: card.responsible.name })}</span>}
            <CompareLink level={card.level} ownerId={card.owner.id} type={card.periodType} />
          </div>
        </div>
        <div className="flex items-start gap-6"><OverallResult card={card} large /></div>
      </div>
      <div className="flex flex-wrap items-center gap-2">
        {can('decide') && (
          <>
            <Button disabled={busy} onClick={() => answer('approved')}>
              {decide.isPending ? <Loader2 className="me-1.5 h-4 w-4 animate-spin" /> : <Check className="me-1.5 h-4 w-4" />}{tx('Approve')}
            </Button>
            <Button variant="outline" disabled={busy} onClick={() => setAsking('reject')}><X className="me-1.5 h-4 w-4" />{tx('Send back')}</Button>
          </>
        )}
        {can('submit') && <Button disabled={busy} onClick={() => setAsking('submit')}><Send className="me-1.5 h-4 w-4 rtl:-scale-x-100" />{tx('Submit for approval')}</Button>}
        {can('edit') && <Button asChild variant="outline"><Link to={`/performance/scorecards/${card.id}/edit`}><Pencil className="me-1.5 h-4 w-4" />{tx('Edit')}</Link></Button>}
        {can('change_targets') && <Button asChild variant="outline"><Link to={`/performance/scorecards/${card.id}/change`}><SlidersHorizontal className="me-1.5 h-4 w-4" />{tx('Change targets')}</Link></Button>}
        {can('refresh') && (
          <Button variant="outline" disabled={busy} onClick={() => run('refresh', tx('Figures updated'))}>
            <RefreshCw className={cn('me-1.5 h-4 w-4', command.isPending && command.variables?.command === 'refresh' && 'animate-spin')} />{tx('Refresh figures')}
          </Button>
        )}
        {can('next_period') && <Button variant="outline" disabled={busy} onClick={copyOn}><CalendarPlus className="me-1.5 h-4 w-4" />{tx('Copy to next period')}</Button>}
        <Button variant="outline" disabled={printing} onClick={print}>
          {printing ? <Loader2 className="me-1.5 h-4 w-4 animate-spin" /> : <FileDown className="me-1.5 h-4 w-4" />}{tx('PDF')}
        </Button>
        {can('end_early') && <Button variant="outline" disabled={busy} onClick={() => setAsking('end')}><UserX className="me-1.5 h-4 w-4" />{tx('End early')}</Button>}
        {can('reopen') && <Button variant="ghost" disabled={busy} onClick={() => setAsking('reopen')}><LockOpen className="me-1.5 h-4 w-4" />{tx('Open again')}</Button>}
        {can('withdraw') && <Button variant="ghost" disabled={busy} onClick={() => setAsking('withdraw')}><Undo2 className="me-1.5 h-4 w-4 rtl:-scale-x-100" />{tx('Withdraw')}</Button>}
        {can('delete') && <Button variant="ghost" className="text-destructive" disabled={busy} onClick={() => setAsking('delete')}><Trash2 className="me-1.5 h-4 w-4" />{tx('Delete draft')}</Button>}
        {can('cancel') && <Button variant="ghost" className="text-destructive" disabled={busy} onClick={() => setAsking('cancel')}>{tx('Cancel scorecard')}</Button>}
      </div>
      <ConfirmDialog open={asking === 'submit'} title={tx('Submit for approval?')} confirmLabel={tx('Submit')} pending={command.isPending}
        description={tx('The targets cannot be edited while they wait for approval. You can withdraw them.')}
        onOpenChange={(o) => !o && setAsking(null)} onConfirm={() => run('submit', tx('Submitted for approval'))} />
      <ConfirmDialog open={asking === 'delete'} destructive title={tx('Delete this draft?')} confirmLabel={tx('Delete')} pending={remove.isPending}
        description={tx('It was never submitted, so nothing of it is kept.')} onOpenChange={(o) => !o && setAsking(null)}
        onConfirm={() => remove.mutate(card.id, { onSuccess: () => { notify.success(tx('Draft deleted')); navigate('/performance/scorecards', { replace: true }); }, onError: failed })} />
      {asking === 'withdraw' && (
        <ReasonDialog title={tx('Withdraw from approval?')} label={tx('Reason')} confirmLabel={tx('Withdraw')} pending={command.isPending}
          onClose={() => setAsking(null)} onConfirm={(r) => run('withdraw', tx('Withdrawn'), r || undefined)} />
      )}
      {asking === 'cancel' && (
        <ReasonDialog required destructive title={tx('Cancel this scorecard?')} label={tx('Reason')} confirmLabel={tx('Cancel scorecard')} pending={command.isPending}
          description={tx('Its history is kept. A new scorecard can be made for the same period.')}
          onClose={() => setAsking(null)} onConfirm={(r) => run('cancel', tx('Scorecard cancelled'), r)} />
      )}
      <ConfirmDialog open={asking === 'end'} title={tx('End this scorecard early?')} confirmLabel={tx('End early')} pending={command.isPending}
        description={tx('This person has left. The figures stop at their last working day and the evaluation can be written now.')}
        onOpenChange={(o) => !o && setAsking(null)} onConfirm={() => run('end-early', tx('Scorecard ended'))} />
      {asking === 'reopen' && (
        <ReasonDialog required title={tx('Open this evaluation again?')} label={tx('Reason')} confirmLabel={tx('Open again')} pending={command.isPending}
          description={tx('The present result is kept beside the new one. The new evaluation needs approval again.')}
          onClose={() => setAsking(null)} onConfirm={(r) => run('reopen', tx('The evaluation is open again'), r)} />
      )}
      {asking === 'reject' && (
        <ReasonDialog required title={tx('Send back?')} label={tx('What should change?')} confirmLabel={tx('Send back')} pending={decide.isPending}
          onClose={() => setAsking(null)} onConfirm={(r) => answer('rejected', r)} />
      )}
    </div>
  );
}

/** What somebody opening the scorecard has to know first. */
function Notices({ card }: { card: Scorecard }) {
  const last = card.approvals.length ? card.approvals[card.approvals.length - 1] : null;
  const refusal = last?.status === 'rejected' && !card.requestId ? last.decisions.find((d) => d.decision === 'rejected') : undefined;
  return (
    <div className="space-y-2">
      {refusal && (
        <Note tone="warning">
          <span className="font-medium">{tx('Sent back by {{name}}:', { name: refusal.decidedBy ?? '—' })}</span> {refusal.comment ?? '—'}
        </Note>
      )}
      {card.change && <Change change={card.change} />}
      {card.status === 'cancelled' && <Note>{tx('Cancelled: {{reason}}', { reason: card.cancelReason ?? '—' })}</Note>}
      {card.setAfterPeriod && <Note>{tx('These targets were approved after the period had ended.')}</Note>}
      {card.lastDay && <Note>{tx('Ended early: the figures run until {{day}}, the last working day.', { day: wallDate(card.lastDay) })}</Note>}
      {card.earlierActions.length > 0 && <Note>{tx('{{n}} actions of earlier periods are still open. They are under Actions.', { n: card.earlierActions.length })}</Note>}
      {card.expectations && (
        <div className="rounded-lg border p-3 text-sm"><span className="font-medium">{tx('Expectations for this period')}: </span><span className="whitespace-pre-line">{card.expectations}</span></div>
      )}
    </div>
  );
}

/** A proposed change beside what counts today. */
function Change({ change }: { change: TargetChange }) {
  return (
    <div className="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm dark:border-amber-500/40 dark:bg-amber-500/10">
      <p className="font-medium">{tx('A target change waits for approval')}</p>
      {change.reason && <p className="text-muted-foreground">{change.reason}</p>}
      <div className="mt-2 overflow-x-auto">
        <table className="w-full min-w-[28rem]">
          <thead>
            <tr className="text-xs text-muted-foreground">
              <th scope="col" className="py-1 text-start font-medium">{tx('Goal')}</th>
              <th scope="col" className="py-1 text-end font-medium">{tx('Target now')}</th>
              <th scope="col" className="py-1 text-end font-medium">{tx('Proposed')}</th>
              <th scope="col" className="py-1 text-end font-medium">{tx('Weight now')}</th>
              <th scope="col" className="py-1 text-end font-medium">{tx('Proposed')}</th>
            </tr>
          </thead>
          <tbody>
            {change.goals.map((g) => (
              <tr key={g.goalId} className="border-t border-amber-200 dark:border-amber-500/20">
                <td className="py-1">
                  {tx(g.name)} {g.isNew && <StatusPill tone="info">{tx('New')}</StatusPill>}{g.removed && <StatusPill tone="danger">{tx('Removed')}</StatusPill>}
                </td>
                <td className="py-1 text-end tabular-nums">{figure(g.targetNow, g)}</td>
                <td className={cn('py-1 text-end tabular-nums', g.target !== g.targetNow && 'font-semibold')}>{figure(g.target, g)}</td>
                <td className="py-1 text-end tabular-nums">{percent(g.weightNow, 2)}</td>
                <td className={cn('py-1 text-end tabular-nums', g.weight !== g.weightNow && 'font-semibold')}>{percent(g.weight, 2)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

function Goals({ card }: { card: Scorecard }) {
  const [entries, setEntries] = useState<string | null>(null);
  const [splitting, setSplitting] = useState<Goal | null>(null);
  const over = card.endDate < localDay() || !!card.lastDay;
  const failed = card.goals.filter((g) => g.failedAt).length;
  if (!card.goals.length) return <p className="py-8 text-center text-sm text-muted-foreground">{tx('This scorecard has no goals yet.')}</p>;
  return (
    <div className="space-y-3">
      <FiguresNote card={card} failed={failed} />
      <ul className="space-y-3">
        {card.goals.map((g) => <li key={g.id}><GoalCard goal={g} card={card} over={over} onEntries={() => setEntries(g.id)} onHandDown={() => setSplitting(g)} /></li>)}
      </ul>
      {entries && <EntriesDialog goalId={entries} onClose={() => setEntries(null)} />}
      {splitting && <HandDownDialog goal={splitting} onClose={() => setSplitting(null)} />}
    </div>
  );
}

function GoalCard({ goal, card, over, onEntries, onHandDown }: { goal: Goal; card: Scorecard; over: boolean; onEntries: () => void; onHandDown: () => void }) {
  const [open, setOpen] = useState(false);
  const typedIn = !goal.automatic && !goal.rollUp && (card.status === 'active' || card.status === 'review' || card.status === 'evaluated' || card.status === 'closed');
  const { source, handedDown } = goal;
  return (
    <div className="space-y-3 rounded-xl border bg-card p-4 shadow-sm">
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0">
          <h3 className="font-medium">{tx(goal.name)}</h3>
          <p className="text-xs text-muted-foreground">{measures(goal)}</p>
        </div>
        {isOver(card.status) ? <ResultTag achievement={goal.achievement} /> : <ProgressTag progress={goal.progress} />}
      </div>
      <AchievementBar achievement={goal.achievement} progress={goal.progress} />
      <GoalFacts goal={goal} over={over} />
      <EarlierFigures goal={goal} comparison={goal.comparison} periods={comparedPeriods(card)} />
      {!!goal.detail?.withoutRecords && (
        <p className="text-xs text-muted-foreground">
          {tx('{{n}} of {{people}} people have no attendance records in this period. They are not in the figure.', { n: goal.detail.withoutRecords, people: goal.detail.people ?? '—' })}
        </p>
      )}
      {goal.expectation && <p className="whitespace-pre-line text-sm"><span className="text-muted-foreground">{tx('Expected outcome')}: </span>{goal.expectation}</p>}
      {source && (source.gone || source.now !== null) && (
        <Note tone="warning">
          {source.gone ? tx('The target was copied from {{source}}, which does not exist any more.', { source: source.name ?? SOURCE_LABEL[source.kind] })
            : tx('The target was copied from {{source}}, which says {{amount}} now.', { source: source.name ?? SOURCE_LABEL[source.kind], amount: figure(source.now, goal) })}
        </Note>
      )}
      {goal.handedDownFrom && (
        <p className="text-xs text-muted-foreground">
          {goal.handedDownFrom.scorecardId
            ? <Link to={`/performance/scorecards/${goal.handedDownFrom.scorecardId}`} className="hover:underline">{tx('Handed down from {{name}}', { name: goal.handedDownFrom.owner })}</Link>
            : tx('Handed down from {{name}}', { name: goal.handedDownFrom.owner })}
        </p>
      )}
      {handedDown && <Below goal={goal} handedDown={handedDown} />}
      {goal.failedAt && (
        <p className="text-xs font-medium text-amber-700 dark:text-amber-400">
          {tx('This figure could not be updated on {{at}}. The last known figure is shown.', { at: dateTime(goal.failedAt) })}
        </p>
      )}
      <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-sm">
        <button type="button" aria-expanded={open} className="inline-flex items-center gap-1 text-primary hover:underline" onClick={() => setOpen(!open)}>
          {tx('How it is calculated')}<ChevronDown className={cn('h-4 w-4 transition-transform', open && 'rotate-180')} />
        </button>
        {typedIn && <button type="button" className="text-primary hover:underline" onClick={onEntries}>{tx('Figures typed in')}</button>}
        {goal.canHandDown && (
          <button type="button" className="inline-flex items-center gap-1 text-primary hover:underline" onClick={onHandDown}><GitFork className="h-3.5 w-3.5 rotate-180" aria-hidden />{tx('Hand down')}</button>
        )}
      </div>
      {open && <Calculation goal={goal} />}
    </div>
  );
}

/** Who has which share of this goal (LIF-10). */
function Below({ goal, handedDown }: { goal: Goal; handedDown: NonNullable<Goal['handedDown']> }) {
  const { total, gap, owners } = handedDown;
  return (
    <details className="rounded-lg border p-2.5 text-sm">
      <summary className="cursor-pointer">
        {total === null ? tx('Handed down to {{n}}', { n: owners.length })
          : tx('{{part}} of {{whole}} handed down', { part: figure(total, goal), whole: figure(goal.target, goal) })}
        {!!gap && gap > 0 && <span className="ms-1 font-medium text-amber-700 dark:text-amber-400">{tx('({{gap}} missing)', { gap: figure(gap, goal) })}</span>}
      </summary>
      <ul className="mt-2 divide-y">
        {owners.map((o, i) => (
          <li key={i} className="flex flex-wrap items-center justify-between gap-2 py-1.5">
            <span className="min-w-0">
              {o.scorecardId ? <Link to={`/performance/scorecards/${o.scorecardId}`} className="hover:underline">{o.owner}</Link> : o.owner}
              <span className="ms-1 text-xs text-muted-foreground">{LEVEL_LABEL[o.level]}</span>
            </span>
            <span className="flex items-center gap-2 whitespace-nowrap tabular-nums">
              {o.actual !== null && `${figure(o.actual, goal)} / `}{figure(o.target, goal)}
              {o.progress ? <ProgressTag progress={o.progress} /> : <StatusTag status={o.status} />}
            </span>
          </li>
        ))}
      </ul>
    </details>
  );
}

function ActionsTab({ card }: { card: Scorecard }) {
  const [goal, setGoal] = useState<Goal | null>(null);
  return (
    <div className="space-y-5">
      {card.actions.includes('add_action') && card.goals.length > 0 && (
        <div className="flex flex-wrap items-center gap-2">
          <Plus className="h-4 w-4 text-muted-foreground" aria-hidden />
          <select aria-label={tx('New corrective action')} className={selectClass} value="" onChange={(e) => setGoal(card.goals.find((g) => g.id === e.target.value) ?? null)}>
            <option value="">{tx('New action for a goal…')}</option>
            {card.goals.map((g) => <option key={g.id} value={g.id}>{tx(g.name)}</option>)}
          </select>
        </div>
      )}
      {card.correctiveActions.length > 0 ? <ActionList actions={card.correctiveActions} />
        : <p className="text-sm text-muted-foreground">{tx('No corrective action was agreed for this period.')}</p>}
      {card.earlierActions.length > 0 && (
        <section className="space-y-2">
          <h2 className="text-base font-semibold">{tx('Still open from earlier periods')}</h2>
          <ActionList actions={card.earlierActions} withScorecard />
        </section>
      )}
      {goal && <ActionDialog goal={goal} onClose={() => setGoal(null)} />}
    </div>
  );
}

function Calculation({ goal }: { goal: Goal }) {
  const two = twoParts(goal.method);
  return (
    <div className="grid grid-cols-2 gap-3 rounded-lg bg-muted/40 p-3 sm:grid-cols-4">
      <Fact label={tx('Method')}>{METHOD_LABEL[goal.method]}</Fact>
      <Fact label={tx('Direction')}>{goal.lowerIsBetter ? tx('Lower is better') : tx('Higher is better')}</Fact>
      <Fact label={tx('Source')}>{goal.automatic ? tx('Automatic') : goal.rollUp ? tx('Added up from the goals below') : tx('Typed in')}</Fact>
      <Fact label={tx('Looks after the KPI')}>{goal.kpiOwner?.name ?? '—'}</Fact>
      {two && (
        <>
          <Fact label={tx('First part')}>{goal.part === null ? '—' : goal.part.toLocaleString(undefined, { maximumFractionDigits: 2 })}</Fact>
          <Fact label={tx('Second part')}>{goal.whole === null ? '—' : goal.whole.toLocaleString(undefined, { maximumFractionDigits: 2 })}</Fact>
        </>
      )}
      <Fact label={tx('Expected by now')}>{figure(goal.expected, goal)}</Fact>
      <Fact label={tx('Variance to the full target')}>{figure(goal.variance, goal)}</Fact>
    </div>
  );
}

/** The figures of each day: the overall result, then every goal beside what was expected. */
function ProgressTab({ card }: { card: Scorecard }) {
  const { data, isLoading, error } = useScorecardProgress(card.id);
  if (isLoading) return <Skeleton className="h-64" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The figures could not be loaded.'))}</p>;
  const day = (d: string) => wallDay(d).toLocaleDateString(currentLang(), { day: 'numeric', month: 'short' });
  if (!data.overall.length) return <p className="py-8 text-center text-sm text-muted-foreground">{tx('There is one point for each day the figures were calculated. None yet.')}</p>;
  return (
    <div className="space-y-4">
      <Card>
        <CardHeader className="pb-2"><CardTitle className="text-base">{tx('Overall result')}</CardTitle></CardHeader>
        <CardContent>
          <TrendChart kind="line" data={data.overall.map((p) => ({ label: day(p.date), overall: p.overall }))}
            series={[{ key: 'overall', label: tx('Overall result') }]} format={(n) => percent(n)} />
        </CardContent>
      </Card>
      <div className="grid gap-4 lg:grid-cols-2">
        {data.goals.filter((g) => g.points.length).map((g) => (
          <Card key={g.id}>
            <CardHeader className="pb-2"><CardTitle className="text-base">{tx(g.name)}</CardTitle><p className="text-xs text-muted-foreground">{tx('Target')}: {figure(g.target, g)}</p></CardHeader>
            <CardContent>
              <TrendChart kind="line" height={200} data={g.points.map((p) => ({ label: day(p.date), actual: p.actual, expected: p.expected }))}
                series={[{ key: 'actual', label: tx('Actual') }, { key: 'expected', label: tx('Expected') }]} format={(n) => figure(n, g)}
                axisFormat={(n) => n.toLocaleString(undefined, { notation: 'compact' })} />
            </CardContent>
          </Card>
        ))}
      </div>
    </div>
  );
}

/** Every version of the targets and every decision, the newest first. */
function History({ card }: { card: Scorecard }) {
  return (
    <div className="grid gap-4 lg:grid-cols-2">
      <section className="space-y-3">
        <h2 className="text-base font-semibold">{tx('Targets')}</h2>
        {!card.targets.length && <p className="text-sm text-muted-foreground">{tx('The targets have not been submitted yet.')}</p>}
        {card.targets.map((v) => (
          <div key={v.version} className="rounded-xl border bg-card p-4 text-sm shadow-sm">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="font-medium">{tx('Version {{n}}', { n: v.version })}</span>
              <StatusPill tone={TARGET_STATE[v.state].tone}>{TARGET_STATE[v.state].label}</StatusPill>
            </div>
            <p className="text-xs text-muted-foreground">{v.proposedBy ?? '—'} · {dateTime(v.proposedAt)}</p>
            {v.reason && <p className="mt-1">{v.reason}</p>}
            <ul className="mt-2 divide-y">
              {v.goals.map((g) => (
                <li key={g.goalId} className="flex justify-between gap-3 py-1">
                  <span className="min-w-0 break-words">{tx(g.name)}</span>
                  <span className="whitespace-nowrap tabular-nums">{g.target === null ? tx('Removed') : `${figure(g.target, g)} · ${percent(g.weight, 2)}`}</span>
                </li>
              ))}
            </ul>
          </div>
        ))}
      </section>
      <section className="space-y-3">
        <h2 className="text-base font-semibold">{tx('Approvals')}</h2>
        {!card.approvals.length && <p className="text-sm text-muted-foreground">{tx('Nothing has been submitted yet.')}</p>}
        {[...card.approvals].reverse().map((a) => (
          <div key={a.id} className="rounded-xl border bg-card p-4 text-sm shadow-sm">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="font-medium">{DOCUMENT_LABEL[a.entityType as keyof typeof DOCUMENT_LABEL] ?? a.entityType}</span>
              <StatusPill tone={a.status === 'approved' ? 'success' : a.status === 'rejected' ? 'danger' : a.status === 'pending' ? 'warning' : 'neutral'}>
                {a.status === 'approved' ? tx('Approved') : a.status === 'rejected' ? tx('Sent back') : a.status === 'pending' ? tx('Waiting') : tx('Withdrawn')}
              </StatusPill>
            </div>
            <p className="text-xs text-muted-foreground">{tx('Submitted by {{name}}', { name: a.submittedBy ?? '—' })} · {dateTime(a.submittedAt)}</p>
            <ol className="mt-2 space-y-2">
              {a.decisions.map((d, i) => (
                <li key={i} className="border-s-2 ps-3">
                  <div>
                    {d.decision === 'approved' ? tx('Approved by {{name}}', { name: d.decidedBy ?? '—' }) : tx('Sent back by {{name}}', { name: d.decidedBy ?? '—' })}
                    {d.onBehalfOf && ` (${tx('for {{name}}', { name: d.onBehalfOf })})`}
                    {d.own && ` (${tx('their own proposal')})`}
                  </div>
                  {d.comment && <div className="text-muted-foreground">{d.comment}</div>}
                  <div className="text-xs text-muted-foreground">{dateTime(d.decidedAt)}</div>
                </li>
              ))}
            </ol>
          </div>
        ))}
        <p className="text-xs text-muted-foreground">{tx('Period')}: {dayRange(card.startDate, card.endDate)}</p>
      </section>
    </div>
  );
}

