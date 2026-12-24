import { useState } from 'react';
import { Link } from 'react-router';
import { CalendarCheck2, CheckCircle2, TriangleAlert } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { ConfirmDialog } from '@/components/confirm-dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { setCutOffDate, useCutOffCandidate, useOpeningAction, type OpeningMigration } from '@/features/opening-balances/api';
import { describeApiError } from '@/lib/api-error';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { useAuthStore } from '@/stores/auth.store';

/** Why the date stays as it is, in the user's language. */
function fixedText(by: NonNullable<OpeningMigration['fixedBy']>): string {
  switch (by) {
    case 'finished': return tx('The move from the old books is finished, so this date stays as it is.');
    case 'stock': return tx('Opening stock is posted for this date. It cannot be reversed, so the date is final.');
    case 'entries': return tx('Old balances are posted for this date. To change it, reverse them first.');
  }
}

/**
 * The first day the company works in this system (ADR-S108). Everything before it belongs to the old books. It is set once,
 * by whoever may finish the move, and is fixed as soon as something is posted for it.
 */
export function CutOffCard({ migration }: { migration: OpeningMigration }) {
  const maySet = useAuthStore((s) => s.permissions.includes(PERMISSIONS.openingBalance.close)) && migration.enabled;
  const [changing, setChanging] = useState(false);
  const { cutOffDate } = migration;

  return (
    <section className="rounded-xl border bg-card p-5 shadow-sm">
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div className="flex items-start gap-3">
          <CalendarCheck2 className="mt-0.5 h-5 w-5 shrink-0 text-primary" aria-hidden />
          <div>
            <h2 className="text-sm font-semibold">{tx('Cut-off date')}</h2>
            {cutOffDate ? (
              <p className="text-lg font-semibold">{date(cutOffDate)}</p>
            ) : (
              <p className="text-sm">{tx('Not set yet')}</p>
            )}
            <p className="max-w-xl text-sm text-muted-foreground">
              {tx('The first day your company works in this system. What was open at the start of that day is brought over from the old books.')}
            </p>
            {cutOffDate && migration.fixedBy && <p className="mt-1 max-w-xl text-xs text-muted-foreground">{fixedText(migration.fixedBy)}</p>}
            {migration.booksLockedThrough && <p className="mt-1 text-xs text-muted-foreground">{tx('The books are locked through {{v1}}.', { v1: date(migration.booksLockedThrough) })}</p>}
            {!cutOffDate && !maySet && <p className="mt-1 text-sm">{tx('A finance manager sets it. Old balances can be entered after that.')}</p>}
          </div>
        </div>
        {maySet && cutOffDate && migration.canChange && !changing && (
          <Button size="sm" variant="outline" onClick={() => setChanging(true)}>{tx('Change')}</Button>
        )}
      </div>
      {maySet && (!cutOffDate || changing) && <CutOffForm current={cutOffDate} onDone={() => setChanging(false)} />}
    </section>
  );
}

function CutOffForm({ current, onDone }: { current: string | null; onDone: () => void }) {
  const [day, setDay] = useState(current ?? '');
  const [asking, setAsking] = useState(false);
  const asked = useDebouncedValue(day, 300);
  const { data, isFetching, error } = useCutOffCandidate(asked, true);
  const save = useOpeningAction(setCutOffDate);
  const mayOpen = useAuthStore((s) => s.permissions.includes(PERMISSIONS.journalEntry.read));
  const checked = data && asked === day && !isFetching ? data : undefined;

  const set = async () => {
    try {
      await save.mutateAsync(day);
      notify.success(tx('Cut-off date set to {{v1}}', { v1: date(day) }));
      setAsking(false);
      onDone();
    } catch (e) {
      setAsking(false);
      notify.error(tx('The cut-off date could not be set'), describeApiError(e, tx('Try again.')));
    }
  };

  return (
    <div className="mt-4 space-y-3 border-t pt-4">
      <div className="flex flex-wrap items-end gap-3">
        <div className="space-y-1">
          <Label htmlFor="cut-off">{tx('First day in this system')}</Label>
          <Input id="cut-off" type="date" value={day} onChange={(e) => setDay(e.target.value)} className="w-44" />
        </div>
        <Button disabled={!checked || checked.entriesBefore > 0 || day === current || save.isPending} onClick={() => setAsking(true)}>
          {current ? tx('Change the cut-off date') : tx('Set the cut-off date')}
        </Button>
        {current && <Button variant="outline" onClick={onDone}>{tx('Cancel')}</Button>}
      </div>
      {error && <p role="alert" className="text-sm text-destructive">{describeApiError(error, tx('This date could not be checked.'))}</p>}
      {checked && checked.entriesBefore === 0 && (
        <p className="flex items-center gap-2 text-sm text-emerald-700 dark:text-emerald-400"><CheckCircle2 className="h-4 w-4" aria-hidden /> {tx('Nothing is posted before this day.')}</p>
      )}
      {checked && checked.entriesBefore > 0 && (
        <div role="alert" className="space-y-2 rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-sm dark:border-amber-800 dark:bg-amber-950/40">
          <p className="flex items-start gap-2">
            <TriangleAlert className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" aria-hidden />
            <span>
              {checked.entriesBefore === 1 ? tx('1 entry is posted before this day. It belongs to the time in this system, so the cut-off date cannot be later than it.')
                : tx('{{v1}} entries are posted before this day. They belong to the time in this system, so the cut-off date cannot be later than the first of them.', { v1: checked.entriesBefore })}
            </span>
          </p>
          <ul className="max-h-48 space-y-1 overflow-y-auto">
            {checked.firstEntriesBefore.map((e) => (
              <li key={e.id}>
                {date(e.postingDate)} · {mayOpen ? <Link className="font-medium text-primary hover:underline" to={`/journal-entries/${e.id}`}>{e.entryNumber ?? tx('Draft')}</Link> : e.entryNumber ?? tx('Draft')}
                {e.description ? ` · ${e.description}` : ''}
              </li>
            ))}
          </ul>
        </div>
      )}
      <ConfirmDialog
        open={asking}
        title={tx('Start on {{v1}}?', { v1: date(day) })}
        description={
          <>
            <p>{tx('Old balances are entered as of the start of this day and are posted once somebody has approved them.')}</p>
            <p>{tx('The first posted balance locks the books before this day: no sale, bill or payment can then be dated earlier. From then on the date stays as it is.')}</p>
          </>
        }
        confirmLabel={current ? tx('Change the cut-off date') : tx('Set the cut-off date')}
        pending={save.isPending}
        onConfirm={() => void set()}
        onOpenChange={setAsking}
      />
    </div>
  );
}
