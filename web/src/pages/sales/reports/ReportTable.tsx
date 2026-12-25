import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode, type RefObject } from 'react';
import { ArrowDown, ArrowUp, ChevronRight, ChevronsUpDown, Search } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import type { ReportColumn, ReportResult, ReportRow } from '@/features/sales/report-center-api';
import { AS_SENT, formatCell, NUMERIC, searchedHere, shownReport, statusTone, TONE_CLASS, type TableView } from './report-format';

function Cell({ col, row }: { col: ReportColumn; row: ReportRow }) {
  const v = row[col.key];
  if (col.type === 'status' && v != null && v !== '') {
    return <span className={cn('whitespace-nowrap rounded-full px-2 py-0.5 text-xs font-medium', TONE_CLASS[statusTone(String(v))])}>{formatCell(v, 'status')}</span>;
  }
  const txt = formatCell(v, col.type, row);
  const negative = (NUMERIC.includes(col.type) || col.type === 'auto') && typeof v === 'number' && v < 0;
  return <span className={cn(negative && 'text-rose-600 dark:text-rose-400')}>{txt}</span>;
}

const drills = (r: ReportRow) => !!(r._route || r._drill);

/** What a shortened table says about itself, in the user's language. */
export function cutText(cut: NonNullable<ReportResult['cut']>): string {
  const n = { shown: cut.shown.toLocaleString(), of: cut.of.toLocaleString() };
  if (cut.kind === 'top') return tx('Top {{shown}} of {{of}}. Totals and shares cover all {{of}}.', n);
  if (cut.kind === 'latest') return tx('The latest {{shown}} of {{of}} rows. Totals cover all {{of}}.', n);
  return tx('The first {{shown}} of {{of}} rows. Totals cover all {{of}}.', n);
}

/** A report with what its reader looks for in the table and sorts it by; print and files take `shown`, the rows on the screen. */
export interface Reading { report: ReportResult | undefined; shown: ReportResult | undefined; view: TableView; setView: (v: TableView) => void }

export function useReading(report: ReportResult | undefined): Reading {
  const [view, setView] = useState(AS_SENT);
  const shown = useMemo(() => report && shownReport(report, view), [report, view]);
  return { report, shown, view, setView };
}

/** How many rows are drawn at first, and with each more. */
const STEP = 200;

/**
 * The line in place of the rows not drawn yet. It draws them itself as it comes near, and it stands inside the list: the total is
 * always in view, and right under row 200 it read as the sum of the rows above it, all zeros when a year began with days without sales.
 */
function MoreRows({ count, span, box, draw }: { count: number; span: number; box: RefObject<HTMLDivElement | null>; draw: () => void }) {
  const line = useRef<HTMLTableRowElement>(null);
  useEffect(() => {
    if (!line.current) return;
    // a new one looks at once, so it goes on for as long as the line stays near
    const near = new IntersectionObserver((seen) => { if (seen.some((s) => s.isIntersecting)) draw(); }, { root: box.current, rootMargin: '0px 0px 1000px 0px' });
    near.observe(line.current);
    return () => near.disconnect();
  }, [count, box, draw]);
  return (
    <tr ref={line} className="border-t">
      <td colSpan={span} className="p-2 text-center">
        <Button variant="ghost" size="sm" onClick={draw}>{tx('Show more')} ({count.toLocaleString()})</Button>
      </td>
    </tr>
  );
}

/**
 * The rows of a report. A report that is searched on the server has its search among the filters; the others get a search box
 * here, and their totals line then adds up the rows it leaves.
 */
export function ReportTable({ reading, onDrill, opens = drills, actions }: {
  reading: Reading; onDrill: (row: ReportRow) => void;
  /** Whether a row can be clicked: it leads to another report or page, unless the page says otherwise. */
  opens?: (row: ReportRow) => boolean;
  /** Buttons at the end of a row. */
  actions?: (row: ReportRow) => ReactNode;
}) {
  const { report, shown, view: { q, sort }, setView } = reading;
  const [limit, setLimit] = useState(STEP);
  const draw = useCallback(() => setLimit((l) => l + STEP), []);
  const box = useRef<HTMLDivElement>(null);
  if (!report || !shown) return null;
  const { rows, totals } = shown;
  const right = (c: ReportColumn) => NUMERIC.includes(c.type) || c.type === 'auto';
  // the first column stays in view when a wide table is moved sideways (not on a phone, where it would take half the screen);
  // long names give way when many columns share the width, the whole text is in the tooltip
  const pinned = 'sm:sticky sm:start-0 sm:z-[1] sm:border-e';
  const words = report.columns.length >= 9 ? 'max-w-[180px] truncate' : 'max-w-[280px] truncate';
  // words start at A, figures at the largest, dates at the latest; the second click turns it round, the third drops it
  const next = (c: ReportColumn) => {
    const first = right(c) || c.type === 'date' || c.type === 'month' ? -1 : 1;
    setView({ q, sort: sort?.key !== c.key ? { key: c.key, dir: first } : sort.dir === first ? { key: c.key, dir: first === 1 ? -1 : 1 } : null });
  };

  return (
    <div className="rounded-xl border bg-card shadow-sm">
      <div className="flex flex-wrap items-center gap-x-3 gap-y-2 border-b px-3 py-2 print:hidden">
        {/* once something is typed the box stays, however few rows the next filter leaves */}
        {searchedHere(report) && (report.rows.length > 5 || q !== '') && (
          <div className="relative">
            <Search className="pointer-events-none absolute start-2.5 top-2.5 h-4 w-4 text-muted-foreground" />
            <Input type="search" className="h-9 w-64 max-w-full ps-8" aria-label={tx('Find in this table…')} placeholder={tx('Find in this table…')} value={q} onChange={(e) => setView({ q: e.target.value, sort })} />
          </div>
        )}
        <span className="text-xs text-muted-foreground" aria-live="polite">
          {rows.length !== report.rows.length ? tx('{{shown}} of {{of}} rows', { shown: rows.length.toLocaleString(), of: report.rows.length.toLocaleString() }) : report.rows.length === 1 ? tx('1 row') : `${report.rows.length.toLocaleString()} ${tx('rows')}`}
        </span>
        {report.cut && (
          <span className="text-xs font-medium text-amber-700 dark:text-amber-300">
            {shown.cut ? cutText(shown.cut) : tx('Only the {{shown}} rows loaded are searched, of {{of}}.', { shown: report.cut.shown.toLocaleString(), of: report.cut.of.toLocaleString() })}
          </span>
        )}
      </div>
      <div ref={box} className="max-h-[70vh] overflow-auto print:max-h-none">
        <table className="w-full text-sm">
          <thead className="sticky top-0 z-10 bg-muted text-start text-xs font-semibold uppercase tracking-wide text-muted-foreground">
            <tr>
              {report.columns.map((c, ci) => {
                const on = sort?.key === c.key;
                const Arrow = !on ? ChevronsUpDown : sort.dir === -1 ? ArrowDown : ArrowUp;
                return (
                  <th key={c.key} scope="col" aria-sort={on ? (sort.dir === -1 ? 'descending' : 'ascending') : undefined} className={cn('p-0 align-bottom', right(c) ? 'text-end' : 'text-start', ci === 0 && cn(pinned, 'bg-muted'))}>
                    <button type="button" onClick={() => next(c)} className={cn('group relative w-full px-3 py-2 uppercase leading-tight hover:text-foreground', right(c) ? 'text-end' : 'text-start')}>
                      {/* a long heading takes a second line before the table has to scroll sideways */}
                      {tx(c.label)}
                      {/* in the padding, so that it takes no width from the figures */}
                      <Arrow className={cn('absolute bottom-2 end-0 h-3 w-3', !on && 'opacity-0 group-hover:opacity-50')} aria-hidden />
                    </button>
                  </th>
                );
              })}
              <th className="w-6" aria-hidden />
            </tr>
          </thead>
          <tbody>
            {rows.length === 0 && (
              <tr><td colSpan={report.columns.length + 1} className="px-3 py-10 text-center text-sm text-muted-foreground">
                {report.rows.length === 0 ? tx('No data for these filters.') : tx('No row of this table has these words.')}</td></tr>
            )}
            {rows.slice(0, limit).map((r, i) => {
              const drill = opens(r);
              return (
                <tr key={i} onClick={drill ? () => onDrill(r) : undefined} tabIndex={drill ? 0 : undefined}
                  onKeyDown={drill ? (e) => { if (e.key === 'Enter' && e.target === e.currentTarget) onDrill(r); } : undefined}
                  className={cn('group/row border-t', drill && 'cursor-pointer hover:bg-muted focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-primary')}>
                  {report.columns.map((c, ci) => (
                    <td key={c.key} title={right(c) || c.type === 'status' ? undefined : formatCell(r[c.key], c.type, r)}
                      className={cn('px-3 py-2', right(c) ? 'whitespace-nowrap text-end tabular-nums' : words, ci === 0 && cn('font-medium bg-card', pinned, drill && 'group-hover/row:bg-muted'))}>
                      <Cell col={c} row={r} />
                    </td>
                  ))}
                  {actions
                    ? <td className="whitespace-nowrap px-2 py-1 text-end print:hidden" onClick={(e) => e.stopPropagation()}>{actions(r)}</td>
                    : <td className="pe-2 text-muted-foreground">{drill && <ChevronRight className="h-4 w-4 rtl:rotate-180" />}</td>}
                </tr>
              );
            })}
            {rows.length > limit && <MoreRows count={rows.length - limit} span={report.columns.length + 1} box={box} draw={draw} />}
          </tbody>
          {Object.keys(totals).length > 0 && rows.length > 0 && (
            <tfoot className="sticky bottom-0 z-10 bg-muted font-semibold">
              <tr className="border-t-2">
                {report.columns.map((c, ci) => (
                  <td key={c.key} className={cn('whitespace-nowrap px-3 py-2', right(c) && 'text-end tabular-nums', ci === 0 && cn(pinned, 'bg-muted'))}>
                    {totals[c.key] !== undefined && totals[c.key] !== null ? formatCell(totals[c.key], c.type === 'auto' ? 'number' : c.type) : ''}
                  </td>
                ))}
                <td />
              </tr>
            </tfoot>
          )}
        </table>
      </div>
    </div>
  );
}
