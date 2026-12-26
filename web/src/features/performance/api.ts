import { useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { api, ownPermissions, resolveAssetUrl } from '@/lib/api';
import type { Paged } from '@/features/hr/teams-api';
import { useAuthStore } from '@/stores/auth.store';

/** Performance and goals (ADR-S104, docs/spec/performance.md). Every list and figure comes ready from the server. */

export type Level = 'company' | 'department' | 'team' | 'employee';
export type PeriodType = 'week' | 'month' | 'quarter' | 'year';
export type ScorecardStatus = 'draft' | 'submitted' | 'active' | 'review' | 'evaluated' | 'closed' | 'cancelled';
export type Progress = 'ahead' | 'on_track' | 'at_risk' | 'behind' | 'no_data' | 'too_early';
export type Method = 'sum' | 'count' | 'average' | 'ratio' | 'difference' | 'closing';
export type Unit = 'money' | 'number' | 'percent' | 'days' | 'times' | 'other';
export type FilterKey = 'branchId' | 'productCategoryId' | 'costCenterId' | 'projectId' | 'departmentId' | 'budgetId';
export type ScorecardAction =
  | 'edit' | 'submit' | 'delete' | 'cancel' | 'withdraw' | 'change_targets' | 'refresh' | 'decide'
  | 'evaluate' | 'comment' | 'reopen' | 'end_early' | 'next_period' | 'add_action';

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

/** A sales target or an approved budget a target can be copied from (LIF-11). */
export interface ExistingTarget {
  kind: 'sales_target' | 'budget';
  id: string;
  name: string | null;
  amount: number;
}

/** Where a target was copied from; `now` only when the source says something else today. */
export interface TargetSource extends ExistingTarget {
  now: number | null;
  gone: boolean;
}

/** The shares of one goal below it (LIF-10); averages and ratios have no total. */
export interface HandedDown {
  total: number | null;
  gap: number | null;
  owners: {
    scorecardId: string | null;
    level: Level;
    owner: string;
    status: ScorecardStatus;
    target: number | null;
    actual: number | null;
    achievement: number | null;
    progress: Progress | null;
  }[];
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
  /** Facts beside the figure: people without attendance records are left out of it (ATT-11). */
  detail: { people?: number; withoutRecords?: number } | null;
  figuresTo: string | null;
  figuresAt: string | null;
  failedAt: string | null;
  /** Null when the reader may not see earlier figures yet. */
  comparison?: Comparison | null;
  /** The figure adds up what was typed in below. */
  rollUp?: boolean;
  source?: TargetSource | null;
  handedDownFrom?: { scorecardId: string | null; level: Level; owner: string } | null;
  handedDown?: HandedDown | null;
  canHandDown?: boolean;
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
  /** Goals at 100 % or more, and below it. */
  met?: number;
  missed?: number;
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
    /** They prepared the document themselves or answer for it, and may approve their own (APR-4). */
    own: boolean;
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

/** One goal of an evaluation; the figures are there once it is submitted. */
export interface GoalResult extends Measured {
  goalId: string;
  name: string;
  lowerIsBetter: boolean;
  reasonId: string | null;
  reason: string | null;
  explanation: string | null;
  noActionNote: string | null;
  target?: number | null;
  weight?: number | null;
  actual?: number | null;
  achievement?: number | null;
  variance?: number | null;
  favourable?: boolean | null;
  /** Whose results were counted; only for people above the owner. */
  members?: Ref[] | null;
  /** Names of those who typed the figures in. */
  typedBy?: string[] | null;
  /** What the records say now, when that differs from the result that was approved (LIF-5). */
  now: { actual: number | null; achievement: number | null; at: string } | null;
}

export interface Evaluation {
  id: string;
  revision: number;
  state: 'open' | 'submitted' | 'approved' | 'reopened';
  /** Missing, like the goals, while the person concerned may read only their own comment (SEC-2). */
  summary?: string | null;
  overall: number | null;
  basis: number | null;
  rating: string | null;
  ratingScore: number | null;
  submittedAt: string | null;
  submittedBy: string | null;
  approvedAt: string | null;
  approvedBy: string | null;
  reopenedAt: string | null;
  reopenedBy: string | null;
  reopenReason: string | null;
  ownerComment: string | null;
  ownerCommentAt: string | null;
  ownerCommentBy: string | null;
  goals: GoalResult[];
}

export type ActionStatus = 'open' | 'done' | 'cancelled';

export interface CorrectiveAction {
  id: string;
  title: string;
  owner: Ref;
  dueDate: string;
  status: ActionStatus;
  overdue: boolean;
  note: string | null;
  finishedAt: string | null;
  finishedBy: string | null;
  createdAt: string;
  createdBy: string | null;
  canEdit: boolean;
  canFinish: boolean;
  /** Both missing when the reader may not open the scorecard. */
  goal: Ref | null;
  scorecard: { id: string; level: Level; owner: string; periodType: PeriodType; startDate: string; endDate: string; status: ScorecardStatus } | null;
}

export interface Reason {
  id: string;
  name: string;
  isActive: boolean;
  used: boolean;
}

export interface Scorecard extends Omit<ScorecardRow, 'goals'> {
  expectations: string | null;
  version: number;
  targetVersion: number;
  cancelReason: string | null;
  /** The last working day of somebody who left: the figures stop there (LIF-8). */
  lastDay: string | null;
  /** Below this achievement a goal needs an action, in percent. */
  actionBelow: number;
  /** The periods behind the three earlier figures; the average runs from `averageFrom` to `previous`. */
  comparedWith: Record<'previous' | 'lastYear' | 'averageFrom', { start: string; end: string }>;
  goals: Goal[];
  change: TargetChange | null;
  targets: TargetVersion[];
  /** Newest first. */
  evaluations: Evaluation[];
  correctiveActions: CorrectiveAction[];
  /** Still open from earlier periods of the same owner. */
  earlierActions: CorrectiveAction[];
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
  goals: (Goal & { scorecardId: string; cardStatus: ScorecardStatus; level: Level; owner: string })[];
  companyVisible: boolean;
  canManage: boolean;
  overdueActions: number;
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
  actions: CorrectiveAction[];
  prepared: ScorecardRow[];
  decide: ScorecardRow[];
}

export interface Entry {
  id: string;
  date: string;
  part: number;
  whole: number | null;
  note: string | null;
  /** Who typed it last. */
  enteredBy: string | null;
  fileName: string | null;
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
  rollUp?: boolean;
  source?: Pick<ExistingTarget, 'kind' | 'id'> | null;
}

/** One owner below a goal, with what they already have of it. */
export interface Below {
  level: Exclude<Level, 'company'>;
  id: string;
  code: string | null;
  name: string;
  scorecardId: string | null;
  status: ScorecardStatus | null;
  target: number | null;
  weight: number | null;
}

export interface BelowGoal {
  goal: Ref & Measured & { method: Method; target: number | null; weight: number | null; rollUp: boolean };
  owners: Below[];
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

/** `permission`: the holders of `performance:approve`. */
export type Approver = 'department_manager' | 'line_manager' | 'role' | 'user' | 'permission';
export type ApprovalDocument = 'performance_targets' | 'performance_target_change' | 'performance_evaluation';

export interface GridStep {
  approver: Approver;
  name?: string;
  roleIds: string[];
  userIds: string[];
  /** Only for the approver `permission`. */
  permissions?: string[];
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
  /** Who may decide on everything beside these rules (APR-14); `own`: also on their own proposals. */
  approvers: { id: string; name: string; own: boolean }[];
  otherRules: { id: string; name: string; entityType: string }[];
  /** Requests nobody can decide on (APR-10). */
  stuck: { requestId: string; entityType: string; entityId: string; reference: string | null; createdAt: string; reason: string }[];
  missing: { departments: Ref[]; teams: Ref[]; employeesWithoutLineManager: number };
  /** Only after saving: changes that wait for a second person. */
  held?: number;
}

/** What a role may do in this module, and how many people who can sign in have the role. */
export interface RolePermissions {
  id: string;
  name: string;
  isSystem: boolean;
  users: number;
  permissions: string[];
}

/** The permissions a role gets and loses; the ones not named stay as they are. */
export interface RoleChange {
  id: string;
  add: string[];
  remove: string[];
}

/** Where a row of results is heading; results are percentages, the change is in points. */
export interface Trend {
  latest: number | null;
  /** The average of the three periods right before the latest; null unless all three have a result. */
  before: number | null;
  change: number | null;
  direction: 'improving' | 'declining' | 'steady' | null;
  /** Periods in a row below 100 %, back from the latest. */
  under: number;
  consistentlyUnder: boolean;
}

export interface TrendPeriod {
  startDate: string;
  endDate: string;
}

export interface TrendRules {
  underPeriods: number;
  points: number;
  averaged: number;
}

/** One owner with the overall result of every period, the oldest first; null where no scorecard was closed. */
export interface TrendOwner {
  level: Level;
  owner: { id: string; code: string | null; name: string };
  department: string | null;
  results: (number | null)[];
  scorecardId: string;
  startDate: string;
  endDate: string;
  rating: string | null;
  ratingScore: number | null;
  trend: Trend;
}

export interface Counted extends Ref {
  count: number;
}

export interface TrendReason extends Counted {
  byPeriod: number[];
  kpis: Counted[];
}

export interface Trends {
  periodType: PeriodType;
  periods: TrendPeriod[];
  rules: TrendRules;
  owners: TrendOwner[];
  departments: Ref[];
  missed: number;
  reasons: TrendReason[];
  kpis: Counted[];
}

/** One KPI of one owner from period to period. */
export interface TrendKpi extends Measured {
  kpiId: string;
  name: string;
  method: Method;
  lowerIsBetter: boolean;
  scope: 'people' | 'company';
  filters: { key: FilterKey; id: string; name: string | null }[];
  points: ({ target: number | null; actual: number | null; achievement: number | null; weight: number | null } | null)[];
  trend: Trend;
}

export interface OwnerTrend {
  level: Level;
  owner: { id: string; code: string | null; name: string };
  department: string | null;
  periodType: PeriodType;
  periods: TrendPeriod[];
  rules: TrendRules;
  results: ({ scorecardId: string; overall: number | null; basis: number | null; rating: string | null; ratingScore: number | null } | null)[];
  trend: Trend;
  kpis: TrendKpi[];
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

export interface TrendFilter {
  periodType: PeriodType;
  date?: string;
  periods?: number;
  level?: string;
  departmentId?: string;
  kpiId?: string;
}

/** Closed scorecards of everybody the reader may open, side by side, and why goals were missed. */
export const useTrends = (filter: TrendFilter) =>
  useQuery<Trends>({
    queryKey: [...ROOT, 'trends', filter],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/trends', { ...filter }),
  });

export const useOwnerTrend = (filter: TrendFilter & { level: string; ownerId: string }) =>
  useQuery<OwnerTrend>({
    queryKey: [...ROOT, 'trends', 'owner', filter],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/trends/owner', { ...filter }),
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

/** One scorecard on paper, with what its reader may see (REP-6). */
export async function downloadScorecardPdf(id: string) {
  const res = await api.get<Blob>(`/performance/scorecards/${id}/pdf`, { responseType: 'blob' });
  const name = /filename="([^"]+)"/.exec(String(res.headers['content-disposition'] ?? ''))?.[1] ?? 'scorecard.pdf';
  const url = URL.createObjectURL(res.data);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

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

/** Anybody who works here, for a corrective action. */
export const useEmployeeOptions = (search: string, enabled: boolean) =>
  useQuery<Option[]>({
    queryKey: [...ROOT, 'employees', search],
    enabled,
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/employees', { search: search || undefined }),
  });

export interface ActionFilter {
  status?: string;
  ownerId?: string;
  mine?: boolean;
  search?: string;
  page: number;
  pageSize: number;
}

export const useActions = (filter: ActionFilter) =>
  useQuery<Paged<CorrectiveAction>>({
    queryKey: [...ROOT, 'actions', filter],
    placeholderData: (previous) => previous,
    queryFn: () => get('/performance/actions', { ...filter }),
  });

export const useReasons = () =>
  useQuery<Reason[]>({ queryKey: [...ROOT, 'reasons'], queryFn: () => get('/performance/reasons') });

export const useBelow = (goalId: string) =>
  useQuery<BelowGoal>({ queryKey: [...ROOT, 'hand-down', goalId], queryFn: () => get(`/performance/goals/${goalId}/hand-down`) });

/** The sales targets or approved budgets that fit a goal, also one that is not saved yet. */
export const useExistingTargets = (q: { level: Level; ownerId?: string; periodType: PeriodType; date: string; kpiId: string; scope: 'people' | 'company'; filters: Partial<Record<FilterKey, string>> }, enabled: boolean) =>
  useQuery<ExistingTarget[]>({
    queryKey: [...ROOT, 'existing-targets', q],
    enabled,
    queryFn: () => {
      const { filters, ...rest } = q;
      return get('/performance/existing-targets', { ...rest, ...filters });
    },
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

/** Asked again whenever the list is opened: roles also change under Staff, and by other people. */
export const useRolePermissions = () =>
  useQuery<RolePermissions[]>({ queryKey: [...ROOT, 'permissions'], queryFn: () => get('/performance/permissions'), staleTime: 0 });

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

export type ScorecardCommand = 'submit' | 'withdraw' | 'cancel' | 'refresh' | 'reopen' | 'end-early';

export const useScorecardCommand = () =>
  useScorecardWrite(async ({ id, command, version, reason }: { id: string; command: ScorecardCommand; version: number; reason?: string }) =>
    (await api.post<Scorecard>(`/performance/scorecards/${id}/${command}`, command === 'refresh' ? undefined
      : { version, ...(reason ? { reason } : {}) })).data);

export const useSaveEvaluation = () =>
  useScorecardWrite(async ({ id, ...body }: {
    id: string; version: number; summary: string | null;
    goals: { goalId: string; reasonId: string | null; explanation: string | null; noActionNote: string | null }[];
  }) => (await api.put<Scorecard>(`/performance/scorecards/${id}/evaluation`, body)).data);

export const useSubmitEvaluation = () =>
  useScorecardWrite(async ({ id, version }: { id: string; version: number }) =>
    (await api.post<Scorecard>(`/performance/scorecards/${id}/evaluation/submit`, { version })).data);

export const useSaveOwnerComment = () =>
  useScorecardWrite(async ({ id, comment }: { id: string; comment: string | null }) =>
    (await api.put<Scorecard>(`/performance/scorecards/${id}/evaluation/comment`, { comment })).data);

export const useHandDown = () =>
  useScorecardWrite(async ({ goalId, targets }: { goalId: string; targets: { level: Level; ownerId: string; target: string; weight: string | null }[] }) =>
    (await api.post<Scorecard>(`/performance/goals/${goalId}/hand-down`, { targets })).data);

/** The same goals for the following period: a new draft, or the scorecard that exists already (LIF-7). */
export function useNextPeriod() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) =>
      (await api.post<{ id: string; created: boolean; skipped: { name: string; reason: string }[] }>(`/performance/scorecards/${id}/next-period`)).data,
    onSuccess: () => refreshAll(qc),
  });
}

function useActionWrite<V>(send: (v: V) => Promise<CorrectiveAction>) {
  const qc = useQueryClient();
  return useMutation({ mutationFn: send, onSuccess: () => qc.invalidateQueries({ queryKey: ROOT }) });
}

export const useCreateAction = () =>
  useActionWrite(async (body: { goalId: string; title: string; ownerId: string; dueDate: string }) =>
    (await api.post<CorrectiveAction>('/performance/actions', body)).data);

export const useChangeAction = () =>
  useActionWrite(async ({ id, ...body }: { id: string; title?: string; ownerId?: string; dueDate?: string; status?: ActionStatus; note?: string }) =>
    (await api.patch<CorrectiveAction>(`/performance/actions/${id}`, body)).data);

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

export const useAttachEntryFile = () =>
  useEntryWrite(async ({ goalId, id, file }: { goalId: string; id: string; file: File }) => {
    const form = new FormData();
    form.append('file', file);
    return (await api.post<EntryList>(`/performance/goals/${goalId}/entries/${id}/file`, form, { headers: { 'Content-Type': 'multipart/form-data' } })).data;
  });

export const useRemoveEntryFile = () =>
  useEntryWrite(async ({ goalId, id }: { goalId: string; id: string }) =>
    (await api.delete<EntryList>(`/performance/goals/${goalId}/entries/${id}/file`)).data);

/** The address of the file beside an entry; it works for one hour. */
export async function entryFileUrl(goalId: string, id: string): Promise<string> {
  const { url } = await get<{ url: string }>(`/performance/goals/${goalId}/entries/${id}/file`);
  return `${resolveAssetUrl(url)}&inline=true`;
}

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

export const useSaveReasons = () =>
  useSetupWrite('reasons', async (reasons: { id?: string; name: string; isActive: boolean }[]) =>
    (await api.put<Reason[]>('/performance/reasons', { reasons })).data);

export const useSaveApprovalGrid = () =>
  useSetupWrite('approval-setup', async (cells: { level: Level; entityType: ApprovalDocument; steps: Omit<GridStep, 'name'>[] }[]) =>
    (await api.put<ApprovalGrid>('/performance/approval-setup', { cells })).data);

/** What roles may do here. The person who saves may have changed their own rights, so those are read again as well. */
export function useSaveRolePermissions() {
  const qc = useQueryClient();
  const setPermissions = useAuthStore((s) => s.setPermissions);
  return useMutation({
    mutationFn: async (roles: RoleChange[]) => {
      const { data: saved } = await api.patch<RolePermissions[]>('/performance/permissions', { roles });
      return { saved, own: await ownPermissions() };
    },
    onSuccess: ({ saved, own }) => {
      qc.setQueryData([...ROOT, 'permissions'], saved);
      if (own) setPermissions(own);
      return Promise.all([refreshAll(qc), qc.invalidateQueries({ queryKey: ['staff'] })]);
    },
  });
}

export function useSaveKpi() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, form }: { id?: string; form: KpiForm }) =>
      (id ? await api.patch<Kpi>(`/performance/kpis/${id}`, form) : await api.post<Kpi>('/performance/kpis', form)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ROOT }),
  });
}
