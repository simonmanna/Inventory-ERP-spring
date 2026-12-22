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

// ---- DC-1 scenarios (business and pricing) --------------------------------------------------------------------

export type DriverType =
  | 'volume_pct' | 'price_pct' | 'deductions_pts' | 'unit_cost_pct' | 'fixed_cost_pct'
  | 'account_pct' | 'account_amount' | 'new_fixed_cost' | 'new_income';

export interface Driver {
  type: DriverType;
  value: number | string;
  startMonth?: number | null;
  rampMonths?: number | null;
  accountId?: string | null;
  label?: string | null;
  elasticity?: number | string | null;
}

export interface BusinessAssumptions {
  horizonMonths?: number | null;
  profile?: 'average' | 'last_year' | null;
  baseMonths?: number | null;
  drivers?: Driver[] | null;
}

export interface PricingItem {
  productId: string;
  newPrice?: number | string | null;
  pricePct?: number | string | null;
  discountPct?: number | string | null;
  returnRatePct?: number | string | null;
  feePct?: number | string | null;
  unitCostPct?: number | string | null;
  elasticity?: number | string | null;
  elasticitySource?: 'entered' | 'estimated' | null;
  competitorPrice?: number | string | null;
  targetMarginPct?: number | string | null;
}

export interface CrossEffect { fromProductId: string; toProductId: string; elasticity: number | string }

export interface PricingAssumptions {
  lookbackMonths?: number | null;
  returnsRestocked?: boolean | null;
  feePct?: number | string | null;
  targetMarginPct?: number | string | null;
  items: PricingItem[];
  crossEffects?: CrossEffect[] | null;
}

export interface Pnl {
  revenue: Decimal; contraRevenue: Decimal; netRevenue: Decimal; otherIncome: Decimal; cogs: Decimal;
  grossProfit: Decimal; operatingExpense: Decimal; otherExpense: Decimal; netProfit: Decimal;
}

export interface BusinessResult {
  kind: 'simulated';
  engine: 'scenario';
  engineVersion: string;
  currency: string | null;
  firstMonth: string;
  horizonMonths: number;
  profile: string;
  baseMonths: string[];
  months: Array<{ month: string; baseline: Pnl; scenario: Pnl }>;
  totals: { baseline: Pnl; scenario: Pnl; change: Pnl; netProfitChangePct: Decimal | null };
  behaviours: Array<{ behaviour: string; baseline: Decimal; scenario: Decimal; change: Decimal }>;
  accounts: Array<{ accountId: string; code: string; name: string; section: string; behaviour: string; baseline: Decimal; scenario: Decimal; change: Decimal }>;
  extraLines: Array<{ type: string; label: string; section: string; total: Decimal }>;
  breakEven: { baselineNetRevenue: Decimal | null; scenarioNetRevenue: Decimal | null; baselineMarginOfSafetyPct: Decimal | null; scenarioMarginOfSafetyPct: Decimal | null };
  warnings: string[];
}

export interface Economics {
  listPrice: Decimal; discountPct: Decimal; pricePaid: Decimal; priceWithTax: Decimal; returnRatePct: Decimal;
  feePct: Decimal; unitCost: Decimal; unitsSold: Decimal; unitsKept: Decimal; netSales: Decimal; fees: Decimal;
  cost: Decimal; contribution: Decimal; marginPct: Decimal | null; tax: Decimal; contributionPerUnit: Decimal | null;
}

export interface PricingItemResult {
  productId: string; code: string; name: string; current: Economics; scenario: Economics;
  contributionChange: Decimal; elasticity: Decimal | null; elasticitySource: string | null; volumeFactor: Decimal;
  competitorPrice: Decimal | null; vsCompetitorPct: Decimal | null;
  thresholds: {
    minimumPrice: Decimal | null; targetMarginPct: Decimal | null; priceForTarget: Decimal | null;
    maxDiscountPctForTarget: Decimal | null; bestDiscountPct: Decimal | null; bestDiscountContribution: Decimal | null;
    bestDiscountUnits: Decimal | null;
  };
  flags: string[];
}

export interface PricingResult {
  kind: 'simulated';
  engine: 'pricing';
  engineVersion: string;
  currency: string | null;
  from: string;
  to: string;
  months: number;
  returnsRestocked: boolean;
  items: PricingItemResult[];
  totals: {
    currentNetSales: Decimal; scenarioNetSales: Decimal; currentContribution: Decimal; scenarioContribution: Decimal;
    contributionChange: Decimal; currentMarginPct: Decimal | null; scenarioMarginPct: Decimal | null;
    currentTax: Decimal; scenarioTax: Decimal; currentUnits: Decimal; scenarioUnits: Decimal;
  };
  warnings: string[];
}

export type ScenarioKind = 'business' | 'pricing';
export type ScenarioStatus = 'draft' | 'final' | 'archived';

export interface ScenarioSummary {
  id: string; name: string; description: string | null; kind: ScenarioKind; status: ScenarioStatus;
  baselineId: string; baselineAsOf: string; currentVersion: number; createdAt: string; createdBy: string | null;
  updatedAt: string; finalizedAt: string | null; lastRunId: string | null; lastRunAt: string | null; lastRunHash: string | null;
}

export interface ScenarioRun {
  id: string | null; scenarioId: string; version: number; baselineId: string; engine: string; engineVersion: string;
  assumptionsHash: string; inputsHash: string | null; resultHash: string; durationMs: number; createdAt: string | null;
  createdBy: string | null; result: BusinessResult | PricingResult;
}

export interface ScenarioDetail {
  scenario: ScenarioSummary;
  assumptions: { business: BusinessAssumptions | null; pricing: PricingAssumptions | null };
  versions: Array<{ version: number; assumptionsHash: string; note: string | null; createdAt: string; createdBy: string | null }>;
  lastRun: ScenarioRun | null;
}

export interface RunVerification {
  runId: string; resultIntact: boolean; baselineIntact: boolean; reproduced: boolean; storedHash: string; recomputedHash: string | null;
}

export interface Comparison {
  sameBaseline: boolean;
  scenarios: Array<{ scenarioId: string; name: string; kind: ScenarioKind; baselineId: string; runId: string; version: number; totals: BusinessResult['totals'] | PricingResult['totals'] }>;
}

export interface ProductFacts {
  productId: string; code: string; name: string; categoryId: string | null; soldQty: Decimal; revenue: Decimal;
  discount: Decimal; tax: Decimal; cost: Decimal; returnQty: Decimal; returns: Decimal; listPrice: Decimal | null;
  costPrice: Decimal | null; actualCost: boolean;
}

export interface ElasticityView {
  productId: string; from: string; to: string;
  estimate: { elasticity: Decimal | null; observations: number; priceCv: Decimal | null; r2: Decimal | null; accepted: boolean; reason: string | null; minObservations: number; minPriceCv: Decimal; minR2: Decimal };
  history: Array<{ month: string; qty: Decimal; price: Decimal | null }>;
}

const invalidateScenarios = (qc: ReturnType<typeof useQueryClient>, id?: string) => {
  qc.invalidateQueries({ queryKey: ['decision-scenarios'] });
  if (id) qc.invalidateQueries({ queryKey: ['decision-scenario', id] });
};

export const useScenarios = (filters: { status?: string; kind?: string } = {}) =>
  useQuery({
    queryKey: ['decision-scenarios', filters],
    queryFn: async () => (await api.get<ScenarioSummary[]>('/decision/scenarios', { params: filters })).data,
  });

export const useScenarioTemplates = () =>
  useQuery({
    queryKey: ['decision-scenario-templates'],
    queryFn: async () => (await api.get<Record<string, BusinessAssumptions>>('/decision/scenarios/templates')).data,
    staleTime: Infinity,
  });

export const useScenario = (id: string | undefined) =>
  useQuery({
    queryKey: ['decision-scenario', id],
    queryFn: async () => (await api.get<ScenarioDetail>(`/decision/scenarios/${id}`)).data,
    enabled: !!id,
  });

export const useCreateScenario = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { name: string; description?: string; kind: ScenarioKind; baselineId?: string; business?: BusinessAssumptions; pricing?: PricingAssumptions; note?: string }) =>
      (await api.post<ScenarioDetail>('/decision/scenarios', body)).data,
    onSuccess: () => invalidateScenarios(qc),
  });
};

export const useUpdateScenario = (id: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { name?: string; description?: string; business?: BusinessAssumptions; pricing?: PricingAssumptions; note?: string }) =>
      (await api.put<ScenarioDetail>(`/decision/scenarios/${id}`, body)).data,
    onSuccess: (data) => { qc.setQueryData(['decision-scenario', id], data); invalidateScenarios(qc); },
  });
};

export const useScenarioAction = (id: string, action: 'run' | 'finalize' | 'archive') => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async () => (await api.post(`/decision/scenarios/${id}/${action}`)).data,
    onSuccess: () => invalidateScenarios(qc, id),
  });
};

export const useCopyScenario = (id: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (name?: string) => (await api.post<ScenarioDetail>(`/decision/scenarios/${id}/copy`, { name })).data,
    onSuccess: () => invalidateScenarios(qc),
  });
};

export const usePreviewScenario = (id: string) =>
  useMutation({
    mutationFn: async (body: { business?: BusinessAssumptions; pricing?: PricingAssumptions }) =>
      (await api.post<BusinessResult | PricingResult>(`/decision/scenarios/${id}/preview`, body)).data,
  });

export const useCompareScenarios = (ids: string[]) =>
  useQuery({
    queryKey: ['decision-compare', ids],
    queryFn: async () => (await api.post<Comparison>('/decision/scenarios/compare', { scenarioIds: ids })).data,
    enabled: ids.length >= 2,
  });

export const useVerifyRun = () =>
  useMutation({
    mutationFn: async (runId: string) => (await api.post<RunVerification>(`/decision/runs/${runId}/verify`)).data,
  });

export const usePricingProducts = (baselineId: string | undefined, search: string, lookbackMonths = 12) =>
  useQuery({
    queryKey: ['decision-pricing-products', baselineId, search, lookbackMonths],
    queryFn: async () => (await api.get<ProductFacts[]>('/decision/pricing/products', { params: { baselineId, search: search || undefined, lookbackMonths, limit: 30 } })).data,
    enabled: !!baselineId,
  });

export const fetchElasticity = async (baselineId: string, productId: string) =>
  (await api.get<ElasticityView>(`/decision/pricing/products/${productId}/elasticity`, { params: { baselineId } })).data;

/** The income-statement accounts of a baseline, for account drivers. */
export const useBaselineAccounts = (baselineId: string | undefined, enabled = true) =>
  useQuery({
    queryKey: ['decision-baseline-accounts', baselineId],
    queryFn: async () => {
      const d = (await api.get<{ state: { accounts: Array<{ id: string; code: string; name: string; section: string; behaviour: string }> } }>(`/decision/baselines/${baselineId}`)).data;
      return d.state.accounts.map(({ id, code, name, section, behaviour }) => ({ id, code, name, section, behaviour }));
    },
    enabled: !!baselineId && enabled,
    staleTime: Infinity,
  });
