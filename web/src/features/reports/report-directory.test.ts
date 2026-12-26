import { describe, expect, it } from 'vitest';
import { matchesReport, searchReports, type ReportEntry } from './report-directory';

const report = (id: string, title: string, description: string): ReportEntry => ({ id, title, description, href: `/${id}`, area: 'sales' });
const STOCK = report('a', 'Stock Valuation', 'Current on-hand at running average cost');
const COST = report('b', 'Gross profit', 'Profit on actual stock cost by product');

describe('report search', () => {
  it('needs every word, in the name or the description, in any order and case', () => {
    expect(matchesReport(STOCK, 'cost STOCK')).toBe(true);
    expect(matchesReport(STOCK, 'stock customer')).toBe(false);
    expect(matchesReport(STOCK, '  ')).toBe(true);
  });

  it('puts a match in the name before a match in the description', () => {
    expect(searchReports([COST, STOCK], 'stock').map((r) => r.id)).toEqual(['a', 'b']);
  });
});
