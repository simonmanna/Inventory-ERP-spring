import { useState } from 'react';
import { Loader2, Plus, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { useRatingBands, useSaveRatingBands, type Band } from '@/features/performance/api';
import { Section, selectClass } from '@/pages/hr/hr-ui';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { afterSave } from '../after-save';
import { isNumber, numberText } from '../goal-editor';
import { percent } from '../perf-format';
import { Note } from '../perf-ui';

/** From which result a rating begins, and the score it gives in the HR appraisal (CAL-8). */
export function BandsTab() {
  const { data, isLoading, error } = useRatingBands();
  if (isLoading) return <Skeleton className="h-64" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The rating bands could not be loaded.'))}</p>;
  return <BandsForm key={JSON.stringify(data)} bands={data} />;
}

interface Row { key: number; name: string; lowerLimit: string; score: string }

function BandsForm({ bands }: { bands: Band[] }) {
  const [rows, setRows] = useState<Row[]>(() => [...bands].sort((a, b) => b.lowerLimit - a.lowerLimit)
    .map((b, key) => ({ key, name: b.name, lowerLimit: String(b.lowerLimit), score: String(b.score) })));
  const save = useSaveRatingBands();
  const put = (key: number, patch: Partial<Row>) => setRows(rows.map((r) => (r.key === key ? { ...r, ...patch } : r)));
  const limits = rows.map((r) => (isNumber(r.lowerLimit) ? Number(numberText(r.lowerLimit)) : NaN));
  const problem = rows.some((r) => !r.name.trim()) ? tx('Every band needs a name.')
    : limits.some((l) => Number.isNaN(l) || l < 0) ? tx('Every band needs a lower limit in percent.')
      : new Set(limits).size < limits.length ? tx('Two bands begin at the same limit.')
        : !limits.includes(0) ? tx('One band must begin at 0%, so that every result has a rating.') : null;
  const above = (limit: number) => Math.min(...limits.filter((l) => l > limit));
  return (
    <Section title={tx('Rating bands')} actions={(
      <Button size="sm" variant="outline" disabled={rows.length >= 10} onClick={() => setRows([...rows, { key: Math.max(0, ...rows.map((r) => r.key)) + 1, name: '', lowerLimit: '', score: '3' }])}>
        <Plus className="me-1.5 h-4 w-4" />{tx('Add band')}
      </Button>
    )}>
      <Note>{tx('A band starts at its lower limit. Changed bands count for scorecards that are still open; closed results keep their rating.')}</Note>
      <ul className="space-y-2">
        {rows.map((r, i) => (
          <li key={r.key} className="grid grid-cols-[1fr_auto] items-end gap-2 rounded-lg border p-2 sm:grid-cols-[2fr_1fr_1fr_1.4fr_auto]">
            <label className="col-span-2 grid gap-1 text-xs text-muted-foreground sm:col-span-1">{tx('Name')}
              <Input maxLength={60} className="text-sm text-foreground" value={r.name} onChange={(e) => put(r.key, { name: e.target.value })} />
            </label>
            <label className="grid gap-1 text-xs text-muted-foreground">{tx('From %')}
              <Input inputMode="decimal" className="text-sm text-foreground" value={r.lowerLimit} onChange={(e) => put(r.key, { lowerLimit: e.target.value })} />
            </label>
            <label className="grid gap-1 text-xs text-muted-foreground">{tx('Score')}
              <select className={cn(selectClass, 'h-10 text-foreground')} value={r.score} onChange={(e) => put(r.key, { score: e.target.value })}>
                {[5, 4, 3, 2, 1].map((n) => <option key={n} value={n}>{n}</option>)}
              </select>
            </label>
            <span className="pb-2 text-xs text-muted-foreground">
              {Number.isNaN(limits[i]) ? '' : Number.isFinite(above(limits[i])) ? tx('{{from}} to below {{to}}', { from: percent(limits[i]), to: percent(above(limits[i])) }) : tx('{{from}} and above', { from: percent(limits[i]) })}
            </span>
            <Button variant="ghost" size="icon" className="text-destructive" disabled={rows.length === 1} aria-label={tx('Remove band')} onClick={() => setRows(rows.filter((x) => x.key !== r.key))}><Trash2 className="h-4 w-4" /></Button>
          </li>
        ))}
      </ul>
      {problem && <p className="text-sm text-destructive">{problem}</p>}
      <Button disabled={!!problem || save.isPending} onClick={() => afterSave(save.mutateAsync(rows.map((r) => ({ name: r.name.trim(), lowerLimit: numberText(r.lowerLimit) ?? '0', score: Number(r.score) }))),
        () => notify.success(tx('Rating bands saved')), (err) => notify.error(apiMessage(err, tx('The rating bands could not be saved'))))}>
        {save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}
      </Button>
    </Section>
  );
}
