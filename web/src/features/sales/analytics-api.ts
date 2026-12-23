import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { REPORT_TIMEOUT, unlessRefused, type AppliedFilter, type ReportParams, type ReportRow } from './report-center-api';

/** Sales analytics (ADR-S011 S10) wire types. Cost and margin are absent without the permission to see them. */
export interface TopCustomer { partnerId: string | null; name: string; revenue: number }
export interface SalesFigures {
  revenueThisMonth: number; revenueLastMonth: number;
  /** Last month up to the same day, which `growthPercent` compares with. */
  revenueLastMonthToDate: number; growthPercent: number | null;
  quotationsPending: { count: number; total: number }; ordersToDeliver: { count: number; total: number };
  ordersToInvoice: number; ordersToInvoiceValue: number; overdueReceivables: { customers: number; total: number };
  chart: Array<{ month: string; revenue: number; margin?: number }>;
  topCustomers: TopCustomer[]; topCustomers12Months: TopCustomer[];
  /** Chosen filters that mean nothing for a figure (an order has no payment mode). */
  ignores: Record<'quotationsPending' | 'ordersToDeliver' | 'ordersToInvoice' | 'overdueReceivables', string[]>;
  applied: AppliedFilter[];
}
export interface CustomerKpis {
  from: string; to: string; revenue: number; grossProfit?: number; invoices: number; averageOrderValue: number | null; activeCustomers: number;
  newCustomers: number; lifetimeValue: number | null; lostCustomers: number; churnPercent: number | null; badDebt: number;
  compared: { from: string; to: string }; ignores: Record<'newCustomers' | 'badDebt', string[]>; applied: AppliedFilter[];
}
type Cut = { kind: 'top'; shown: number; of: number } | null;
export interface AnalysisTotals { quantity: number; revenue: number; cost?: number; margin?: number; marginPercent?: number | null; documents: number }
export interface AnalysisRow extends AnalysisTotals { key: string | null; label: string; share: number | null; _drill?: ReportRow['_drill'] }
export interface Analysis { groupBy: string; from: string; to: string; rows: AnalysisRow[]; totals: AnalysisTotals; cut: Cut; applied: AppliedFilter[] }
export interface ProfitFigures {
  revenue: number; cost: number; grossMargin: number; freight: number | null; rebates: number | null; commissions: number; netContribution: number; netPercent: number | null;
}
export interface ProfitRow extends ProfitFigures { partnerId: string | null; name: string; _drill?: ReportRow['_drill'] }
export interface Profitability {
  from: string; to: string; rows: ProfitRow[]; totals: ProfitFigures; cut: Cut; applied: AppliedFilter[];
  /** Costs the chosen filters cannot split: missing from every row, not zero. */
  leftOut: Array<'rebates' | 'freight'>;
}
export interface ForecastMonth { month: string; runRate: number; invoiced: number; openOrders: number; weightedQuotations: number; agreements: number; expected: number }
export interface Forecast { horizon: string; conversionRate: number; months: ForecastMonth[]; applied: AppliedFilter[] }
export interface Advice {
  kind: string; severity: 'info' | 'warning' | 'critical'; title: string; detail: string; entityType: string; entityId: string; partnerId: string | null;
}

/** The figures of one tab. The last ones stay while a changed filter loads (`isPlaceholderData`); a refusal is the page's to explain. */
function useAnalytics<T>(path: string, params: ReportParams) {
  return useQuery({
    queryKey: ['sales', 'analytics', path, params],
    placeholderData: keepPreviousData,
    retry: unlessRefused,
    queryFn: async ({ signal }) => (await api.get<T>(`/sales/analytics/${path}`, { params, signal, timeout: REPORT_TIMEOUT, silentForbidden: true } as object)).data,
  });
}

export const useSalesFigures = (params: ReportParams) => useAnalytics<SalesFigures>('dashboard', params);
export const useCustomerKpis = (params: ReportParams) => useAnalytics<CustomerKpis>('kpis', params);
export const useAnalysis = (params: ReportParams) => useAnalytics<Analysis>('analysis', params);
export const useProfitability = (params: ReportParams) => useAnalytics<Profitability>('profitability', params);
export const useForecast = (params: ReportParams) => useAnalytics<Forecast>('forecast', params);

export function useAdvice() {
  return useQuery({
    queryKey: ['sales', 'advisor'],
    retry: unlessRefused,
    queryFn: async ({ signal }) => (await api.get<Advice[]>('/sales/advisor', { signal, timeout: REPORT_TIMEOUT, silentForbidden: true } as object)).data,
  });
}
