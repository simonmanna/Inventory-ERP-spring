import { describe, expect, it } from 'vitest';
import { localDay } from '@/lib/dates';
import type { Analysis, Forecast, Profitability } from '@/features/sales/analytics-api';
import { ANALYSIS, analysisReport, FORECAST, forecastReport, GROUPS, OVERVIEW, profitReport, PROFITABILITY } from './analytics-view';

const analysis = (o: Partial<Analysis> = {}): Analysis => ({
  groupBy: 'customer', from: '2026-01-01', to: '2026-12-22', applied: [], cut: null,
  rows: [{ key: 'c1', label: 'Acme', share: 75, documents: 3, quantity: 5, revenue: 300, cost: 100, margin: 200, marginPercent: 66.7 }, { key: null, label: 'null', share: 25, documents: 1, quantity: 1, revenue: 100, cost: 50, margin: 50, marginPercent: 50 }],
  totals: { documents: 4, quantity: 6, revenue: 400, cost: 150, margin: 250, marginPercent: 62.5 }, ...o,
});
const keys = (r: { columns: Array<{ key: string }> }) => r.columns.map((c) => c.key);

describe('an analysis as a report', () => {
  it('has the totals of the server and names a missing value', () => {
    const r = analysisReport(analysis());
    expect(r.totals).toMatchObject({ label: 'Total', revenue: 400, documents: 4 });
    expect(r.rows.map((x) => x.label)).toEqual(['Acme', '(none)']);
    expect(r.columns[0].label).toBe('Customer');
  });

  it('has no cost column when the server sent none', () => {
    const bare = analysis({ rows: [{ key: 'c1', label: 'Acme', share: 100, documents: 1, quantity: 1, revenue: 1 }], totals: { documents: 1, quantity: 1, revenue: 1 } });
    expect(keys(analysisReport(bare))).toEqual(['label', 'documents', 'quantity', 'revenue', 'share']);
    expect(analysisReport(bare).chart.series.map((s) => s.key)).toEqual(['revenue']);
  });

  it('draws time as a line of every bucket and names as the first bars', () => {
    const rows = Array.from({ length: 30 }, (_, i) => ({ ...analysis().rows[0], key: `k${i}`, label: `L${i}` }));
    expect(analysisReport(analysis({ rows, groupBy: 'day' }))).toMatchObject({ chart: { kind: 'combo' }, chartData: null, chartCut: null });
    const named = analysisReport(analysis({ rows, cut: { kind: 'top', shown: 30, of: 90 } }));
    expect(named.chartData).toHaveLength(15);
    expect(named.chartCut).toEqual({ shown: 15, of: 90 });
  });

  it('lists the periods in which something was sold, says so, and draws them all', () => {
    const none = { documents: 0, quantity: 0, revenue: 0, cost: 0, margin: 0, marginPercent: null, share: 0 };
    const [busy] = analysis().rows;
    const rows = [{ ...none, key: 'a', label: '2026-12-01' }, { ...busy, key: 'b', label: '2026-12-02' }, { ...busy, ...none, documents: 1, key: 'c', label: '2026-12-03' }, { ...none, key: 'd', label: '2026-12-04' }];
    const r = analysisReport(analysis({ rows, groupBy: 'day' }));
    expect(r.rows.map((x) => x.label)).toEqual(['2026-12-02', '2026-12-03']);
    expect(r.chartData?.map((x) => x.label)).toEqual(['2026-12-01', '2026-12-02', '2026-12-03', '2026-12-04']);
    expect(r.notes).toContain('Days without activity are not listed.');
    // a product that sold nothing is no empty period
    const named = analysisReport(analysis({ rows }));
    expect(named.rows).toHaveLength(4);
    expect(named.notes.join()).not.toContain('without activity');
  });

  it('says so when an invoice with several products is in several rows', () => {
    const once = 'A customer, invoice or return that is in several rows counts once in the total.';
    expect(analysisReport(analysis()).notes).not.toContain(once);
    const twice = analysis({ totals: { ...analysis().totals, documents: 3 } });
    expect(analysisReport(twice).notes).toContain(once);
    expect(analysisReport({ ...twice, cut: { kind: 'top', shown: 2, of: 9 } }).notes).not.toContain(once);
  });

  it('can be grouped by everything the page offers', () => {
    expect(ANALYSIS.params.groupBy.options).toBe(GROUPS);
    expect(new Set(GROUPS.map((g) => g.id)).size).toBe(GROUPS.length);
  });
});

describe('profitability as a report', () => {
  const p = (leftOut: Profitability['leftOut']): Profitability => {
    const f = { revenue: 100, cost: 40, grossMargin: 60, freight: leftOut.includes('freight') ? null : 5, rebates: leftOut.includes('rebates') ? null : 2, commissions: 3, netContribution: 50, netPercent: 50 };
    return { from: 'a', to: 'b', applied: [], cut: null, leftOut, rows: [{ partnerId: 'c1', name: 'Acme', ...f }], totals: f };
  };

  it('leaves a cost out that the filters cannot split, and says so', () => {
    expect(keys(profitReport(p([])))).toContain('freight');
    const r = profitReport(p(['freight', 'rebates']));
    expect(keys(r)).not.toContain('freight');
    expect(keys(r)).not.toContain('rebates');
    expect(r.notes).toHaveLength(3);
  });
});

describe('the forecast as a report', () => {
  const m = (month: string, expected: number) => ({ month, runRate: 100, invoiced: 10, openOrders: 20, weightedQuotations: 5, agreements: 1, expected });
  const f: Forecast = { horizon: '2027-02-28', conversionRate: 37.5, applied: [], months: [m('2026-12', 100), m('2027-01', 120), m('2027-02', 130)] };

  it('adds its months up and gives the conversion as a percent', () => {
    const r = forecastReport(f);
    expect(r.totals).toMatchObject({ expected: 350, openOrders: 60, invoiced: 30 });
    expect(r.kpis.find((k) => k.key === 'conversion')).toMatchObject({ value: 37.5, type: 'percent' });
    expect([r.asOf, r.to]).toEqual([localDay(), '2027-02-28']);
  });
});

describe('the filters of the tabs', () => {
  it('have a period everywhere but in the forecast, which looks ahead', () => {
    expect([OVERVIEW, ANALYSIS, PROFITABILITY].every((d) => d.filters.includes('period'))).toBe(true);
    expect(FORECAST.filters).not.toContain('period');
    expect(FORECAST.filters).not.toContain('product');
  });
});
