import { describe, expect, it } from 'vitest';
import { col, localReport } from './local-report';
import { csvLines, latinOnly } from './report-export';

describe('the spreadsheet file', () => {
  const columns = [col('scope', 'For'), col('day', 'Day', 'date'), col('month', 'Month', 'month'), col('target', 'Target', 'auto'), col('percent', 'Achieved %', 'percent'), col('status', 'Status', 'status'), col('note', 'Notes')];
  const rows = [
    { type: 'money', scope: 'Whole company', day: '2026-12-21', month: '2026-12', target: 60000000.5, percent: 70.2, status: 'on_track', note: '' },
    { type: 'count', scope: 'Admin User', day: null, month: '2026-11', target: 3, percent: null, status: 'behind', note: 'x' },
  ];
  const report = localReport('sales-targets', 'Sales targets', {
    columns, rows, asOf: '2026-12-22', totals: { scope: 'Total', target: 60000003.5 }, applied: [{ filter: 'metric', param: 'metric', label: 'Measure', values: [{ id: 'revenue', name: 'Revenue' }], fixed: false }],
  });

  it('says what it covers, then the headings, the rows and the totals', () => {
    expect(csvLines(report).slice(0, 5)).toEqual([['Sales targets'], ['As of 2026-12-22'], ['Measure: Revenue'], [], ['For', 'Day', 'Month', 'Target', 'Achieved %', 'Status', 'Notes']]);
    expect(csvLines(report)).toHaveLength(8);
    expect(csvLines({ ...report, filters: ['period'], from: '2026-12-01', to: '2026-12-22' })[1]).toEqual(['Period 2026-12-01 – 2026-12-22']);
  });

  it('writes figures and days as they are, so that they can be added up and sorted, and nothing for what is missing', () => {
    expect(csvLines(report)[5]).toEqual(['Whole company', '2026-12-21', '2026-12', '60000000.5', '70.2', 'On track', '']);
    expect(csvLines(report)[6]).toEqual(['Admin User', '', '2026-11', '3', '', 'Behind', 'x']);
    expect(csvLines(report)[7]).toEqual(['Total', '', '', '60000003.5', '', '', '']);
  });

  it('says what it is compared with, that rows are missing, and what the page says under the table', () => {
    const lines = csvLines({ ...report, compared: { from: '2025-12-01', to: '2025-12-22' }, cut: { kind: 'top', shown: 2, of: 40 }, notes: ['Without tax.', 'Till sales included.'] });
    expect(lines.slice(3, 6)).toEqual([['Compared with 2025-12-01 – 2025-12-22'], ['Top 2 of 40. Totals and shares cover all 40.'], []]);
    expect(lines.slice(-4)).toEqual([[], ['Without tax.'], [], ['Till sales included.']]);
  });
});

describe('a figure in the file', () => {
  it('has no rest of the reckoning', () => {
    const r = localReport('x', 'T', { columns: [col('left', 'Left', 'money')], rows: [{ left: 20000000 - 13857025.05 }, { left: 0.1 + 0.2 }, { left: 45000000000.25 }] });
    expect(csvLines(r).slice(-3)).toEqual([['6142974.95'], ['0.3'], ['45000000000.25']]);
  });
});

describe('the PDF file', () => {
  const named = (name: string, notes: string[] = []) => localReport('x', 'Sales by customer', { columns: [col('name', 'Create → confirm'), col('total', 'Dispatched − received', 'money')], rows: [{ name, total: -12.5 }], notes });

  it('is written for names its letters can show', () => {
    for (const name of ['Café Müller – Kampala', '“Ntinda” €5 m³', 'Plain']) expect(latinOnly(named(name))).toBe(true);
  });

  it('is left to the browser for the others, wherever they stand', () => {
    for (const name of ['شركة النور', 'አበበ ንግድ', '北京']) expect(latinOnly(named(name))).toBe(false);
    expect(latinOnly(named('Plain', ['ያለ ግብር']))).toBe(false);
    expect(latinOnly({ ...named('Plain'), applied: [{ filter: 'customer', param: 'partnerId', label: 'Customer', values: [{ id: 'c', name: 'شركة' }], fixed: false }] })).toBe(false);
  });
});
