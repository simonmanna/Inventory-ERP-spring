import type { ReactNode } from 'react';
import { ArrowRight } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import type { ReportParams, ReportRow } from '@/features/sales/report-center-api';
import { formatCell } from './report-format';

export type Open = (key: string, extra?: ReportParams) => void;
export type Top = { label: string; revenue: number; _drill?: ReportRow['_drill'] };

/** A small switch between ways to see the same card. */
export function Segment({ label, options, value, onChange }: { label: string; options: ReadonlyArray<readonly [string, string]>; value: string; onChange: (v: string) => void }) {
  return (
    <span className="flex rounded-md border p-0.5" role="group" aria-label={label}>
      {options.map(([v, l]) => (
        <button key={v} type="button" aria-pressed={value === v} onClick={() => onChange(v)}
          className={cn('rounded px-2 py-0.5 text-xs font-medium', value === v ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:bg-muted')}>{l}</button>
      ))}
    </span>
  );
}

/** A titled card of figures with a link to the report behind it. */
export function FigureCard({ title, action, onOpen, extra, children }: { title: string; action?: string; onOpen?: () => void; extra?: ReactNode; children: ReactNode }) {
  return (
    <div className="min-w-0 rounded-xl border bg-card p-4 shadow-sm">
      <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
        <h3 className="text-sm font-semibold">{title}</h3>
        <span className="flex items-center gap-3">
          {extra}
          {onOpen && <button type="button" onClick={onOpen} className="inline-flex items-center gap-1 text-xs text-primary hover:underline">{action}<ArrowRight className="h-3 w-3 rtl:rotate-180" /></button>}
        </span>
      </div>
      {children}
    </div>
  );
}

/** Names with their net sales, largest first; each opens what is behind it. */
export function TopList({ title, rows, report, onOpen, extra }: { title: string; rows: Top[]; report: string; onOpen: Open; extra?: ReactNode }) {
  const max = Math.max(1, ...rows.map((r) => Number(r.revenue) || 0));
  return (
    <FigureCard title={title} action={tx('Full report')} onOpen={() => onOpen(report)} extra={extra}>
      {rows.length === 0 && <p className="py-6 text-center text-sm text-muted-foreground">{tx('No sales in this period.')}</p>}
      <ul className="space-y-2.5">
        {rows.map((r, i) => (
          <li key={i}>
            <button type="button" className="w-full text-start" disabled={!r._drill} onClick={() => r._drill && onOpen(r._drill.report, r._drill.params)}>
              <span className="flex items-baseline justify-between gap-3 text-sm">
                <span className="truncate"><span className="me-1.5 text-xs text-muted-foreground">{i + 1}</span>{formatCell(r.label, 'text')}</span>
                <span className={cn('shrink-0 font-medium tabular-nums', Number(r.revenue) < 0 && 'text-rose-600 dark:text-rose-400')}>{formatCell(r.revenue, 'money')}</span>
              </span>
              <span className="mt-1 block h-1.5 overflow-hidden rounded-full bg-muted">
                <span className="block h-full rounded-full bg-primary" style={{ width: `${Math.max(0, (Number(r.revenue) / max) * 100)}%` }} />
              </span>
            </button>
          </li>
        ))}
      </ul>
    </FigureCard>
  );
}
