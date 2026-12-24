import { describe, expect, it } from 'vitest';
import { arrow, compact, filterLine, periodWord } from './analysis';
import { applyEdits, before, buildReport, monthToDate } from './report';
import type { PresentationData } from './types';

const cmp = (current: number, previous: number) => ({ current, previous, changePercent: previous ? ((current - previous) / previous) * 100 : null });

const data: PresentationData = {
  organization: { name: 'Demo Granite Group', currencyCode: 'UGX' },
  period: { from: '2026-11-30', to: '2026-12-06', days: 7, span: 'days' },
  previousPeriod: { from: '2026-11-23', to: '2026-11-29' },
  olderPeriod: { from: '2026-11-16', to: '2026-11-22' },
  generatedAt: '2026-12-07T08:00:00Z',
  applied: [], leftOut: [],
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
  forecast: { conversionRate: 37.5, months: [{ month: '2026-12', runRate: 50_000_000, invoiced: 12_000_000, openOrders: 6_000_000, weightedQuotations: 3_000_000, agreements: 0, expected: 55_000_000 }] },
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

  it('advises collection calls about what is collected, not about old debts that wait for the end of the move', () => {
    const calls = (overdueWaiting?: number) => buildReport({ data: { ...data, receivables: { ...data.receivables, overdueWaiting } }, older: null, month: null, presenter: '' })
      .find((s) => s.id === 'receivables')!.list!.some((l) => l.includes('collection calls'));
    expect(calls()).toBe(true);
    expect(calls(500_000)).toBe(true);
    expect(calls(2_000_000)).toBe(false);
  });

  it('leaves a slide out when its data is empty', () => {
    const empty = buildReport({ data: { ...data, salespeople: [], trend: { ...data.trend, buckets: [] } }, older: null, month: null, presenter: '' });
    expect(empty.find((s) => s.id === 'team')!.on).toBe(false);
    expect(empty.find((s) => s.id === 'trend')!.on).toBe(false);
  });
});

const deck = (own: Partial<PresentationData>, more: Partial<Parameters<typeof buildReport>[0]> = {}) => {
  const slides = buildReport({ data: { ...data, ...own }, older: null, month: null, presenter: 'Asha', ...more });
  return (id: string) => slides.find((s) => s.id === id)!;
};
const at = (span: PresentationData['period']['span'], from: string, to: string): PresentationData['period'] => {
  const day = (iso: string) => Date.parse(`${iso}T00:00:00Z`) / 86_400_000;
  return { from, to, days: day(to) - day(from) + 1, span };
};

describe('the period of a deck', () => {
  it.each([
    ['day', '2026-12-22', '2026-12-22', 'day'], ['week', '2026-12-21', '2026-12-22', 'week'], ['days', '2026-12-01', '2026-12-07', 'week'], ['month', '2026-12-01', '2026-12-07', 'month'],
    ['month', '2027-01-01', '2027-01-20', 'month'], ['quarter', '2027-01-01', '2027-01-20', 'quarter'], ['year', '2027-01-01', '2027-01-20', 'year'],
    ['days', '2026-11-23', '2026-12-22', 'period'], ['months', '2026-08-01', '2026-09-30', 'period'],
  ] as const)('%s, %s to %s, is a %s', (span, from, to, word) => {
    expect(periodWord(at(span, from, to))).toBe(word);
  });

  it('names what it is compared with', () => {
    expect(before(data)).toBe('last week');
    expect(before({ period: at('days', '2026-12-01', '2026-12-07'), previousPeriod: { from: '2026-11-24', to: '2026-11-30' } })).toBe('last week');
    expect(before({ period: at('month', '2026-12-01', '2026-12-22'), previousPeriod: { from: '2026-11-01', to: '2026-11-22' } })).toBe('the same days of last month');
    expect(before({ period: at('month', '2026-11-01', '2026-11-30'), previousPeriod: { from: '2026-10-01', to: '2026-10-31' } })).toBe('last month');
    expect(before({ period: at('year', '2027-01-01', '2027-01-20'), previousPeriod: { from: '2026-01-01', to: '2026-01-20' } })).toBe('the same days of last year');
    expect(before({ period: at('day', '2026-12-22', '2026-12-22'), previousPeriod: { from: '2026-12-21', to: '2026-12-21' } })).toBe('the day before');
    expect(before({ period: at('days', '2026-11-23', '2026-12-22'), previousPeriod: { from: '2026-10-24', to: '2026-11-22' } })).toBe('the 30 days before');
    expect(before({ period: at('months', '2026-11-01', '2027-02-28'), previousPeriod: { from: '2026-07-01', to: '2026-10-31' } })).toBe('the 4 months before');
  });

  it('has a month beside a week, and the month before beside a month', () => {
    expect(monthToDate(data)).toEqual({ from: '2026-12-01', to: '2026-12-06' });
    const month = { ...data, period: at('month', '2026-12-01', '2026-12-06') };
    expect(deck({}, { month: { ...month, kpis: { ...data.kpis, revenue: cmp(40, 0) } } })('summary').table?.header).toEqual(['Metric', 'This Week', 'Month', 'Comment']);
    const monthly = { period: at('month', '2026-11-01', '2026-11-30'), previousPeriod: { from: '2026-10-01', to: '2026-10-31' } };
    expect(monthToDate({ ...data, ...monthly })).toBeNull();
    const summary = deck(monthly)('summary');
    expect(summary.title).toBe('MONTHLY ACTIVITY REPORT — DEMO GRANITE GROUP');
    expect(summary.table?.header).toEqual(['Metric', 'This Month', 'Previous Month', 'Comment']);
    expect(summary.table?.rows[5].slice(1, 3)).toEqual(['12,000,000.00', '10,000,000.00']);
    expect(summary.table?.rows[2].slice(1, 3)).toEqual(['8', '6']);
  });

  it('leaves the month empty, not zero, while it is not known', () => {
    expect(deck({})('summary').table?.rows.map((r) => r[2]).join('')).toBe('');
  });
});

describe('category slides', () => {
  it('compare three periods, or two when the older one is not known', () => {
    const older = { ...data, period: at('days', '2026-11-16', '2026-11-22'), categories: [{ ...data.categories[0], revenue: 5_000_000 }] };
    const three = deck({}, { older });
    expect(three('cat-compare-slab')).toMatchObject({ title: '3. GRANITE SLAB SALES COMPARISON', note: 'LAST 3 WEEKS GRAPH', chart: { labels: ['16 NOV - 22 NOV', '23 NOV - 29 NOV', '30 NOV - 06 DEC'], values: [5_000_000, 7_000_000, 9_000_000] } });
    expect(three('cat-compare-tile').chart?.values).toEqual([0, 3_000_000, 3_000_000]);
    expect(deck({})('cat-compare-slab')).toMatchObject({ label: 'Granite slab — 2-week comparison', note: 'LAST 2 WEEKS GRAPH', chart: { values: [7_000_000, 9_000_000] } });
  });

  it('say how sales moved', () => {
    expect(deck({})('cat-compare-slab').text).toContain('Granite slab sales rose 28.6% to UGX 9,000,000.00 compared with last week (UGX 7,000,000.00)');
    expect(deck({})('cat-compare-tile').text).toContain('Tiles sales stayed at UGX 3,000,000.00 compared with last week');
    const fell = [{ ...data.categories[0], revenue: 3_500_000 }];
    expect(deck({ categories: fell, period: at('month', '2026-12-01', '2026-12-22'), previousPeriod: { from: '2026-11-01', to: '2026-11-22' } })('cat-compare-slab').text)
      .toContain('dropped 50.0% to UGX 3,500,000.00 compared with the same days of last month');
  });

  it('total the whole category, not only the products listed', () => {
    const c = { ...data.categories[0], quantity: 100, revenue: 12_000_000, productCount: 11 };
    const t = deck({ categories: [c] })('cat-table-slab').table!;
    expect(t.rows).toEqual([['BLACK', '60', '9,000,000.00', '75.0%'], ['10 OTHER PRODUCTS', '40', '3,000,000.00', '25.0%']]);
    expect(t.total).toEqual(['TOTAL', '100', '12,000,000.00', '100%']);
    expect(deck({})('cat-table-slab').table?.rows).toHaveLength(1);
  });

  it('do not add up different units', () => {
    const c = { ...data.categories[0], unit: null, quantity: null, productCount: 2, products: [data.categories[0].products[0], { ...data.categories[1].products[0], unit: 'pc' }] };
    const t = deck({ categories: [c] })('cat-table-slab').table!;
    expect(t.rows.map((r) => r[1])).toEqual(['60 M²', '40 PCS']);
    expect(t.total?.[1]).toBe('');
  });
});

describe('what a deck leaves out', () => {
  it('has no word about cost for somebody who may not see it', () => {
    const { margin: _m, marginPercent: _p, ...kpis } = data.kpis;
    const strip = <T extends { margin?: number; marginPercent?: number | null }>({ margin: _a, marginPercent: _b, ...r }: T) => r;
    const slides = buildReport({
      data: {
        ...data, kpis, categories: data.categories.map((c) => ({ ...strip(c), products: c.products.map(strip) })), salespeople: data.salespeople.map(strip),
        trend: { ...data.trend, buckets: data.trend.buckets.map(({ margin: _x, ...b }) => b) },
      }, older: null, month: null, presenter: '',
    });
    expect(JSON.stringify(slides)).not.toMatch(/margin|NaN|undefined/i);
    expect(slides.find((s) => s.id === 'trend')!.chart?.values2).toBeUndefined();
    expect(slides.find((s) => s.id === 'exec')!.cards).toHaveLength(deck({})('exec').cards!.length);
  });

  it('switches the slides off that the filters do not apply to', () => {
    const applied = [{ filter: 'branch', param: 'branchId', label: 'Branch', values: [{ id: 'b1', name: 'Kampala' }, { id: 'b2', name: 'Gulu' }], fixed: false }];
    const of = deck({ pipeline: null, activities: null, advisories: null, applied });
    expect(['pipeline', 'market', 'visits', 'risks'].map((id) => of(id).on)).toEqual([false, false, false, false]);
    expect(of('summary').table?.rows.slice(0, 2).map((r) => r[1])).toEqual(['', '']);
    expect(filterLine({ applied })).toBe('Branch: Kampala, Gulu');
    expect(of('cover').title).toContain('\nBranch: Kampala, Gulu');
    expect(of('exec').subtitle).toContain('Branch: Kampala, Gulu');
  });

  it('gives the conversion rate as it is and names what the month already has', () => {
    const f = deck({})('forecast');
    expect(f.note).toContain('(37.5%)');
    expect(f.list?.[0]).toContain('UGX 12.0M already invoiced');
  });
});

describe('changes on top of a deck', () => {
  it('replace only the fields that were changed', () => {
    const slides = buildReport({ data, older: null, month: null, presenter: 'Asha' });
    const [cover] = applyEdits(slides, { cover: { meta: { logoText: 'MENA' } } });
    expect(cover.meta).toEqual({ logoText: 'MENA', logoSub: 'GROUP' });
    expect(cover.title).toBe(slides[0].title);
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
