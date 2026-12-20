import { useState } from 'react';
import { Loader2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { useBelow, useHandDown, type Below, type BelowGoal, type Goal } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { afterSave } from './after-save';
import { addsUp } from './evaluation';
import { isNumber, numberText } from './goal-editor';
import { LEVEL_LABEL, STATUS_LABEL, figure } from './perf-format';
import { Note } from './perf-ui';

/** Splits one goal over the level below (LIF-10): each share becomes a goal on a draft of its owner. */
export function HandDownDialog({ goal, onClose }: { goal: Goal; onClose: () => void }) {
  const { data, isLoading, error } = useBelow(goal.id);
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-2xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{tx('Hand down: {{name}}', { name: tx(goal.name) })}</DialogTitle>
          <DialogDescription>{tx('Each share goes onto a draft. Its manager completes it and submits it for approval.')}</DialogDescription>
        </DialogHeader>
        {isLoading && <Skeleton className="h-40" />}
        {!!error && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The people below could not be loaded.'))}</p>}
        {data && <Shares data={data} onClose={onClose} />}
      </DialogContent>
    </Dialog>
  );
}

interface Share { target: string; weight: string }

const keyOf = (o: Below) => `${o.level}-${o.id}`;
const open = (o: Below) => o.status === null || o.status === 'draft';

function Shares({ data, onClose }: { data: BelowGoal; onClose: () => void }) {
  const { goal, owners } = data;
  const [typed, setTyped] = useState<Record<string, Share>>({});
  const save = useHandDown();
  const textOf = (o: Below): Share => typed[keyOf(o)] ?? { target: o.target === null ? '' : String(o.target), weight: o.weight === null ? '' : String(o.weight) };
  const put = (o: Below, patch: Partial<Share>) => setTyped((old) => ({ ...old, [keyOf(o)]: { ...textOf(o), ...patch } }));
  // departments and teams share people, so a company goal is compared per kind of owner, not over both together
  const levels = [...new Set(owners.map((o) => o.level))];
  const changed = owners.filter((o) => open(o) && typed[keyOf(o)] && textOf(o).target.trim() !== '');
  const valid = changed.every((o) => isNumber(textOf(o).target) && (!textOf(o).weight.trim() || isNumber(textOf(o).weight)));
  const total = (level: string) => owners.filter((o) => o.level === level)
    .reduce((sum, o) => sum + (isNumber(textOf(o).target) ? Number(numberText(textOf(o).target)) : 0), 0);
  if (!owners.length) return <p className="text-sm text-muted-foreground">{tx('There is nobody below to hand this goal down to.')}</p>;
  return (
    <form className="space-y-4" onSubmit={(e) => {
      e.preventDefault();
      void afterSave(save.mutateAsync({ goalId: goal.id, targets: changed.map((o) => ({ level: o.level, ownerId: o.id, target: numberText(textOf(o).target) ?? '', weight: numberText(textOf(o).weight) })) }),
        () => { notify.success(tx('Handed down')); onClose(); }, (err) => notify.error(apiMessage(err, tx('The goal could not be handed down'))));
    }}>
      {levels.map((level) => {
        const sum = total(level);
        const gap = goal.target === null ? 0 : goal.target - sum;
        return (
          <section key={level} className="space-y-2">
            <div className="flex flex-wrap items-baseline justify-between gap-2">
              <h3 className="text-sm font-semibold">{LEVEL_LABEL[level]}</h3>
              {addsUp(goal.method) && (
                <span className={cn('text-sm tabular-nums', gap > 0 ? 'text-amber-700 dark:text-amber-400' : 'text-muted-foreground')}>
                  {tx('{{part}} of {{whole}} handed down', { part: figure(sum, goal), whole: figure(goal.target, goal) })}
                </span>
              )}
            </div>
            <ul className="divide-y rounded-lg border">
              {owners.filter((o) => o.level === level).map((o) => {
                const t = textOf(o);
                return (
                  <li key={keyOf(o)} className="grid grid-cols-[1fr_5rem] items-center gap-2 px-3 py-2 text-sm sm:grid-cols-[1fr_7rem_5rem]">
                    <span className="col-span-2 min-w-0 sm:col-span-1">
                      <span className="block break-words">{o.name}</span>
                      {!open(o) && o.status && <span className="block text-xs text-muted-foreground">{STATUS_LABEL[o.status]}</span>}
                    </span>
                    <Input inputMode="decimal" className="h-8" aria-label={tx('Target of {{name}}', { name: o.name })} placeholder={tx('Target')} disabled={!open(o)} value={t.target} onChange={(e) => put(o, { target: e.target.value })} />
                    <Input inputMode="decimal" className="h-8" aria-label={tx('Weight of {{name}} in %', { name: o.name })} placeholder={goal.weight === null ? '%' : `${goal.weight}%`} disabled={!open(o)} value={t.weight} onChange={(e) => put(o, { weight: e.target.value })} />
                  </li>
                );
              })}
            </ul>
          </section>
        );
      })}
      {owners.some((o) => !open(o)) && <Note>{tx('Submitted targets change by a target change on that scorecard.')}</Note>}
      <DialogFooter className="gap-2">
        <Button type="button" variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
        <Button type="submit" disabled={!changed.length || !valid || save.isPending}>{save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Hand down')}</Button>
      </DialogFooter>
    </form>
  );
}
