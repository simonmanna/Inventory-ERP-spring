import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { BY_VIEW_ORDER } from '@/features/products/api';
import { api } from '@/lib/api';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import type { UnitAwareProduct } from '@/features/products/units';
import { tx } from '@/lib/i18n/tx';
import { useDebouncedValue } from '@/lib/use-debounced-value';

// ---- Types (CRM sales suite, ADR-S010) ----

export type DealKind = 'lead' | 'opportunity';
export type DealStatus = 'open' | 'won' | 'lost';
export type ActivityState = 'overdue' | 'today' | 'planned' | 'none';
export type PlannedType = 'call' | 'email' | 'meeting' | 'task' | 'note';
export type QuoteStatus =
  | 'draft' | 'pending_approval' | 'approved' | 'sent' | 'accepted' | 'rejected' | 'expired' | 'cancelled' | 'converted';
export type Color =
  | 'slate' | 'sky' | 'blue' | 'indigo' | 'violet' | 'pink' | 'rose' | 'orange' | 'amber' | 'lime' | 'emerald' | 'teal';

export const COLORS: Color[] = ['slate', 'sky', 'blue', 'indigo', 'violet', 'pink', 'rose', 'orange', 'amber', 'lime', 'emerald', 'teal'];

export interface Stage {
  id: string;
  name: string;
  sequence: number;
  probability: number;
  isWon: boolean;
  fold: boolean;
  color: Color;
  requirements: string | null;
  legacyStage: string;
  teamId: string | null;
  rottingDays: number | null;
  isActive: boolean;
  openCount?: number;
  /** Stage rules (T2b): fields a deal needs before entering, and an optional follow-up for the owner. */
  requiredFields?: string[];
  followUpType?: 'call' | 'email' | 'meeting' | 'task' | null;
  followUpTitle?: string | null;
  followUpDays?: number | null;
}

/** An HR employee who may sit on a sales team (active, with a login). */
export interface TeamEmployee {
  employeeId: string;
  userId: string;
  employeeCode: string;
  name: string;
  employmentStatus: string;
  departmentId: string | null;
  departmentName: string | null;
  positionName: string | null;
  branchId: string | null;
  branchName: string | null;
  eligible: boolean;
}

/** A team leader / member with the HR employee behind the login (null for a user who is not an employee). */
export interface TeamMember {
  userId: string;
  name: string;
  employee: TeamEmployee | null;
  eligible: boolean;
}

export interface Team {
  id: string;
  name: string;
  leaderId: string | null;
  memberIds: string[];
  monthlyTarget: number;
  color: Color;
  isActive: boolean;
  departmentId?: string | null;
  branchId?: string | null;
  departmentName?: string | null;
  branchName?: string | null;
  members?: TeamMember[];
  leader?: TeamMember | null;
  notEligibleCount?: number;
}

export interface TeamCandidates {
  employees: TeamEmployee[];
  departments: Array<{ id: string; code: string; name: string }>;
  branches: Array<{ id: string; code: string; name: string }>;
}

export interface Tag { id: string; name: string; color: Color }
export interface Lookup { id: string; name: string; isActive: boolean }
export interface CrmUserRef { id: string; email: string; name: string }

export interface CrmSettings {
  quoteMaxDiscountPercent: number;
  quoteApprovalAmount: number;
  creditCheck: boolean;
  quoteValidityDays: number;
  defaultQuoteTerms: string | null;
  autoWinOnConversion: boolean;
  /** Quotations offer product images: an Image column each user can show or hide, also on print and PDF. */
  quoteLineImages?: boolean;
  /** Email compose defaults; placeholders {number} {customer} {validUntil} {total} {company} {link}. */
  quoteEmailSubject?: string | null;
  quoteEmailBody?: string | null;
  /** Remind the owner this many days before an open offer expires (0 = off). */
  quoteExpiryReminderDays?: number;
  /** What an online acceptance starts. */
  quoteOnlineAcceptAction?: 'none' | 'sales_order' | 'proforma';
  assignmentMode: 'manual' | 'round_robin' | 'least_loaded';
  assignmentPool: string[];
  rottingDays: number;
  useLeads: boolean;
}

export interface CrmLookups {
  stages: Stage[];
  teams: Team[];
  tags: Tag[];
  sources: Lookup[];
  lostReasons: Lookup[];
  competitors?: Lookup[];
  /** Marketing campaigns a lead or opportunity can belong to (ADR-S109). */
  campaigns?: Array<{ id: string; name: string; code: string; status: string }>;
  users: CrmUserRef[];
  settings: CrmSettings;
}

export interface NextActivity { id: string; title: string; type: PlannedType; dueAt: string }

export interface Opportunity {
  id: string;
  kind: DealKind;
  name: string;
  /** Goes up on every change; sent back on edit so a stale save is refused (409). */
  version?: number;
  partnerId: string | null;
  partnerName: string | null;
  contactId: string | null;
  contactName: string | null;
  companyName: string | null;
  email: string | null;
  phone: string | null;
  city: string | null;
  country: string | null;
  ownerId: string | null;
  ownerName: string | null;
  teamId: string | null;
  stageId: string | null;
  stageName: string | null;
  legacyStage: string;
  status: DealStatus;
  amount: number;
  currencyCode: string;
  probability: number;
  probabilityOverride: number | null;
  priority: number;
  tagIds: string[];
  sourceId: string | null;
  campaignId?: string | null;
  lostReasonId: string | null;
  lostNote: string | null;
  expectedClose: string | null;
  createdAt: string;
  updatedAt: string;
  stageChangedAt: string;
  wonAt: string | null;
  lostAt: string | null;
  convertedAt: string | null;
  notes: string | null;
  quotationCount: number;
  activityState: ActivityState;
  daysInStage: number;
  rotting: boolean;
  weightedAmount: number;
  nextActivity: NextActivity | null;
  competitorId?: string | null;
  forecastCategory?: ForecastCategory | null;
}

/** CRM enhancements T3b. */
export type ForecastCategory = 'pipeline' | 'best_case' | 'commit' | 'omitted';
export const FORECAST_LABEL: Record<ForecastCategory, string> = {
  commit: tx('Commit'), best_case: tx('Best case'), pipeline: tx('Pipeline'), omitted: tx('Omitted'),
};
export interface DealLine {
  id?: string;
  productId: string | null;
  variantId?: string | null;
  description: string;
  quantity: number;
  unitPrice: number;
  discountPercent: number;
  lineTotal?: number;
  productName?: string | null;
  productCode?: string | null;
  variantName?: string | null;
  taxId?: string | null;
  taxInclusive?: boolean | null;
}
export interface DealContact { contactId: string; role: string | null; name: string | null; email: string | null; phone: string | null; position: string | null; partnerId: string | null; partnerName: string | null }
export interface EmailTemplate { id: string; name: string; subject: string; body: string; isActive: boolean; updatedAt: string }

export interface PartnerLite {
  id: string;
  code: string;
  name: string;
  email: string | null;
  phone: string | null;
  creditLimit: number;
  creditHold: boolean;
  isCustomer: boolean;
  contacts: Array<{ id: string; firstName: string; lastName: string | null; position: string | null; email: string | null; phone: string | null; isPrimary: boolean }>;
}

export interface PlannedActivity {
  id: string;
  type: PlannedType;
  title: string;
  body: string | null;
  status: string;
  outcome: string | null;
  dueAt: string | null;
  remindAt: string | null;
  duration: number | null;
  completedAt: string | null;
  dealId: string | null;
  partnerId: string | null;
  assignedToId: string | null;
  assignedToName: string | null;
  dealName?: string | null;
  dealKind?: DealKind | null;
  partnerName?: string | null;
  state?: 'overdue' | 'today' | 'planned' | 'done';
}

export interface OpportunityDetail extends Opportunity {
  partner: PartnerLite | null;
  quotations: Array<{ id: string; number: string; status: QuoteStatus; total: number; currencyCode: string; issueDate: string; validUntil: string | null; convertedType?: string | null; convertedId?: string | null; convertedNumber?: string | null }>;
  /** Sales orders that came out of this opportunity. */
  salesOrders?: SalesOrderLite[];
  plannedActivities: PlannedActivity[];
  stageDurations: Array<{ stageId: string; seconds: number }>;
  lines?: DealLine[];
  contacts?: DealContact[];
}

export interface TimelineItem {
  id: string;
  source: 'activity' | 'stage' | 'audit';
  at: string;
  userName: string | null;
  type?: string;
  title?: string;
  body?: string | null;
  status?: string;
  outcome?: string | null;
  fromStage?: string | null;
  toStage?: string | null;
  fromStatus?: string | null;
  toStatus?: string;
  secondsInStage?: number | null;
  action?: string;
  newValues?: Record<string, unknown> | null;
}

export interface Paged<T, X = Record<string, number>> {
  data: T[];
  meta: { page: number; pageSize: number; total: number; totalPages: number };
  totals?: X;
}

export interface KanbanColumn {
  stage: Stage;
  count: number;
  amount: number;
  activity: Record<ActivityState, number>;
  items: Opportunity[];
}

export interface GroupRow { key: string | null; label: string | null; count: number; amount: number; weighted: number }

/** Sales users work through /sales/quotations, which needs no CRM switch; CRM-only roles keep the facade. */
export const quoteBase = () => (useAuthStore.getState().hasPermission(PERMISSIONS.sales.quotationRead) ? '/sales/quotations' : '/crm/quotations');

/** Screen (not API) path for quotations: /crm/quotations for CRM users, /sales/quotations for sales-only users. */
export const quoteUi = () => (useAuthStore.getState().hasPermission(PERMISSIONS.crm.quotationRead) ? '/crm/quotations' : '/sales/quotations');

/** May the user open / create quotations through either the CRM or the sales permissions? */
export const canReadQuotes = (has: (p: string) => boolean) => has(PERMISSIONS.crm.quotationRead) || has(PERMISSIONS.sales.quotationRead);
export const canWriteQuotes = (has: (p: string) => boolean) => has(PERMISSIONS.crm.quotationWrite) || has(PERMISSIONS.sales.quotationWrite);

export interface QuoteLine {
  id?: string;
  /** Section heading or free note row between priced lines (no amounts); null for a priced line. */
  displayType?: 'line_section' | 'line_note' | null;
  leadTimeDays?: number | null;
  productId: string | null;
  variantId?: string | null;
  variantName?: string | null;
  uomId?: string | null;
  productName?: string | null;
  /** Signed URL of the product image; only while the organization shows images on quotations. */
  productImage?: string | null;
  productCode?: string | null;
  description: string;
  quantity: number;
  listPrice?: number;
  unitPrice: number;
  discountPercent: number;
  priceSource?: 'list' | 'rule' | 'customer' | 'manual';
  taxId: string | null;
  taxName?: string | null;
  taxInclusive?: boolean;
  lineSubtotal?: number;
  lineTax?: number;
  lineTotal?: number;
  /** Optional product: shown to the customer, counted only when taken. */
  isOptional?: boolean;
  /** Size of a line sold by size (ADR-S066). */
  pieces?: number | null;
  length?: number | null;
  width?: number | null;
  height?: number | null;
  stock?: { onHand: number; reserved: number; available: number; sufficient: boolean } | null;
}

export interface CreditInfo {
  creditLimit: number;
  creditHold: boolean;
  openReceivables: number;
  overdueReceivables: number;
  headroom: number | null;
  exceeded: boolean;
  /** Owed from before the company moved to this ERP and in no other figure until that move is finished; absent without any. */
  oldDebts?: number;
}

/** The site measurements a quotation was made from (ADR-S111). */
export interface QuoteMeasurement {
  sheetId: string; sheetNumber: string; versionNo: number; newerVersionNo: number | null; alternativeName: string | null; printSizes: boolean;
  differences: Array<{ group: string; measured: number; billBy: 'area' | 'length'; quoted: number | null }>;
  others: Array<{ id: string; number: string; status: QuoteStatus; alternativeName: string | null }>;
}

export interface Quotation {
  id: string;
  measurement?: QuoteMeasurement;
  /** The organization shows product images on quotations (sales setting). */
  lineImages?: boolean;
  internalNotes?: string | null;
  branchId?: string | null;
  paymentTermId?: string | null;
  deliveryAddress?: string | null;
  /** Promised delivery date; becomes the sales order's commitment date. */
  commitmentDate?: string | null;
  lostReasonId?: string | null;
  siteId?: string | null;
  agreementId?: string | null;
  exchangeRate?: number | null;
  orderDiscountPercent?: number | null;
  orderDiscountAmount?: number | null;
  /** Days of validity left on the business calendar (negative: past its date; null: no date). */
  validityDaysLeft?: number | null;
  number: string;
  revision: number;
  dealId: string | null;
  dealName: string | null;
  partnerId: string;
  partnerName: string | null;
  contactId: string | null;
  ownerId: string | null;
  ownerName: string | null;
  status: QuoteStatus;
  issueDate: string;
  validUntil: string | null;
  currencyCode: string;
  subtotal: number;
  discountTotal: number;
  taxAmount: number;
  total: number;
  maxDiscountPercent: number;
  notes: string | null;
  terms: string | null;
  approvalReasons: string[];
  rejectionReason: string | null;
  /** Set when the customer declined (status rejected): changes need a new revision, not an in-place edit. */
  declinedAt?: string | null;
  approvedAt: string | null;
  sentAt: string | null;
  acceptedAt: string | null;
  convertedType: 'sales_order' | 'order' | 'proforma' | null;
  convertedId: string | null;
  convertedNumber: string | null;
  createdById: string | null;
  createdAt: string;
  lines?: QuoteLine[];
  credit?: CreditInfo | null;
  canApprove?: boolean;
}

export interface QuoteRevision { id: string; revision: number; status: QuoteStatus; total: number; reason: string | null; createdById: string | null; createdAt: string; snapshot: Record<string, unknown> & { lines?: QuoteLine[] } }
export interface QuoteTemplate { id: string; name: string; description: string | null; notes: string | null; terms: string | null; lineCount: number; createdAt: string; lines?: Array<Record<string, unknown>> }
export type QuoteTotals = { count: number; total: number; byCurrency?: Array<{ currencyCode: string; count: number; total: number }> };

export interface PriceRule {
  id: string;
  name: string;
  partnerId: string | null;
  partnerName?: string | null;
  partnerCategoryId: string | null;
  partnerCategoryName?: string | null;
  productId: string | null;
  productName?: string | null;
  productCategoryId: string | null;
  productCategoryName?: string | null;
  minQuantity: number;
  kind: 'fixed_price' | 'discount_percent';
  value: number;
  validFrom: string | null;
  validTo: string | null;
  priority: number;
  isActive: boolean;
  notes: string | null;
}

export interface ResolvedPrice {
  productId: string;
  quantity: number;
  listPrice: number;
  unitPrice: number;
  discountPercent: number;
  netPrice: number;
  source: 'list' | 'rule' | 'customer';
  ruleName: string | null;
  taxId: string | null;
  taxInclusive: boolean;
  description: string;
}

export interface SavedFilter { id: string; userId: string; scope: string; name: string; filters: Record<string, string>; shared: boolean; isDefault: boolean }

// ---- Labels ----

export const QUOTE_STATUS_LABEL: Record<QuoteStatus, string> = {
  draft: tx('Draft'),
  pending_approval: tx('Awaiting approval'),
  approved: tx('Approved'),
  sent: tx('Sent'),
  accepted: tx('Accepted'),
  rejected: tx('Rejected'),
  expired: tx('Expired'),
  cancelled: tx('Cancelled'),
  converted: tx('Converted'),
};

export const ACTIVITY_TYPE_LABEL: Record<PlannedType, string> = {
  call: tx('Call'),
  email: tx('Email'),
  meeting: tx('Meeting'),
  task: tx('To-do'),
  note: tx('Note'),
};

export const STATUS_LABEL: Record<DealStatus, string> = { open: tx('Open'), won: tx('Won'), lost: tx('Lost') };

export const GROUP_BY_LABEL: Record<string, string> = {
  stage: tx('Stage'),
  owner: tx('Salesperson'),
  team: tx('Sales team'),
  source: tx('Source'),
  campaign: tx('Campaign'),
  tag: tx('Tag'),
  lostReason: tx('Lost reason'),
  partner: tx('Customer'),
  city: tx('City'),
  country: tx('Country'),
  status: tx('Status'),
  priority: tx('Priority'),
  createdMonth: tx('Created (month)'),
  closeMonth: tx('Expected closing (month)'),
  wonMonth: tx('Won (month)'),
};

// ---- Hooks ----

const clean = (p: Record<string, unknown>) =>
  Object.fromEntries(Object.entries(p).filter(([, v]) => v !== undefined && v !== null && v !== ''));

export function useCrmLookups() {
  return useQuery({
    queryKey: ['crm-suite', 'lookups'],
    queryFn: async () => (await api.get<CrmLookups>('/crm/config/lookups')).data,
    staleTime: 60_000,
  });
}

/** HR employees, departments and branches for the sales team editor (crm:configure). */
export function useTeamCandidates(enabled = true) {
  return useQuery({
    queryKey: ['crm-suite', 'team-candidates'],
    queryFn: async () => (await api.get<TeamCandidates>('/crm/config/team-candidates')).data,
    enabled,
  });
}

export function useKanban(params: Record<string, string | undefined>) {
  return useQuery({
    queryKey: ['crm-suite', 'kanban', params],
    queryFn: async () => (await api.get<{ columns: KanbanColumn[]; unstaged: Opportunity[] }>('/crm/opportunities/kanban', { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

export function useOpportunities(params: Record<string, string | number | undefined>, path = '/crm/opportunities', enabled = true) {
  return useQuery({
    queryKey: ['crm-suite', 'list', path, params],
    queryFn: async () => (await api.get<Paged<Opportunity, { count: number; amount: number; weighted: number }>>(path, { params: clean(params) })).data,
    placeholderData: keepPreviousData,
    enabled,
  });
}

export function useGrouped(groupBy: string, params: Record<string, string | undefined>, enabled = true) {
  return useQuery({
    queryKey: ['crm-suite', 'grouped', groupBy, params],
    queryFn: async () => (await api.get<GroupRow[]>('/crm/opportunities/grouped', { params: clean({ ...params, groupBy }) })).data,
    enabled,
  });
}

/** Record routes of a lead (crm:lead:*) or an opportunity (crm:deal:*). */
export const dealBase = (kind?: string | null) => (kind === 'lead' ? '/crm/leads' : '/crm/opportunities');

type DealRef = string | { id: string; kind?: string | null };
const refOf = (r: DealRef) => (typeof r === 'string' ? { id: r, kind: undefined } : r);

export function useOpportunity(id: string | undefined, kind?: 'lead' | 'opportunity') {
  return useQuery({
    queryKey: ['crm-suite', 'opportunity', id],
    queryFn: async () => (await api.get<OpportunityDetail>(`${dealBase(kind)}/${id}`)).data,
    enabled: !!id,
  });
}

export function useTimeline(id: string | undefined, kind?: 'lead' | 'opportunity') {
  return useQuery({
    queryKey: ['crm-suite', 'timeline', id],
    queryFn: async () => (await api.get<TimelineItem[]>(`${dealBase(kind)}/${id}/timeline`)).data,
    enabled: !!id,
  });
}

/** Generic CRM mutation that refreshes every CRM query on success. */
export function useCrmMutation<TVars, TOut = unknown>(fn: (v: TVars) => Promise<TOut>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: fn,
    // Every CRM screen (the partner page's CRM tab included) reads through the 'crm-suite' tree.
    onSuccess: () => qc.invalidateQueries({ queryKey: ['crm-suite'] }),
  });
}

export interface BulkResult { action: string; done: number; failed: Array<{ id: string; error: string }> }
export interface ImportRow { row: number; name?: string; status: 'ok' | 'duplicate' | 'error' | 'skipped' | 'created'; error?: string; warnings?: string[]; duplicates?: number; id?: string }
export interface ImportResult { dryRun: boolean; total: number; created: number; skipped: number; errors: number; rows: ImportRow[] }

export const crmApi = {
  bulk: async ({ kind, ...body }: { kind: DealKind; ids: string[]; action: string } & Record<string, unknown>) =>
    (await api.post<BulkResult>(`/crm/${kind === 'lead' ? 'leads' : 'opportunities'}/bulk`, body)).data,
  importLeads: async (body: { rows: Array<Record<string, string>>; dryRun: boolean; skipDuplicates?: boolean }) =>
    (await api.post<ImportResult>('/crm/leads/import', body)).data,
  createOpportunity: async (body: Record<string, unknown>) => (await api.post<OpportunityDetail>('/crm/opportunities', body)).data,
  createLead: async (body: Record<string, unknown>) => (await api.post<OpportunityDetail>('/crm/leads', body)).data,
  update: async ({ id, kind, ...body }: { id: string; kind?: string | null } & Record<string, unknown>) =>
    (await api.patch<OpportunityDetail>(`${dealBase(kind)}/${id}`, body)).data,
  move: async ({ id, stageId, index }: { id: string; stageId: string; index?: number }) =>
    (await api.post<OpportunityDetail>(`/crm/opportunities/${id}/move`, { stageId, index })).data,
  won: async (id: string) => (await api.post<OpportunityDetail>(`/crm/opportunities/${id}/won`)).data,
  lost: async ({ id, kind, ...body }: { id: string; kind?: string | null; lostReasonId?: string; lostNote?: string; competitorId?: string }) =>
    (await api.post<OpportunityDetail>(`${dealBase(kind)}/${id}/lost`, body)).data,
  reopen: async (r: DealRef) => { const { id, kind } = refOf(r); return (await api.post<OpportunityDetail>(`${dealBase(kind)}/${id}/reopen`)).data; },
  convert: async ({ id, ...body }: { id: string } & Record<string, unknown>) =>
    (await api.post<OpportunityDetail>(`/crm/leads/${id}/convert`, body)).data,
  assign: async ({ id, ownerId }: { id: string; ownerId?: string | null }) =>
    (await api.post<OpportunityDetail>(`/crm/opportunities/${id}/assign`, { ownerId })).data,
  archive: async (r: DealRef) => { const { id, kind } = refOf(r); return (await api.delete(`${dealBase(kind)}/${id}`)).data; },

  schedule: async (body: Record<string, unknown>) => (await api.post<PlannedActivity>('/crm/planner', body)).data,
  updateActivity: async ({ id, ...body }: { id: string } & Record<string, unknown>) => (await api.patch<PlannedActivity>(`/crm/planner/${id}`, body)).data,
  doneActivity: async ({ id, ...body }: { id: string; outcome?: string; followUp?: Record<string, unknown> }) =>
    (await api.post<PlannedActivity>(`/crm/planner/${id}/done`, body)).data,
  cancelActivity: async (id: string) => (await api.post<PlannedActivity>(`/crm/planner/${id}/cancel`)).data,

  createStage: async (body: Partial<Stage>) => (await api.post<Stage>('/crm/config/stages', body)).data,
  updateStage: async ({ id, ...body }: Partial<Stage> & { id: string }) => (await api.patch<Stage>(`/crm/config/stages/${id}`, body)).data,
  deleteStage: async (id: string) => (await api.delete(`/crm/config/stages/${id}`)).data,
  reorderStages: async (ids: string[]) => (await api.post<Stage[]>('/crm/config/stages/reorder', { ids })).data,
  saveTeam: async ({ id, ...body }: Partial<Team> & { id?: string }) =>
    (id ? await api.patch<Team>(`/crm/config/teams/${id}`, body) : await api.post<Team>('/crm/config/teams', body)).data,
  deleteTeam: async (id: string) => (await api.delete(`/crm/config/teams/${id}`)).data,
  saveLookup: async ({ kind, id, ...body }: { kind: 'tags' | 'sources' | 'lost-reasons' | 'competitors'; id?: string; name?: string; color?: string; isActive?: boolean }) =>
    (id ? await api.patch(`/crm/config/${kind}/${id}`, body) : await api.post(`/crm/config/${kind}`, body)).data,
  deleteLookup: async ({ kind, id }: { kind: 'tags' | 'sources' | 'lost-reasons' | 'competitors'; id: string }) => (await api.delete(`/crm/config/${kind}/${id}`)).data,
  updateSettings: async (body: Partial<CrmSettings>) => (await api.put<CrmSettings>('/crm/config/settings', body)).data,

  saveFilter: async (body: { scope: string; name: string; filters: Record<string, string>; shared?: boolean }) => (await api.post<SavedFilter>('/crm/saved-filters', body)).data,
  deleteFilter: async (id: string) => (await api.delete(`/crm/saved-filters/${id}`)).data,

  saveRule: async ({ id, ...body }: Partial<PriceRule> & { id?: string }) =>
    (id ? await api.patch<PriceRule>(`/crm/pricing/rules/${id}`, body) : await api.post<PriceRule>('/crm/pricing/rules', body)).data,
  deleteRule: async (id: string) => (await api.delete(`/crm/pricing/rules/${id}`)).data,
  resolvePrices: async (body: { partnerId?: string; lines: Array<{ productId: string; quantity: number; variantId?: string; uomId?: string }> }) =>
    (await api.post<{ lines: ResolvedPrice[] }>('/crm/pricing/resolve', body)).data,

  createQuote: async (body: Record<string, unknown>) => (await api.post<Quotation>(quoteBase(), body)).data,
  updateQuote: async ({ id, ...body }: { id: string } & Record<string, unknown>) => (await api.put<Quotation>(`${quoteBase()}/${id}`, body)).data,
  quoteAction: async ({ id, action, body }: { id: string; action: 'submit' | 'approve' | 'reject' | 'send' | 'accept' | 'decline' | 'cancel' | 'revise'; body?: Record<string, unknown> }) =>
    (await api.post<Quotation>(`${quoteBase()}/${id}/${action}`, body ?? {})).data,
  /** `idempotencyKey`: keep the same one when retrying the same conversion, so a lost answer is replayed, not redone. */
  convertQuote: async ({ id, target, allowBackorder, idempotencyKey }: { id: string; target: 'sales_order' | 'direct_sale' | 'order' | 'proforma'; allowBackorder?: boolean; idempotencyKey?: string }) =>
    (await api.post<Quotation & { converted: { type: string; id: string; number: string } }>(`${quoteBase()}/${id}/convert`, { target, allowBackorder },
      { headers: { 'Idempotency-Key': idempotencyKey ?? crypto.randomUUID() } })).data,
  deleteQuote: async (id: string) => (await api.delete(`${quoteBase()}/${id}`)).data,
  /** Prices exactly as saving will (customer, date, branch, site, currency, agreement; variant / unit / quantity). */
  resolveQuotePrices: async (body: { partnerId?: string; issueDate?: string; branchId?: string; siteId?: string; currencyCode?: string; agreementId?: string; lines: Array<{ productId: string; quantity: number; variantId?: string; uomId?: string }> }) =>
    (await api.post<{ lines: ResolvedPrice[] }>(`${quoteBase()}/resolve-prices`, body)).data,
  acceptQuote: async ({ id, optionalLineIds }: { id: string; optionalLineIds?: string[] }) =>
    (await api.post<Quotation>(`${quoteBase()}/${id}/accept`, { optionalLineIds: optionalLineIds ?? [] })).data,
  /** `measurementName`: keep the site measurements on the copy, as an alternative of this name (ADR-S111). */
  duplicateQuote: async ({ id, measurementName }: { id: string; measurementName?: string }) =>
    (await api.post<Quotation & { measurementLink?: 'kept' | 'no_name' | 'other_project' | 'cancelled' }>(`${quoteBase()}/${id}/duplicate`, measurementName ? { measurementName } : {})).data,
  emailQuote: async ({ id, ...body }: { id: string; to?: string; cc?: string[]; subject?: string; body?: string }) =>
    (await api.post<{ ok: boolean; sentTo: string; cc: string[]; delivered: boolean }>(`${quoteBase()}/${id}/email`, body)).data,
  saveQuoteTemplate: async (body: { name: string; quotationId: string; description?: string }) => (await api.post<QuoteTemplate>('/sales/quotation-templates', body)).data,
  deleteQuoteTemplate: async (id: string) => (await api.delete(`/sales/quotation-templates/${id}`)).data,
  quoteTemplate: async (id: string) => (await api.get<QuoteTemplate>(`/sales/quotation-templates/${id}`)).data,
};

export function useQuoteRevisions(id: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['crm-suite', 'quote-revisions', id],
    queryFn: async () => (await api.get<QuoteRevision[]>(`${quoteBase()}/${id}/revisions`)).data,
    enabled: !!id && enabled,
  });
}

export function useQuoteTemplates(enabled = true) {
  return useQuery({
    queryKey: ['crm-suite', 'quote-templates'],
    queryFn: async () => (await api.get<QuoteTemplate[]>('/sales/quotation-templates')).data,
    enabled, retry: false,
  });
}

export function useSavedFilters(scope: string) {
  return useQuery({
    queryKey: ['crm-suite', 'saved', scope],
    queryFn: async () => (await api.get<SavedFilter[]>('/crm/saved-filters', { params: { scope } })).data,
  });
}

export function usePlanner(params: Record<string, string | undefined>) {
  return useQuery({
    queryKey: ['crm-suite', 'planner', params],
    queryFn: async () => (await api.get<{ data: PlannedActivity[]; counts: { overdue: number; today: number; upcoming: number } }>('/crm/planner', { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

export function usePriceRules(params: Record<string, string | undefined> = {}) {
  return useQuery({
    queryKey: ['crm-suite', 'rules', params],
    queryFn: async () => (await api.get<PriceRule[]>('/crm/pricing/rules', { params: clean(params) })).data,
  });
}

export function useQuotations(params: Record<string, string | number | undefined>) {
  return useQuery({
    queryKey: ['crm-suite', 'quotes', params],
    queryFn: async () => (await api.get<Paged<Quotation, QuoteTotals>>(quoteBase(), { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

export function useQuotation(id: string | undefined) {
  return useQuery({
    queryKey: ['crm-suite', 'quote', id],
    queryFn: async () => (await api.get<Quotation>(`${quoteBase()}/${id}`)).data,
    enabled: !!id,
  });
}

export interface CustomerRow {
  id: string; code: string; name: string; email: string | null; phone: string | null; isCompany: boolean; isCustomer: boolean;
  creditLimit: number; creditHold: boolean; categoryName: string | null; openOpportunities: number; openValue: number;
  /** Null without invoice:read. */
  wonValue: number; won: number; openReceivables: number | null; overdueReceivables: number | null; lastActivityAt: string | null;
}

export function useCustomers(params: Record<string, string | number | undefined>) {
  return useQuery({
    queryKey: ['crm-suite', 'customers', params],
    queryFn: async () => (await api.get<Paged<CustomerRow>>('/crm/customers', { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

export interface SalesOrderLite {
  id: string; number: string; status: string; deliveryStatus: string; invoiceStatus: string; total: number;
  currencyCode: string; quotationId: string | null; createdAt: string;
}

export interface Customer360 {
  partner: PartnerLite & Record<string, unknown>;
  opportunities: Opportunity[];
  quotations: Quotation[];
  activities: Array<{ id: string; type: string; title: string; status: string; dueAt: string | null; occurredAt: string; dealId: string | null; outcome: string | null }>;
  invoices: Array<{ id: string; documentNumber: string; documentType: string; status: string; issueDate: string; dueDate: string | null; totalAmount: number; amountResidual: number; paymentStatus: string }>;
  orders: Array<{ id: string; orderNumber: string; status: string; total: number; createdAt: string; invoiceId: string | null }>;
  /** B2B sales orders (quotation conversions and direct sales orders). */
  salesOrders: SalesOrderLite[];
  /** Null without invoice:read (owner decision 2026-11-22), like `invoices` (then empty). */
  credit: CreditInfo | null;
  financeHidden?: boolean;
  priceRules: PriceRule[];
}

export function useCustomer(id: string | undefined) {
  return useQuery({
    queryKey: ['crm-suite', 'customer', id],
    queryFn: async () => (await api.get<Customer360>(`/crm/customers/${id}`)).data,
    enabled: !!id,
  });
}

export interface Breakdown { key: string | null; label: string; total: number; leads: number; open: number; won: number; lost: number; wonValue: number; openValue: number; winRate: number; conversion: number }

export interface CrmReport {
  range: { from: string; to: string };
  currency: string;
  kpis: {
    leads: number; opportunities: number; converted: number; leadConversion: number; open: number; openValue: number;
    weightedValue: number; won: number; lost: number; wonValue: number; winRate: number; avgDealSize: number;
    avgCycleDays: number; quotations: number; quotationValue: number; quoteAcceptance: number;
  };
  funnel: Array<{ key: string; label: string; color: Color; isWon: boolean; count: number }>;
  byStage: Array<{ key: string; label: string; color: Color; count: number; amount: number; weighted: number }>;
  byOwner: Breakdown[];
  byTeam: Breakdown[];
  bySource: Breakdown[];
  byTag: Breakdown[];
  byCountry: Breakdown[];
  lostReasons: Array<{ key: string | null; label: string; count: number; amount: number }>;
  trend: Array<{ month: string; created: number; won: number; wonValue: number }>;
  forecast: Array<{ month: string; count: number; amount: number; weighted: number; commit?: number; bestCase?: number }>;
  forecastCategories?: Array<{ key: ForecastCategory; count: number; amount: number }>;
  lostCompetitors?: Array<{ key: string | null; label: string; count: number; amount: number }>;
  timeInStage: Array<{ key: string; label: string; avgDays: number; samples: number }>;
  quotations: { count: number; value: number; acceptanceRate: number; byStatus: Array<{ key: QuoteStatus; count: number; value: number }> };
  activities: { byType: Array<{ key: string; done: number }>; overdue: number };
}

export function useCrmReport(params: Record<string, string | undefined>) {
  return useQuery({
    queryKey: ['crm-suite', 'report', params],
    queryFn: async () => (await api.get<CrmReport>('/crm/reports', { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

export interface CrmDashboard {
  scope: 'mine' | 'all';
  currency: string;
  totals: { openCount: number; openValue: number; weighted: number; leads: number };
  month: { won: number; wonValue: number; target: number; progress: number | null };
  activities: { overdue: number; today: number };
  pendingApproval: { count: number; value: number } | null;
  byStage: Array<{ key: string; label: string; color: Color; count: number; amount: number }>;
  closingSoon: Opportunity[];
  rotting: Opportunity[];
  /** Salesperson targets (sales module) covering today; only the caller's own in "mine" scope. */
  salesTargets?: Array<{ id: string; salespersonId: string; salespersonName: string | null; metric: string; periodType: string; periodEnd: string; target: number; actual: number; percent: number | null }>;
}

export function useCrmDashboard(scope: string) {
  return useQuery({
    queryKey: ['crm-suite', 'dashboard', scope],
    queryFn: async () => (await api.get<CrmDashboard>('/crm/dashboard', { params: { scope } })).data,
  });
}

/** A product as `/products` lists it; also carries its units (ADR-S003) for line unit pickers. */
export interface ProductOption extends UnitAwareProduct { id: string; name: string; code: string | null; salesPrice: number | string | null; taxId: string | null; image?: string | null; hasVariants?: boolean }

export function useProductOptions() {
  return useQuery({
    // Outside the 'crm-suite' tree: CRM writes must not refetch the whole product catalogue.
    queryKey: ['crm-products'],
    // SF-34: the order and quotation product pickers stopped at the first 500 products; read every page (bounded).
    queryFn: async () => {
      const all: ProductOption[] = [];
      for (let page = 1; page <= 40; page += 1) {
        const rows = (await api.get<{ data: ProductOption[] }>('/products', { params: { page, pageSize: 500, ...BY_VIEW_ORDER } })).data.data;
        all.push(...rows);
        if (rows.length < 500) break;
      }
      return all;
    },
    staleTime: 5 * 60_000,
  });
}

export function usePartnerOptions(search: string, enabled = true, type?: 'customer' | 'supplier') {
  return useQuery({
    enabled,
    queryKey: ['crm-suite', 'partners', search, type ?? 'all'],
    queryFn: async () => (await api.get<{ data: Array<{ id: string; name: string; code: string | null; isCustomer: boolean; email: string | null }> }>('/partners', {
      params: { page: 1, pageSize: 20, search: search || undefined, type },
    })).data.data,
    placeholderData: keepPreviousData,
  });
}

export function useTaxOptions() {
  return useQuery({
    queryKey: ['crm-taxes'],
    queryFn: async () => {
      const res = await api.get<Array<{ id: string; name: string; rate: number | string }> | { data: Array<{ id: string; name: string; rate: number | string }> }>('/taxes', { params: { pageSize: 200 } });
      return Array.isArray(res.data) ? res.data : res.data.data;
    },
    staleTime: 5 * 60_000,
  });
}

export function useCategoryOptions(kind: 'partner' | 'product') {
  const canRead = useAuthStore((s) => s.hasPermission(
    kind === 'partner' ? PERMISSIONS.partnerCategory.read : PERMISSIONS.productCategory.read));
  return useQuery({
    queryKey: ['crm-suite', 'categories', kind],
    enabled: canRead,
    queryFn: async () => {
      const res = await api.get<Array<{ id: string; name: string }> | { data: Array<{ id: string; name: string }> }>(
        kind === 'partner' ? '/partner-categories' : '/product-categories', { params: { pageSize: 200 } });
      return Array.isArray(res.data) ? res.data : res.data.data;
    },
    staleTime: 5 * 60_000,
  });
}

/** A user of the organization for owner / salesperson pickers (moved from the removed legacy CRM API module). */
export interface CrmUser { id: string; email: string; name: string }

export function useCrmUsers(enabled = true) {
  return useQuery<CrmUser[]>({
    enabled,
    queryKey: ['crm-users'],
    queryFn: async () => {
      const res = await api.get('/users');
      const rows: Array<Record<string, unknown>> = Array.isArray(res.data) ? res.data : (res.data?.data ?? []);
      return rows.map((u) => ({
        id: String(u.id),
        email: String(u.email ?? ''),
        name: [u.firstName, u.lastName].filter(Boolean).join(' ') || String(u.email ?? ''),
      }));
    },
  });
}

// ---------------------------------------------------------------- duplicate check (CRM enhancements T1)

export interface DuplicateDeal { id: string | null; kind: DealKind; name: string | null; companyName: string | null; status: DealStatus; ownerName: string | null; visible: boolean; matchedOn: string[] }
export interface DuplicatePartner { id: string; name: string; isCustomer: boolean; matchedOn: string[] }
export interface Duplicates { deals: DuplicateDeal[]; partners: DuplicatePartner[] }

/** Possible duplicates of a lead by email, phone or company (advisory, debounced while typing). */
export function useDuplicates(input: { email?: string | null; phone?: string | null; companyName?: string | null; excludeId?: string }, enabled = true) {
  // Debounce a string, not a fresh object (a new object every render would restart the timer forever).
  const key = useDebouncedValue(JSON.stringify({
    email: input.email?.trim() || undefined,
    phone: (input.phone ?? '').replace(/\D/g, '').length >= 7 ? input.phone!.trim() : undefined,
    companyName: (input.companyName ?? '').trim().length >= 3 ? input.companyName!.trim() : undefined,
    excludeId: input.excludeId,
  }), 400);
  const q = JSON.parse(key) as { email?: string; phone?: string; companyName?: string; excludeId?: string };
  return useQuery({
    queryKey: ['crm-suite', 'duplicates', key],
    queryFn: async () => (await api.get<Duplicates>('/crm/leads/duplicates', { params: clean(q) })).data,
    enabled: enabled && !!(q.email || q.phone || q.companyName),
    staleTime: 30_000,
  });
}
