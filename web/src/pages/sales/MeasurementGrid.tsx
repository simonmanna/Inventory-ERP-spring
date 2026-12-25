import { AlertTriangle, Check, Plus, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { WARNING_LABEL, newKey } from '@/features/sales/measurements-api';
import {
  accepted, complete, editRow, emptyRow, guessed, num, rowArea, totals, warnings, type EditGroup, type EditRow, type SheetUnit,
} from '@/features/sales/measurement-math';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';

export const blankRow = (): EditRow => ({
  key: newKey(), sideA: '', sideB: '', pieces: '', piecesSource: 'inferred', runSide: 'a', label: '', originalText: null,
  acknowledged: false, acknowledgedAt: null, sourceRowId: null,
});

export const qty = (v: number, digits = 4) => v.toLocaleString(undefined, { maximumFractionDigits: digits });

/** One group of a measurement sheet: every row as it was written, with what still needs a person's answer in amber. */
export function MeasurementGrid({ group, unit, readOnly, onChange, onRemove }: {
  group: EditGroup; unit: SheetUnit; readOnly: boolean; onChange: (g: EditGroup) => void; onRemove: () => void;
}) {
  const checks = warnings(unit, group.rows);
  const t = totals(unit, [group]);
  const patch = (key: string, p: Partial<EditRow>) => onChange({ ...group, rows: group.rows.map((r) => (r.key === key ? editRow(r, p) : r)) });
  const cell = 'h-8 px-2 text-sm tabular-nums';
  return (
    <section className="overflow-hidden rounded-xl border bg-card shadow-sm">
      <div className="flex flex-wrap items-center gap-2 border-b bg-muted/40 px-3 py-2">
        {readOnly ? <h2 className="font-semibold">{group.name}</h2>
          : <Input className="h-8 max-w-xs font-semibold" aria-label={tx('Group name')} value={group.name} onChange={(e) => onChange({ ...group, name: e.target.value })} />}
        <span className="text-xs text-muted-foreground">
          {t.rows} {tx('rows')} · {t.pieces} {tx('pcs')} · <b className="text-foreground">{qty(t.area)} m²</b> · {qty(t.run)} m{t.unchosen > 0 && ` (${tx('sides to choose')}: ${t.unchosen})`}
        </span>
        {!readOnly && <Button variant="ghost" size="sm" className="ml-auto text-destructive" onClick={onRemove}><Trash2 className="mr-1 h-3.5 w-3.5" />{tx('Remove group')}</Button>}
      </div>
      <div className="overflow-x-auto">
        <table className="w-full min-w-[760px] text-sm">
          <thead className="text-left text-xs text-muted-foreground">
            <tr>
              <th className="w-10 px-3 py-1.5">#</th><th className="w-24 px-1">{tx('1st side')} ({unit})</th><th className="w-24 px-1">{tx('2nd side')} ({unit})</th>
              <th className="w-36 px-1">{tx('Pieces')}</th><th className="w-40 px-1">{tx('Note')}</th><th className="w-24 px-1 text-right">m²</th>
              <th className="px-3">{tx('To check')}</th><th className="w-10" />
            </tr>
          </thead>
          <tbody>
            {group.rows.map((r, i) => {
              const open = guessed(r) && !emptyRow(r);
              const long = (num(r.sideB) ?? 0) > (num(r.sideA) ?? 0);
              const unusual = checks[i].length > 0;
              const bad = !emptyRow(r) && !complete(r);
              return (
                <tr key={r.key} className={cn('border-t align-middle', (open || (unusual && !accepted(r))) && 'bg-amber-50 dark:bg-amber-500/10', bad && 'bg-rose-50 dark:bg-rose-500/10')}
                  title={r.originalText ? `${tx('Written as')}: ${r.originalText}` : undefined}>
                  <td className="px-3 py-1 text-xs text-muted-foreground">{i + 1}</td>
                  <td className="px-1"><Input className={cell} inputMode="decimal" aria-label={`${tx('1st side')} ${i + 1}`} disabled={readOnly} value={r.sideA} onChange={(e) => patch(r.key, { sideA: e.target.value })} /></td>
                  <td className="px-1"><Input className={cell} inputMode="decimal" aria-label={`${tx('2nd side')} ${i + 1}`} disabled={readOnly} value={r.sideB} onChange={(e) => patch(r.key, { sideB: e.target.value })} /></td>
                  <td className="px-1">
                    <div className="flex items-center gap-1">
                      <Input className={cn(cell, 'w-16')} inputMode="numeric" aria-label={`${tx('Pieces')} ${i + 1}`} disabled={readOnly} value={r.pieces} placeholder="1" onChange={(e) => patch(r.key, { pieces: e.target.value })} />
                      {open && !readOnly && (
                        <Button variant="outline" size="sm" className="h-7 border-amber-400 px-2 text-xs" title={tx('Nobody wrote the number of pieces')}
                          onClick={() => onChange({ ...group, rows: group.rows.map((x) => (x.key === r.key ? { ...x, pieces: x.pieces.trim() || '1', piecesSource: 'confirmed' } : x)) })}>
                          <Check className="mr-0.5 h-3 w-3" />{tx('Confirm')}
                        </Button>
                      )}
                    </div>
                  </td>
                  <td className="px-1"><Input className="h-8 px-2 text-sm" aria-label={`${tx('Note')} ${i + 1}`} maxLength={60} disabled={readOnly} value={r.label} onChange={(e) => patch(r.key, { label: e.target.value })} /></td>
                  <td className="px-1 text-right tabular-nums">{complete(r) ? qty(rowArea(unit, r)) : '—'}</td>
                  <td className="px-3">
                    <div className="flex flex-wrap items-center gap-2 text-xs">
                      {bad && <span className="text-rose-700 dark:text-rose-300">{tx('Both sides and whole pieces are needed')}</span>}
                      {long && complete(r) && (
                        <span className="flex items-center gap-1">{tx('Running side')}:
                          {(['a', 'b'] as const).map((s) => (
                            <button key={s} type="button" disabled={readOnly} aria-pressed={r.runSide === s} onClick={() => patch(r.key, { runSide: s })}
                              className={cn('rounded border px-1.5 py-0.5 tabular-nums', r.runSide === s ? 'border-primary bg-primary/10 text-primary' : 'border-amber-400')}>{s === 'a' ? r.sideA : r.sideB}</button>
                          ))}
                        </span>
                      )}
                      {unusual && (
                        <span className="flex items-center gap-1 text-amber-800 dark:text-amber-300"><AlertTriangle className="h-3.5 w-3.5" />{checks[i].map((w) => WARNING_LABEL[w]).join(', ')}
                          {accepted(r) ? <span className="text-muted-foreground">({tx('accepted')})</span>
                            : !readOnly && <Button variant="outline" size="sm" className="h-6 px-2 text-xs" onClick={() => patch(r.key, { acknowledged: true })}>{tx('It is right')}</Button>}
                        </span>
                      )}
                    </div>
                  </td>
                  <td className="pr-2">{!readOnly && <Button variant="ghost" size="icon" className="h-7 w-7 text-muted-foreground hover:text-destructive" aria-label={`${tx('Remove row')} ${i + 1}`}
                    onClick={() => onChange({ ...group, rows: group.rows.filter((x) => x.key !== r.key) })}><Trash2 className="h-3.5 w-3.5" /></Button>}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {!readOnly && <div className="border-t p-2"><Button variant="ghost" size="sm" onClick={() => onChange({ ...group, rows: [...group.rows, blankRow()] })}><Plus className="mr-1 h-4 w-4" />{tx('Add row')}</Button></div>}
    </section>
  );
}
