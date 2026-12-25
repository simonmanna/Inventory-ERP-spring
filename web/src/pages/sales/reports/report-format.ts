import { date } from '@/lib/format';
import { currentLang, tx } from '@/lib/i18n/tx';
import type { ColumnType, ReportColumn, ReportResult, ReportRow } from '@/features/sales/report-center-api';

const num2 = new Intl.NumberFormat(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const num3 = new Intl.NumberFormat(undefined, { maximumFractionDigits: 3 });
const int = new Intl.NumberFormat(undefined, { maximumFractionDigits: 0 });
const compact = new Intl.NumberFormat(undefined, { notation: 'compact', maximumFractionDigits: 1 });

export const NUMERIC: ColumnType[] = ['money', 'number', 'qty', 'percent', 'days', 'count'];

type Words = (s: string) => string;

/** "November 2026" for 2026-11, in the language of the app. */
export function monthName(m: string): string {
  const [y, n] = m.split('-').map(Number);
  return new Date(y, n - 1, 1).toLocaleDateString(currentLang(), { month: 'long', year: 'numeric' });
}

/** Display text of a report cell; `t` translates the words in it, names stay as they are. */
export function formatCell(value: unknown, type: ColumnType, row?: ReportRow, t: Words = tx): string {
  if (value === null || value === undefined || value === '') return '—';
  const as = type === 'auto' ? ((row?.type as ColumnType) ?? 'number') : type;
  const n = typeof value === 'number' ? value : Number(value);
  switch (as) {
    case 'money': return Number.isNaN(n) ? String(value) : num2.format(n);
    case 'qty':
    case 'number': return Number.isNaN(n) ? String(value) : num3.format(n);
    case 'count': return Number.isNaN(n) ? String(value) : int.format(n);
    case 'percent': return Number.isNaN(n) ? String(value) : `${num3.format(n)}%`;
    case 'days': return Number.isNaN(n) ? String(value) : `${int.format(n)} d`;
    // the word "Total" can stand in a date column
    case 'date': return Number.isNaN(Date.parse(String(value))) ? textOf(value, row, t) : date(String(value));
    case 'month': return /^\d{4}-\d{2}$/.test(String(value)) ? monthName(String(value)) : textOf(value, row, t);
    case 'status': return statusText(String(value), t);
    default: return textOf(value, row, t);
  }
}

/** Sales channels, payment modes, item types and states as the server names them: its words, so they are translated like its titles. */
const WORDS = new Set([
  'Total', 'Other', 'Sales order', 'Direct sale', 'Point of sale', 'Fleet delivery', 'Project billing', 'Collection fee', 'Recurring invoice', 'Intercompany',
  'Reversal or reissue', 'Opening balance', 'Manual invoice', 'Direct invoice', 'Cash', 'Card', 'Mobile money', 'Mixed', 'On credit', 'Products', 'Menu items', 'Charges',
  'Paid', 'Not paid', 'Partial', 'Overpaid', 'Draft', 'Confirmed', 'Approved', 'Rejected', 'Sent', 'Expired', 'Converted', 'Cancelled', 'Pending approval', 'Delivered', 'Closed',
]);

/** Those of them, the tiles of the first page and the lines under a list that no other screen says, for the translators. */
export const SERVER_WORDS = [
  tx('Overdue invoices'), tx('Sales orders'), tx('Pending quotations'), tx('Awaiting delivery'), tx('Pending orders'), tx('Target achievement'), tx('Sales order'), tx('Direct sale'), tx('Point of sale'),
  tx('Fleet delivery'), tx('Project billing'), tx('Collection fee'), tx('Recurring invoice'), tx('Intercompany'), tx('Reversal or reissue'), tx('Opening balance'), tx('Manual invoice'), tx('Direct invoice'),
  tx('On credit'), tx('Menu items'), tx('Charges'), tx('Deposit refund'), tx('Rows with'), tx('Days without activity are not listed.'), tx('Weeks without activity are not listed.'),
  tx('Months without activity are not listed.'), tx('Quarters without activity are not listed.'), tx('Years without activity are not listed.'),
  tx('A customer, invoice or return that is in several rows counts once in the total.'), tx('In the total, sales above one target make up for what is missing on another.'),
];

/** Words the server writes itself, not names somebody gave: totals, "(none)" and the lines of a one-figure-per-row report. */
function textOf(value: unknown, row: ReportRow | undefined, t: Words): string {
  const s = String(value);
  if (s === '(none)') return t('Not assigned');
  return row?.key !== undefined || WORDS.has(s) || (s.startsWith('(') && s.endsWith(')')) ? t(s) : s;
}

export function compactNumber(v: number): string {
  return compact.format(v);
}

export function statusText(v: string, t: Words = tx): string {
  if (/^r5[a-g]$/i.test(v)) return v.toUpperCase();
  const s = v.replace(/_/g, ' ');
  return t(s.charAt(0).toUpperCase() + s.slice(1));
}

export type Tone = 'good' | 'warn' | 'bad' | 'info' | 'neutral';

/** By the whole word: "not paid" is not "paid", "inactive" is not "active". */
const TONES: Record<Exclude<Tone, 'neutral'>, string[]> = {
  good: ['up', 'ok', 'achieved', 'on_time', 'paid', 'overpaid', 'done', 'full', 'invoiced', 'active', 'approved', 'converted', 'delivered', 'closed', 'peak',
    'accepted', 'posted', 'settled', 'received', 'good', 'actual', 'repaired', 'restocked', 'returned_to_stock', 'resolved'],
  warn: ['at_risk', 'partial', 'partially_paid', 'partly_paid', 'pending', 'pending_approval', 'awaiting_approval', 'sent', 'in_fulfilment', 'in_transit', 'loading',
    'weighed', 'draft', 'month_to_date', 'expiring', 'requested', 'inspected', 'to_invoice', 'not_dispatched', 'behind', 'required', 'cash_to_follow'],
  bad: ['down', 'difference', 'late', 'overdue', 'missed', 'rejected', 'cancelled', 'inactive', 'lost', 'expired', 'not_paid', 'unpaid', 'never', 'low', 'loss',
    'written_off', 'refunded', 'void', 'returned', 'scrapped', 'damaged', 'not_invoiced'],
  info: ['on_track', 'confirmed', 'projection', 'open', 'invoice', 'sales_invoice', 'sales_order', 'quotation', 'receipt', 'delivery', 'dispatched', 'planned', 'order', 'direct', 'pos',
    'credit', 'cash', 'card', 'mobile_money', 'mixed', 'deposit'],
};
const TONE_OF = new Map(Object.entries(TONES).flatMap(([tone, words]) => words.map((w) => [w, tone as Tone] as const)));

/** Tone of a status value (good / warn / bad / info / neutral). */
export function statusTone(v: string): Tone {
  return TONE_OF.get(v.trim().toLowerCase().replace(/[\s-]+/g, '_')) ?? 'neutral';
}

export const TONE_CLASS: Record<Tone, string> = {
  good: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-500/15 dark:text-emerald-300',
  warn: 'bg-amber-100 text-amber-800 dark:bg-amber-500/15 dark:text-amber-300',
  bad: 'bg-rose-100 text-rose-800 dark:bg-rose-500/15 dark:text-rose-300',
  info: 'bg-sky-100 text-sky-800 dark:bg-sky-500/15 dark:text-sky-300',
  neutral: 'bg-muted text-muted-foreground',
};

/** Validated categorical palette (fixed order, light / dark). */
export const SERIES_LIGHT = ['#2a78d6', '#eb6834', '#1baf7a', '#eda100', '#e87ba4', '#008300', '#6250d6', '#e34948'];
export const SERIES_DARK = ['#3987e5', '#d95926', '#199e70', '#c98500', '#d55181', '#008300', '#9085e9', '#e66767'];

// ------------------------------------------------------------------ rows of a table

/** Rows whose displayed cells hold every word of `q`. */
export function findRows(rows: ReportRow[], columns: ReportColumn[], q: string): ReportRow[] {
  const words = q.trim().toLowerCase().split(/\s+/).filter(Boolean);
  if (words.length === 0) return rows;
  return rows.filter((r) => {
    const text = columns.map((c) => `${r[c.key] ?? ''} ${formatCell(r[c.key], c.type, r)}`).join(' ').toLowerCase();
    return words.every((w) => text.includes(w));
  });
}

/** Rows by one column; empty cells last whichever way it sorts. */
export function sortRows(rows: ReportRow[], key: string, dir: 1 | -1): ReportRow[] {
  const empty = (v: unknown) => v === null || v === undefined || v === '';
  return [...rows].sort((a, b) => {
    const x = a[key];
    const y = b[key];
    if (empty(x) || empty(y)) return Number(empty(x)) - Number(empty(y));
    if (typeof x === 'number' && typeof y === 'number') return (x - y) * dir;
    return String(x).localeCompare(String(y), undefined, { numeric: true }) * dir;
  });
}

const ADDS: ColumnType[] = ['money', 'number', 'qty', 'count'];

/**
 * The totals line for the rows a search leaves. Only a column whose total is the sum of its rows can be added up again (an
 * average price or a customer count is not), and only when the table holds every row; the others stay empty.
 */
export function totalsOf(report: Pick<ReportResult, 'rows' | 'columns' | 'totals' | 'cut'>, shown: ReportRow[]): Record<string, unknown> {
  if (shown.length === report.rows.length) return report.totals;
  const sum = (rows: ReportRow[], key: string) => rows.reduce((s, r) => s + Number(r[key] ?? 0), 0);
  const out: Record<string, unknown> = {};
  for (const c of report.columns) {
    const total = report.totals[c.key];
    if (total === undefined) continue;
    if (typeof total !== 'number') out[c.key] = total;
    else if (ADDS.includes(c.type) && !report.cut && Math.abs(sum(report.rows, c.key) - total) <= 0.01 * Math.max(1, report.rows.length)) out[c.key] = sum(shown, c.key);
  }
  return out;
}

/** What the reader did to a table: the words looked for in it and the column it is sorted by. */
export interface TableView { q: string; sort: { key: string; dir: 1 | -1 } | null }
export const AS_SENT: TableView = { q: '', sort: null };

/** Whether a table is searched on the page; a report with a search filter is searched on the server. */
export const searchedHere = (report: Pick<ReportResult, 'filters'>) => !report.filters.includes('search');

/** The report as its table shows it, so that paper and files hold the same rows in the same order and say what was looked for. */
export function shownReport(report: ReportResult, { q, sort }: TableView): ReportResult {
  const found = searchedHere(report) ? findRows(report.rows, report.columns, q) : report.rows;
  const rows = sort && report.columns.some((c) => c.key === sort.key) ? sortRows(found, sort.key, sort.dir) : found;
  if (rows === report.rows) return report;
  if (found === report.rows) return { ...report, rows };
  const words = `${q.trim()} (${tx('{{shown}} of {{of}} rows', { shown: found.length.toLocaleString(), of: report.rows.length.toLocaleString() })})`;
  return { ...report, rows, cut: null, totals: found.length ? totalsOf(report, found) : {}, applied: [...report.applied, { filter: 'search', param: 'q', label: 'Rows with', values: [{ id: q, name: words }], fixed: false }] };
}

// ------------------------------------------------------------------ charts

const TIME = /^(Wk )?\d{4}(-\d{2}(-\d{2})?|-Q[1-4])?$/;

/** Points along a time line are all drawn; other bars are cut where they stop being readable. */
export function chartPoints(rows: ReportRow[], x: string, max: number): { data: ReportRow[]; cut: { shown: number; of: number } | null } {
  const points = rows.filter((r) => r[x] !== undefined);
  if (points.length <= max || points.every((r) => TIME.test(String(r[x])))) return { data: points, cut: null };
  return { data: points.slice(0, max), cut: { shown: max, of: points.length } };
}

/** The round number for steps of about `size`: up to a sixth smaller, else the next larger one. */
function roundStep(size: number): number {
  const power = 10 ** Math.floor(Math.log10(size));
  return ([1, 2, 2.5, 5].find((n) => size <= n * power * 1.2) ?? 10) * power;
}

/**
 * The value axis of a chart with amounts on both sides of zero, in round steps. What is small on one side, a return among
 * large sales, gets the room it needs there and not a whole step, which would leave a quarter of the chart empty.
 * Undefined when all amounts are on one side: the chart's own axis fits then.
 */
export function valueAxis(rows: ReportRow[], keys: string[], stacked: boolean): { domain: [number, number]; ticks: number[] } | undefined {
  let below = 0;
  let above = 0;
  for (const r of rows) {
    const values = keys.map((k) => Number(r[k])).filter(Number.isFinite);
    const reach = (side: number[]) => (stacked ? side.reduce((sum, v) => sum + v, 0) : Math.max(0, ...side));
    below = Math.max(below, reach(values.filter((v) => v < 0).map((v) => -v)));
    above = Math.max(above, reach(values.filter((v) => v > 0)));
  }
  if (!below || !above) return undefined;
  const step = roundStep((below + above) / 4);
  const edge = (v: number) => (v < step / 2 ? v : Math.ceil(v / step) * step);
  const ticks: number[] = [];
  for (let n = -Math.floor(edge(below) / step); n <= Math.floor(edge(above) / step); n++) ticks.push(Number((n * step).toPrecision(12)) || 0);
  return { domain: [-edge(below), edge(above)], ticks };
}
