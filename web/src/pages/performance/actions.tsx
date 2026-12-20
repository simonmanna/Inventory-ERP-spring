import { useState } from 'react';
import { Link } from 'react-router';
import { Check, Loader2, Pencil, RotateCcw, X } from 'lucide-react';
import { StatusPill, type Tone } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { useChangeAction, useCreateAction, useEmployeeOptions, type ActionStatus, type CorrectiveAction, type Ref } from '@/features/performance/api';
import { Field } from '@/pages/hr/hr-ui';
import { localDay } from '@/lib/dates';
import { wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { afterSave } from './after-save';
import { ReasonDialog } from './dialogs';
import { LEVEL_LABEL, periodLabel } from './perf-format';

/** Corrective actions (EVA-5): what will be done about a goal, by whom and until when. */

export const ACTION_LABEL: Record<ActionStatus, string> = { open: tx('Open'), done: tx('Done'), cancelled: tx('Cancelled') };
const ACTION_TONE: Record<ActionStatus, Tone> = { open: 'info', done: 'success', cancelled: 'neutral' };

const failed = (err: unknown) => notify.error(apiMessage(err, tx('The action could not be saved')));

export function ActionList({ actions, withScorecard, className }: { actions: CorrectiveAction[]; withScorecard?: boolean; className?: string }) {
  const [finishing, setFinishing] = useState<{ action: CorrectiveAction; status: 'done' | 'cancelled' } | null>(null);
  const [editing, setEditing] = useState<CorrectiveAction | null>(null);
  const change = useChangeAction();
  const finish = (note: string) => finishing && afterSave(change.mutateAsync({ id: finishing.action.id, status: finishing.status, note }),
    () => { notify.success(finishing.status === 'done' ? tx('Reported as done') : tx('Action cancelled')); setFinishing(null); }, failed);
  return (
    <>
      <ul className={cn('divide-y rounded-xl border bg-card shadow-sm', className)}>
        {actions.map((a) => (
          <li key={a.id} className="flex flex-wrap items-start justify-between gap-x-4 gap-y-2 px-4 py-3 text-sm">
            <div className="min-w-0 flex-1 basis-60">
              <div className="break-words font-medium">{a.title}</div>
              <div className="text-xs text-muted-foreground">
                {a.owner.name} · <span className={a.overdue ? 'font-medium text-rose-700 dark:text-rose-400' : undefined}>{tx('due {{day}}', { day: wallDate(a.dueDate) })}</span>
                {!withScorecard && a.goal && ` · ${tx(a.goal.name)}`}
              </div>
              {withScorecard && a.scorecard && (
                <Link to={`/performance/scorecards/${a.scorecard.id}?tab=actions`} className="text-xs text-primary hover:underline">
                  {a.goal && tx(a.goal.name)} · {LEVEL_LABEL[a.scorecard.level]}: {a.scorecard.owner} · {periodLabel(a.scorecard.periodType, a.scorecard.startDate, a.scorecard.endDate)}
                </Link>
              )}
              {a.note && <p className="mt-1 whitespace-pre-line break-words">{a.note}</p>}
              {a.finishedAt && <div className="text-xs text-muted-foreground">{a.finishedBy ?? '—'} · {wallDate(localDay(new Date(a.finishedAt)))}</div>}
            </div>
            <div className="flex flex-wrap items-center gap-1">
              <StatusPill tone={a.overdue ? 'danger' : ACTION_TONE[a.status]}>{a.overdue ? tx('Overdue') : ACTION_LABEL[a.status]}</StatusPill>
              {a.canFinish && <Button size="sm" variant="outline" className="h-8" onClick={() => setFinishing({ action: a, status: 'done' })}><Check className="me-1 h-4 w-4" />{tx('Done')}</Button>}
              {a.canEdit && a.status === 'open' && (
                <>
                  <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('Change action')} onClick={() => setEditing(a)}><Pencil className="h-4 w-4" /></Button>
                  <Button size="icon" variant="ghost" className="h-8 w-8 text-destructive" aria-label={tx('Cancel action')} onClick={() => setFinishing({ action: a, status: 'cancelled' })}><X className="h-4 w-4" /></Button>
                </>
              )}
              {a.canEdit && a.status !== 'open' && (
                <Button size="icon" variant="ghost" className="h-8 w-8" disabled={change.isPending} aria-label={tx('Open the action again')}
                  onClick={() => afterSave(change.mutateAsync({ id: a.id, status: 'open' }), () => notify.success(tx('The action is open again')), failed)}>
                  <RotateCcw className="h-4 w-4 rtl:-scale-x-100" />
                </Button>
              )}
            </div>
          </li>
        ))}
      </ul>
      {finishing && (
        <ReasonDialog required title={finishing.status === 'done' ? tx('Report as done?') : tx('Cancel this action?')} description={finishing.action.title}
          label={finishing.status === 'done' ? tx('What came out of it?') : tx('Reason')} confirmLabel={finishing.status === 'done' ? tx('Done') : tx('Cancel action')}
          destructive={finishing.status === 'cancelled'} pending={change.isPending} onClose={() => setFinishing(null)} onConfirm={finish} />
      )}
      {editing && <ActionDialog action={editing} onClose={() => setEditing(null)} />}
    </>
  );
}

/** A new action for one goal, or the changes to an open one. */
export function ActionDialog({ goal, action, onClose }: { goal?: Ref; action?: CorrectiveAction; onClose: () => void }) {
  const [title, setTitle] = useState(action?.title ?? '');
  const [owner, setOwner] = useState<Ref | null>(action?.owner ?? null);
  const [dueDate, setDueDate] = useState(action?.dueDate ?? '');
  const create = useCreateAction();
  const change = useChangeAction();
  const pending = create.isPending || change.isPending;
  const ready = !!title.trim() && !!owner && !!dueDate;
  const save = () => {
    if (!owner) return;
    const done = () => { notify.success(tx('Action saved')); onClose(); };
    const body = { title: title.trim(), ownerId: owner.id, dueDate };
    if (action) void afterSave(change.mutateAsync({ id: action.id, ...body }), done, failed);
    else if (goal) void afterSave(create.mutateAsync({ goalId: goal.id, ...body }), done, failed);
  };
  return (
    <Dialog open onOpenChange={(o) => !o && !pending && onClose()}>
      <DialogContent className="w-[calc(100vw-2rem)] max-w-lg">
        <DialogHeader>
          <DialogTitle>{action ? tx('Change action') : tx('New corrective action')}</DialogTitle>
          <DialogDescription>{tx(goal?.name ?? action?.goal?.name ?? '')}</DialogDescription>
        </DialogHeader>
        <form className="grid gap-3" onSubmit={(e) => { e.preventDefault(); if (ready) save(); }}>
          <Field label={`${tx('What will be done?')} *`} htmlFor="action-title">
            <Input id="action-title" maxLength={300} value={title} onChange={(e) => setTitle(e.target.value)} autoFocus />
          </Field>
          <Field label={`${tx('Who does it?')} *`} htmlFor="action-owner"><EmployeeChoice id="action-owner" value={owner} onPick={setOwner} /></Field>
          <Field label={`${tx('Until when?')} *`} htmlFor="action-due">
            <Input id="action-due" type="date" min={action ? undefined : localDay()} value={dueDate} onChange={(e) => setDueDate(e.target.value)} />
          </Field>
          <DialogFooter className="gap-2">
            <Button type="button" variant="outline" disabled={pending} onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={!ready || pending}>{pending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

/** Anybody in the company by name: a manager needs no HR permission to agree an action with somebody. */
function EmployeeChoice({ id, value, onPick }: { id: string; value: Ref | null; onPick: (v: Ref | null) => void }) {
  const [search, setSearch] = useState('');
  const [open, setOpen] = useState(false);
  const found = useEmployeeOptions(search.trim(), open);
  const rows = found.data ?? [];
  return (
    <div id={id}>
      <SearchableSelect value={value?.id ?? ''} selectedLabel={value?.name} onQueryChange={setSearch} onOpenChange={setOpen} loading={found.isFetching}
        options={rows.map((o) => ({ value: o.id, label: o.name, code: o.code ?? undefined }))} placeholder={tx('Choose…')} searchPlaceholder={tx('Type a name or code…')}
        onValueChange={(v) => { const o = rows.find((x) => x.id === v); onPick(o ? { id: o.id, name: o.name } : null); }} />
    </div>
  );
}
