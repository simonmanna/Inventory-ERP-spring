import { exportCSV } from '@/lib/export-csv';
import { exportPDF } from '@/lib/export-pdf';
import { date, dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import type { AppliedFilter, ReportResult, ReportRow } from '@/features/sales/report-center-api';
import { cutText } from './ReportTable';
import { formatCell, NUMERIC } from './report-format';

const typeOf = (c: ReportResult['columns'][number]) => (c.type === 'auto' ? 'number' : c.type);

function cellsFor(report: ReportResult, t: (s: string) => string): { headers: string[]; body: string[][]; foot: string[][] } {
  const headers = report.columns.map((c) => t(c.label));
  const body = report.rows.map((r) => report.columns.map((c) => formatCell(r[c.key], c.type, r, t)));
  const foot = Object.keys(report.totals).length
    ? [report.columns.map((c) => (report.totals[c.key] != null ? formatCell(report.totals[c.key], typeOf(c), undefined, t) : ''))]
    : [];
  return { headers, body, foot };
}

const period = (r: ReportResult) => (r.filters.includes('period') ? `${date(r.from)} – ${date(r.to)}` : date(r.asOf ?? r.to));
const span = (r: ReportResult) => (r.filters.includes('period') ? `${r.from}_${r.to}` : r.asOf ?? r.to);
const filterText = (a: AppliedFilter, t: (s: string) => string) => `${t(a.label)}: ${a.values.map((v) => (a.filter === 'search' ? v.name : t(v.name))).join(', ')}`;

/** The report on paper: what it covers, its figures, its table. */
export function printReport(report: ReportResult) {
  const { headers, body, foot } = cellsFor(report, tx);
  const esc = (s: string) => s.replace(/[&<>"]/g, (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[ch] as string));
  const num = report.columns.map((c) => NUMERIC.includes(c.type) || c.type === 'auto');
  const lines = [
    period(report),
    report.compared ? `${tx('Compared with')} ${date(report.compared.from)} – ${date(report.compared.to)}` : '',
    ...report.applied.map((a) => filterText(a, tx)),
    `${tx('Printed')} ${dateTime(new Date())}`,
  ].filter(Boolean);
  const w = window.open('', '_blank', 'width=1100,height=800');
  if (!w) return false;
  const row = (cells: string[], tag: string) => `<tr>${cells.map((c, i) => `<${tag} class="${num[i] ? 'r' : ''}">${esc(c)}</${tag}>`).join('')}</tr>`;
  w.document.write(`<!doctype html><html dir="${document.documentElement.dir || 'ltr'}"><head><meta charset="utf-8"><title>${esc(tx(report.title))}</title><style>
    body{font:12px system-ui,sans-serif;color:#111;margin:24px}h1{font-size:18px;margin:0}p{color:#555;margin:4px 0 12px}
    .k{display:flex;flex-wrap:wrap;gap:8px;margin-bottom:12px}.k div{border:1px solid #ddd;border-radius:6px;padding:6px 10px}
    .k b{display:block;font-size:14px}table{border-collapse:collapse;width:100%}th,td{border-bottom:1px solid #e5e5e5;padding:4px 6px;text-align:start}
    th{background:#f4f4f4;font-size:11px;text-transform:uppercase}.r{text-align:end;font-variant-numeric:tabular-nums}tfoot td{font-weight:700;border-top:2px solid #999}
    thead{display:table-header-group}tr{break-inside:avoid}
    @page{size:${headers.length > 7 ? 'landscape' : 'portrait'};margin:12mm}</style></head><body>
    <h1>${esc(tx(report.title))}</h1><p>${lines.map(esc).join(' · ')}</p>
    <div class="k">${report.kpis.map((k) => `<div>${esc(tx(k.label))}<b>${esc(formatCell(k.value, k.type))}</b></div>`).join('')}</div>
    ${report.cut ? `<p>${esc(cutText(report.cut))}</p>` : ''}
    <table><thead>${row(headers, 'th')}</thead><tbody>${body.map((r) => row(r, 'td')).join('')}</tbody><tfoot>${foot.map((r) => row(r, 'td')).join('')}</tfoot></table>
    ${report.notes.map((n) => `<p>${esc(tx(n))}</p>`).join('')}</body></html>`);
  w.document.close();
  w.focus();
  setTimeout(() => w.print(), 300);
  return true;
}

/** The lines of the spreadsheet file, laid out like the files of the server: what it covers, headings, rows, totals. Numbers and days are as stored, never formatted. */
export function csvLines(report: ReportResult): string[][] {
  const cell = (v: unknown, type: ReportResult['columns'][number]['type'], row: ReportRow) => {
    if (v === null || v === undefined || v === '') return '';
    // without the rest that 0.1 + 0.2 leaves
    if (typeof v === 'number') return String(Number(v.toPrecision(15)));
    return NUMERIC.includes(type) || type === 'date' || type === 'month' ? String(v) : formatCell(v, type, row);
  };
  const rows = [...report.rows, ...(Object.keys(report.totals).length ? [report.totals as ReportRow] : [])];
  return [
    [tx(report.title)], [report.filters.includes('period') ? `${tx('Period')} ${report.from} – ${report.to}` : `${tx('As of')} ${report.asOf ?? report.to}`], ...report.applied.map((a) => [filterText(a, tx)]),
    ...(report.compared ? [[`${tx('Compared with')} ${report.compared.from} – ${report.compared.to}`]] : []), ...(report.cut ? [[cutText(report.cut)]] : []), [],
    report.columns.map((c) => tx(c.label)), ...rows.map((r) => report.columns.map((c) => cell(r[c.key], c.type, r))), ...report.notes.flatMap((n) => [[], [tx(n)]]),
  ];
}

/** The rows as a spreadsheet file; for figures the server has no export of. */
export function csvReport(report: ReportResult) {
  const [title, ...lines] = csvLines(report);
  exportCSV(`${report.key}_${span(report)}.csv`, title, lines);
}

/** Letters and signs of the font a PDF file is written with. */
const LATIN = /^[\u0000-\u00ff\u0152\u0153\u0160\u0161\u0178\u017d\u017e\u0192\u02c6\u02dc\u2013\u2014\u2018-\u201a\u201c-\u201e\u2020-\u2022\u2026\u2030\u2039\u203a\u20ac\u2122]*$/;
/** Signs of the reports that font does not have. */
const latin = (s: string) => s.replace(/\u2212/g, '-').replace(/\u2192/g, '>').replace(/[\u2009\u202f]/g, ' ');

/** The texts of the PDF file. It keeps the English words of the server. */
function pdfText(report: ReportResult) {
  const english = (s: string) => s;
  const { headers, body, foot } = cellsFor(report, english);
  const about = [
    period(report), report.compared ? `Compared with ${date(report.compared.from)} – ${date(report.compared.to)}` : '', ...report.applied.map((a) => filterText(a, english)),
    ...report.kpis.map((k) => `${k.label}: ${formatCell(k.value, k.type, undefined, english)}`),
    report.cut ? `${report.cut.shown} of ${report.cut.of} rows; totals cover all` : '',
  ].filter(Boolean).join(' · ');
  return { title: latin(report.title), subtitle: latin([about, ...report.notes].join('\n')), headers: headers.map(latin), body: body.map((r) => r.map(latin)), foot: foot.map((r) => r.map(latin)) };
}

/** Whether a PDF file can show the report: an Amharic or Arabic name in it would come out as signs nobody can read. */
export function latinOnly(report: ReportResult): boolean {
  const { title, subtitle, headers, body, foot } = pdfText(report);
  return [title, subtitle, ...headers, ...body.flat(), ...foot.flat()].every((s) => LATIN.test(s));
}

export function pdfReport(report: ReportResult) {
  const { title, subtitle, headers, body, foot } = pdfText(report);
  exportPDF(`${report.key}_${span(report)}.pdf`, title, headers, body, { subtitle, foot, align: report.columns.map((c) => (NUMERIC.includes(c.type) || c.type === 'auto' ? 'right' : 'left')) });
}
