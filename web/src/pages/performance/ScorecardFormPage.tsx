import { useState, type ReactNode } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { ArrowLeft, Loader2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Label } from '@/components/ui/label';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { Skeleton } from '@/components/ui/skeleton';
import { Textarea } from '@/components/ui/textarea';
import {
  useChangeTargets, useCreateScorecard, useOwners, useScorecard, useScorecardCommand, useUpdateScorecard,
  type Level, type PeriodType, type Scorecard,
} from '@/features/performance/api';
import { Field, selectClass } from '@/pages/hr/hr-ui';
import { localDay } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { GoalsEditor, OpenPoints, periodOf, readyToSubmit } from './GoalsEditor';
import { ActionList } from './actions';
import { afterSave } from './after-save';
import { draftFrom, formOf, type GoalDraft } from './goal-editor';
import { LEVEL_LABEL, PERIOD_LABEL } from './perf-format';
import { Note, PeriodPicker } from './perf-ui';

const failed = (err: unknown) => notify.error(apiMessage(err, tx('The scorecard could not be saved')));

function Shell({ title, subtitle, back, children }: { title: string; subtitle?: string; back: string; children: ReactNode }) {
  return (
    <div className="mx-auto max-w-5xl space-y-5">
      <div>
        <Link to={back} className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground"><ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Back')}</Link>
        <h1 className="mt-1 text-2xl font-bold tracking-tight">{title}</h1>
        {subtitle && <p className="text-sm text-muted-foreground">{subtitle}</p>}
      </div>
      {children}
    </div>
  );
}

function Expectations({ value, onChange }: { value: string; onChange: (v: string) => void }) {
  return (
    <div className="grid gap-1.5">
      <Label htmlFor="expectations">{tx('Expectations for this period')}</Label>
      <Textarea id="expectations" rows={3} maxLength={4000} value={value} onChange={(e) => onChange(e.target.value)} />
    </div>
  );
}

/** A new scorecard: for whom, for which period, and its goals. */
export function ScorecardNewPage() {
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const has = useAuthStore((s) => s.hasPermission);
  const asked = params.get('level') as Level | null;
  const [level, setLevel] = useState<Level>(asked && asked in LEVEL_LABEL ? asked : 'employee');
  const [owner, setOwner] = useState<{ id: string; name: string } | null>(null);
  const askedPeriod = params.get('period') as PeriodType | null;
  const [type, setType] = useState<PeriodType>(askedPeriod && askedPeriod in PERIOD_LABEL ? askedPeriod : 'month');
  const [date, setDate] = useState<string | undefined>(params.get('date') ?? undefined);
  const [expectations, setExpectations] = useState('');
  const [goals, setGoals] = useState<GoalDraft[]>([]);
  const create = useCreateScorecard();
  const submit = useScorecardCommand();
  const complete = level === 'company' || !!owner;
  const save = (thenSubmit: boolean) =>
    afterSave(create.mutateAsync({
      level, ...(level === 'company' ? {} : { ownerId: owner?.id }), periodType: type, date: date ?? localDay(), expectations: expectations.trim() || null,
      goals: goals.map(formOf),
    }), (card) => {
      if (!thenSubmit) {
        notify.success(tx('Draft saved'), tx('Earlier figures are shown beside each goal now.'));
        navigate(`/performance/scorecards/${card.id}/edit`, { replace: true });
        return;
      }
      return afterSave(submit.mutateAsync({ id: card.id, command: 'submit', version: card.version }),
        () => { notify.success(tx('Submitted for approval')); navigate(`/performance/scorecards/${card.id}`, { replace: true }); },
        (err) => { failed(err); navigate(`/performance/scorecards/${card.id}/edit`, { replace: true }); });
    }, failed);
  const busy = create.isPending || submit.isPending;
  return (
    <Shell title={tx('New scorecard')} subtitle={tx('Choose who it is for and the period, then add the goals.')} back="/performance/scorecards">
      <div className="space-y-4 rounded-xl border bg-card p-4 shadow-sm">
        <div className="grid items-start gap-3 sm:grid-cols-2">
          <Field label={tx('Who is it for?')} htmlFor="level">
            <select id="level" className={selectClass} value={level} onChange={(e) => { setLevel(e.target.value as Level); setOwner(null); setGoals([]); }}>
              {(Object.keys(LEVEL_LABEL) as Level[]).map((l) => <option key={l} value={l}>{LEVEL_LABEL[l]}</option>)}
            </select>
          </Field>
          {level !== 'company' && <OwnerField level={level} owner={owner} onPick={setOwner} />}
        </div>
        <div className="grid gap-1.5">
          <Label>{tx('Period')}</Label>
          <PeriodPicker type={type} date={date} onChange={(t, d) => { setType(t); setDate(d); }} />
        </div>
        <Expectations value={expectations} onChange={setExpectations} />
      </div>
      <GoalsEditor level={level} ownerId={owner?.id} periodType={type} date={date ?? localDay()} goals={goals} onChange={setGoals} />
      <OpenPoints goals={goals} />
      {!has(PERMISSIONS.performance.manageAll) && (
        <p className="text-xs text-muted-foreground">{tx('You prepare scorecards for your own people, the teams you lead and the departments you manage.')}</p>
      )}
      <Buttons busy={busy} canSave={complete} canSubmit={complete && readyToSubmit(goals)} onSave={() => save(false)} onSubmit={() => save(true)}
        onCancel={() => navigate('/performance/scorecards')} />
    </Shell>
  );
}

function OwnerField({ level, owner, onPick }: { level: Level; owner: { id: string; name: string } | null; onPick: (o: { id: string; name: string } | null) => void }) {
  const [search, setSearch] = useState('');
  const [open, setOpen] = useState(false);
  const found = useOwners(level, search.trim(), open || !!owner);
  const rows = found.data ?? [];
  const chosen = rows.find((o) => o.id === owner?.id);
  const missing = chosen && !chosen.hasManager
    ? level === 'employee' ? tx('This person has no line manager, so nobody may be able to approve the targets. Set one in HR first.')
      : level === 'team' ? tx('This team has no leader. Set one in HR first.') : tx('This department has no manager. Set one in HR first.')
    : null;
  return (
    <div className="space-y-1.5">
      <Field label={LEVEL_LABEL[level]}>
        <SearchableSelect value={owner?.id ?? ''} selectedLabel={owner?.name} onQueryChange={setSearch} onOpenChange={setOpen} loading={found.isFetching}
          options={rows.map((o) => ({ value: o.id, label: o.name, code: o.code ?? undefined, hint: o.department ?? undefined }))}
          placeholder={tx('Choose…')} searchPlaceholder={tx('Type a name or code…')} emptyText={tx('Nobody you prepare scorecards for matches.')}
          onValueChange={(id) => { const o = rows.find((x) => x.id === id); onPick(o ? { id: o.id, name: o.name } : null); }} />
      </Field>
      {missing && <p className="text-xs text-amber-700 dark:text-amber-400">{missing}</p>}
    </div>
  );
}

function Buttons({ busy, canSave, canSubmit, onSave, onSubmit, onCancel }: {
  busy: boolean; canSave: boolean; canSubmit: boolean; onSave: () => void; onSubmit: () => void; onCancel: () => void;
}) {
  return (
    <div className="flex flex-wrap justify-end gap-2">
      <Button type="button" variant="ghost" disabled={busy} onClick={onCancel}>{tx('Cancel')}</Button>
      <Button type="button" variant="outline" disabled={busy || !canSave} onClick={onSave}>{tx('Save draft')}</Button>
      <Button type="button" disabled={busy || !canSubmit} onClick={onSubmit}>
        {busy && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Submit for approval')}
      </Button>
    </div>
  );
}

function useLoaded(children: (card: Scorecard) => ReactNode) {
  const { id } = useParams();
  const { data, isLoading, error } = useScorecard(id);
  if (isLoading) return <Skeleton className="h-96" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('This scorecard could not be opened.'))}</p>;
  return <>{children(data)}</>;
}

/** Changes a draft. */
export const ScorecardEditPage = () => useLoaded((card) => <EditForm key={`${card.id}-${card.version}`} card={card} />);

function EditForm({ card }: { card: Scorecard }) {
  const navigate = useNavigate();
  const [expectations, setExpectations] = useState(card.expectations ?? '');
  const [goals, setGoals] = useState<GoalDraft[]>(card.goals.map(draftFrom));
  const update = useUpdateScorecard();
  const submit = useScorecardCommand();
  const to = `/performance/scorecards/${card.id}`;
  if (!card.actions.includes('edit')) return <NotNow card={card} text={tx('Only a draft can be edited. Ask for a target change instead.')} />;
  const save = (thenSubmit: boolean) =>
    afterSave(update.mutateAsync({ id: card.id, version: card.version, expectations: expectations.trim() || null, goals: goals.map(formOf) }), (saved) => {
      if (!thenSubmit) {
        notify.success(tx('Draft saved'));
        return;
      }
      return afterSave(submit.mutateAsync({ id: card.id, command: 'submit', version: saved.version }),
        () => { notify.success(tx('Submitted for approval')); navigate(to, { replace: true }); }, failed);
    }, failed);
  return (
    <Shell title={card.owner.name} subtitle={`${LEVEL_LABEL[card.level]} · ${periodOf(card)}`} back={to}>
      <div className="rounded-xl border bg-card p-4 shadow-sm"><Expectations value={expectations} onChange={setExpectations} /></div>
      {card.earlierActions.length > 0 && (
        <section className="space-y-2">
          <h2 className="text-base font-semibold">{tx('Still open from earlier periods')}</h2>
          <ActionList actions={card.earlierActions} withScorecard />
        </section>
      )}
      <GoalsEditor level={card.level} ownerId={card.owner.id ?? undefined} periodType={card.periodType} date={card.startDate} goals={goals} onChange={setGoals} saved={card} />
      <OpenPoints goals={goals} />
      <Buttons busy={update.isPending || submit.isPending} canSave canSubmit={readyToSubmit(goals)} onSave={() => save(false)} onSubmit={() => save(true)}
        onCancel={() => navigate(to)} />
    </Shell>
  );
}

function NotNow({ card, text }: { card: Scorecard; text: string }) {
  return (
    <Shell title={card.owner.name} subtitle={periodOf(card)} back={`/performance/scorecards/${card.id}`}><Note>{text}</Note></Shell>
  );
}

/** Asks for other targets on an active scorecard; the old ones count until the change is approved (LIF-3). */
export const TargetChangePage = () => useLoaded((card) => <ChangeForm key={`${card.id}-${card.version}`} card={card} />);

function ChangeForm({ card }: { card: Scorecard }) {
  const navigate = useNavigate();
  const [goals, setGoals] = useState<GoalDraft[]>(card.goals.map(draftFrom));
  const [reason, setReason] = useState('');
  const change = useChangeTargets();
  const to = `/performance/scorecards/${card.id}`;
  if (!card.actions.includes('change_targets')) {
    return <NotNow card={card} text={card.change ? tx('A target change is already waiting for approval.') : tx('The targets cannot be changed now.')} />;
  }
  return (
    <Shell title={tx('Change targets')} subtitle={`${card.owner.name} · ${periodOf(card)}`} back={to}>
      <Note>{tx('The present targets count until the change is approved. They stay in the history.')}</Note>
      <GoalsEditor level={card.level} ownerId={card.owner.id ?? undefined} periodType={card.periodType} date={card.startDate} goals={goals} onChange={setGoals} saved={card} />
      <OpenPoints goals={goals} />
      <div className="grid gap-1.5">
        <Label htmlFor="reason">{tx('Why do the targets change?')} *</Label>
        <Textarea id="reason" rows={3} maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} />
      </div>
      <div className="flex flex-wrap justify-end gap-2">
        <Button type="button" variant="ghost" disabled={change.isPending} onClick={() => navigate(to)}>{tx('Cancel')}</Button>
        <Button type="button" disabled={change.isPending || !reason.trim() || !readyToSubmit(goals)}
          onClick={() => afterSave(change.mutateAsync({ id: card.id, version: card.version, reason: reason.trim(), goals: goals.map(formOf) }),
            () => { notify.success(tx('Sent for approval')); navigate(to, { replace: true }); }, failed)}>
          {change.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Ask for approval')}
        </Button>
      </div>
    </Shell>
  );
}
