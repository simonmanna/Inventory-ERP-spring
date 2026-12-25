import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';

/**
 * Decision Center (ADR-S107, docs/spec/decision-center.md). Every figure comes ready from the server and carries its
 * kind: actual figures come from the books; forecasts and simulations (later phases) are never mixed with them.
 * Decimals arrive as strings, as everywhere in the API.
 */

export type Decimal = string;

export interface Finding {
  code: string;
  severity: 'info' | 'warning' | 'critical';
  message: string;
  count: number;
  detail: string[];
}

export interface DataQuality {
  grade: 'A' | 'B' | 'C' | 'D';
  historyMonths: number;
  findings: Finding[];
}

export interface Kpi {
  key: string;
  label: string;
  unit: 'money' | 'percent' | 'months';
  value: Decimal | null;
  previous: Decimal | null;
  changePct: Decimal | null;
  lastYear: Decimal | null;
  changeVsLastYearPct: Decimal | null;
}

export interface TrendPoint {
  month: string;
  partial: boolean;
  netRevenue: Decimal;
  grossProfit: Decimal;
  netProfit: Decimal;
}

export interface BranchRow {
  branchId: string | null;
  name: string;
  netRevenue: Decimal;
  netProfit: Decimal;
  netMarginPct: Decimal | null;
}

export interface BudgetBlock {
  budgetId: string;
  budgetName: string;
  month: string;
  actualNetRevenue: Decimal;
  budgetNetRevenue: Decimal;
  actualExpenses: Decimal;
  budgetExpenses: Decimal;
  actualNetProfit: Decimal;
  budgetNetProfit: Decimal;
}

export interface Mover {
  accountId: string;
  code: string;
  name: string;
  section: string;
  previous: Decimal;
  current: Decimal;
  change: Decimal;
}

export interface Overview {
  kind: 'actual';
  asOf: string;
  currency: string | null;
  lastCompleteMonth: string | null;
  priorMonth: string | null;
  financeVisible: boolean;
  kpis: Kpi[];
  balances: Kpi[];
  trend: TrendPoint[];
  branches: BranchRow[];
  budget: BudgetBlock | null;
  movers: Mover[];
  dataQuality: DataQuality;
}

export interface Settings {
  minimumCash: Decimal;
  discountRate: Decimal;
  historyMonths: number;
  staleDays: number;
  retentionDays: number;
}

export interface BaselineSummary {
  id: string;
  asOf: string;
  fromMonth: string;
  toMonth: string;
  schemaVersion: number;
  engineVersion: string;
  branchIds: string[];
  stateHash: string;
  sizeBytes: number;
  qualityGrade: DataQuality['grade'];
  purpose: string;
  pinned: boolean;
  note: string | null;
  createdAt: string;
  createdBy: string | null;
}

export interface Verification {
  id: string;
  intact: boolean;
  storedHash: string;
  recomputedHash: string;
  ledgerUnchanged: boolean;
  rebuiltHash: string | null;
  changedMonths: string[];
}

export interface CostClassRow {
  accountId: string;
  code: string;
  name: string;
  section: string;
  behaviour: 'variable_unit' | 'variable_revenue' | 'fixed' | 'step_fixed';
  directness: 'direct' | 'indirect';
  stepCapacity: Decimal | null;
  overridden: boolean;
  defaultBehaviour: string;
  defaultDirectness: string;
}

export const useDecisionOverview = (enabled = true) =>
  useQuery({
    queryKey: ['decision-overview'],
    queryFn: async () => (await api.get<Overview>('/decision/overview')).data,
    enabled,
    staleTime: 60_000,
  });

export const useDecisionSettings = (enabled = true) =>
  useQuery({
    queryKey: ['decision-settings'],
    queryFn: async () => (await api.get<Settings>('/decision/settings')).data,
    enabled,
  });

export const useUpdateDecisionSettings = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: Partial<Record<keyof Settings, string | number>>) =>
      (await api.put<Settings>('/decision/settings', body)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['decision-settings'] });
      qc.invalidateQueries({ queryKey: ['decision-overview'] });
    },
  });
};

export const useBaselines = (enabled = true) =>
  useQuery({
    queryKey: ['decision-baselines'],
    queryFn: async () => (await api.get<BaselineSummary[]>('/decision/baselines')).data,
    enabled,
  });

export const useCreateBaseline = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { note?: string }) => (await api.post<BaselineSummary>('/decision/baselines', body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['decision-baselines'] }),
  });
};

export const useVerifyBaseline = () =>
  useMutation({
    mutationFn: async (id: string) => (await api.post<Verification>(`/decision/baselines/${id}/verify`)).data,
  });

export const useCostClasses = (enabled = true) =>
  useQuery({
    queryKey: ['decision-cost-classes'],
    queryFn: async () => (await api.get<CostClassRow[]>('/decision/cost-classes')).data,
    enabled,
  });

export const useSetCostClass = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ accountId, ...body }: { accountId: string; behaviour?: string | null; directness?: string; stepCapacity?: number | null; note?: string }) =>
      (await api.put<CostClassRow>(`/decision/cost-classes/${accountId}`, body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['decision-cost-classes'] }),
  });
};
