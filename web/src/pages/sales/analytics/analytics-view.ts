import { localDay } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import type { Analysis, Forecast, Profitability } from '@/features/sales/analytics-api';
import type { ColumnType, Lookup, ReportColumn, ReportDef, ReportParam, ReportResult, ReportSeries } from '@/features/sales/report-center-api';

/**
 * The tabs of Sales Analytics as reports: their filters are described the way the report catalog describes a report's, and
 * their answers take a report's shape, so the same filter bar, table, chart, print and files serve them all.
 */

const PICKS = ['branch', 'salesperson', 'customer', 'product', 'category', 'channel', 'team', 'customerCategory', 'paymentMode', 'itemType'];

/** What an analysis can be grouped by, in the server's words. */
export const GROUPS: Lookup[] = [
  { id: 'product', name: 'Product' }, { id: 'productCategory', name: 'Product category' }, { id: 'itemType', name: 'Item type' },
  { id: 'customer', name: 'Customer' }, { id: 'customerCategory', name: 'Customer type' }, { id: 'branch', name: 'Branch' },
  { id: 'salesperson', name: 'Salesperson' }, { id: 'team', name: 'Sales team' }, { id: 'channel', name: 'Sales channel' },
  { id: 'paymentMode', name: 'Payment mode' }, { id: 'day', name: 'Day' }, { id: 'week', name: 'Week' }, { id: 'month', name: 'Month' },
  { id: 'quarter', name: 'Quarter' }, { id: 'year', name: 'Year' },
];
const TIME: Record<string, string> = { day: 'Days', week: 'Weeks', month: 'Months', quarter: 'Quarters', year: 'Years' };

const def = (key: string, title: string, filters: string[], params: Record<string, ReportParam> = {}): ReportDef =>
  ({ key, category: 'analytics', title, description: '', permission: '', filters, params });

export const OVERVIEW = def('analytics-overview', 'Sales analytics', ['period', ...PICKS]);
export const ANALYSIS = def('sales-analysis', 'Sales analysis', ['period', 'groupBy', ...PICKS], { groupBy: { label: null, default: 'product', options: GROUPS, max: null } });
export const PROFITABILITY = def('customer-profitability', 'Customer profitability', ['period', ...PICKS]);
/** Orders and quotations do not say which product is sold when, so a forecast is narrowed by who sells and who buys. */
export const FORECAST = def('sales-forecast', 'Forecast', ['branch', 'salesperson', 'customer', 'team', 'customerCategory']);

const col = (key: string, label: string, type: ColumnType): ReportColumn => ({ key, label, type });
const bar = (key: string, label: string): ReportSeries => ({ key, label, kind: 'bar' });
const line = (key: string, label: string): ReportSeries => ({ key, label, kind: 'line' });

function result(of: ReportDef, r: Partial<ReportResult> & Pick<ReportResult, 'from' | 'to' | 'columns' | 'rows' | 'totals' | 'applied'>): ReportResult {
  return {
    key: of.key, category: of.category, title: of.title, description: '', filters: of.filters, kpis: [], chart: { kind: 'none', x: null, series: [], stacked: false },
    chartData: null, notes: [], generatedAt: '', asOf: null, cut: null, chartCut: null, compared: null, ...r,
  };
}

/** The most bars a chart by name holds. */
const BARS = 15;

export function analysisReport(a: Analysis): ReportResult {
  const time = a.groupBy in TIME;
  const cost = a.totals.margin !== undefined;
  const rows = a.rows.map(({ key, label, ...r }) => ({ label: key === null ? '(none)' : label, ...r }));
  // as in the lists by period of the server: the table has those in which something was sold, the chart the whole time line
  const listed = time ? rows.filter((r) => [r.documents, r.quantity, r.revenue, r.cost].some(Number)) : rows;
  const once = !a.cut && rows.reduce((sum, r) => sum + r.documents, 0) > a.totals.documents;
  return result(ANALYSIS, {
    from: a.from, to: a.to, applied: a.applied, rows: listed, totals: { label: 'Total', ...a.totals }, cut: a.cut,
    columns: [
      col('label', GROUPS.find((g) => g.id === a.groupBy)?.name ?? 'Name', 'text'), col('documents', 'Invoices', 'count'), col('quantity', 'Quantity', 'qty'),
      col('revenue', 'Net sales', 'money'), col('share', 'Share %', 'percent'),
      ...(cost ? [col('cost', 'Cost of sales', 'money'), col('margin', 'Gross profit', 'money'), col('marginPercent', 'Margin %', 'percent')] : []),
    ],
    chart: { kind: time ? 'combo' : 'hbar', x: 'label', stacked: false, series: [bar('revenue', 'Net sales'), ...(cost ? [time ? line('margin', 'Gross profit') : bar('margin', 'Gross profit')] : [])] },
    chartData: time ? (listed.length < rows.length ? rows : null) : rows.slice(0, BARS),
    chartCut: !time && (a.cut?.of ?? rows.length) > BARS ? { shown: BARS, of: a.cut?.of ?? rows.length } : null,
    notes: [
      'Net sales are posted invoices and till sales less credit notes and refunds, without tax.', ...(cost ? ['Cost is what the stock ledger booked for the goods.'] : []),
      ...(listed.length < rows.length ? [`${TIME[a.groupBy]} without activity are not listed.`] : []), ...(once ? ['A customer, invoice or return that is in several rows counts once in the total.'] : []),
    ],
  });
}

const COSTS: Record<Profitability['leftOut'][number], string> = {
  freight: 'Freight is left out: a trip cannot be split by the filters you chose.',
  rebates: 'Rebates are left out: they belong to a customer and cannot be split by the filters you chose.',
};

export function profitReport(p: Profitability): ReportResult {
  const has = (c: Profitability['leftOut'][number]) => !p.leftOut.includes(c);
  const rows = p.rows.map(({ partnerId, name, ...r }) => ({ name: partnerId === null ? '(none)' : name, ...r }));
  return result(PROFITABILITY, {
    from: p.from, to: p.to, applied: p.applied, rows, totals: { name: 'Total', ...p.totals }, cut: p.cut,
    columns: [
      col('name', 'Customer', 'text'), col('revenue', 'Net sales', 'money'), col('cost', 'Cost of sales', 'money'), col('grossMargin', 'Gross profit', 'money'),
      ...(has('freight') ? [col('freight', 'Freight', 'money')] : []), ...(has('rebates') ? [col('rebates', 'Rebates', 'money')] : []),
      col('commissions', 'Commissions', 'money'), col('netContribution', 'Net contribution', 'money'), col('netPercent', 'Net %', 'percent'),
    ],
    chart: { kind: 'hbar', x: 'name', stacked: false, series: [bar('grossMargin', 'Gross profit'), bar('netContribution', 'Net contribution')] },
    chartData: rows.slice(0, BARS),
    chartCut: (p.cut?.of ?? rows.length) > BARS ? { shown: BARS, of: p.cut?.of ?? rows.length } : null,
    notes: ['Net contribution is net sales less cost of sales, freight, rebates and commissions.', ...p.leftOut.map((c) => COSTS[c])],
  });
}

const PARTS = [['invoiced', 'Invoiced so far'], ['openOrders', 'Open orders'], ['weightedQuotations', 'Quotations (weighted)'], ['agreements', 'Agreements']] as const;

export function forecastReport(f: Forecast): ReportResult {
  const sum = (k: 'invoiced' | 'openOrders' | 'weightedQuotations' | 'agreements' | 'runRate' | 'expected') => f.months.reduce((s, m) => s + Number(m[k]), 0);
  return result(FORECAST, {
    from: f.months[0]?.month ?? '', to: f.horizon, asOf: localDay(), applied: f.applied, rows: f.months.map((m) => ({ ...m })),
    totals: { month: 'Total', invoiced: sum('invoiced'), openOrders: sum('openOrders'), weightedQuotations: sum('weightedQuotations'), agreements: sum('agreements'), runRate: sum('runRate'), expected: sum('expected') },
    columns: [col('month', 'Month', 'text'), ...PARTS.map(([k, l]) => col(k, l, 'money')), col('runRate', 'Run rate', 'money'), col('expected', 'Expected', 'money')],
    kpis: [
      { key: 'expected', label: 'Expected', value: sum('expected'), type: 'money', hint: null },
      { key: 'runRate', label: 'Run rate a month', value: f.months[0]?.runRate ?? 0, type: 'money', hint: 'Average of the last three full months' },
      { key: 'orders', label: 'Open orders', value: sum('openOrders'), type: 'money', hint: 'Confirmed and not yet invoiced' },
      { key: 'quotations', label: 'Quotations (weighted)', value: sum('weightedQuotations'), type: 'money', hint: null },
      { key: 'conversion', label: 'Conversion rate', value: f.conversionRate, type: 'percent', hint: 'Quotations of the last 90 days' },
    ],
    chart: { kind: 'combo', x: 'month', stacked: true, series: [...PARTS.map(([k, l]) => bar(k, l)), line('expected', 'Expected')] },
    notes: [
      'Expected is the larger of the run rate and what is invoiced, ordered, quoted and agreed for the month.',
      'Quotations count at the conversion rate of the last 90 days; an order or a quotation without a date counts in this month.',
    ],
  });
}

/** The words above that the server does not send, for the translators. */
export const ANALYTICS_WORDS = [
  tx('Sales analysis'), tx('Name'), tx('Freight'), tx('Rebates'), tx('Commissions'), tx('Net contribution'), tx('Net %'), tx('Invoiced so far'), tx('Open orders'),
  tx('Quotations (weighted)'), tx('Agreements'), tx('Run rate'), tx('Expected'), tx('Run rate a month'), tx('Conversion rate'),
  tx('Average of the last three full months'), tx('Confirmed and not yet invoiced'), tx('Quotations of the last 90 days'),
  tx('Net sales are posted invoices and till sales less credit notes and refunds, without tax.'), tx('Cost is what the stock ledger booked for the goods.'),
  tx('Net contribution is net sales less cost of sales, freight, rebates and commissions.'),
  tx('Freight is left out: a trip cannot be split by the filters you chose.'),
  tx('Rebates are left out: they belong to a customer and cannot be split by the filters you chose.'),
  tx('Expected is the larger of the run rate and what is invoiced, ordered, quoted and agreed for the month.'),
  tx('Quotations count at the conversion rate of the last 90 days; an order or a quotation without a date counts in this month.'),
];
