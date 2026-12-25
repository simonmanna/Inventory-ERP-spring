import { useRef, useState } from 'react';
import { Loader2, Paperclip, Pencil, Trash2, X } from 'lucide-react';
import { ConfirmDialog } from '@/components/confirm-dialog';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Skeleton } from '@/components/ui/skeleton';
import { Textarea } from '@/components/ui/textarea';
import {
  entryFileUrl, useAttachEntryFile, useDeleteEntry, useEntries, useRemoveEntryFile, useSaveEntry, type Entry, type EntryList, type Goal,
} from '@/features/performance/api';
import { Field } from '@/pages/hr/hr-ui';
import { localDay } from '@/lib/dates';
import { dateTime, wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { afterSave } from './after-save';
import { isNumber, numberText } from './goal-editor';
import { UNIT_LABEL, figure, periodLabel, twoParts } from './perf-format';
import { Fact } from './perf-ui';

/** Asks for a reason before something is sent back, withdrawn or cancelled. */
export function ReasonDialog({ title, description, label, confirmLabel, required, destructive, pending, onConfirm, onClose }: {
  title: string;
  description?: string;
  label: string;
  confirmLabel: string;
  required?: boolean;
  destructive?: boolean;
  pending: boolean;
  onConfirm: (reason: string) => void;
  onClose: () => void;
}) {
  const [reason, setReason] = useState('');
  return (
    <Dialog open onOpenChange={(o) => !o && !pending && onClose()}>
      <DialogContent className="w-[calc(100vw-2rem)] max-w-lg">
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          <DialogDescription>{description}</DialogDescription>
        </DialogHeader>
        <div className="grid gap-1.5">
          <Label htmlFor="perf-reason">{label}{required && ' *'}</Label>
          <Textarea id="perf-reason" rows={3} maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} autoFocus />
        </div>
        <DialogFooter className="gap-2">
          <Button variant="outline" disabled={pending} onClick={onClose}>{tx('Back')}</Button>
          <Button variant={destructive ? 'destructive' : 'default'} disabled={pending || (required && !reason.trim())} onClick={() => onConfirm(reason.trim())}>
            {pending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{confirmLabel}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** What the two parts of a figure are called for people who type them. */
function partNames(goal: Pick<Goal, 'method' | 'unit' | 'unitLabel'>): [string, string | null] {
  const unit = goal.unit === 'other' ? goal.unitLabel || UNIT_LABEL.other : UNIT_LABEL[goal.unit];
  switch (goal.method) {
    case 'average':
    case 'ratio': return [tx('First part (above the line)'), tx('Second part (below the line)')];
    case 'difference': return [tx('First part'), tx('Second part, taken away')];
    case 'closing': return [tx('Value on this day ({{unit}})', { unit }), null];
    default: return [tx('Achieved since the last entry ({{unit}})', { unit }), null];
  }
}

/** The typed-in figures of one goal: the list, and a form for who may enter them (KPI-5). */
export function EntriesDialog({ goalId, onClose }: { goalId: string; onClose: () => void }) {
  const { data, isLoading, error } = useEntries(goalId);
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-2xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{data ? tx(data.goal.name) : tx('Figures')}</DialogTitle>
          <DialogDescription>
            {data && `${data.scorecard.owner} · ${periodLabel(data.scorecard.periodType, data.scorecard.startDate, data.scorecard.endDate)}`}
          </DialogDescription>
        </DialogHeader>
        {isLoading && <Skeleton className="h-40" />}
        {!!error && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The figures could not be loaded.'))}</p>}
        {data && <Entries goalId={goalId} data={data} />}
      </DialogContent>
    </Dialog>
  );
}

function Entries({ goalId, data }: { goalId: string; data: EntryList }) {
  const { goal, scorecard, entries, canEnter } = data;
  const [editing, setEditing] = useState<Entry | null>(null);
  const [deleting, setDeleting] = useState<Entry | null>(null);
  const [detaching, setDetaching] = useState<Entry | null>(null);
  const remove = useDeleteEntry();
  const detach = useRemoveEntryFile();
  const two = twoParts(goal.method);
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 gap-3">
        <Fact label={tx('Target')}>{figure(goal.target, goal)}</Fact>
        <Fact label={tx('Actual so far')}>{figure(goal.actual, goal)}</Fact>
      </div>
      {canEnter && (
        <EntryForm key={editing?.id ?? `new-${entries.length}`} goalId={goalId} goal={goal} scorecard={scorecard} entry={editing} onDone={() => setEditing(null)} />
      )}
      {entries.length === 0 ? <p className="text-sm text-muted-foreground">{tx('No figure has been typed in yet.')}</p> : (
        <ul className="divide-y rounded-lg border">
          {entries.map((e) => (
            <li key={e.id} className="flex items-start justify-between gap-3 px-3 py-2 text-sm">
              <div className="min-w-0">
                <div className="flex flex-wrap items-baseline gap-x-2 font-medium tabular-nums">
                  {two ? `${e.part.toLocaleString()} / ${(e.whole ?? 0).toLocaleString()}` : figure(e.part, goal)}
                  <span className="font-normal text-muted-foreground">{wallDate(e.date)}</span>
                </div>
                {e.note && <div className="break-words">{e.note}</div>}
                {e.fileName && (
                  <div className="flex items-center gap-1 text-xs">
                    <button type="button" className="flex min-w-0 items-center gap-1 text-primary hover:underline" onClick={() => openFile(goalId, e.id)}>
                      <Paperclip className="h-3 w-3 shrink-0" /><span dir="auto" className="truncate">{e.fileName}</span>
                    </button>
                    {canEnter && (
                      <Button variant="ghost" size="icon" className="h-6 w-6 text-muted-foreground" aria-label={tx('Remove the file')} onClick={() => setDetaching(e)}><X className="h-3 w-3" /></Button>
                    )}
                  </div>
                )}
                <div className="text-xs text-muted-foreground">{e.enteredBy ?? '—'} · {dateTime(e.updatedAt ?? e.createdAt)}</div>
              </div>
              {canEnter && (
                <div className="flex shrink-0">
                  <AttachButton goalId={goalId} entry={e} />
                  <Button variant="ghost" size="icon" className="h-8 w-8" aria-label={tx('Correct this figure')} onClick={() => setEditing(e)}><Pencil className="h-4 w-4" /></Button>
                  <Button variant="ghost" size="icon" className="h-8 w-8 text-destructive" aria-label={tx('Delete')} onClick={() => setDeleting(e)}><Trash2 className="h-4 w-4" /></Button>
                </div>
              )}
            </li>
          ))}
        </ul>
      )}
      {deleting && (
        <ConfirmDialog open destructive title={tx('Delete this figure?')} confirmLabel={tx('Delete')} pending={remove.isPending}
          description={tx('The figure of {{day}} is removed. It stays in the audit log.', { day: wallDate(deleting.date) })}
          onOpenChange={(o) => !o && setDeleting(null)}
          onConfirm={() => remove.mutate({ goalId, id: deleting.id }, {
            onSuccess: () => { notify.success(tx('Figure deleted')); setDeleting(null); },
            onError: (err) => notify.error(apiMessage(err, tx('The figure could not be deleted'))),
          })} />
      )}
      {detaching && (
        <ConfirmDialog open destructive title={tx('Remove the file?')} confirmLabel={tx('Remove')} pending={detach.isPending}
          description={tx('{{name}} is deleted. The figure stays.', { name: detaching.fileName ?? '' })}
          onOpenChange={(o) => !o && setDetaching(null)}
          onConfirm={() => void afterSave(detach.mutateAsync({ goalId, id: detaching.id }),
            () => { notify.success(tx('File removed')); setDetaching(null); },
            (err) => notify.error(apiMessage(err, tx('The file could not be removed'))))} />
      )}
    </div>
  );
}

async function openFile(goalId: string, id: string) {
  try {
    window.open(await entryFileUrl(goalId, id), '_blank', 'noopener');
  } catch (err) {
    notify.error(apiMessage(err, tx('The file could not be opened')));
  }
}

/** Picks a file for a figure; it takes the place of the one that is there. */
function AttachButton({ goalId, entry }: { goalId: string; entry: Entry }) {
  const input = useRef<HTMLInputElement>(null);
  const attach = useAttachEntryFile();
  return (
    <>
      <Button variant="ghost" size="icon" className="h-8 w-8" disabled={attach.isPending} aria-label={entry.fileName ? tx('Replace the file') : tx('Attach a file')} onClick={() => input.current?.click()}>
        {attach.isPending ? <Loader2 className="h-4 w-4 animate-spin" /> : <Paperclip className="h-4 w-4" />}
      </Button>
      <input ref={input} type="file" hidden onChange={(e) => {
        const file = e.target.files?.[0];
        e.target.value = '';
        if (!file) return;
        void afterSave(attach.mutateAsync({ goalId, id: entry.id, file }), () => notify.success(tx('File attached')),
          (err) => notify.error(apiMessage(err, tx('The file could not be attached'))));
      }} />
    </>
  );
}

function EntryForm({ goalId, goal, scorecard, entry, onDone }: {
  goalId: string; goal: Goal; scorecard: EntryList['scorecard']; entry: Entry | null; onDone: () => void;
}) {
  const today = localDay();
  const last = today < scorecard.endDate ? today : scorecard.endDate;
  const [date, setDate] = useState(entry?.date ?? last);
  const [part, setPart] = useState(entry ? String(entry.part) : '');
  const [whole, setWhole] = useState(entry?.whole == null ? '' : String(entry.whole));
  const [note, setNote] = useState(entry?.note ?? '');
  const save = useSaveEntry();
  const [first, second] = partNames(goal);
  const ready = !!date && isNumber(part) && (!second || isNumber(whole));
  return (
    <form className="space-y-3 rounded-lg border bg-muted/30 p-3" onSubmit={(e) => {
      e.preventDefault();
      if (!ready) return;
      void afterSave(save.mutateAsync({ goalId, id: entry?.id, date, part: numberText(part) ?? '', whole: second ? numberText(whole) : null, note: note.trim() || null }),
        () => { notify.success(entry ? tx('Figure corrected') : tx('Figure saved')); onDone(); },
        (err) => notify.error(apiMessage(err, tx('The figure could not be saved'))));
    }}>
      <div className="grid items-start gap-3 sm:grid-cols-2">
        <Field label={tx('Day')} htmlFor="entry-date">
          <Input id="entry-date" type="date" min={scorecard.startDate} max={last} value={date} onChange={(e) => setDate(e.target.value)} />
        </Field>
        <Field label={first} htmlFor="entry-part">
          <Input id="entry-part" inputMode="decimal" value={part} onChange={(e) => setPart(e.target.value)} />
        </Field>
        {second && (
          <Field label={second} htmlFor="entry-whole">
            <Input id="entry-whole" inputMode="decimal" value={whole} onChange={(e) => setWhole(e.target.value)} />
          </Field>
        )}
        <Field label={tx('Note')} htmlFor="entry-note">
          <Input id="entry-note" maxLength={1000} value={note} onChange={(e) => setNote(e.target.value)} />
        </Field>
      </div>
      <div className="flex justify-end gap-2">
        {entry && <Button type="button" size="sm" variant="ghost" onClick={onDone}>{tx('Cancel')}</Button>}
        <Button type="submit" size="sm" disabled={!ready || save.isPending}>
          {save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{entry ? tx('Save correction') : tx('Add figure')}
        </Button>
      </div>
    </form>
  );
}
