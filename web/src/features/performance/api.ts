import { useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import type { Paged } from '@/features/hr/teams-api';

/** Performance and goals (ADR-S104, docs/spec/performance.md). Every list and figure comes ready from the server. */

export type Level = 'company' | 'department' | 'team' | 'employee';
export type PeriodType = 'week' | 'month' | 'quarter' | 'year';
export type ScorecardStatus = 'draft' | 'submitted' | 'active' | 'review' | 'evaluated' | 'closed' | 'cancelled';
export type Progress = 'ahead' | 'on_track' | 'at_risk' | 'behind' | 'no_data' | 'too_early';
export type Method = 'sum' | 'count' | 'average' | 'ratio' | 'difference' | 'closing';
export type Unit = 'money' | 'number' | 'percent' | 'days' | 'times' | 'other';
export type FilterKey = 'branchId' | 'productCategoryId' | 'costCenterId' | 'projectId' | 'departmentId' | 'budgetId';
export type ScorecardAction =
  | 'edit' | 'submit' | 'delete' | 'cancel' | 'withdraw' | 'change_targets' | 'refresh' | 'decide';

export interface Ref {
  id: string;
  name: string;
}

export interface Period {
  type: PeriodType;
  start: string;
  end: string;
  days: number;
  completedDays: number;
  /** First day of the neighbouring periods. */
  previous: string;
  next: string;
}

/** What every goal carries to show its figures. */
export interface Measured {
  unit: Unit;
  unitLabel: string | null;
}

/** A figure of an earlier period; the change is null while it cannot be compared yet. */
export interface Earlier {
  actual: number;
  change: number | null;
  origin: 'closed' | 'calculated' | 'mixed';
}

export interface Comparison {
  previous: Earlier | null;
  lastYear: Earlier | null;
  average: Earlier | null;
}

export interface Goal extends Measured {
  id: string;
  kpiId: string;
  code: string;
  name: string;
  automatic: boolean;
  method: Method;
  lowerIsBetter: boolean;
  kpiOwner: Ref | null;
  scope: 'people' | 'company';
  filters: { key: FilterKey; id: string; name: string | null }[];
  expectation: string | null;
  target: number | null;
  weight: number | null;
  part: number | null;
  whole: number | null;
  actual: number | null;
  achievement: number | null;
  variance: number | null;
  favourable: boolean | null;
  expected: number | null;
  expectedVariance: number | null;
  expectedFavourable: boolean | null;
  progress: Progress | null;
  detail: Record<string, unknown> | null;
  figuresTo: string | null;
  figuresAt: string | null;
  failedAt: string | null;
  /** Null when the reader may not see earlier figures yet. */
  comparison?: Comparison | null;
}

export interface ScorecardRow {
  id: string;
  level: Level;
  owner: { id: string | null; code: string | null; name: string };
  department: string | null;
  periodType: PeriodType;
  startDate: string;
  endDate: string;
  status: ScorecardStatus;
  responsible: Ref | null;
  setAfterPeriod: boolean;
  requestId: string | null;
  requestKind: 'targets' | 'target_change' | 'evaluation' | null;
  overall: number | null;
  basis: number | null;
  rating: string | null;
  ratingScore: number | null;
  figuresTo: string | null;
  figuresAt: string | null;
  goals?: number;
  ahead?: number;
  onTrack?: number;
  atRisk?: number;
  behind?: number;
  noData?: number;
  failed?: number;
}

export interface TargetVersion {
  version: number;
  state: 'proposed' | 'in_force' | 'replaced' | 'rejected' | 'withdrawn';
  reason: string | null;
  proposedAt: string;
  proposedBy: string | null;
  decidedAt: string | null;
  goals: (Measured & { goalId: string; name: string; target: number | null; weight: number | null })[];
}

export interface ApprovalRecord {
  id: string;
  entityType: string;
  status: 'pending' | 'approved' | 'rejected' | 'cancelled';
  submittedAt: string;
  submittedBy: string | null;
  decidedAt: string | null;
  decisions: {
    step: number;
    decision: 'approved' | 'rejected';
    comment: string | null;
    decidedAt: string;
    decidedBy: string | null;
    onBehalfOf: string | null;
  }[];
}

export interface TargetChange {
  version: number;
  reason: string | null;
  goals: (Measured & {
    goalId: string;
    name: string;
    isNew: boolean;
    removed: boolean;
    targetNow: number | null;
    weightNow: number | null;
    target: number | null;
    weight: number | null;
  })[];
}

export interface Scorecard extends Omit<ScorecardRow, 'goals'> {
  expectations: string | null;
  version: number;
  targetVersion: number;
  cancelReason: string | null;
  /** The periods behind the three earlier figures; the average runs from `averageFrom` to `previous`. */
  comparedWith: Record<'previous' | 'lastYear' | 'averageFrom', { start: string; end: string }>;
  goals: Goal[];
  change: TargetChange | null;
  targets: TargetVersion[];
  approvals: ApprovalRecord[];
  actions: ScorecardAction[];
}

export interface ScorecardProgress {
  overall: { date: string; overall: number | null }[];
  goals: (Measured & {
    id: string;
    name: string;
    lowerIsBetter: boolean;
    target: number | null;
    points: { date: string; actual: number | null; achievement: number | null; expected: number | null }[];
  })[];
}

export interface CompanyView {
  period: Period;
  company: ScorecardRow | null;
  departments: ScorecardRow[];
  teams: ScorecardRow[];
  /** Goals at risk or behind, the worst first. */
  goals: (Goal & { scorecardId: string; level: Level; owner: string })[];
  companyVisible: boolean;
  canManage: boolean;
}

export interface EntryGoal extends Measured {
  goalId: string;
  name: string;
  method: Method;
  target: number | null;
  actual: number | null;
  scorecardId: string;
  level: Level;
  ownerName: string;
  periodType: PeriodType;
  startDate: string;
  endDate: string;
  lastDate: string | null;
}

export interface MyPerformance {
  employee: Ref | null;
  canManage: boolean;
  scorecards: ScorecardRow[];
  entries: EntryGoal[];
  prepared: ScorecardRow[];
  decide: ScorecardRow[];
}

export interface Entry {
  id: string;
  date: string;
  part: number;
  whole: number | null;
  note: string | null;
  enteredBy: string | null;
  createdAt: string;
  updatedAt: string | null;
}

export interface EntryList {
  goal: Goal;
  scorecard: { id: string; owner: string; periodType: PeriodType; startDate: string; endDate: string; status: ScorecardStatus };
  canEnter: boolean;
  entries: Entry[];
}

export interface OwnerOption {
  id: string;
  code: string | null;
  name: string;
  department: string | null;
  hasManager: boolean;
}

export interface Option {
  id: string;
  code: string | null;
  name: string;
}

export interface Kpi extends Measured {
  id: string;
  code: string;
  name: string;
  description: string | null;
  area: string;
  method: Method;
  lowerIsBetter: boolean;
  minPeriod: PeriodType;
  defaultTarget: number | null;
  defaultWeight: number | null;
  aheadLimit: number;
  onTrackLimit: number;
  atRiskLimit: number;
  isActive: boolean;
  used: boolean;
  owner: Ref | null;
  automatic: boolean;
  scopes: ('people' | 'company')[];
  filters: FilterKey[];
  requiredFilters: FilterKey[];
  /** The report the figure equals, and where to open it. */
  report: string | null;
  reportRoute: string | null;
  /** The reader may put it on a scorecard. */
  allowed: boolean;
  /** Why it cannot be used yet, or null. */
  closed: string | null;
}

export interface GoalForm {
  id?: string;
  kpiId: string;
  scope: 'people' | 'company';
  filters: Partial<Record<FilterKey, string>>;
  expectation: string | null;
  target: string | null;
  weight: string | null;
}

export interface KpiForm {
  code?: string;
  name: string;
  description: string | null;
  area: string;
  method: Method;
  unit: Unit;
  unitLabel: string | null;
  lowerIsBetter: boolean;
  minPeriod: PeriodType;
  defaultTarget: string | null;
  defaultWeight: string | null;
  ownerId: string | null;
  aheadLimit: string | null;
  onTrackLimit: string | null;
  atRiskLimit: string | null;
  isActive: boolean;
}

export interface PerfSettings {
  firstWeekday: number;
  achievementCap: number;
  actionBelow: number;
  entryReminderDays: number;
  evaluationReminderDays: number;
  trendPeriods: number;
  trendPoints: number;
  generalManager: (Ref & { hasLogin: boolean }) | null;
  fiscalStartMonth: number;
  today: string;
}

export interface Band {
  name: string;
  lowerLimit: number;
  score: number;
}

export type Approver = 'department_manager' | 'line_manager' | 'role' | 'user';
export type ApprovalDocument = 'performance_targets' | 'performance_target_change' | 'performance_evaluation';

export interface GridStep {
  approver: Approver;
  name?: string;
  roleIds: string[];
  userIds: string[];
  requiredCount: number;
}

export interface GridCell {
  level: Level;
  entityType: ApprovalDocument;
  workflowId: string | null;
  steps: GridStep[];
  problem: string | null;
}

export interface ApprovalGrid {
  cells: GridCell[];
  otherRules: { id: string; name: string; entityType: string }[];
  /** Requests nobody can decide on (APR-10). */
  stuck: { requestId: string; entityType: string; entityId: string; reference: string | null; createdAt: string; reason: string }[];
  missing: { departments: Ref[]; teams: Ref[]; employeesWithoutLineManager: number };
  /** Only after saving: changes that wait for a second person. */
  held?: number;
}

const ROOT = ['performance'] as const;

const get = async <T,>(url: string, params?: Record<string, unknown>) => (await api.get<T>(url, { params })).data;

// ---- reading ----

export const usePeriod = (type: PeriodType, date?: string) =>
  useQuery<Period>({
    queryKey: [...ROOT, 'period', type, date ?? 'today'],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/period', { periodType: type, date }),
  });

export const useCompanyView = (type: PeriodType, date?: string) =>
  useQuery<CompanyView>({
    queryKey: [...ROOT, 'company', type, date ?? 'today'],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/company', { periodType: type, date }),
  });

export interface ScorecardFilter {
  periodType?: string;
  startDate?: string;
  level?: string;
  ownerId?: string;
  departmentId?: string;
  status?: string;
  search?: string;
  page: number;
  pageSize: number;
}

export const useScorecards = (filter: ScorecardFilter) =>
  useQuery<Paged<ScorecardRow>>({
    queryKey: [...ROOT, 'scorecards', filter],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/scorecards', { ...filter }),
  });

/** Asked again whenever it is opened, because somebody else may have decided in the meantime. */
export const useScorecard = (id: string | undefined) =>
  useQuery<Scorecard>({
    queryKey: [...ROOT, 'scorecard', id],
    enabled: !!id,
    staleTime: 0,
    queryFn: () => get(`/performance/scorecards/${id}`),
  });

export const useScorecardProgress = (id: string) =>
  useQuery<ScorecardProgress>({
    queryKey: [...ROOT, 'scorecard', id, 'progress'],
    queryFn: () => get(`/performance/scorecards/${id}/progress`),
  });

export const useMyPerformance = () =>
  useQuery<MyPerformance>({ queryKey: [...ROOT, 'me'], staleTime: 0, queryFn: () => get('/performance/me') });

export const useEntries = (goalId: string | null) =>
  useQuery<EntryList>({
    queryKey: [...ROOT, 'entries', goalId],
    enabled: !!goalId,
    queryFn: () => get(`/performance/goals/${goalId}/entries`),
  });

export const useOwners = (level: Level, search: string, enabled: boolean) =>
  useQuery<OwnerOption[]>({
    queryKey: [...ROOT, 'owners', level, search],
    enabled: enabled && level !== 'company',
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/owners', { level, search: search || undefined }),
  });

export const useFilterOptions = (filter: FilterKey, search: string, enabled: boolean) =>
  useQuery<Option[]>({
    queryKey: [...ROOT, 'filter-options', filter, search],
    enabled,
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/filter-options', { filter, search: search || undefined }),
  });

export const useKpis = (params: { search?: string; area?: string; isActive?: boolean; page?: number; pageSize?: number } = {}) =>
  useQuery<Paged<Kpi>>({
    queryKey: [...ROOT, 'kpis', params],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/kpis', params),
  });

export const usePerfSettings = () =>
  useQuery<PerfSettings>({ queryKey: [...ROOT, 'settings'], queryFn: () => get('/performance/settings') });

export const useRatingBands = () =>
  useQuery<Band[]>({ queryKey: [...ROOT, 'rating-bands'], queryFn: () => get('/performance/rating-bands') });

export const useApprovalGrid = () =>
  useQuery<ApprovalGrid>({ queryKey: [...ROOT, 'approval-setup'], queryFn: () => get('/performance/approval-setup') });

// ---- writing ----

const refreshAll = (qc: QueryClient) =>
  Promise.all([qc.invalidateQueries({ queryKey: ROOT }), qc.invalidateQueries({ queryKey: ['approvals'] })]);

/** Every command on a scorecard answers with the whole scorecard, so the open page shows the new state at once. */
function useScorecardWrite<V>(send: (v: V) => Promise<Scorecard>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: send,
    onSuccess: (card) => {
      qc.setQueryData([...ROOT, 'scorecard', card.id], card);
      return refreshAll(qc);
    },
  });
}

export const useCreateScorecard = () =>
  useScorecardWrite(async (body: { level: Level; ownerId?: string; periodType: PeriodType; date: string; expectations: string | null; goals: GoalForm[] }) =>
    (await api.post<Scorecard>('/performance/scorecards', body)).data);

export const useUpdateScorecard = () =>
  useScorecardWrite(async ({ id, ...body }: { id: string; version: number; expectations: string | null; goals: GoalForm[] }) =>
    (await api.patch<Scorecard>(`/performance/scorecards/${id}`, body)).data);

export const useChangeTargets = () =>
  useScorecardWrite(async ({ id, ...body }: { id: string; version: number; reason: string; goals: GoalForm[] }) =>
    (await api.post<Scorecard>(`/performance/scorecards/${id}/target-changes`, body)).data);

export type ScorecardCommand = 'submit' | 'withdraw' | 'cancel' | 'refresh';

export const useScorecardCommand = () =>
  useScorecardWrite(async ({ id, command, version, reason }: { id: string; command: ScorecardCommand; version: number; reason?: string }) =>
    (await api.post<Scorecard>(`/performance/scorecards/${id}/${command}`, command === 'refresh' ? undefined
      : { version, ...(reason ? { reason } : {}) })).data);

export function useDeleteScorecard() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/performance/scorecards/${id}`)).data,
    onSuccess: (_, id) => {
      qc.removeQueries({ queryKey: [...ROOT, 'scorecard', id] });
      return refreshAll(qc);
    },
  });
}

/** Approve, or send back with a reason. The decision itself belongs to the approvals; the figures follow from it. */
export function useDecideScorecard() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (v: { requestId: string; status: 'approved' | 'rejected'; comment?: string }) =>
      (await api.post(`/approvals/${v.requestId}/decide`, { status: v.status, comment: v.comment || undefined })).data,
    onSettled: () => refreshAll(qc),
  });
}

function useEntryWrite<V extends { goalId: string }>(send: (v: V) => Promise<EntryList>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: send,
    onSuccess: (list, v) => {
      qc.setQueryData([...ROOT, 'entries', v.goalId], list);
      return qc.invalidateQueries({ queryKey: ROOT });
    },
  });
}

export const useSaveEntry = () =>
  useEntryWrite(async ({ goalId, id, ...body }: { goalId: string; id?: string; date: string; part: string; whole: string | null; note: string | null }) =>
    (id ? await api.patch<EntryList>(`/performance/goals/${goalId}/entries/${id}`, body)
      : await api.post<EntryList>(`/performance/goals/${goalId}/entries`, body)).data);

export const useDeleteEntry = () =>
  useEntryWrite(async ({ goalId, id }: { goalId: string; id: string }) =>
    (await api.delete<EntryList>(`/performance/goals/${goalId}/entries/${id}`)).data);

function useSetupWrite<V, R>(key: string, send: (v: V) => Promise<R>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: send,
    onSuccess: (saved) => {
      qc.setQueryData([...ROOT, key], saved);
      return refreshAll(qc);
    },
  });
}

export const useSavePerfSettings = () =>
  useSetupWrite('settings', async (body: Record<string, unknown>) => (await api.put<PerfSettings>('/performance/settings', body)).data);

export const useSaveRatingBands = () =>
  useSetupWrite('rating-bands', async (bands: { name: string; lowerLimit: string; score: number }[]) =>
    (await api.put<Band[]>('/performance/rating-bands', { bands })).data);

export const useSaveApprovalGrid = () =>
  useSetupWrite('approval-setup', async (cells: { level: Level; entityType: ApprovalDocument; steps: Omit<GridStep, 'name'>[] }[]) =>
    (await api.put<ApprovalGrid>('/performance/approval-setup', { cells })).data);

export function useSaveKpi() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, form }: { id?: string; form: KpiForm }) =>
      (id ? await api.patch<Kpi>(`/performance/kpis/${id}`, form) : await api.post<Kpi>('/performance/kpis', form)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ROOT }),
  });
}
