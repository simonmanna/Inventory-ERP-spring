/**
 * The one table every POS report tab renders through.
 *
 * Each tab used to hand-roll its markup, its CSV builder and its PDF builder
 * separately, so a column could show one thing on screen and export another (and
 * several footers summed different columns than the ones above them). Declaring
 * columns once means the screen, the CSV and the PDF are the same report by
 * construction, and sorting comes for free on every tab.
 */
import React from 'react';
import { ArrowDown, ArrowUp, ChevronsUpDown, Download, FileText, Inbox } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { exportCSV } from '@/lib/export-csv';
import { exportPDF } from '@/lib/export-pdf';
import { convertedTo, rateLine } from './report-currency';
import { useTableSort } from './report-utils';
import { orgCur } from '@/features/pos/currency';
import { tx } from '@/lib/i18n/tx';

export interface ReportColumn<T> {
  key: string;
  header: string;
  align?: 'left' | 'right' | 'center';
  /** Value used for sorting; omit to make the column unsortable. */
  sort?: (row: T) => string | number | null | undefined;
  cell: (row: T) => React.ReactNode;
  /** Plain text for CSV. Omit for UI-only columns (action buttons). */
  text?: (row: T) => string;
  /** Formatted text for PDF; falls back to `text`. */
  pdf?: (row: T) => string;
  /** Footer cell — rendered in the totals row. */
  footer?: (rows: T[]) => React.ReactNode;
  className?: string;
}

/** The words of a cell, for the files. */
function wordsOf(node: React.ReactNode): string {
  if (React.isValidElement<{ children?: React.ReactNode }>(node)) return wordsOf(node.props.children);
  return React.Children.toArray(node).map((n) => (React.isValidElement(n) ? wordsOf(n) : String(n))).join('');
}

/** Set for a shop: its reports have no tables or order types, and nobody there is a waiter. */
export const ShopReports = React.createContext(false);

function shopColumns<T>(columns: Array<ReportColumn<T>>): Array<ReportColumn<T>> {
  const names: Record<string, string> = { waiter: tx('Sold by'), servedBy: tx('Rung up by'), server: tx('Rung up by') };
  return columns.filter((c) => c.key !== 'table' && c.key !== 'type')
    .map((c) => (names[c.key] ? { ...c, header: names[c.key] } : c));
}

interface Props<T> {
  title: string;
  rows: T[];
  columns: Array<ReportColumn<T>>;
  /** Base filename for exports (no extension). */
  exportName: string;
  /** PDF document title; defaults to `title`. */
  exportTitle?: string;
  loading?: boolean;
  emptyMessage?: string;
  rowKey?: (row: T, index: number) => string;
  initialSortKey?: string;
  initialSortDir?: 'asc' | 'desc';
  /** Rendered above the table (summary cards, notes). */
  children?: React.ReactNode;
  /** Explanatory line under the heading — what the numbers mean. */
  note?: React.ReactNode;
  /** Beside the export buttons, also when there are no rows. */
  actions?: React.ReactNode;
  rowClass?: (row: T) => string;
}

export function ReportTable<T>({
  title,
  rows,
  columns: allColumns,
  exportName,
  exportTitle,
  loading,
  emptyMessage = tx('No data for these filters.'),
  rowKey,
  initialSortKey,
  initialSortDir = 'desc',
  children,
  note,
  actions,
  rowClass,
}: Props<T>) {
  const shop = React.useContext(ShopReports);
  const columns = React.useMemo(() => (shop ? shopColumns(allColumns) : allColumns), [shop, allColumns]);
  const accessors = React.useMemo(() => {
    const map: Record<string, (row: T) => string | number | null | undefined> = {};
    for (const c of columns) if (c.sort) map[c.key] = c.sort;
    return map;
  }, [columns]);

  const { sorted, sortKey, dir, toggle } = useTableSort(rows, accessors, initialSortKey, initialSortDir);

  // Exports follow the SORTED, filtered view — what the user is looking at is
  // what lands in the file. The PDF ends with the totals too; the CSV holds rows only, so that they can be added up again.
  const exportable = columns.filter((c) => c.text);
  const headers = exportable.map((c) => c.header);
  // Files with converted amounts say so: in the name, and in a column of their own or under the title.
  const other = convertedTo();
  const file = other ? `${exportName}-${other.code}` : exportName;
  const handleCSV = () => exportCSV(`${file}.csv`, other ? [...headers, tx('Currency'), tx('Rate')] : headers,
    sorted.map((r) => [...exportable.map((c) => c.text!(r)), ...(other ? [other.code, rateLine(other, orgCur())] : [])]));
  const hasFooter = columns.some((c) => c.footer);
  const handlePDF = () =>
    exportPDF(`${file}.pdf`, exportTitle ?? title, headers, sorted.map((r) => exportable.map((c) => (c.pdf ?? c.text!)(r))), {
      subtitle: other ? `${tx('Amounts in {{ccy}}', { ccy: other.code })} (${rateLine(other, orgCur())})` : undefined,
      foot: hasFooter ? [exportable.map((c) => wordsOf(c.footer?.(sorted)))] : undefined,
    });
  const alignClass = (a?: string) => (a === 'right' ? 'text-end' : a === 'center' ? 'text-center' : '');

  return (
    <div className="pos-report-card">
      <div className="mb-3 flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0 flex-1 basis-64">
          <h3>{title}</h3>
          {note ? <p className="text-sm text-muted-foreground">{note}</p> : null}
        </div>
        <div className="flex flex-wrap items-center gap-2 no-print">
          {actions}
          {rows.length > 0 && (
            <>
              <Button variant="outline" size="sm" onClick={handleCSV}><Download className="h-3.5 w-3.5 me-1" /> {tx('CSV')}</Button>
              <Button variant="outline" size="sm" onClick={handlePDF}><FileText className="h-3.5 w-3.5 me-1" /> {tx('PDF')}</Button>
            </>
          )}
        </div>
      </div>

      {children}

      {rows.length === 0 ? (
        <div className="flex flex-col items-center gap-2 rounded-lg border border-dashed py-10 text-center text-sm text-muted-foreground">
          <Inbox className="h-7 w-7 opacity-50" aria-hidden="true" />
          {loading ? tx('Loading…') : emptyMessage}
        </div>
      ) : (
        <div className="pos-report-scroll overflow-x-auto" tabIndex={0} role="region" aria-label={title}>
          <table className="pos-report-table w-full text-sm">
            <thead>
              <tr>
                {columns.map((c) => (
                  <th key={c.key} scope="col" aria-sort={sortKey === c.key ? (dir === 'asc' ? 'ascending' : 'descending') : undefined} className={`${alignClass(c.align)} ${c.className ?? ''}`}>
                    {c.sort ? (
                      <button
                        className="inline-flex items-center gap-1 hover:text-foreground"
                        onClick={() => toggle(c.key)}
                        title={tx('Sort by {{header}}', { header: c.header })}
                      >
                        {c.header}
                        {sortKey === c.key ? (
                          dir === 'asc' ? <ArrowUp className="h-3 w-3" /> : <ArrowDown className="h-3 w-3" />
                        ) : (
                          <ChevronsUpDown className="h-3 w-3 opacity-30" />
                        )}
                      </button>
                    ) : (
                      c.header
                    )}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {sorted.map((r, i) => (
                <tr key={rowKey ? rowKey(r, i) : i} className={rowClass?.(r)}>
                  {columns.map((c) => (
                    <td key={c.key} className={`${alignClass(c.align)} ${c.className ?? ''}`}>
                      {c.cell(r)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
            {hasFooter && (
              <tfoot>
                <tr>
                  {columns.map((c) => (
                    <td key={c.key} className={`${alignClass(c.align)} ${c.className ?? ''}`}>
                      {c.footer ? c.footer(sorted) : null}
                    </td>
                  ))}
                </tr>
              </tfoot>
            )}
          </table>
        </div>
      )}
    </div>
  );
}

export default ReportTable;
