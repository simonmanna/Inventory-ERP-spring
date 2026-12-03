import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect } from 'react';
import { api } from '@/lib/api';
import { openTicketStream } from '@/features/pos/realtime';

/** Loss prevention (ADR-S077): cases raised by reconciliation, the rules behind them, runs and reports. */
export type Severity = 'info' | 'warning' | 'critical';
export type CaseState = 'open' | 'reviewing' | 'escalated' | 'closed';
export type Outcome = 'explained' | 'confirmed_variance' | 'false_alarm' | 'inconclusive';
type Num = number | string | null;

export const OUTCOMES: Outcome[] = ['explained', 'confirmed_variance', 'false_alarm', 'inconclusive'];
export const CAUSE_CODES = [
  'spillage', 'breakage', 'complimentary', 'staff_drink', 'unrecorded_sale', 'bottle_transfer', 'measurement_error',
  'unexplained', 'remake', 'waste', 'late_sync', 'training',
] as const;

export interface Paged<T> {
  data: T[];
  meta: { page: number; pageSize: number; total: number; totalPages: number };
}

export interface LpCase {
  id: string;
  caseNumber: string;
  engine: string;
  ruleCode: string;
  branchId: string;
  businessDate: string;
  title: string;
  severity: Severity;
  state: CaseState;
  outcome: Outcome | null;
  causeCode: string | null;
  subjectType: string | null;
  subjectId: string | null;
  subjectName: string | null;
  assigneeId: string | null;
  assigneeName: string | null;
  exposureAmount: Num;
  exposureMethod: string | null;
  openedAt: string;
  closedAt: string | null;
  closedBy: string | null;
  /** AI-2 workflow. */
  acknowledgedAt?: string | null;
  acknowledgedBy?: string | null;
  dueAt?: string | null;
  slaBreachedAt?: string | null;
  confirmedLoss?: Num;
  recoveredAmount?: Num;
  currency?: string | null;
}

export interface Finding {
  id: string;
  runId: string;
  ruleCode: string;
  fingerprint: string;
  severity: Severity;
  title: string;
  subjectId: string | null;
  expected: Num;
  observed: Num;
  delta: Num;
  unit: string | null;
  exposureAmount: Num;
  exposureMethod: string | null;
  detail: Record<string, unknown>;
  status: 'active' | 'superseded';
  createdAt: string;
  caseId?: string | null;
  caseNumber?: string | null;
  caseState?: CaseState | null;
}

export interface LedgerEvent {
  id: string;
  type: string;
  source: string;
  occurredAt: string;
  evidenceLevel: string;
  evidenceSource: string;
  observationStatus: string;
  payload: Record<string, unknown>;
}

export interface TimelineEntry {
  id: string;
  kind: string;
  actorId: string | null;
  actorName: string | null;
  note: string | null;
  data: Record<string, unknown>;
  createdAt: string;
}

export interface CaseDetail extends LpCase {
  findings: Finding[];
  events: LedgerEvent[];
  timeline: TimelineEntry[];
}

export interface Rule {
  code: string;
  engine: string;
  title: string;
  enabled: boolean;
  severity: Severity;
  params: Record<string, Num>;
  defaults: { enabled: boolean; severity: Severity; params: Record<string, Num> };
  finalOnly: boolean;
  version: number;
  customized: boolean;
  configured: boolean;
}

export interface RuleInput {
  enabled: boolean;
  severity: Severity;
  params: Record<string, number | null>;
}

export interface Run {
  id: string;
  windowId: string;
  engine: string;
  engineVersion: string;
  branchId: string;
  businessDate: string;
  trigger: string;
  isFinal: boolean;
  inputCount: number;
  findingCount: number;
  supersedesRunId: string | null;
  createdAt: string;
  /** LP2: a camera window was not fully observed (a vision gap, or past the agent's watermark). */
  observationGap?: boolean;
}

export interface RunComparison {
  from: Run;
  to: Run;
  added: Finding[];
  removed: Finding[];
  changed: { fingerprint: string; before: Finding; after: Finding }[];
  unchanged: number;
  configChanged: boolean;
  inputChanged: boolean;
}

export interface Dashboard {
  totals: {
    open: number; notStarted: number; reviewing: number; escalated: number; critical: number; exposure: Num;
    oldestOpenedAt: string | null;
  };
  byEngine: { engine: string; cases: number }[];
  byRule: { ruleCode: string; title: string; cases: number }[];
  byBranch: { branchId: string; branchName: string | null; cases: number }[];
  trend: { day: string; cases: number; confirmed: number }[];
  /** Optional so an older API still type-checks; AI-0 (ADR-S102) always sends it. */
  freshness?: Freshness;
  disclaimer: string;
}

export type FreshnessState = 'no_data' | 'replay_only' | 'stale' | 'live';
export type SourceStatus = 'live' | 'recent' | 'stale' | 'replay';

/** Where the dashboard's figures come from and how fresh each source is (AI-0, ADR-S102). */
export interface Freshness {
  state: FreshnessState;
  message: string;
  checkedAt: string;
  sources: {
    source: string; kind: 'pos' | 'edge' | 'external'; replay: boolean; status: SourceStatus;
    lastOccurredAt: string | null; lastIngestedAt: string | null; events: number; ingested24h: number; backfilled: number;
  }[];
  agents: { active: number; online: number; lastHeartbeatAt: string | null };
  lastRunAt: string | null;
}

export interface Summary {
  generated: number; reviewed: number; closed: number; closedAutomatically: number; explained: number;
  confirmedVariance: number; falseAlarm: number; inconclusive: number; escalated: number;
  medianHoursToReview: Num; medianHoursToClose: Num;
}

export interface Performance {
  from: string;
  to: string;
  summary: Summary;
  previous: { from: string; to: string; summary: Summary };
  byEngine: { engine: string; cases: number; confirmed: number; falseAlarm: number }[];
  byRule: { ruleCode: string; title: string; cases: number; confirmed: number; falseAlarm: number; exposure: Num; exposureMethod: string | null }[];
  byBranch: { branchId: string; branchName: string | null; cases: number; confirmed: number }[];
  byCause: { causeCode: string; cases: number }[];
  disclaimer: string;
}

export interface CashierRow {
  subjectId: string; subjectName: string | null; cases: number; open: number; confirmed: number; explained: number;
  falseAlarm: number; rules: string[]; exposure: Num;
}

export interface BarRow {
  productId: string; productName: string | null; lines: number; varianceMl: Num; shortageMl: Num; soldMl: Num;
  withoutCause: number;
}

export type Filters = Record<string, string | number | undefined>;

const KEY = ['loss-prevention'] as const;
const BASE = '/loss-prevention';
const idem = () => ({ headers: { 'Idempotency-Key': crypto.randomUUID() } });

/** `refetchInterval` (ms) keeps a live screen moving; off by default. */
export const useLpDashboard = (refetchInterval?: number) => useQuery({
  queryKey: [...KEY, 'dashboard'],
  refetchInterval,
  queryFn: async () => (await api.get<Dashboard>(`${BASE}/dashboard`)).data,
});

export const useLpCases = (filters: Filters, refetchInterval?: number) => useQuery({
  queryKey: [...KEY, 'cases', filters],
  refetchInterval,
  queryFn: async () => (await api.get<Paged<LpCase>>(`${BASE}/cases`, { params: filters })).data,
});

export const useLpCase = (id: string | null) => useQuery({
  queryKey: [...KEY, 'case', id],
  enabled: !!id,
  queryFn: async () => (await api.get<CaseDetail>(`${BASE}/cases/${id}`)).data,
});

/** A review step on a case: `action` is the last path segment (assign, notes, start-review, escalate, close, reopen). */
export const useLpCaseAction = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (v: { id: string; action: string; body?: Record<string, unknown> }) =>
      (await api.post<LpCase>(`${BASE}/cases/${v.id}/${v.action}`, v.body ?? {})).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: KEY }),
  });
};

export const useLpRules = () => useQuery({
  queryKey: [...KEY, 'rules'],
  queryFn: async () => (await api.get<Rule[]>(`${BASE}/rules`)).data,
});

export const useSaveLpRule = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (v: { code: string; body: RuleInput }) =>
      (await api.put<Rule>(`${BASE}/rules/${v.code}`, v.body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: [...KEY, 'rules'] }),
  });
};

export const useLpRuns = (filters: Filters) => useQuery({
  queryKey: [...KEY, 'runs', filters],
  queryFn: async () => (await api.get<Paged<Run>>(`${BASE}/runs`, { params: filters })).data,
});

export const useLpRunComparison = (from: string | null, to: string | null) => useQuery({
  queryKey: [...KEY, 'compare', from, to],
  enabled: !!from && !!to,
  queryFn: async () => (await api.get<RunComparison>(`${BASE}/runs/${from}/compare/${to}`)).data,
});

export const useLpReplay = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { engine: string; from: string; to: string }) =>
      (await api.post<{ windows: number; findings: number }>(`${BASE}/runs/replay`, body, idem())).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: KEY }),
  });
};

/** Sweep this ERP's records into the ledger and run what is due, now instead of on the schedule. */
export const useLpSync = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async () => (await api.post<{ windowsReconciled: number }>(`${BASE}/projection/run`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: KEY }),
  });
};

export const useLpPerformance = (filters: Filters) => useQuery({
  queryKey: [...KEY, 'performance', filters],
  queryFn: async () => (await api.get<Performance>(`${BASE}/reports/performance`, { params: filters })).data,
});

export const useLpByCashier = (filters: Filters) => useQuery({
  queryKey: [...KEY, 'by-cashier', filters],
  queryFn: async () => (await api.get<{ rows: CashierRow[] }>(`${BASE}/reports/by-cashier`, { params: filters })).data,
});

export const useLpBarVariance = (filters: Filters) => useQuery({
  queryKey: [...KEY, 'bar-variance', filters],
  queryFn: async () => (await api.get<{ rows: BarRow[] }>(`${BASE}/reports/bar-variance`, { params: filters })).data,
});

// ------------------------------------------------------------------ AI-1 (ADR-S102)

export type RiskLevel = 'insufficient_data' | 'low' | 'medium' | 'high';
export interface RiskContribution {
  metric: string;
  incidents: number;
  rate?: string;
  peerMedian?: string;
  z?: string;
  weight?: string;
  contribution?: string;
  eventIds: string[];
}
export interface RiskRow {
  id: string;
  branchId: string;
  subjectId: string;
  subjectName: string | null;
  peerGroup: string;
  opportunities: number;
  score: string | null;
  level: RiskLevel;
  contributions: RiskContribution[];
  policyVersion: string;
  computedAt: string;
}
export interface RiskList { from: string; to: string; rows: RiskRow[]; computedAt: string | null; policyVersion: string; note: string }

export const useLpRisk = (filters: Filters, enabled = true) => useQuery({
  queryKey: [...KEY, 'risk', filters],
  enabled,
  queryFn: async () => (await api.get<RiskList>(`${BASE}/risk`, { params: filters })).data,
});

export const useComputeLpRisk = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { from?: string; to?: string; branchId?: string; minOpportunities?: number }) =>
      (await api.post<{ assessed: number }>(`${BASE}/risk/compute`, body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: [...KEY, 'risk'] }),
  });
};

export interface RulePerformanceRow {
  ruleCode: string;
  title: string;
  engine: string | null;
  total: number;
  confirmed: number;
  falseAlarm: number;
  explained: number;
  inconclusive: number;
  open: number;
  unreviewed: number;
  adjudicated: number;
  precision: string | null;
  noisy: boolean;
  advice: string | null;
}

export const useLpRulePerformance = (filters: Filters) => useQuery({
  queryKey: [...KEY, 'rule-performance', filters],
  queryFn: async () => (await api.get<{ rows: RulePerformanceRow[]; note: string; minAdjudicated: number }>(
    `${BASE}/rules/performance`, { params: filters })).data,
});

/**
 * AI-2: live signals for AI Operations. The stream says only that something changed; every list refetches through
 * its own permission-checked route. The 30 s polls stay as the fallback.
 */
export function useLpLiveUpdates(enabled: boolean) {
  const qc = useQueryClient();
  useEffect(() => {
    if (!enabled) return undefined;
    const handle = openTicketStream('/loss-prevention/stream', {}, {
      onMessage: (msg) => { if (msg?.type === 'changed') void qc.invalidateQueries({ queryKey: KEY }); },
      onReconnect: () => { void qc.invalidateQueries({ queryKey: KEY }); },
    }, '/loss-prevention/stream-ticket');
    return () => handle.close();
  }, [enabled, qc]);
}

// ------------------------------------------------------------------ AI-4 (ADR-S102), shadow mode

export interface Compliance {
  from: string; to: string; eligible: number; matched: number; unmatched: number;
  coverage: string | null; minCoverage: string; status: 'ok' | 'insufficient_coverage'; compliance: string | null;
}
export interface CorrelationComparison { agree: number; onlyCorrelation: string[]; onlyEngine: string[]; note: string }

export const useLpCompliance = (filters: Filters, enabled = true) => useQuery({
  queryKey: [...KEY, 'compliance', filters],
  enabled,
  queryFn: async () => (await api.get<Compliance>(`${BASE}/correlation/compliance`, { params: filters })).data,
});

export const useLpCorrelationComparison = (filters: Filters, enabled = true) => useQuery({
  queryKey: [...KEY, 'correlation-compare', filters],
  enabled,
  queryFn: async () => (await api.get<CorrelationComparison>(`${BASE}/correlation/compare`, { params: filters })).data,
});

/** AI-4 replay regression (ADR-S102 §8): evidence for a switch-over; engines do not read correlations either way. */
export type ReplayVerdict = 'pass' | 'fail' | 'no_data';
export interface ReplayDay {
  branchId: string; businessDate: string; status: 'identical' | 'differs' | 'not_correlated';
  findings: number; observations: number; onlyEngine: string[]; onlyCorrelation: string[]; storedDrift: boolean;
  salesAtCameraTills: number; salesCovered: number;
}
export interface ReplayRun {
  id: string; branchId: string | null; fromDate: string; toDate: string; verdict: ReplayVerdict; days: number;
  identicalDays: number; differingDays: number; notCorrelatedDays: number; observations: number;
  engineVersion: string; policyVersion: string; createdAt: string; result?: ReplayDay[]; note?: string;
}

export const useLpReplayRuns = (enabled = true) => useQuery({
  queryKey: [...KEY, 'correlation-replays'],
  enabled,
  queryFn: async () => (await api.get<{ rows: ReplayRun[] }>(`${BASE}/correlation/replay`)).data.rows,
});

export const useRunLpReplay = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (v: { from: string; to: string; branchId?: string }) =>
      (await api.post<ReplayRun>(`${BASE}/correlation/replay`, v)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: [...KEY, 'correlation-replays'] }),
  });
};

// ------------------------------------------------------------------ AI-5 (ADR-S102), operations

export interface ServiceTimeRow {
  station: string; hour: number | null; tickets: number;
  prepP50Seconds: string | null; prepP90Seconds: string | null; serveP50Seconds: string | null; serveP90Seconds: string | null;
}
export interface BranchRow {
  branchId: string; name: string | null; sales: number; total: string; averageTicket: string | null;
  voidsPer100: string | null; refundsPer100: string | null; noSalesPer100: string | null;
  openCases: number; slaBreaches: number; confirmedLoss: string | null;
}
export interface StaffingRow { hour: number; peopleIn: string; staffHours: number; sales: number; peoplePerStaff: string | null; advice: string | null }
export interface AbandonmentRow {
  zoneId: string; name: string; tillId: string; waits: number; served: number; abandoned: number;
  incomplete: number; duplicates: number; abandonmentRate: string | null; coverage: string | null;
}
export interface BriefingItem { kind: string; severity: 'info' | 'warning' | 'critical'; text: string; link: string }

const opsQuery = <T,>(path: string, filters: Filters) => ({
  queryKey: [...KEY, 'operations', path, filters],
  queryFn: async () => (await api.get<T>(`${BASE}/operations/${path}`, { params: filters })).data,
});

export const useLpServiceTimes = (f: Filters) => useQuery(opsQuery<{ rows: ServiceTimeRow[] }>('service-times', f));
export const useLpBranches = (f: Filters) => useQuery(opsQuery<{ rows: BranchRow[] }>('branches', f));
export const useLpStaffing = (f: Filters) =>
  useQuery(opsQuery<{ rows: StaffingRow[]; status: 'ok' | 'insufficient_data'; days: number; note: string }>('staffing', f));
export const useLpAbandonment = (f: Filters) => useQuery(opsQuery<{ rows: AbandonmentRow[]; note: string }>('abandonment', f));
export const useLpBriefing = (f: Filters) =>
  useQuery(opsQuery<{ businessDate: string; items: BriefingItem[]; note: string }>('briefing', f));

// ------------------------------------------------------------------ AI-6 (ADR-S102), read-only assistant

export interface AssistantSettings {
  enabled: boolean; provider: 'anthropic' | 'openai_compatible'; baseUrl: string | null; model: string | null;
  keyConfigured: boolean; defaultModel: string; note: string;
}
export interface AssistantDraft {
  kind: string; status: 'ok' | 'rejected' | 'refused' | 'error'; text: string | null; citedIds: string[];
  message: string | null; disclaimer: string;
}

export const useLpAssistantSettings = (enabled = true) => useQuery({
  queryKey: [...KEY, 'assistant-settings'],
  enabled,
  queryFn: async () => (await api.get<AssistantSettings>(`${BASE}/assistant/settings`)).data,
});

export const useSaveLpAssistantSettings = () => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { enabled?: boolean; provider?: string; baseUrl?: string; model?: string; apiKey?: string }) =>
      (await api.put<AssistantSettings>(`${BASE}/assistant/settings`, body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: [...KEY, 'assistant-settings'] }),
  });
};

export const useLpAssistantDraft = () => useMutation({
  mutationFn: async (req: { caseId: string } | { date?: string; branchId?: string }) =>
    'caseId' in req
      ? (await api.post<AssistantDraft>(`${BASE}/assistant/cases/${req.caseId}/narrative`)).data
      : (await api.post<AssistantDraft>(`${BASE}/assistant/summary`, req)).data,
});
