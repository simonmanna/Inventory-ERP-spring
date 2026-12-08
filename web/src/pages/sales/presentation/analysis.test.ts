import { describe, expect, it } from 'vitest';
import { arrow, compact } from './analysis';
import { buildReport } from './report';
import type { PresentationData } from './types';

const cmp = (current: number, previous: number) => ({ current, previous, changePercent: previous ? ((current - previous) / previous) * 100 : null });

const data: PresentationData = {
  organization: { name: 'Demo Granite Group', currencyCode: 'UGX' },
  period: { from: '2026-11-30', to: '2026-12-06', days: 7 },
  previousPeriod: { from: '2026-11-23', to: '2026-11-29' },
  generatedAt: '2026-12-07T08:00:00Z',
  kpis: {
    revenue: cmp(12_000_000, 10_000_000), margin: cmp(3_000_000, 2_800_000), marginPercent: { current: 25, previous: 28 },
    invoices: { current: 30, previous: 25 }, activeCustomers: { current: 12, previous: 10 }, averageInvoice: cmp(400_000, 400_000),
    quantity: { current: 100, previous: 90 },
    quotationsIssued: { count: 8, value: 9_000_000, previousCount: 6, converted: 3, conversionPercent: 37.5 },
    ordersConfirmed: { count: 5, value: 6_000_000, previousCount: 4, previousValue: 5_000_000 },
    ordersLost: { count: 1, value: 500_000, cancelledOrders: 1, lostQuotations: 0 },
    collections: cmp(8_000_000, 9_000_000), newCustomers: 2,
  },
  categories: [
    { key: 'slab', label: 'Granite slab', unit: 'm²', quantity: 60, revenue: 9_000_000, previousRevenue: 7_000_000, changePercent: 28.6, margin: 2_400_000, marginPercent: 26.7, sharePercent: 75, productCount: 1,
      products: [{ key: 'p1', label: 'Granite slab - Black', unit: 'm²', quantity: 60, revenue: 9_000_000, margin: 2_400_000, marginPercent: 26.7, sharePercent: 100 }] },
    { key: 'tile', label: 'Tiles', unit: 'm²', quantity: 40, revenue: 3_000_000, previousRevenue: 3_000_000, changePercent: 0, margin: 600_000, marginPercent: 20, sharePercent: 25, productCount: 1,
      products: [{ key: 'p2', label: 'Tile 60x60', unit: 'm²', quantity: 40, revenue: 3_000_000, margin: 600_000, marginPercent: 20, sharePercent: 100 }] },
  ],
  trend: {
    granularity: 'period', series: [],
    buckets: [
      { from: '2026-11-16', to: '2026-11-22', revenue: 8_000_000, margin: 2_000_000, byCategory: {} },
      { from: '2026-11-23', to: '2026-11-29', revenue: 10_000_000, margin: 2_800_000, byCategory: {} },
      { from: '2026-11-30', to: '2026-12-06', revenue: 12_000_000, margin: 3_000_000, byCategory: {} },
    ],
  },
  topCustomers: [
    { partnerId: 'c1', name: 'Acme Builders', revenue: 7_000_000, previousRevenue: 5_000_000, changePercent: 40, sharePercent: 58.3, invoices: 10 },
    { partnerId: 'c2', name: 'Bravo Homes', revenue: 2_000_000, previousRevenue: 3_000_000, changePercent: -33.3, sharePercent: 16.7, invoices: 5 },
  ],
  salespeople: [{ userId: 'u1', name: 'Asha', revenue: 12_000_000, margin: 3_000_000, marginPercent: 25, customers: 12, invoices: 30 }],
  pipeline: {
    open: { count: 4, value: 20_000_000, weighted: 8_000_000 }, won: { count: 2, value: 5_000_000 }, lost: { count: 1, value: 1_000_000 },
    newLeads: 3, newOpportunities: 2, winRatePercent: 66.7,
    byStage: [{ stage: 'Qualified', count: 2, value: 12_000_000 }, { stage: 'Proposal', count: 2, value: 8_000_000 }],
    lostReasons: [], topOpen: [],
  },
  lostBusiness: [],
  receivables: { total: 10_000_000, overdue: 4_000_000, overdueCustomers: 3, aging: [{ bucket: 'Current', amount: 6_000_000 }, { bucket: '1–30', amount: 4_000_000 }] },
  activities: { counts: { meeting: 2 }, highlights: [], upcoming: [] },
  forecast: { conversionRate: 0.375, months: [{ month: '2026-12', runRate: 50_000_000, openOrders: 6_000_000, weightedQuotations: 3_000_000, agreements: 0, expected: 55_000_000 }] },
  advisories: [{ kind: 'overdue', severity: 'warning', title: 'Overdue invoices', detail: '3 customers are past due' }],
};

describe('analysis slides in the weekly report', () => {
  const slides = buildReport({ data, older: null, month: null, presenter: 'Asha' });
  const ids = slides.map((s) => s.id);

  it('runs from the overall picture to the detail around the hand-made slides', () => {
    const order = ['cover', 'exec', 'summary', 'trend', 'mix', 'cat-table-slab', 'customers', 'team', 'pipeline', 'lost', 'receivables', 'forecast', 'risks', 'visits', 'plan'];
    const at = order.map((id) => ids.indexOf(id));
    expect(at.every((i) => i >= 0)).toBe(true);
    expect([...at].sort((a, b) => a - b)).toEqual(at);
  });

  it('fills the executive summary from live KPIs with changes against the previous period', () => {
    const exec = slides.find((s) => s.id === 'exec')!;
    expect(exec.cards?.[0]).toEqual({ title: 'Revenue', body: 'UGX 12.0M\n▲ 20.0% vs previous' });
    expect(exec.cards?.[5].body).toBe('UGX 8.0M\n▼ 11.1% vs previous');
    expect(exec.list?.[0]).toBe('Revenue rose 20.0% to UGX 12,000,000.00 (previous UGX 10,000,000.00).');
    expect(exec.list?.[1]).toBe('Gross margin 25.0%, down 3.0 pts on the previous period.');
  });

  it('charts the data each analysis slide reads', () => {
    const trend = slides.find((s) => s.id === 'trend')!;
    expect(trend.chart?.values).toEqual([8_000_000, 10_000_000, 12_000_000]);
    expect(trend.chart?.values2).toEqual([2_000_000, 2_800_000, 3_000_000]);
    expect(slides.find((s) => s.id === 'mix')!.chart).toMatchObject({ type: 'doughnut', labels: ['Granite slab', 'Tiles'] });
    expect(slides.find((s) => s.id === 'customers')!.text).toContain('Acme Builders is the largest customer');
    expect(slides.find((s) => s.id === 'customers')!.list).toContain('Bravo Homes bought less (▼ 33.3%): follow up.');
    expect(slides.find((s) => s.id === 'receivables')!.text).toBe('Customers owe UGX 10,000,000.00; UGX 4,000,000.00 (40.0%) is overdue across 3 customers.');
    expect(slides.find((s) => s.id === 'risks')!.list).toEqual(['WARNING — Overdue invoices: 3 customers are past due']);
  });

  it('leaves a slide out when its data is empty', () => {
    const empty = buildReport({ data: { ...data, salespeople: [], trend: { ...data.trend, buckets: [] } }, older: null, month: null, presenter: '' });
    expect(empty.find((s) => s.id === 'team')!.on).toBe(false);
    expect(empty.find((s) => s.id === 'trend')!.on).toBe(false);
  });
});

describe('formatting helpers', () => {
  it('compacts money', () => {
    expect(compact(1_250_000, 'UGX')).toBe('UGX 1.3M');
    expect(compact(9_500, 'USD')).toBe('USD 9,500');
    expect(compact(125_000_000, 'UGX')).toBe('UGX 125M');
  });
  it('marks changes', () => {
    expect(arrow(12.34)).toBe('▲ 12.3%');
    expect(arrow(-4)).toBe('▼ 4.0%');
    expect(arrow(null, 5)).toBe('new');
    expect(arrow(0.01)).toBe('no change');
  });
});
