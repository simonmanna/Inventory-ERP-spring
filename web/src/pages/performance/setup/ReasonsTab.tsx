import { useState } from 'react';
import { ArrowDown, ArrowUp, Loader2, Plus, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { useReasons, useSaveReasons, type Reason } from '@/features/performance/api';
import { Section } from '@/pages/hr/hr-ui';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { afterSave } from '../after-save';
import { Note } from '../perf-ui';

/** The reasons offered when a target was missed (EVA-3); the trends page counts them. */
export function ReasonsTab() {
  const { data, isLoading, error } = useReasons();
  if (isLoading) return <Skeleton className="h-64" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The reasons could not be loaded.'))}</p>;
  return <ReasonsForm key={JSON.stringify(data)} reasons={data} />;
}

interface Row { key: string; id?: string; name: string; isActive: boolean; used: boolean }

function ReasonsForm({ reasons }: { reasons: Reason[] }) {
  const [rows, setRows] = useState<Row[]>(() => reasons.map((r) => ({ key: r.id, ...r })));
  const [added, setAdded] = useState(0);
  const save = useSaveReasons();
  const put = (key: string, patch: Partial<Row>) => setRows(rows.map((r) => (r.key === key ? { ...r, ...patch } : r)));
  const move = (from: number, to: number) => {
    const out = [...rows];
    out.splice(to, 0, ...out.splice(from, 1));
    setRows(out);
  };
  const names = rows.map((r) => r.name.trim().toLowerCase());
  const problem = names.some((n) => !n) ? tx('Every reason needs a name.')
    : new Set(names).size < names.length ? tx('One reason is on the list twice.')
      : !rows.some((r) => r.isActive) ? tx('Keep at least one reason in use.') : null;
  return (
    <Section title={tx('Reasons for a missed target')} actions={(
      <Button size="sm" variant="outline" disabled={rows.length >= 50} onClick={() => { setRows([...rows, { key: `new-${added}`, name: '', isActive: true, used: false }]); setAdded(added + 1); }}>
        <Plus className="me-1.5 h-4 w-4" />{tx('Add reason')}
      </Button>
    )}>
      <Note>{tx('A reason that an evaluation uses cannot be deleted. Switch it off and nobody can choose it any more.')}</Note>
      <ul className="space-y-2">
        {rows.map((r, i) => (
          <li key={r.key} className="flex flex-wrap items-center gap-2 sm:flex-nowrap">
            <div className="order-1 flex shrink-0 sm:order-none">
              <Button type="button" variant="ghost" size="icon" className="h-8 w-8" disabled={i === 0} aria-label={tx('Move up')} onClick={() => move(i, i - 1)}><ArrowUp className="h-4 w-4" /></Button>
              <Button type="button" variant="ghost" size="icon" className="h-8 w-8" disabled={i === rows.length - 1} aria-label={tx('Move down')} onClick={() => move(i, i + 1)}><ArrowDown className="h-4 w-4" /></Button>
            </div>
            <Input maxLength={80} className="basis-full sm:basis-auto" aria-label={tx('Reason')} value={r.name} onChange={(e) => put(r.key, { name: e.target.value })} />
            <label className="order-1 flex shrink-0 items-center gap-1.5 text-sm sm:order-none">
              <input type="checkbox" className="h-4 w-4 accent-primary" checked={r.isActive} onChange={(e) => put(r.key, { isActive: e.target.checked })} />{tx('In use')}
            </label>
            <Button type="button" variant="ghost" size="icon" className="order-1 ms-auto h-8 w-8 shrink-0 text-destructive sm:order-none sm:ms-0" disabled={r.used || rows.length === 1} aria-label={tx('Remove reason')} onClick={() => setRows(rows.filter((x) => x.key !== r.key))}><Trash2 className="h-4 w-4" /></Button>
          </li>
        ))}
      </ul>
      {problem && <p className="text-sm text-destructive">{problem}</p>}
      <Button disabled={!!problem || save.isPending} onClick={() => afterSave(save.mutateAsync(rows.map((r) => ({ id: r.id, name: r.name.trim(), isActive: r.isActive }))),
        () => notify.success(tx('Reasons saved')), (err) => notify.error(apiMessage(err, tx('The reasons could not be saved'))))}>
        {save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}
      </Button>
    </Section>
  );
}
