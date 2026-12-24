import type { AppliedFilter } from '@/features/sales/report-center-api';

/** Response of `GET /sales/analytics/presentation` (SalesPresentationService). */

export interface Compare { current: number; previous: number; changePercent: number | null }

/** Figures that show cost are missing for a user who may not see it. */
interface Margin { margin?: number; marginPercent?: number | null }

export interface PresentationProduct extends Margin {
  key: string; label: string; unit: string | null; quantity: number; revenue: number; sharePercent: number | null;
}

export interface PresentationCategory extends Margin {
  key: string | null; label: string; unit: string | null; quantity: number | null; revenue: number; previousRevenue: number;
  changePercent: number | null; sharePercent: number | null; productCount: number; products: PresentationProduct[];
}

export interface TrendBucket { from: string; to: string; revenue: number; margin?: number; byCategory: Record<string, number> }

export interface Advisory { kind: string; severity: 'info' | 'warning' | 'critical'; title: string; detail: string }

export interface ActivityRow { type: string; title: string; subject: string | null; date: string | null }

/** Sections the chosen filters cannot be applied to; they are null in the answer. */
export type LeftOut = 'pipeline' | 'activities' | 'advisories';

export interface PresentationData {
  organization: { name: string; currencyCode: string };
  /** `span`: what the days stand for, and so what they are compared with; `months` are several whole ones, `days` any others. */
  period: { from: string; to: string; days: number; span: 'day' | 'week' | 'month' | 'quarter' | 'year' | 'months' | 'days' };
  previousPeriod: { from: string; to: string };
  /** The period before the previous one. */
  olderPeriod: { from: string; to: string };
  generatedAt: string;
  applied: AppliedFilter[];
  leftOut: LeftOut[];
  kpis: {
    revenue: Compare; margin?: Compare; marginPercent?: { current: number | null; previous: number | null };
    invoices: { current: number; previous: number }; activeCustomers: { current: number; previous: number };
    averageInvoice: Compare; quantity: { current: number; previous: number };
    quotationsIssued: { count: number; value: number; previousCount: number; converted: number; conversionPercent: number | null };
    ordersConfirmed: { count: number; value: number; previousCount: number; previousValue: number };
    ordersLost: { count: number; value: number; cancelledOrders: number; lostQuotations: number };
    collections: Compare; newCustomers: number;
  };
  categories: PresentationCategory[];
  trend: { granularity: 'period' | 'month'; series: Array<{ key: string; label: string }>; buckets: TrendBucket[] };
  topCustomers: Array<{ partnerId: string; name: string; revenue: number; previousRevenue: number; changePercent: number | null; sharePercent: number | null; invoices: number }>;
  salespeople: Array<Margin & { userId: string | null; name: string; revenue: number; customers: number; invoices: number }>;
  pipeline: null | {
    open: { count: number; value: number; weighted: number }; won: { count: number; value: number }; lost: { count: number; value: number };
    newLeads: number; newOpportunities: number; winRatePercent: number | null;
    byStage: Array<{ stage: string; count: number; value: number }>;
    lostReasons: Array<{ reason: string; count: number; value: number }>;
    topOpen: Array<{ id: string; name: string; customer: string | null; stage: string; amount: number; probability: number; expectedClose: string | null; owner: string | null }>;
  };
  lostBusiness: Array<{ kind: 'order' | 'quotation'; number: string; customer: string | null; value: number; reason: string | null; date: string | null }>;
  /** `overdueWaiting`: overdue debts from the old books nobody is asked for yet; only when there are any. */
  receivables: { total: number; overdue: number; overdueWaiting?: number; overdueCustomers: number; aging: Array<{ bucket: string; amount: number }> };
  activities: null | { counts: Record<string, number>; highlights: ActivityRow[]; upcoming: ActivityRow[] };
  /** `conversionRate` is a percent; `invoiced` is what the running month already has, and part of `expected`. */
  forecast: { conversionRate: number; months: Array<{ month: string; runRate: number; invoiced: number; openOrders: number; weightedQuotations: number; agreements: number; expected: number }> };
  advisories: Advisory[] | null;
}
