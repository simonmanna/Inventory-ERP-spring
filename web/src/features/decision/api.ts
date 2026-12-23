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

export type ScenarioKind = 'business' | 'pricing' | 'cashflow' | 'working_capital' | 'expansion';
export type ScenarioStatus = 'draft' | 'final' | 'archived';

export interface ScenarioSummary {
  id: string; name: string; description: string | null; kind: ScenarioKind; status: ScenarioStatus;
  baselineId: string; baselineAsOf: string; currentVersion: number; createdAt: string; createdBy: string | null;
  updatedAt: string; finalizedAt: string | null; lastRunId: string | null; lastRunAt: string | null; lastRunHash: string | null;
}

export interface ScenarioRun {
  id: string | null; scenarioId: string; version: number; baselineId: string; engine: string; engineVersion: string;
  assumptionsHash: string; inputsHash: string | null; resultHash: string; durationMs: number; createdAt: string | null;
  createdBy: string | null; result: AnyResult;
}

export type AnyResult = BusinessResult | PricingResult | CashFlowResult | WorkingCapitalResult | ExpansionResult;

export interface AssumptionBody {
  business?: BusinessAssumptions; pricing?: PricingAssumptions; cashflow?: CashFlowAssumptions;
  workingCapital?: WorkingCapitalAssumptions; expansion?: ExpansionAssumptions;
}

export interface ScenarioDetail {
  scenario: ScenarioSummary;
  assumptions: { business: BusinessAssumptions | null; pricing: PricingAssumptions | null; cashflow: CashFlowAssumptions | null; workingCapital: WorkingCapitalAssumptions | null; expansion: ExpansionAssumptions | null };
  versions: Array<{ version: number; assumptionsHash: string; note: string | null; createdAt: string; createdBy: string | null }>;
  lastRun: ScenarioRun | null;
}

export interface RunVerification {
  runId: string; resultIntact: boolean; baselineIntact: boolean; reproduced: boolean; storedHash: string; recomputedHash: string | null;
}

export interface Comparison {
  sameBaseline: boolean;
  scenarios: Array<{ scenarioId: string; name: string; kind: ScenarioKind; baselineId: string; runId: string; version: number; totals: BusinessResult['totals'] | PricingResult['totals'] | CashFlowResult['summary'] | ExpansionResult['metrics'] | { released: Decimal; annualCarryingValue: Decimal; dso: Decimal | null; dio: Decimal | null; dpo: Decimal | null; ccc: Decimal | null } }>;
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
    mutationFn: async (body: AssumptionBody & { name: string; description?: string; kind: ScenarioKind; baselineId?: string; note?: string }) =>
      (await api.post<ScenarioDetail>('/decision/scenarios', body)).data,
    onSuccess: () => invalidateScenarios(qc),
  });
};

export const useUpdateScenario = (id: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: AssumptionBody & { name?: string; description?: string; note?: string }) =>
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
    mutationFn: async (body: AssumptionBody) =>
      (await api.post<AnyResult>(`/decision/scenarios/${id}/preview`, body)).data,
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

// ---- DC-2 planning: cash flow, working capital, expansion, budget adoption ------------------------------------

export type PlanningKind = 'cashflow' | 'working_capital' | 'expansion';

export interface CashItem { type: 'loan_in' | 'loan_repayment' | 'capex' | 'tax' | 'owner' | 'asset_sale' | 'other'; label: string; amount: number | string; month: number; endMonth?: number | null }

export interface CashFlowAssumptions {
  horizonMonths?: number | null;
  business?: BusinessAssumptions | null;
  collectionDays?: number | string | null;
  paymentDays?: number | string | null;
  delay?: { sharePct: number | string; days: number } | null;
  overdueCollectionPct?: number | string | null;
  over90CollectionPct?: number | string | null;
  minimumCash?: number | string | null;
  items?: CashItem[] | null;
}

export interface WorkingCapitalAssumptions {
  lookbackMonths?: number | null;
  targetDso?: number | string | null;
  targetDio?: number | string | null;
  targetDpo?: number | string | null;
  rampMonths?: number | null;
  horizonMonths?: number | null;
}

export type ProjectType = 'branch' | 'warehouse' | 'hire' | 'equipment' | 'product' | 'market' | 'other';

export interface ExpansionAssumptions {
  type: ProjectType;
  label: string;
  investment: number | string;
  investmentMonth?: number | null;
  horizonMonths?: number | null;
  monthlyRevenue: number | string;
  grossMarginPct: number | string;
  monthlyFixedCost?: number | string | null;
  startMonth?: number | null;
  rampMonths?: number | null;
  rampStartPct?: number | string | null;
  growthPct?: number | string | null;
  workingCapitalPct?: number | string | null;
  residualValue?: number | string | null;
  discountRatePct?: number | string | null;
}

export interface Ratios {
  from: string; to: string; days: number; netRevenue: Decimal; costOfSales: Decimal; receivable: Decimal;
  inventory: Decimal; payable: Decimal; tiedUp: Decimal; dso: Decimal | null; dio: Decimal | null; dpo: Decimal | null; ccc: Decimal | null;
}

export interface Aging { notDue: Decimal; days1to30: Decimal; days31to60: Decimal; days61to90: Decimal; over90: Decimal }

export interface CashFlowResult {
  kind: 'simulated'; engine: 'cashflow'; engineVersion: string; currency: string | null; firstMonth: string; horizonMonths: number;
  minimumCash: Decimal; collectionDays: Decimal; paymentDays: Decimal; baseMonths: string[];
  months: Array<{ month: string; opening: Decimal; collectionsOpen: Decimal; collectionsNew: Decimal; otherIncome: Decimal; paymentsOpen: Decimal; purchases: Decimal; operating: Decimal; items: Decimal; net: Decimal; closing: Decimal; belowMinimum: boolean }>;
  summary: { openingCash: Decimal; closingCash: Decimal; minimumBalance: Decimal; minimumMonth: string; deficitMonths: number; firstDeficitMonth: string | null; recoveryMonth: string | null; collectionsAfterHorizon: Decimal; paymentsAfterHorizon: Decimal; doubtfulReceivables: Decimal; nonCashCosts: Decimal; nonCashIncome?: Decimal };
  warnings: string[];
}

export interface WorkingCapitalResult {
  kind: 'simulated'; engine: 'working-capital'; engineVersion: string; currency: string | null; ratios: Ratios;
  receivablesAging: Aging; payablesAging: Aging;
  levers: Array<{ lever: 'receivables' | 'inventory' | 'payables'; currentDays: Decimal | null; targetDays: Decimal | null; currentBalance: Decimal; targetBalance: Decimal; released: Decimal }>;
  released: Decimal; annualCarryingValue: Decimal; discountRate: Decimal;
  months: Array<{ month: string; receivable: Decimal; inventory: Decimal; payable: Decimal; total: Decimal; cumulative: Decimal }>;
  warnings: string[];
}

export interface ExpansionResult {
  kind: 'simulated'; engine: 'expansion'; engineVersion: string; currency: string | null; type: ProjectType; label: string; firstMonth: string; horizonMonths: number;
  months: Array<{ index: number; month: string; revenue: Decimal; contribution: Decimal; fixedCost: Decimal; profit: Decimal; workingCapital: Decimal; investment: Decimal; cash: Decimal; cumulative: Decimal }>;
  metrics: { investment: Decimal; totalRevenue: Decimal; totalProfit: Decimal; netCash: Decimal; maxCashNeed: Decimal; breakEvenMonth: number | null; paybackMonth: number | null; roiPct: Decimal | null; npv: Decimal; irrPct: Decimal | null; discountRatePct: Decimal; fullMonthProfit: Decimal };
  warnings: string[];
}

export interface Position {
  baselineId: string; asOf: string; currency: string | null; cash: Decimal; ratios: Ratios; receivablesAging: Aging; receivablesOpen: Decimal;
  payablesAging: Aging; payablesOpen: Decimal; minimumCash: Decimal; discountRate: Decimal;
}

export interface BudgetAdoption {
  budgetId: string; name: string; status: string; from: string; to: string; lines: number;
  skipped: Array<{ accountId: string; code: string; name: string; reason: string }>; notBudgeted: string[];
}

/** The request field that carries a kind's assumptions. */
export const assumptionField = (kind: string): 'business' | 'pricing' | 'cashflow' | 'workingCapital' | 'expansion' =>
  kind === 'working_capital' ? 'workingCapital' : (kind as 'business' | 'pricing' | 'cashflow' | 'expansion');

export const usePosition = (baselineId: string | undefined, lookbackMonths = 12) =>
  useQuery({
    queryKey: ['decision-position', baselineId, lookbackMonths],
    queryFn: async () => (await api.get<Position>('/decision/planning/position', { params: { baselineId, lookbackMonths } })).data,
    enabled: !!baselineId,
  });

export const useAdoptBudget = (id: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (name?: string) => (await api.post<BudgetAdoption>(`/decision/scenarios/${id}/adopt-budget`, { name })).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['budgets'] }); },
  });
};

// ------------------------------------------------------------------------------------------- DC-3 forecasts

export type Reliability = 'ok' | 'low' | 'withheld';

export interface DcJob {
  id: string;
  kind: 'forecast' | 'scores' | 'montecarlo';
  status: 'queued' | 'running' | 'done' | 'failed';
  params: Record<string, unknown>;
  attempts: number;
  result: Record<string, unknown> | null;
  error: string | null;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
}

export interface ForecastPoint { month: string; ahead: number; point: Decimal; lo80: Decimal; hi80: Decimal; lo95: Decimal; hi95: Decimal }

export interface ForecastAccuracy {
  method: string;
  horizon: number;
  n: number;
  mae: Decimal | null;
  wape: Decimal | null;
  mase: Decimal | null;
  coverage80: Decimal | null;
  coverage95: Decimal | null;
  chosen: boolean;
}

export interface ForecastSummary {
  runId: string;
  seriesKey: string;
  label: string;
  reliability: Reliability;
  reasons: string[];
  method: string | null;
  benchmark: string | null;
  asOf: string;
  firstMonth: string;
  horizonMonths: number;
  historyMonths: string[];
  history: Decimal[];
  points: ForecastPoint[];
  accuracy: ForecastAccuracy[];
  createdAt: string;
}

export interface ForecastOverview { lastJob: DcJob | null; series: ForecastSummary[] }

export interface ForecastDetail {
  summary: ForecastSummary;
  result: {
    tried: Array<{ method: string; score: Decimal | null; parameters: Record<string, Decimal> }>;
    accuracy: ForecastAccuracy[];
    backtestOrigins: number;
    parameters: Record<string, Decimal>;
  };
  actuals: Array<{ month: string; ahead: number; point: Decimal; lo80: Decimal; hi80: Decimal; actual: Decimal; actualRecordedAt: string }>;
  engineVersion: string;
  inputsHash: string;
  resultHash: string;
}

export interface ForecastVerification { id: string; intact: boolean; inputsIntact: boolean; storedHash: string; recomputedHash: string; engineVersion: string; currentEngineVersion: string }

export interface TrackedMonth { month: string; runId: string; ahead: number; point: Decimal; lo80: Decimal; hi80: Decimal; lo95: Decimal; hi95: Decimal; actual: Decimal; inside80: boolean; inside95: boolean }

export interface ForecastMonitor { seriesKey: string; label: string; months: TrackedMonth[]; mae: Decimal | null; wape: Decimal | null; coverage80: Decimal | null; drift: boolean }

const jobBusy = (j: DcJob | null | undefined) => j?.status === 'queued' || j?.status === 'running';

export const useForecasts = () =>
  useQuery({
    queryKey: ['decision-forecasts'],
    queryFn: async () => (await api.get<ForecastOverview>('/decision/forecasts')).data,
    refetchInterval: (q) => (jobBusy(q.state.data?.lastJob) ? 5000 : false),
  });

export const useRunForecasts = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (horizonMonths: number) => (await api.post<DcJob>('/decision/forecasts/runs', { horizonMonths })).data,
    onSettled: () => qc.invalidateQueries({ queryKey: ['decision-forecasts'] }),
  });
};

export const useForecastRun = (id: string | undefined) =>
  useQuery({
    queryKey: ['decision-forecast-run', id],
    queryFn: async () => (await api.get<ForecastDetail>(`/decision/forecasts/runs/${id}`)).data,
    enabled: !!id,
  });

export const useVerifyForecast = () =>
  useMutation({
    mutationFn: async (id: string) => (await api.post<ForecastVerification>(`/decision/forecasts/runs/${id}/verify`)).data,
  });

export const useForecastMonitoring = () =>
  useQuery({
    queryKey: ['decision-forecast-monitoring'],
    queryFn: async () => (await api.get<ForecastMonitor[]>('/decision/forecasts/monitoring')).data,
  });

// ── DC-4 demand and customer intelligence ─────────────────────────────────────────────────────────────────────

export type DemandStatus = 'stockout_risk' | 'reorder' | 'dead' | 'overstock' | 'slow' | 'ok';

export interface DemandRow {
  productId: string; productName: string; onHand: Decimal; reserved: Decimal; stockValue: Decimal | null;
  unitsWindow: Decimal; dailyVelocity: Decimal; coverDays: Decimal | null; stockOutDate: string | null;
  leadTimeDays: number; reorderPoint: Decimal; suggestedQty: Decimal; hasRule: boolean; lastSaleMonth: string | null;
  abcClass: 'A' | 'B' | 'C' | null; status: DemandStatus; evidence: Record<string, unknown>;
}

export interface DemandView { lastJob: DcJob | null; asOf: string | null; counts: Partial<Record<DemandStatus, number>>; items: DemandRow[] }

export type RiskBand = 'low' | 'medium' | 'high' | 'very_high' | 'insufficient';
export type ChurnBand = 'active' | 'slipping' | 'lapsed' | 'insufficient';
export type Segment = 'champion' | 'loyal' | 'new' | 'at_risk' | 'lost' | 'regular' | 'inactive';

export interface EvidenceDoc { id: string; kind: string; number: string | null; due: string | null; paid: string | null; amount: Decimal; days: number }

export interface CustomerScore {
  partnerId: string; partnerName: string; paidInvoices: number; avgDaysLate: Decimal | null; riskScore: number | null;
  riskBand: RiskBand; creditLimit: Decimal | null; exposure: Decimal | null; projectedExposure30: Decimal | null;
  breach30: boolean; revenue12m: Decimal; grossProfit12m: Decimal; purchases12m: number; lastPurchase: string | null;
  churnBand: ChurnBand; value12m: Decimal | null; segment: Segment; factors: Record<string, unknown>;
  evidence: { late?: EvidenceDoc[]; overdue?: EvidenceDoc[] };
}

export interface CustomersView {
  lastJob: DcJob | null; asOf: string | null; bands: Partial<Record<RiskBand, number>>;
  segments: Partial<Record<Segment, number>>; customers: CustomerScore[];
}

const scoresBusy = (j: DcJob | null | undefined) => j?.status === 'queued' || j?.status === 'running';

export const useDemand = (status: DemandStatus | '') =>
  useQuery({
    queryKey: ['decision-demand', status],
    queryFn: async () => (await api.get<DemandView>('/decision/demand', { params: status ? { status } : {} })).data,
    refetchInterval: (q) => (scoresBusy(q.state.data?.lastJob) ? 5000 : false),
  });

export const useCustomerScores = (band: RiskBand | '', segment: Segment | '') =>
  useQuery({
    queryKey: ['decision-customers', band, segment],
    queryFn: async () => (await api.get<CustomersView>('/decision/customers', {
      params: { ...(band ? { band } : {}), ...(segment ? { segment } : {}) },
    })).data,
    refetchInterval: (q) => (scoresBusy(q.state.data?.lastJob) ? 5000 : false),
  });

export const useCustomerScore = (partnerId: string | undefined) =>
  useQuery({
    queryKey: ['decision-customer', partnerId],
    queryFn: async () => (await api.get<CustomerScore>(`/decision/customers/${partnerId}`)).data,
    enabled: !!partnerId,
  });

export const useRunScores = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async () => (await api.post<DcJob>('/decision/intelligence/runs')).data,
    onSettled: () => {
      // One run feeds every page below: each must see it start, finish or fail without a reload.
      for (const key of ['decision-demand', 'decision-customers', 'decision-actions', 'decision-insights', 'decision-health', 'decision-overview']) {
        qc.invalidateQueries({ queryKey: [key] });
      }
    },
  });
};

export const useDraftRequisition = () =>
  useMutation({
    mutationFn: async (body: { lines: Array<{ productId: string; quantity: number }>; note?: string }) =>
      (await api.post<{ id: string; requestNumber?: string }>('/decision/demand/requisition', body)).data,
  });

// ── DC-5 insights and Business Health Scorecard ──────────────────────────────────────────────────────────────

export type InsightKind = 'anomaly' | 'leakage' | 'warning';
export type InsightSeverity = 'info' | 'warning' | 'critical';

export interface Insight {
  id: string; kind: InsightKind; rule: string; severity: InsightSeverity; audience: 'finance' | 'customers' | 'view';
  subjectType: string; subjectId: string; subjectName: string | null; period: string | null;
  value: Decimal | null; expected: Decimal | null; impact: Decimal | null; evidence: Record<string, unknown>;
}

export interface InsightsView { lastJob: DcJob | null; asOf: string | null; counts: Partial<Record<InsightKind, number>>; insights: Insight[] }

export interface HealthKpi { key: string; unit: 'percent' | 'months' | 'points'; value: Decimal | null; poor: Decimal; good: Decimal; score: Decimal | null; note: string | null }
export interface HealthArea { area: string; score: Decimal | null; kpis: HealthKpi[] }

export interface HealthView {
  lastJob: DcJob | null; asOf: string | null; month: string | null; overall: Decimal | null; coverage: Decimal | null;
  weakest: string[]; previous: Decimal | null; previousMonth: string | null; weights: Record<string, number>;
  valuesVisible: boolean; areas: HealthArea[];
}

export const useInsights = (kind: InsightKind | '', severity: InsightSeverity | '') =>
  useQuery({
    queryKey: ['decision-insights', kind, severity],
    queryFn: async () => (await api.get<InsightsView>('/decision/insights', {
      params: { ...(kind ? { kind } : {}), ...(severity ? { severity } : {}) },
    })).data,
    refetchInterval: (q) => (scoresBusy(q.state.data?.lastJob) ? 5000 : false),
  });

export const useHealth = () =>
  useQuery({
    queryKey: ['decision-health'],
    queryFn: async () => (await api.get<HealthView>('/decision/health')).data,
  });

export const useHealthWeights = () =>
  useQuery({
    queryKey: ['decision-health-weights'],
    queryFn: async () => (await api.get<Record<string, number>>('/decision/health/weights')).data,
  });

export const useSetHealthWeights = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (weights: Record<string, number>) => (await api.put<Record<string, number>>('/decision/health/weights', { weights })).data,
    onSettled: () => {
      qc.invalidateQueries({ queryKey: ['decision-health-weights'] });
      qc.invalidateQueries({ queryKey: ['decision-health'] });
    },
  });
};

// ── DC-6 goal seek, sensitivity, Monte Carlo, allocation, Action Board, Decision Register ─────────────────────

export type Lever = 'volume_pct' | 'price_pct' | 'deductions_pts' | 'unit_cost_pct' | 'fixed_cost_pct';
export type AnalysisMetric = 'net_profit' | 'gross_profit' | 'net_revenue';
export interface LeverInput { type: Lever; min?: number; max?: number; delta?: number; elasticity?: number }

export interface LeverSolution { type: Lever; min: number; max: number; status: 'reached' | 'closest'; value: number; metric: number; roots: number[]; binding: 'lower' | 'upper' | 'interior' | null }
export interface GoalPath { key: 'all' | 'revenue' | 'cost'; levers: Lever[]; status: 'reached' | 'closest'; share: number; values: Record<string, number>; metric: number; binding: string | null }
export interface GoalSeekResult { metric: AnalysisMetric; target: number; baseline: number; horizonMonths: number; asOf: string; levers: LeverSolution[]; paths: GoalPath[]; engineVersion: string }
export interface TornadoRow { type: Lever; delta: number; low: number; high: number; swing: number }
export interface SensitivityResult { metric: AnalysisMetric; baseline: number; horizonMonths: number; asOf: string; rows: TornadoRow[] }

export type DistKind = 'triangular' | 'normal' | 'uniform' | 'lognormal' | 'discrete';
export interface McVariable { key: Lever | 'inflation_pct'; dist: DistKind; min?: number; mode?: number; max?: number; mean?: number; sd?: number; values?: number[]; probs?: number[]; elasticity?: number }
export interface McResult {
  metric: AnalysisMetric; horizonMonths: number; asOf: string; baseline: number; startingCash: number; minimumCash: Decimal;
  iterations: number; seed: number; mean: number; p10: number; p50: number; p90: number; min: number; max: number;
  chanceOfLoss: number; chanceCashBelowMinimum: number; histogram: number[]; histogramFrom: number; histogramStep: number; engineVersion: string;
}

export interface AllocationOption { key: string; label?: string; curve: Array<[number, number]>; min?: number; max?: number; downside?: number }
export interface AllocationResult {
  result: { status: 'optimal' | 'infeasible'; allocation: Record<string, number>; expected: number; p10: number; unallocated: number; concave: boolean; lambda: number; binding: 'capital' | 'curves' | 'risk_floor'; step: number };
  capital: number; available: number; labels: Record<string, string>; engineVersion: string;
}

export const useGoalSeek = () =>
  useMutation({
    mutationFn: async (body: { metric: AnalysisMetric; target: number; horizonMonths: number; levers: LeverInput[] }) =>
      (await api.post<GoalSeekResult>('/decision/analysis/goal-seek', body)).data,
  });

export const useSensitivity = () =>
  useMutation({
    mutationFn: async (body: { metric: AnalysisMetric; horizonMonths: number; levers: LeverInput[] }) =>
      (await api.post<SensitivityResult>('/decision/analysis/sensitivity', body)).data,
  });

export const useMonteCarlo = (enabled = true) =>
  useQuery({
    queryKey: ['decision-montecarlo'],
    queryFn: async () => (await api.get<DcJob | null>('/decision/analysis/monte-carlo')).data ?? null,
    enabled,
    refetchInterval: (q) => (jobBusy(q.state.data) ? 2000 : false),
  });

export const useRunMonteCarlo = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { metric: AnalysisMetric; horizonMonths: number; iterations: number; seed: number; variables: McVariable[]; correlations?: number[][] }) =>
      (await api.post<DcJob>('/decision/analysis/monte-carlo', body)).data,
    onSettled: () => qc.invalidateQueries({ queryKey: ['decision-montecarlo'] }),
  });
};

export const useAllocate = () =>
  useMutation({
    mutationFn: async (body: { capital: number; step?: number; useCash: boolean; p10Floor?: number; options: AllocationOption[] }) =>
      (await api.post<AllocationResult>('/decision/analysis/allocation', body)).data,
  });

export type RecommendationStatus = 'proposed' | 'accepted' | 'dismissed' | 'registered';
export interface Recommendation {
  id: string; sourceKey: string; source: 'insight' | 'health'; action: string; audience: string;
  subjectType: string | null; subjectId: string | null; subjectName: string | null; horizonMonths: 3 | 6 | 12;
  impact: Decimal | null; confidence: 'low' | 'medium' | 'high'; urgency: 'info' | 'warning' | 'critical'; rank: Decimal;
  evidence: Record<string, unknown>; status: RecommendationStatus; active: boolean; note: string | null; decisionId: string | null;
  statusAt: string | null; updatedAt: string;
}
export interface ActionBoard { lastJob: DcJob | null; counts: Record<RecommendationStatus, number>; items: Recommendation[] }

export const useActionBoard = (status: RecommendationStatus | '', horizon: number | '') =>
  useQuery({
    queryKey: ['decision-actions', status, horizon],
    queryFn: async () => (await api.get<ActionBoard>('/decision/actions', {
      params: { ...(status ? { status } : {}), ...(horizon ? { horizon } : {}) },
    })).data,
    refetchInterval: (q) => (scoresBusy(q.state.data?.lastJob) ? 5000 : false),
  });

export const useSetRecommendationStatus = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, status, note }: { id: string; status: 'proposed' | 'accepted' | 'dismissed'; note?: string }) =>
      (await api.put<Recommendation>(`/decision/actions/${id}/status`, { status, note })).data,
    onSettled: () => qc.invalidateQueries({ queryKey: ['decision-actions'] }),
  });
};

export type DecisionStatus = 'draft' | 'submitted' | 'approved' | 'rejected' | 'implemented' | 'reviewed' | 'cancelled';
export type DecisionMetricKey = 'net_revenue' | 'gross_profit' | 'net_profit' | 'operating_expense';
export interface DecisionSummary {
  id: string; title: string; status: DecisionStatus; ownerId: string | null; scenarioRunId: string | null; recommendationId: string | null;
  implementationDate: string | null; reviewDate: string | null; reviewDue: boolean; createdAt: string; createdBy: string | null; updatedAt: string;
}
export interface DecisionMetric { metric: DecisionMetricKey; month: string; expected: Decimal; baseline: Decimal | null; baselineSource: string | null; actual: Decimal | null; actualFrozen: boolean; variance: Decimal | null; lift: Decimal | null }
export interface DecisionTotals { metric: DecisionMetricKey; expected: Decimal | null; baseline: Decimal | null; actual: Decimal | null; monthsWithActual: number; expectedLift: Decimal | null; actualLift: Decimal | null }
export type DecisionAction = 'update' | 'submit' | 'cancel' | 'approve' | 'reject' | 'implement' | 'review';
export interface DecisionDetail {
  decision: DecisionSummary; justification: string | null; submittedBy: string | null; submittedAt: string | null;
  decidedBy: string | null; decidedAt: string | null; decisionNote: string | null; implementedBy: string | null; implementedAt: string | null;
  reviewedBy: string | null; reviewedAt: string | null; outcome: string | null; lessons: string | null;
  approvalRequestId: string | null; approvalPending: boolean; valuesVisible: boolean;
  metrics: DecisionMetric[]; totals: DecisionTotals[]; allowed: DecisionAction[];
}
export interface DecisionInput {
  title: string; justification?: string; ownerId?: string; scenarioRunId?: string; recommendationId?: string;
  implementationDate?: string; reviewDate?: string; metrics?: Array<{ metric: DecisionMetricKey; month: string; expected: number }>;
}

export const useDecisions = (status: DecisionStatus | '') =>
  useQuery({
    queryKey: ['decision-decisions', status],
    queryFn: async () => (await api.get<DecisionSummary[]>('/decision/decisions', { params: status ? { status } : {} })).data,
  });

export const useDecision = (id: string | undefined) =>
  useQuery({
    queryKey: ['decision-decision', id],
    queryFn: async () => (await api.get<DecisionDetail>(`/decision/decisions/${id}`)).data,
    enabled: !!id,
  });

const invalidateDecisions = (qc: ReturnType<typeof useQueryClient>, id?: string) => {
  qc.invalidateQueries({ queryKey: ['decision-decisions'] });
  qc.invalidateQueries({ queryKey: ['decision-actions'] });
  if (id) qc.invalidateQueries({ queryKey: ['decision-decision', id] });
};

export const useCreateDecision = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: DecisionInput) => (await api.post<DecisionDetail>('/decision/decisions', body)).data,
    onSettled: () => invalidateDecisions(qc),
  });
};

export const useDecisionAction = (id: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ action, body }: { action: Exclude<DecisionAction, 'update'>; body?: Record<string, unknown> }) =>
      (await api.post<DecisionDetail>(`/decision/decisions/${id}/${action}`, body ?? {})).data,
    onSettled: () => invalidateDecisions(qc, id),
  });
};

export const useUpdateDecision = (id: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: DecisionInput) => (await api.put<DecisionDetail>(`/decision/decisions/${id}`, body)).data,
    onSettled: () => invalidateDecisions(qc, id),
  });
};

// ------------------------------------------------------------------ DC-7 advisor and executive brief

export type AdvisorIntent = 'health' | 'cash' | 'profit' | 'actions' | 'forecast' | 'stock' | 'customers' | 'decisions' | 'help';
export type NarrativeStatus = 'off' | 'ok' | 'rejected' | 'refused' | 'error' | 'limit';
export interface AdvisorFact { label: string; value: Decimal | null; unit: string | null; category: 'aggregates' | 'products' | 'customers'; ref: string | null }
export interface AdvisorCard {
  intent: AdvisorIntent; answer: string; data: AdvisorFact[]; impact: string | null; assumptions: string[];
  recommendation: string | null; confidence: 'none' | 'low' | 'medium' | 'high'; links: { label: string; to: string }[];
  asOf: string | null; narrative: string | null; narrativeStatus: NarrativeStatus; narrativeNote: string | null; engineVersion: string;
}
export type AdvisorCategory = 'aggregates' | 'products' | 'customers';
export interface AdvisorSettings {
  enabled: boolean; provider: 'anthropic' | 'openai_compatible'; baseUrl: string | null; model: string | null; keyConfigured: boolean;
  categories: AdvisorCategory[]; retentionNote: string | null; acknowledgedAt: string | null; acknowledgedBy: string | null;
  dailyLimit: number; defaultModel: string;
}
export interface AdvisorSettingsInput {
  enabled?: boolean; provider?: string; baseUrl?: string; model?: string; apiKey?: string; categories?: AdvisorCategory[];
  retentionNote?: string; acknowledge?: boolean; dailyLimit?: number;
}
export interface OutboundRecord {
  id: string; provider: string; host: string; model: string | null; categories: AdvisorCategory[]; payloadSha256: string;
  bytes: number; intent: AdvisorIntent; status: NarrativeStatus; createdAt: string;
}

/** Never cached: every answer is asked fresh (offline cache policy "never"). */
export const useAskAdvisor = () =>
  useMutation({
    mutationFn: async (question: string) => (await api.post<AdvisorCard>('/decision/advisor/ask', { question })).data,
  });

export const useAdvisorSettings = (enabled: boolean) =>
  useQuery({
    queryKey: ['decision-advisor-settings'],
    queryFn: async () => (await api.get<AdvisorSettings>('/decision/advisor/settings')).data,
    enabled,
  });

export const useSaveAdvisorSettings = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: AdvisorSettingsInput) => (await api.put<AdvisorSettings>('/decision/advisor/settings', body)).data,
    onSuccess: (s) => qc.setQueryData(['decision-advisor-settings'], s),
    onSettled: () => qc.invalidateQueries({ queryKey: ['decision-advisor-settings'] }),
  });
};

export const useAdvisorOutbound = (enabled: boolean) =>
  useQuery({
    queryKey: ['decision-advisor-outbound'],
    queryFn: async () => (await api.get<OutboundRecord[]>('/decision/advisor/outbound')).data,
    enabled,
  });

export const useBrief = (enabled: boolean) =>
  useQuery({
    queryKey: ['decision-brief'],
    queryFn: async () => (await api.get<AdvisorCard[]>('/decision/brief')).data,
    enabled,
  });

/** Downloads the executive brief PDF. */
export async function downloadBrief() {
  const r = await api.get('/decision/brief/pdf', { responseType: 'blob' });
  const url = URL.createObjectURL(r.data as Blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = 'executive-brief.pdf';
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}
