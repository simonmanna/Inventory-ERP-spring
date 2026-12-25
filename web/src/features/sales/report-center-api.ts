import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';

/** Sales report center (ADR-S057) wire types. */
export type ColumnType = 'text' | 'date' | 'month' | 'money' | 'number' | 'qty' | 'percent' | 'days' | 'status' | 'count' | 'auto';
export interface ReportColumn { key: string; label: string; type: ColumnType }
export interface ReportKpi { key: string; label: string; value: number | string | null; type: ColumnType; hint: string | null }
export interface ReportSeries { key: string; label: string; kind: 'bar' | 'line' | 'area' }
export interface ReportChartSpec { kind: 'bar' | 'hbar' | 'line' | 'area' | 'pie' | 'combo' | 'none'; x: string | null; series: ReportSeries[]; stacked: boolean }
export type ReportRow = Record<string, unknown> & { _route?: string; _drill?: { report: string; params: Record<string, string> } };
/** One value a filter was applied with, named by the server. `fixed`: the caller's own branches, which cannot be lifted. */
export interface AppliedFilter { filter: string; param: string; label: string; values: Lookup[]; fixed: boolean }
export interface ReportResult {
  key: string; category: string; title: string; description: string; from: string; to: string;
  columns: ReportColumn[]; rows: ReportRow[]; totals: Record<string, unknown>; kpis: ReportKpi[];
  chart: ReportChartSpec; chartData: ReportRow[] | null; notes: string[]; filters: string[]; generatedAt: string;
  asOf: string | null;
  /** Set when more rows match than the table holds: the totals still cover all of them. */
  cut: { kind: 'top' | 'latest' | 'first'; shown: number; of: number } | null;
  chartCut: { shown: number; of: number } | null;
  /** The period the figures are compared with. */
  compared: { from: string; to: string } | null;
  applied: AppliedFilter[];
}
/** How one filter control behaves in a report: its name there, the value used while nothing is chosen, its choices. */
export interface ReportParam { label: string | null; default: string | number | null; options: Lookup[]; max: number | null }
export interface ReportDef {
  key: string; category: string; title: string; description: string; permission: string; filters: string[];
  params: Record<string, ReportParam>;
}
export interface ReportCategory { key: string; title: string; description: string; reports: ReportDef[] }
export interface ReportCatalog { categories: ReportCategory[]; count: number; overview: ReportDef }
export interface Lookup { id: string; name: string }
export interface ReportLookups {
  branches: Lookup[]; salespeople: Lookup[]; teams: Lookup[]; customers: Lookup[]; products: Lookup[];
  categories: Lookup[]; customerCategories: Lookup[]; channels: Lookup[]; paymentModes: Lookup[]; itemTypes: Lookup[];
  /** Lists that hold only the first entries; the rest are found by typing. */
  more: string[];
}
export interface DashboardKpi {
  key: string; label: string; value: number | null; type: ColumnType; sub: number | string | null; report: string;
  /** What is open today, whatever the period. */
  now?: boolean;
  /** Chosen filters that mean nothing for this figure (an order has no payment mode). */
  ignores?: string[];
}
export type DashboardTop = ReportRow & { id: string | null; label: string; revenue: number; margin?: number; quantity: number };
export interface TrendPoint { label: string; revenue: number; margin?: number; discount: number }
export interface ReportDashboard {
  from: string; to: string; previousFrom: string; previousTo: string; kpis: DashboardKpi[]; applied: AppliedFilter[];
  /** The twelve months up to the end of the period. */
  trend: TrendPoint[];
  /** The period itself. */
  periodTrend: { bucket: string; points: TrendPoint[] };
  topCustomers: DashboardTop[]; topProducts: DashboardTop[]; topSalespeople: DashboardTop[];
  byBranch: DashboardTop[]; byCategory: DashboardTop[]; byChannel: DashboardTop[];
  generatedAt: string;
}

export type ReportParams = Record<string, string>;

const BASE = '/sales/report-center';
const FIVE_MINUTES = 5 * 60_000;
/**
 * Answers are kept on the device for a day (lib/offline) and shown before the new ones arrive. A page must not read one that an
 * earlier version stored with fewer fields, so a change of their shape needs another name here; until then they were `report-center`.
 */
const KEY = ['sales', 'reports-2'];

/**
 * How long a report may take to answer. After the 30 seconds of other requests the app takes the server for unreachable and
 * goes offline, the POS with it; the server gives up on a report by itself and says so.
 */
export const REPORT_TIMEOUT = 120_000;

/** One more try for a lost connection or a server fault; what the server refused it refuses again. */
export function unlessRefused(failures: number, error: Error): boolean {
  const status = (error as { response?: { status?: number } })?.response?.status;
  return failures < 1 && !(status && status >= 400 && status < 500);
}

export function useReportCatalog(enabled = true) {
  return useQuery({ queryKey: [...KEY, 'catalog'], enabled, staleTime: FIVE_MINUTES, queryFn: async () => (await api.get<ReportCatalog>(`${BASE}/catalog`)).data });
}

export function useReportLookups() {
  return useQuery({ queryKey: [...KEY, 'lookups'], staleTime: FIVE_MINUTES, queryFn: async () => (await api.get<ReportLookups>(`${BASE}/lookups`)).data });
}

/** Customers or products by name or code, for lists too long to load whole. */
export function useLookupSearch(kind: 'customers' | 'products' | undefined, search: string) {
  return useQuery({
    queryKey: [...KEY, 'lookups', kind, search],
    enabled: !!kind && search.trim().length > 0,
    staleTime: FIVE_MINUTES,
    placeholderData: keepPreviousData,
    queryFn: async ({ signal }) => (await api.get<{ items: Lookup[]; more: boolean }>(`${BASE}/lookups`, { params: { kind, search: search.trim() }, signal })).data,
  });
}

/**
 * A report with its filters. While a changed filter loads, the last result stays on screen (`isPlaceholderData`) so the page
 * does not jump; the page must say so, or the old figures read as the answer. A request the next change overtakes is dropped.
 */
export function useReportRun(key: string | undefined, params: ReportParams, enabled = true) {
  return useQuery<ReportResult>({
    queryKey: [...KEY, 'run', key, params],
    enabled: !!key && enabled,
    placeholderData: (prev) => (prev?.key === key ? prev : undefined),
    retry: unlessRefused,
    queryFn: async ({ signal }) => (await api.get<ReportResult>(`${BASE}/run/${key}`, { params, signal, timeout: REPORT_TIMEOUT })).data,
  });
}

export function useReportDashboard(params: ReportParams) {
  return useQuery({
    queryKey: [...KEY, 'dashboard', params],
    placeholderData: keepPreviousData,
    retry: unlessRefused,
    queryFn: async ({ signal }) => (await api.get<ReportDashboard>(`${BASE}/dashboard`, { params, signal, timeout: REPORT_TIMEOUT })).data,
  });
}

/** Downloads the server-rendered Excel / CSV export. */
export async function downloadReport(key: string, params: ReportParams, format: 'xlsx' | 'csv') {
  const res = await api.get<Blob>(`${BASE}/export/${key}`, { params: { ...params, format }, responseType: 'blob', timeout: REPORT_TIMEOUT });
  const disposition = String(res.headers['content-disposition'] ?? '');
  const name = /filename="([^"]+)"/.exec(disposition)?.[1] ?? `${key}.${format}`;
  const url = URL.createObjectURL(res.data);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
