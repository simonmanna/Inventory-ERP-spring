import { describe, expect, it } from 'vitest';
import type { ReportColumn, ReportResult } from '@/features/sales/report-center-api';
import { AS_SENT, chartPoints, findRows, formatCell, shownReport, sortRows, statusText, statusTone, totalsOf, valueAxis } from './report-format';
import { choices, chosen, localReport, sumOf, wants, withPicked } from './local-report';

const col = (key: string, type: ReportColumn['type']): ReportColumn => ({ key, label: key, type });
const columns = [col('name', 'text'), col('revenue', 'money'), col('price', 'money'), col('invoices', 'count')];
const rows = [
  { name: 'Acme', revenue: 1500, price: 10, invoices: 2 }, { name: 'Bravo', revenue: 500.5, price: 20, invoices: 1 }, { name: 'Coffee House', revenue: null, price: null, invoices: 0 },
];
const report = (own: Partial<ReportResult> = {}) => ({ rows, columns, totals: { name: 'Total', revenue: 2000.5, price: 13.33, invoices: 3 }, cut: null, ...own });

describe('a cell', () => {
  it('shows a figure by its type', () => {
    expect(formatCell(1234.5, 'money')).toBe('1,234.50');
    expect(formatCell('1234.5678', 'qty')).toBe('1,234.568');
    expect(formatCell(12.5, 'percent')).toBe('12.5%');
    expect(formatCell(7, 'days')).toBe('7 d');
    expect(formatCell(0, 'money')).toBe('0.00');
  });

  it('shows a dash for what is missing, never a zero', () => {
    for (const v of [null, undefined, '']) expect(formatCell(v, 'money')).toBe('—');
  });

  it('takes the type of the row where the column has none', () => {
    expect(formatCell(3, 'auto', { type: 'count' })).toBe('3');
    expect(formatCell(3, 'auto', { type: 'money' })).toBe('3.00');
  });

  it('writes a status as words', () => {
    expect(statusText('partially_paid')).toBe('Partially paid');
    expect(statusText('r5a')).toBe('R5A');
  });

  it('translates the words of the server and never a name', () => {
    const t = (s: string) => `<${s}>`;
    expect(formatCell('Point of sale', 'text', { name: 'x' }, t)).toBe('<Point of sale>');
    expect(formatCell('(none)', 'text', { name: 'x' }, t)).toBe('<Not assigned>');
    expect(formatCell('Acme', 'text', { name: 'Acme' }, t)).toBe('Acme');
  });
});

describe('the total line', () => {
  it('keeps its word in a column of dates', () => {
    expect(formatCell('Total', 'date')).toBe('Total');
    expect(formatCell('Total', 'month')).toBe('Total');
    expect(formatCell('2026-11', 'month')).toMatch(/^Nov\w* 2026$/);
    expect(formatCell('2026-12-13', 'date')).toMatch(/2026/);
  });
});

describe('the colour of a status', () => {
  it.each([['paid', 'good'], ['not_paid', 'bad'], ['active', 'good'], ['inactive', 'bad'], ['Not Invoiced', 'bad'], ['invoiced', 'good'], ['on_track', 'info'], ['behind', 'warn'], ['something', 'neutral']])('%s is %s', (status, tone) => {
    expect(statusTone(status)).toBe(tone);
  });
});

describe('searching in a table', () => {
  it('finds the rows that hold every word, in any column and as displayed', () => {
    expect(findRows(rows, columns, 'house coffee').map((r) => r.name)).toEqual(['Coffee House']);
    expect(findRows(rows, columns, '1,500').map((r) => r.name)).toEqual(['Acme']);
    expect(findRows(rows, columns, '  ')).toHaveLength(3);
    expect(findRows(rows, columns, 'acme bravo')).toEqual([]);
  });

  it('adds up again only what is a sum of the rows', () => {
    expect(totalsOf(report(), rows.slice(0, 1))).toEqual({ name: 'Total', revenue: 1500, invoices: 2 });
    expect(totalsOf(report(), rows)).toEqual(report().totals);
  });

  it('adds nothing up when the table does not hold every row', () => {
    expect(totalsOf(report({ cut: { kind: 'top', shown: 3, of: 9 } }), rows.slice(0, 1))).toEqual({ name: 'Total' });
  });
});

describe('sorting', () => {
  it('sorts figures as figures and leaves the empty ones last both ways', () => {
    expect(sortRows(rows, 'revenue', 1).map((r) => r.name)).toEqual(['Bravo', 'Acme', 'Coffee House']);
    expect(sortRows(rows, 'revenue', -1).map((r) => r.name)).toEqual(['Acme', 'Bravo', 'Coffee House']);
  });

  it('sorts numbers inside words by their value', () => {
    expect(sortRows([{ n: 'INV-10' }, { n: 'INV-9' }], 'n', 1).map((r) => r.n)).toEqual(['INV-9', 'INV-10']);
  });
});

describe('the report as the reader left its table', () => {
  const whole = localReport('k', 'T', report());

  it('is the report itself while nothing is searched or sorted', () => {
    expect(shownReport(whole, AS_SENT)).toBe(whole);
    expect(shownReport(whole, { q: '  ', sort: { key: 'gone', dir: 1 } })).toBe(whole);
  });

  it('holds the rows found in the order shown, their sum, and what was looked for', () => {
    const r = shownReport({ ...whole, cut: { kind: 'top', shown: 3, of: 9 } }, { q: 'o', sort: { key: 'revenue', dir: 1 } });
    expect(r.rows.map((x) => x.name)).toEqual(['Bravo', 'Coffee House']);
    expect(r.applied).toEqual([{ filter: 'search', param: 'q', label: 'Rows with', values: [{ id: 'o', name: 'o (2 of 3 rows)' }], fixed: false }]);
    expect(r.cut).toBeNull();
    expect(shownReport(whole, { q: 'bravo', sort: null }).totals.revenue).toBe(500.5);
    expect(shownReport(whole, { q: 'zebra', sort: null })).toMatchObject({ rows: [], totals: {} });
  });

  it('keeps its totals and its filters when it is only sorted', () => {
    const r = shownReport(whole, { q: '', sort: { key: 'name', dir: -1 } });
    expect(r.rows.map((x) => x.name)).toEqual(['Coffee House', 'Bravo', 'Acme']);
    expect(r.totals).toBe(whole.totals);
    expect(r.applied).toEqual([]);
  });

  it('is not searched again when the server searches it', () => {
    expect(shownReport({ ...whole, filters: ['search'] }, { q: 'bravo', sort: null }).rows).toHaveLength(3);
  });
});

describe('the points of a chart', () => {
  const many = Array.from({ length: 40 }, (_, i) => ({ label: `Customer ${i}`, v: i }));

  it('stops where bars cannot be read any more, and says so', () => {
    expect(chartPoints(many, 'label', 15)).toMatchObject({ cut: { shown: 15, of: 40 } });
    expect(chartPoints(many, 'label', 15).data).toHaveLength(15);
  });

  it('never cuts a line through time', () => {
    const days = Array.from({ length: 40 }, (_, i) => ({ label: `2026-${String(1 + Math.floor(i / 28)).padStart(2, '0')}-${String(1 + (i % 28)).padStart(2, '0')}`, v: i }));
    expect(chartPoints(days, 'label', 15)).toMatchObject({ cut: null });
    expect(chartPoints(days, 'label', 15).data).toHaveLength(40);
  });
});

describe('tables the web builds itself', () => {
  it('filters by any of the picked values', () => {
    expect([wants(undefined, null), wants('a,b', 'b'), wants('a,b', 'c'), wants('a', null)]).toEqual([true, true, false, false]);
  });

  it('names what was picked, or shows its id when the name is gone', () => {
    expect(chosen({ userId: 'u1,u2' }, 'userId', 'Rep', [{ value: 'u1', label: 'Asha' }])).toEqual([
      { filter: 'userId', param: 'userId', label: 'Rep', values: [{ id: 'u1', name: 'Asha' }, { id: 'u2', name: 'u2' }], fixed: false },
    ]);
    expect(chosen({}, 'userId', 'Rep', [])).toEqual([]);
  });

  it('offers each value once, by name', () => {
    const list = [{ i: 'u2', n: 'Zoe' }, { i: 'u1', n: 'Asha' }, { i: 'u2', n: 'Zoe' }, { i: null, n: null }];
    expect(choices(list, (r) => r.i, (r) => r.n)).toEqual([{ value: 'u1', label: 'Asha' }, { value: 'u2', label: 'Zoe' }]);
  });

  it('keeps a picked value in the list by name when the period has nothing of it', () => {
    const now = [{ value: 'u1', label: 'Asha' }];
    expect(withPicked(now, 'u1', () => undefined)).toBe(now);
    expect(withPicked(now, 'u1,u2', (id) => (id === 'u2' ? 'Zoe' : undefined))).toEqual([...now, { value: 'u2', label: 'Zoe' }]);
    expect(withPicked(now, 'u3', () => undefined)[1]).toEqual({ value: 'u3', label: 'Nothing in this period' });
    expect(withPicked([], 'u3', () => undefined)).toEqual([{ value: 'u3', label: '…' }]);
  });

  it('adds money up without a rest', () => {
    expect(sumOf([0.1, 0.2, 0.3], (n) => n)).toBe(0.6);
    expect(sumOf(['1.10', null, '2.20'] as unknown as number[], (n) => n)).toBe(3.3);
  });

  it('is a report without a period unless it says so', () => {
    expect(localReport('k', 'T', { columns: [], rows: [] })).toMatchObject({ key: 'k', title: 'T', filters: [], cut: null, applied: [] });
  });
});

describe('the value axis of a chart', () => {
  const at = (...values: (number | null)[]) => valueAxis(values.map((v) => ({ v })), ['v'], false);

  it('gives a small amount below zero the room it needs, not a whole step', () => {
    expect(at(28_300_000, 5_400_000, null, -3_400)).toEqual({ domain: [-3_400, 30_000_000], ticks: [0, 10_000_000, 20_000_000, 30_000_000] });
  });

  it('has the same steps below zero as above when much is there', () => {
    expect(at(28, -12)).toEqual({ domain: [-20, 30], ticks: [-20, -10, 0, 10, 20, 30] });
    expect(at(0.3, -0.25)).toEqual({ domain: [-0.4, 0.4], ticks: [-0.4, -0.2, 0, 0.2, 0.4] });
    expect(at(28_285_000, -12_000_000)).toMatchObject({ domain: [-20_000_000, 30_000_000] });
  });

  it('is left to the chart when all amounts are on one side of zero', () => {
    expect(at(5, 10)).toBeUndefined();
    expect(at(-5, -10, 0)).toBeUndefined();
    expect(at()).toBeUndefined();
  });

  it('adds up what is stacked', () => {
    expect(valueAxis([{ a: 30, b: 30, c: -5 }, { a: 10 }], ['a', 'b', 'c'], true)).toEqual({ domain: [-5, 60], ticks: [0, 20, 40, 60] });
  });
});
