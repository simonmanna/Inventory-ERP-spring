import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { PaginatedResult } from '@erp/shared';
import { idempotentPost } from '@/lib/idempotent-request';
import { api } from '@/lib/api';
import { PERMISSIONS } from '@erp/shared';
import { currencyDecimals, money } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import { apiMessage, notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';

/**
 * Toast a mutation failure once. The HTTP client already toasts 403 (with the
 * server's message, e.g. the maker-checker refusal), 402 and 5xx, so those are
 * skipped here to avoid a second toast for the same error. Pages that use a hook
 * with this `onError` must not toast again in their own catch.
 */
export function toastMutationError(title: string, e: unknown): void {
  const status = (e as { response?: { status?: number } })?.response?.status;
  if (status === 402 || status === 403 || (status !== undefined && status >= 500)) return;
  notify.error(title, apiMessage(e, (e as Error)?.message ?? tx('Request failed')));
}

/** Accounting behavior of an account. Modules resolve accounts by `key`. */
export interface AccountCategory {
  id: string;
  key: string;
  name: string;
  description?: string | null;
  classification: string;
  normalBalance: 'debit' | 'credit';
  reportSection: string;
  cashFlowClass: string;
  isContra: boolean;
  isCashEquivalent: boolean;
  allowReconciliation: boolean;
  allowManualPosting: boolean;
  allowBudgeting: boolean;
  isSystem: boolean;
  isActive: boolean;
  sortOrder: number;
  /** Only present on the /account-categories/usage response. */
  accountCount?: number;
}

/** `ControlAccountType` values accepted by POST/PATCH /accounts. */
export const CONTROL_ACCOUNT_TYPES = ['ar', 'ap', 'inventory', 'fixed_assets', 'payroll', 'tax'] as const;
export type ControlAccountType = (typeof CONTROL_ACCOUNT_TYPES)[number];

export interface Account {
  id: string;
  code: string;
  name: string;
  /** Source of truth for how the engine treats this account. */
  categoryId?: string | null;
  category?: Pick<
    AccountCategory,
    | 'id'
    | 'key'
    | 'name'
    | 'classification'
    | 'normalBalance'
    | 'reportSection'
    | 'cashFlowClass'
    | 'isContra'
    | 'isCashEquivalent'
    | 'allowReconciliation'
    | 'allowManualPosting'
    | 'allowBudgeting'
  >;
  normalBalance?: 'debit' | 'credit';
  /** @deprecated legacy mirror of the category — read `category.key` instead. */
  accountType: string;
  /** false = group (summary) account: a structural node that cannot be posted to and has no category. */
  isPostable: boolean;
  isActive: boolean;
  description?: string;
  parentAccountId?: string;
  sortOrder?: number;
  currencyId?: string;
  cashFlowCategory?: string;
  bankName?: string;
  accountNumber?: string;
  isDefault?: boolean;
  isSystem?: boolean;
  isProtected?: boolean;
  /** Set when the account is backed by a subledger (AR / AP / stock / ...). */
  controlAccountType?: ControlAccountType | null;
  deprecatedAt?: string | null;
  /** `null` = inherit the category default. */
  allowReconciliation?: boolean | null;
  allowManualPosting?: boolean | null;
  allowBudgeting?: boolean | null;
  parent?: { id: string; code: string; name: string };
  children?: { id: string; code: string; name: string }[];
}

export interface AccountTreeNode {
  id: string;
  code: string;
  name: string;
  isPostable: boolean;
  isActive: boolean;
  deprecatedAt?: string | null;
  sortOrder: number;
  controlAccountType: ControlAccountType | null;
  categoryKey: string | null;
  categoryName: string | null;
  classification: string | null;
  normalBalance: 'debit' | 'credit';
  reportSection: string | null;
  level: number;
  ownBalance?: string;
  subtotal?: string;
  children: AccountTreeNode[];
}

/** The chart of accounts as a forest, built server-side with balance roll-ups. */
export function useAccountTree(opts: { includeBalances?: boolean; includeInactive?: boolean } = {}) {
  return useQuery({
    queryKey: ['accounts', 'tree', opts],
    queryFn: async () =>
      (
        await api.get<{ nodes: AccountTreeNode[] }>('/accounts/tree', {
          params: {
            ...(opts.includeBalances ? { includeBalances: 'true' } : {}),
            ...(opts.includeInactive ? { includeInactive: 'true' } : {}),
          },
        })
      ).data,
  });
}

export function useAccountCategories() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.accountCategory.read));
  return useQuery({
    queryKey: ['account-categories'],
    enabled: canRead,
    queryFn: async () =>
      (await api.get<AccountCategory[]>('/account-categories/usage')).data,
  });
}

export function useCreateAccountCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: Partial<AccountCategory>) =>
      (await api.post<AccountCategory>('/account-categories', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['account-categories'] });
      qc.invalidateQueries({ queryKey: ['accounts'] });
      notify.success(tx('Account category created'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to create category'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateAccountCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: Partial<AccountCategory> & { id: string }) =>
      (await api.patch<AccountCategory>(`/account-categories/${id}`, input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['account-categories'] });
      qc.invalidateQueries({ queryKey: ['accounts'] });
      notify.success(tx('Account category updated'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to update category'), e?.response?.data?.message ?? e.message),
  });
}

export function useDeleteAccountCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/account-categories/${id}`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['account-categories'] });
      notify.success(tx('Account category deleted'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to delete category'), e?.response?.data?.message ?? e.message),
  });
}

/** Active, postable, non-deprecated — the accounts the posting engine accepts at all. */
export function isPostingAccount(a: Account): boolean {
  return a.isPostable !== false && a.isActive && !a.deprecatedAt;
}

/** Effective manual-posting flag: the account override, else the category default (server default true). */
export function allowsManualPosting(a: Account): boolean {
  return a.allowManualPosting ?? a.category?.allowManualPosting ?? true;
}

/**
 * A designated AR / AP control account (explicit `controlAccountType`, never the name). Manual, recurring and
 * deferral journals cannot post to it; only a control-account adjustment entry can (server control-account policy).
 */
export function isReceivablePayableControl(a: Pick<Account, 'controlAccountType'>): boolean {
  return a.controlAccountType === 'ar' || a.controlAccountType === 'ap';
}

/** The server caps `pageSize` at 1000; page through until `total` so pickers see every account. */
const ACCOUNT_PAGE_SIZE = 1000;

export function useAccounts() {
  return useQuery({
    queryKey: ['accounts'],
    queryFn: async (): Promise<PaginatedResult<Account>> => {
      const first = (await api.get<PaginatedResult<Account>>('/accounts', {
        params: { page: 1, pageSize: ACCOUNT_PAGE_SIZE },
      })).data;
      const all = [...first.data];
      const totalPages = first.meta?.totalPages ?? 1;
      for (let page = 2; page <= totalPages; page++) {
        const next = (await api.get<PaginatedResult<Account>>('/accounts', {
          params: { page, pageSize: ACCOUNT_PAGE_SIZE },
        })).data;
        all.push(...next.data);
        if (next.data.length === 0) break;
      }
      return { data: all, meta: { ...first.meta, page: 1, pageSize: all.length, totalPages: 1 } };
    },
  });
}

export function useAccount(id: string | undefined) {
  return useQuery({
    queryKey: ['accounts', id],
    queryFn: async () => (await api.get<Account>(`/accounts/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: {
      code: string;
      name: string;
      categoryId?: string | null;
      isPostable?: boolean;
      parentAccountId?: string | null;
      description?: string;
      cashFlowCategory?: string;
      sortOrder?: number;
      controlAccountType?: ControlAccountType | null;
      bankName?: string;
      accountNumber?: string;
      allowReconciliation?: boolean | null;
      allowManualPosting?: boolean | null;
      allowBudgeting?: boolean | null;
    }) => (await api.post<Account>('/accounts', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['accounts'] });
      notify.success(tx('Account created'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to create account'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: {
      id: string;
      code?: string;
      name?: string;
      categoryId?: string | null;
      isPostable?: boolean;
      isActive?: boolean;
      parentAccountId?: string | null;
      description?: string | null;
      cashFlowCategory?: string | null;
      bankName?: string | null;
      accountNumber?: string | null;
      sortOrder?: number;
      controlAccountType?: ControlAccountType | null;
      allowReconciliation?: boolean | null;
      allowManualPosting?: boolean | null;
      allowBudgeting?: boolean | null;
    }) => (await api.patch<Account>(`/accounts/${id}`, input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['accounts'] });
      notify.success(tx('Account updated'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to update account'), e?.response?.data?.message ?? e.message),
  });
}

export interface AccountMappingRow {
  id: string;
  key: string;
  accountId: string;
}

export function useAccountMappings() {
  return useQuery({
    queryKey: ['account-mappings'],
    queryFn: async () =>
      (await api.get<AccountMappingRow[]>('/account-mappings')).data,
  });
}

/** Catalog of mapping keys and the account categories each one expects. */
export interface AccountMappingDef {
  key: string;
  label: string;
  group: string;
  expectedCategories: string[];
  required: boolean;
  description?: string;
}

export function useAccountMappingRegistry() {
  return useQuery({
    queryKey: ['account-mappings', 'registry'],
    queryFn: async () =>
      (await api.get<AccountMappingDef[]>('/account-mappings/registry')).data,
    staleTime: 5 * 60 * 1000,
  });
}

/** Required mapping keys with no account assigned — these throw at posting time. */
export function useMissingAccountMappings() {
  return useQuery({
    queryKey: ['account-mappings', 'missing'],
    queryFn: async () => (await api.get<string[]>('/account-mappings/missing')).data,
  });
}

export interface BalanceSheetRow {
  accountId: string;
  code: string;
  name: string;
  balance: string;
}

export interface BalanceSheetSection {
  key: string;
  label: string;
  type: 'asset' | 'liability' | 'equity';
  rows: BalanceSheetRow[];
  subtotal: string;
}

export interface BalanceSheetDetailedResult {
  asOf: string;
  balanced: boolean;
  source: 'snapshot' | 'live';
  sections: BalanceSheetSection[];
  /** Unclosed profit / loss for the year to date (part of equity, not in the equity rows). */
  currentYearEarnings?: string;
  totals: {
    assets: string;
    liabilities: string;
    equity: string;
    liabilitiesAndEquity: string;
  };
}

export function useBalanceSheet(asOf: string) {
  return useQuery({
    queryKey: ['balance-sheet', asOf],
    queryFn: async () =>
      (await api.get<BalanceSheetResult>('/reports/accounting/balance-sheet', { params: { asOf } })).data,
    enabled: !!asOf,
  });
}

export function useBalanceSheetDetailed(asOf: string) {
  return useQuery({
    queryKey: ['balance-sheet-detailed', asOf],
    queryFn: async () =>
      (await api.get<BalanceSheetDetailedResult>('/reports/accounting/balance-sheet/detailed', { params: { asOf } })).data,
    enabled: !!asOf,
  });
}

export interface BalanceSheetResult {
  asOf: string;
  totalAssets: string;
  totalLiabilities: string;
  totalEquity: string;
  currentYearEarnings: string;
  totalLiabilitiesAndEquity: string;
  balanced: boolean;
  source: 'snapshot' | 'live';
}

export function useRebuildSnapshots() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async () =>
      (await api.post('/reports/accounting/rebuild-snapshots')).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['balance-sheet'] });
      qc.invalidateQueries({ queryKey: ['trial-balance'] });
    },
  });
}

export function useUpdateAccountMapping() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ key, accountId }: { key: string; accountId: string }) =>
      (await api.put(`/account-mappings/${key}`, { accountId })).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['account-mappings'] });
    },
  });
}

export interface TrialBalanceRow {
  accountId: string;
  code: string;
  name: string;
  accountType: string;
  debit: string;
  credit: string;
  balance: string;
}

export interface TrialBalance {
  rows: TrialBalanceRow[];
  totals: { debit: string; credit: string };
  balanced: boolean;
  /** Old balances entered in the period (ADR-S108), which `rows` leaves out; absent when there are none. */
  oldBalances?: Pick<TrialBalance, 'rows' | 'totals'>;
  source?: string;
  view?: 'pre_closing' | 'post_closing';
}

/** ACC-1/ACC-8: `view` = pre_closing leaves out the period / year closing entries. */
export function useTrialBalance(params: { from?: string; to?: string; view?: 'pre_closing' | 'post_closing' }) {
  return useQuery({
    queryKey: ['trial-balance', params],
    queryFn: async () =>
      (await api.get<TrialBalance>('/reports/accounting/trial-balance', { params })).data,
  });
}

export interface GeneralLedgerRow {
  id: string;
  journalEntryId: string;
  date: string;
  entryNumber: string;
  accountCode: string;
  accountName: string;
  description: string | null;
  debit: string;
  credit: string;
}

export interface GeneralLedgerResult {
  data: GeneralLedgerRow[];
  meta: { page: number; pageSize: number; total: number; totalPages: number };
}

export function useGeneralLedger(params: {
  from?: string;
  to?: string;
  page?: number;
  /** Server default 100, max 500. */
  pageSize?: number;
  accountId?: string;
}) {
  return useQuery({
    queryKey: ['general-ledger', params],
    queryFn: async () =>
      (await api.get<GeneralLedgerResult>('/reports/accounting/general-ledger', { params })).data,
  });
}

/* ── Profit & Loss ─────────────────────────────────────────────── */

export interface PnLResult {
  revenue: string;
  contraRevenue: string;
  netRevenue: string;
  cogs: string;
  grossProfit: string;
  expense: string;
  otherIncome: string;
  otherExpense?: string;
  operatingProfit: string;
  netProfit?: string;
  source: string;
  asOf?: string;
}

export function usePnL(params: { from?: string; to?: string }) {
  return useQuery({
    queryKey: ['pnl', params],
    queryFn: async () =>
      (await api.get<PnLResult>('/reports/accounting/profit-and-loss', { params })).data,
  });
}

/* ── Cash Flow ─────────────────────────────────────────────────── */

export interface CashFlowResult {
  from: string | null;
  to: string | null;
  openingCash: string;
  /** The part of `openingCash` that was entered in this period as an old balance; absent when there is none. */
  oldBalances?: string;
  operating: string;
  investing: string;
  financing: string;
  netCashFlow: string;
  /** IAS 7: revaluation of cash balances; closingCash = openingCash + netCashFlow + this. Absent on older APIs. */
  effectOfExchangeRateChanges?: string;
  closingCash: string;
  actualClosingCash: string;
  reconciled: boolean;
}

export function useCashFlow(params: { from?: string; to?: string }) {
  return useQuery({
    queryKey: ['cash-flow', params],
    queryFn: async () =>
      (await api.get<CashFlowResult>('/reports/accounting/cash-flow', { params })).data,
  });
}

/* ── Account Ledger ────────────────────────────────────────────── */

export interface AccountLedgerLine {
  id: string;
  journalEntryId: string;
  date: string;
  entryNumber: string;
  description: string | null;
  debit: string;
  credit: string;
  balance: string;
}

export interface AccountLedgerResult {
  account: { id: string; code: string; name: string } | null;
  /** The account's normal side; balances are always debit-minus-credit. */
  normalBalance?: 'debit' | 'credit';
  /** Debit-minus-credit before `from` (the running balance starts here), with old balances entered since. */
  openingBalance?: string;
  /** The part of `openingBalance` that was entered in this period as an old balance; absent when there is none. */
  oldBalances?: string;
  lines: AccountLedgerLine[];
  closingBalance: string;
  /** Wave C (C6): set when the request was paged. */
  page?: number;
  pageSize?: number;
  total?: number;
  /** Running balance before the first line of this page. */
  pageOpeningBalance?: string;
}

export function useAccountLedger(
  accountId: string | undefined,
  params: { from?: string; to?: string; page?: number; pageSize?: number },
) {
  return useQuery({
    queryKey: ['account-ledger', accountId, params],
    queryFn: async () =>
      (await api.get<AccountLedgerResult>(`/reports/accounting/account-ledger/${accountId}`, { params })).data,
    enabled: !!accountId,
  });
}

/* ── Tie-Out / Reconciliation ──────────────────────────────────── */

export interface TieOutResult {
  asOf: string;
  arBalanced: boolean;
  arVariance: string;
  apBalanced: boolean;
  apVariance: string;
  arDetails: { glBalance: string; subLedgerBalance: string } | null;
  apDetails: { glBalance: string; subLedgerBalance: string } | null;
}

export function useTieOut(asOf?: string) {
  return useQuery({
    queryKey: ['tieout', asOf],
    queryFn: async () =>
      (await api.get<TieOutResult>('/reports/accounting/tieout', { params: asOf ? { asOf } : {} })).data,
  });
}

/* ── POS → GL Reconciliation (C-20) + inventory/COGS lag (C-08) ── */

export interface PosGlReconciliation {
  window: { from: string; to: string };
  pos: {
    invoiceCount: number;
    grossSubtotal: string;
    discounts: string;
    tax: string;
    refundedRevenue: string;
    refundedTax: string;
    refundedTotal: string;
    expectedNetRevenue: string;
    expectedNetTax: string;
    refundCount: number;
  };
  gl: {
    revenue: string;
    otherIncome: string;
    contraRevenue: string;
    tax: string;
    actualNetRevenue: string;
    cogs: string;
  };
  variance: { revenue: string; revenueBalanced: boolean; tax: string; taxBalanced: boolean };
  inventory: {
    stockCogsValue: string;
    glCogs: string;
    cogsVariance: string;
    cogsBalanced: boolean;
    jobCounts: Record<string, number>;
    unpostedJobs: number;
    note: string;
  };
  balanced: boolean;
}

export function usePosGlReconciliation(from?: string, to?: string) {
  return useQuery({
    queryKey: ['pos-gl-reconciliation', from, to],
    queryFn: async () =>
      (
        await api.get<PosGlReconciliation>('/reports/accounting/pos-gl-reconciliation', {
          params: { from, to },
        })
      ).data,
  });
}

/* ── Audit Log ─────────────────────────────────────────────────── */

export interface AuditLogEntry {
  id: string;
  entity: string;
  entityId: string;
  action: string;
  oldValues: unknown | null;
  newValues: unknown | null;
  actorId: string | null;
  ipAddress: string | null;
  userAgent: string | null;
  createdAt: string;
}

export function useAuditLogs(params: { page?: number; pageSize?: number; entity?: string }) {
  return useQuery({
    queryKey: ['audit-logs', params],
    queryFn: async () =>
      (await api.get<PaginatedResult<AuditLogEntry>>('/audit-logs', { params })).data,
  });
}

/* ── Fiscal Periods ───────────────────────────────────────────── */

export interface FiscalPeriod {
  id: string;
  name: string;
  startDate: string;
  endDate: string;
  status: 'open' | 'closed' | 'locked';
  closedAt: string | null;
  lockedAt: string | null;
  createdAt: string;
}

export function useFiscalPeriods(params?: { page?: number }) {
  return useQuery({
    queryKey: ['fiscal-periods', params],
    queryFn: async () =>
      (await api.get<PaginatedResult<FiscalPeriod>>('/fiscal-periods', { params })).data,
  });
}

export interface CloseChecklistCheck {
  key: string;
  label: string;
  blocking: boolean;
  count: number;
  ok: boolean;
}

export interface CloseChecklistSignOff {
  key: string;
  label: string;
  signed: boolean;
  note: string | null;
  signedBy: string | null;
  signedByName: string | null;
  signedAt: string | null;
}

export interface CloseChecklist {
  periodId: string;
  name: string;
  status: FiscalPeriod['status'];
  startDate: string;
  endDate: string;
  checks: CloseChecklistCheck[];
  signOffs: CloseChecklistSignOff[];
  readyToClose: boolean;
  complete: boolean;
}

export function useCloseChecklist(periodId: string | undefined) {
  return useQuery({
    queryKey: ['close-checklist', periodId],
    queryFn: async () => (await api.get<CloseChecklist>(`/fiscal-periods/${periodId}/close-checklist`)).data,
    enabled: !!periodId,
  });
}

export function useSignCloseStep(periodId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ key, signed, note }: { key: string; signed: boolean; note?: string }) =>
      (await api.put<CloseChecklist>(`/fiscal-periods/${periodId}/close-checklist/${key}`, { signed, note })).data,
    onSuccess: (data) => qc.setQueryData(['close-checklist', periodId], data),
  });
}

export function useCreateFiscalPeriod() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: { name: string; startDate: string; endDate: string }) =>
      (await api.post<FiscalPeriod>('/fiscal-periods', input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['fiscal-periods'] }); notify.success(tx('Period created')); },
    onError: (e) => toastMutationError(tx('Failed'), e),
  });
}

export function useClosePeriod() {
  const qc = useQueryClient();
  return useMutation({
    // Stable Idempotency-Key per operation: a retry after a timeout replays instead of acting twice.
    mutationFn: (id: string) => idempotentPost(`/fiscal-periods/${id}/close`),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['fiscal-periods'] }); notify.success(tx('Period closed')); },
    onError: (e) => toastMutationError(tx('Failed'), e),
  });
}

export function useReopenPeriod() {
  const qc = useQueryClient();
  return useMutation({
    // Stable Idempotency-Key per operation: a retry after a timeout replays instead of acting twice.
    mutationFn: (id: string) => idempotentPost(`/fiscal-periods/${id}/reopen`),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['fiscal-periods'] }); notify.success(tx('Period reopened')); },
    onError: (e) => toastMutationError(tx('Failed'), e),
  });
}

export function useLockPeriod() {
  const qc = useQueryClient();
  return useMutation({
    // Stable Idempotency-Key per operation: a retry after a timeout replays instead of acting twice.
    mutationFn: (id: string) => idempotentPost(`/fiscal-periods/${id}/lock`),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['fiscal-periods'] }); notify.success(tx('Period locked')); },
    onError: (e) => toastMutationError(tx('Failed'), e),
  });
}

/* ── Period controls (finance readiness audit B1) ─────────────── */

export interface PeriodControlsInput {
  /** Nothing dated on or before this day posts; null = the books are not locked. */
  booksLockDate: string | null;
  requireFiscalPeriod: boolean;
  autoCreatePeriods: boolean;
  /** 0 = no limit. */
  futurePostingLimitDays: number;
}

export interface PeriodControls extends PeriodControlsInput {
  today: string;
  /** End of the last fiscal period, or null when there are none. */
  periodsThrough: string | null;
  openPeriodCoversToday: boolean;
  autoCreateLeadDays: number;
}

export function usePeriodControls() {
  return useQuery({
    queryKey: ['period-controls'],
    queryFn: async () => (await api.get<PeriodControls>('/fiscal-periods/controls')).data,
  });
}

export function useUpdatePeriodControls() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: PeriodControlsInput) =>
      (await api.put<PeriodControls>('/fiscal-periods/controls', input)).data,
    onSuccess: (data) => {
      qc.setQueryData(['period-controls'], data);
      notify.success(tx('Period controls saved'));
    },
    onError: (e) => toastMutationError(tx('Failed'), e),
  });
}

/* ── Fiscal Years (year-end close, ADR-S023) ──────────────────── */

export interface FiscalYear {
  id: string;
  name: string;
  startDate: string;
  endDate: string;
  periodicity: 'monthly' | 'quarterly' | 'yearly';
  status: 'open' | 'closed';
  lockedPeriods: boolean;
  closedAt: string | null;
  closedBy: string | null;
  netIncome: string | null;
  openPeriods: number;
  periods: Pick<FiscalPeriod, 'id' | 'name' | 'startDate' | 'endDate' | 'status' | 'closedAt' | 'lockedAt'>[];
}

export interface YearCloseChecklist extends Omit<CloseChecklist, 'periodId' | 'status'> {
  fiscalYearId: string;
  status: FiscalYear['status'];
}

export interface YearClosingBalances {
  fiscalYearId: string;
  name: string;
  asOf: string;
  status: FiscalYear['status'];
  accounts: { accountId: string; code: string; name: string; debit: string; credit: string; balance: string }[];
}

export function useFiscalYears() {
  return useQuery({
    queryKey: ['fiscal-years'],
    queryFn: async () => (await api.get<FiscalYear[]>('/fiscal-years')).data,
  });
}

export function useFiscalYear(id: string | undefined) {
  return useQuery({
    queryKey: ['fiscal-years', id],
    queryFn: async () => (await api.get<FiscalYear>(`/fiscal-years/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateFiscalYear() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: { name?: string; startDate: string; endDate?: string; periodicity: FiscalYear['periodicity'] }) =>
      (await api.post<FiscalYear>('/fiscal-years', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['fiscal-years'] });
      qc.invalidateQueries({ queryKey: ['fiscal-periods'] });
      notify.success(tx('Fiscal year created'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useYearCloseChecklist(id: string | undefined) {
  return useQuery({
    queryKey: ['year-close-checklist', id],
    queryFn: async () => (await api.get<YearCloseChecklist>(`/fiscal-years/${id}/close-checklist`)).data,
    enabled: !!id,
  });
}

export function useSignYearCloseStep(id: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ key, signed, note }: { key: string; signed: boolean; note?: string }) =>
      (await api.put<YearCloseChecklist>(`/fiscal-years/${id}/close-checklist/${key}`, { signed, note })).data,
    onSuccess: (data) => qc.setQueryData(['year-close-checklist', id], data),
  });
}

export function useYearClosingBalances(id: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['year-closing-balances', id],
    queryFn: async () => (await api.get<YearClosingBalances>(`/fiscal-years/${id}/closing-balances`)).data,
    enabled: !!id && enabled,
  });
}

function useYearAction(path: 'close' | 'reopen', done: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, lockPeriods }: { id: string; lockPeriods?: boolean }) =>
      idempotentPost<FiscalYear>(`/fiscal-years/${id}/${path}`, path === 'close' ? { lockPeriods } : undefined),
    onSuccess: () => {
      ['fiscal-years', 'year-close-checklist', 'year-closing-balances', 'fiscal-periods'].forEach((k) =>
        qc.invalidateQueries({ queryKey: [k] }));
      notify.success(done);
    },
    onError: (e) => toastMutationError(tx('Failed'), e),
  });
}

export function useCloseFiscalYear() {
  return useYearAction('close', tx('Fiscal year closed'));
}

export function useReopenFiscalYear() {
  return useYearAction('reopen', tx('Fiscal year reopened'));
}

/* ── Taxes ────────────────────────────────────────────────────── */

export interface Tax {
  id: string;
  name: string;
  code: string | null;
  type: string;
  rate: number;
  isInclusive: boolean;
  isCompound: boolean;
  vatCategory: string;
  accountId: string | null;
  isActive: boolean;
  /** ADR-S071: a group applies its ordered children; reverse charge self-assesses VAT on vendor bills. */
  isGroup?: boolean;
  reverseCharge?: boolean;
  children?: Array<{ id: string; name: string; code: string | null; type: string; rate: number | string }>;
}

/** Tax create / update body (children: ordered child tax ids of a group). */
export type TaxInput = Partial<Omit<Tax, 'children'>> & { children?: string[] };

export function useTaxes(params?: { page?: number; pageSize?: number }) {
  return useQuery({
    queryKey: ['taxes', params],
    queryFn: async () =>
      (await api.get<PaginatedResult<Tax>>('/taxes', { params })).data,
  });
}

export function useCreateTax() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: TaxInput) =>
      (await api.post<Tax>('/taxes', input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['taxes'] }); notify.success(tx('Tax created')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateTax() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: { id: string } & TaxInput) =>
      (await api.patch(`/taxes/${id}`, input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['taxes'] }); notify.success(tx('Tax updated')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useDeleteTax() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => api.delete(`/taxes/${id}`),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['taxes'] }); notify.success(tx('Tax deleted')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/* ── Withholding tax certificates (ADR-S071) ──────────────────── */

export interface WithholdingCertificate {
  id: string;
  number: string;
  direction: 'issued' | 'received';
  partnerId: string;
  partnerName: string;
  partnerTaxNumber: string | null;
  documentId: string | null;
  documentNumber: string | null;
  paymentId: string | null;
  paymentNumber: string | null;
  taxId: string | null;
  taxName: string | null;
  certificateDate: string;
  baseAmount: string;
  rate: string | null;
  amount: string;
  status: 'issued' | 'cancelled';
  notes: string | null;
}

export interface WithholdingReport {
  direction: 'issued' | 'received';
  from: string;
  to: string;
  lines: Array<{ partnerId: string; partnerName: string; partnerTaxNumber: string | null; taxId: string | null;
    taxName: string | null; rate: string | null; baseAmount: string; amount: string; certificates: number }>;
  baseTotal: string;
  amountTotal: string;
  certificates: number;
  glMovement: string;
  glDifference: string;
}

export function useWithholdingCertificates(params: { direction?: string; from?: string; to?: string;
  page?: number; pageSize?: number }) {
  return useQuery({
    queryKey: ['withholding-certificates', params],
    queryFn: async () =>
      (await api.get<PaginatedResult<WithholdingCertificate>>('/withholding-certificates', { params })).data,
  });
}

export function useWithholdingReport(params: { direction: string; from: string; to: string }) {
  return useQuery({
    queryKey: ['withholding-certificates', 'report', params],
    enabled: !!params.from && !!params.to,
    queryFn: async () =>
      (await api.get<WithholdingReport>('/withholding-certificates/report', { params })).data,
  });
}

export function useUpdateWithholdingCertificate() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: { id: string; number?: string; notes?: string }) =>
      (await api.patch(`/withholding-certificates/${id}`, input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['withholding-certificates'] });
      notify.success(tx('Certificate updated')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/* ── Cost Centers ─────────────────────────────────────────────── */

export interface CostCenter {
  id: string;
  code: string;
  name: string;
  type: string;
  isActive: boolean;
  /** ADR-S007 hierarchy + classification. */
  parentId?: string | null;
  branchId?: string | null;
  category?: string;
  description?: string | null;
  validFrom?: string | null;
  validTo?: string | null;
}

export function useCostCenters(params?: { page?: number; type?: string }, enabled = true) {
  return useQuery({
    queryKey: ['cost-centers', params],
    enabled,
    queryFn: async () =>
      (await api.get<PaginatedResult<CostCenter>>('/cost-centers', { params })).data,
  });
}

export function useCreateCostCenter() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: { code: string; name: string; type?: string }) =>
      (await api.post<CostCenter>('/cost-centers', input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['cost-centers'] }); notify.success(tx('Cost center created')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateCostCenter() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: { id: string; code?: string; name?: string; type?: string; isActive?: boolean }) =>
      (await api.patch(`/cost-centers/${id}`, input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['cost-centers'] }); notify.success(tx('Updated')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useDeleteCostCenter() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => api.delete(`/cost-centers/${id}`),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['cost-centers'] }); notify.success(tx('Deleted')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/* ── Currency / Rates ─────────────────────────────────────────── */

export interface Currency {
  code: string;
  symbol: string;
  name: string;
  decimalPlaces: number;
}

export interface CurrencyRate {
  id: string;
  fromCode?: string;
  toCode?: string;
  asOf: string;
  rate: number;
  source: string;
  rateType?: string;
  status?: 'pending' | 'approved' | 'rejected';
  createdBy?: string | null;
  createdByName?: string | null;
  approvedBy?: string | null;
  shared?: boolean;
  /** The rate in force when this one was entered, and why it was entered (known for the rates of the tills). */
  previousRate?: number | string | null;
  reason?: string | null;
}

/** Asked only by those who may read them: the list of money accounts is open to people who may not. */
export function useCurrencies() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.read));
  return useQuery({
    queryKey: ['currencies'],
    enabled: canRead,
    queryFn: async () => (await api.get<Currency[]>('/currencies')).data,
  });
}

/**
 * Minor-unit count of a currency: the configured `Currency.decimalPlaces` when the user may read currencies, else
 * the ISO 4217 default for the code, else 2. For amounts held in a currency other than the base one (a foreign
 * bank account's statement).
 */
export function useCurrencyDecimalsOf(code?: string | null): number {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.read));
  const currencies = useQuery({
    queryKey: ['currencies'],
    queryFn: async () => (await api.get<Currency[]>('/currencies')).data,
    enabled: canRead && !!code,
    staleTime: 10 * 60 * 1000,
  });
  const configured = currencies.data?.find((c) => c.code === code)?.decimalPlaces;
  return typeof configured === 'number' ? configured : currencyDecimals(code);
}

/**
 * Minor-unit count of the org base currency: the configured `Currency.decimalPlaces`
 * when the user may read currencies, else the ISO 4217 default for the code, else 2.
 */
export function useBaseCurrencyDecimals(): number {
  return useCurrencyDecimalsOf(useAuthStore((s) => s.organization?.currencyCode ?? ''));
}

/** `money()` bound to the base currency's decimals, for accounting reports. */
export function useAccountingMoney(): (value?: string | number | null) => string {
  const decimals = useBaseCurrencyDecimals();
  return (value) => money(value, undefined, decimals);
}

export type RateType = 'official' | 'bank' | 'cash' | 'market';
export const RATE_TYPES: RateType[] = ['official', 'bank', 'cash', 'market'];

export interface FxRatePolicy {
  context: string;
  rateType: RateType;
  requireApprovedRate: boolean;
  statedRateTolerancePct: number | string | null;
  allowStatedRate: boolean;
  configured: boolean;
}

/**
 * FX-2 B: rates waiting for a second person's approval. Somebody else decides, so whoever waits for it on the page sees
 * the decision: read again each time the list is shown, and while a rate waits.
 */
export function usePendingRates(options: { enabled?: boolean; refetchInterval?: number } = {}) {
  return useQuery({
    queryKey: ['currency-rates', 'pending'],
    staleTime: 0,
    refetchInterval: (q) => (q.state.data?.length ? 10_000 : false),
    queryFn: async () => (await api.get<CurrencyRate[]>('/currencies/rates', { params: { status: 'pending' } })).data,
    ...options,
  });
}

export function useDecideRate() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, approve }: { id: string; approve: boolean }) =>
      (await api.post(`/currencies/rates/${id}/${approve ? 'approve' : 'reject'}`)).data,
    onSuccess: () => {
      // A rate of the tills is decided here too: their set-up screen and the payment window read it again.
      for (const key of ['currency-rates', 'pos-till-rates', 'pos-till-currency-setup', 'pos-till-currencies']) {
        qc.invalidateQueries({ queryKey: [key] });
      }
      notify.success(tx('Saved'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useFxRatePolicies() {
  return useQuery({
    queryKey: ['fx-rate-policies'],
    queryFn: async () => (await api.get<FxRatePolicy[]>('/fx-rate-policies')).data,
  });
}

export function useSaveFxRatePolicy() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (p: Omit<FxRatePolicy, 'configured'>) =>
      (await api.put<FxRatePolicy>(`/fx-rate-policies/${p.context}`, {
        rateType: p.rateType,
        requireApprovedRate: p.requireApprovedRate,
        statedRateTolerancePct: p.statedRateTolerancePct === '' ? null : p.statedRateTolerancePct,
        allowStatedRate: p.allowStatedRate,
      })).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['fx-rate-policies'] }); notify.success(tx('Policy saved')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useCurrencyRates(params?: { fromCode?: string; toCode?: string; rateType?: string }) {
  return useQuery({
    queryKey: ['currency-rates', params],
    queryFn: async () =>
      (await api.get<CurrencyRate[]>('/currencies/rates', { params })).data,
  });
}

export function useCreateCurrencyRate() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: { fromCode: string; toCode: string; rate: number; asOf?: string; rateType?: RateType }) =>
      (await api.post<CurrencyRate>('/currencies/rates', input)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['currency-rates'] }); notify.success(tx('Rate added')); },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/* ── Inventory Valuation Report ───────────────────────────────── */

export interface InventoryValuationItem {
  productId: string;
  productName: string;
  sku: string;
  unitCost: string;
  onHandQty: number;
  totalValue: string;
  accountCode: string;
  accountName: string;
  categoryName: string;
}

export interface InventoryValuationResult {
  asOf: string;
  /** current_cost_by_method = remaining value per costing method (AVCO avg, STANDARD cost, FIFO/batch lots, serial costs); ledger = rebuilt from the stock ledger up to asOf. */
  basis: 'current_cost_by_method' | 'ledger';
  items: InventoryValuationItem[];
  summary: { totalItems: number; totalValue: string; totalQty: number };
  groupedBy: string;
}

export function useInventoryValuation(asOf?: string) {
  return useQuery({
    queryKey: ['inventory-valuation', asOf],
    queryFn: async () =>
      (await api.get<InventoryValuationResult>('/reports/inventory/valuation', { params: asOf ? { asOf } : {} })).data,
  });
}

export interface InventoryGlTieOut {
  asOf: string;
  accounts: { id: string; code: string; name: string }[];
  subledgerValue: number;
  subledgerBasis?: 'current_cost_by_method' | 'ledger';
  glBalance: number;
  variance: number;
  tolerance: number;
  withinTolerance: boolean;
  bySource: { source: string; ledgerValue: number; glValue: number; difference: number }[];
  unpostedMovements: { source: string; moveType: string; rows: number; value: number }[];
  warning?: string;
}

export function useInventoryGlTieOut(asOf?: string, opts: { enabled?: boolean } = {}) {
  return useQuery({
    queryKey: ['inventory-gl-tieout', asOf],
    enabled: opts.enabled ?? true,
    queryFn: async () =>
      (await api.get<InventoryGlTieOut>('/reports/inventory/gl-tieout', { params: asOf ? { asOf } : {} })).data,
  });
}

export interface JournalEntryRow {
  id: string;
  entryNumber: string;
  postingDate: string;
  description: string | null;
  status: string;
  journal: { code: string; name: string };
  journalId?: string;
  sourceType?: string | null;
  sourceId?: string | null;
  reversalOfId?: string | null;
  reversedEntryId?: string | null;
  postedAt?: string | null;
  postedBy?: string | null;
  createdBy?: string | null;
  /** A control-account adjustment (the only manual entry allowed on a designated AR / AP control account). */
  controlAdjustment?: boolean;
  controlAdjustmentReason?: string | null;
  /**
   * Present when a customer / supplier sub-ledger document posted the entry (or the entry reverses one that did). Such
   * an entry is never reversed generically: it is reversed by the document's own action (`action` / `route`).
   */
  sourceDocument?: JournalSourceDocument | null;
  _count?: { lines: number };
}

/**
 * The document or process behind a journal entry that the generic reverse refuses (document reversals, owner decision
 * 2026-11-17; every source but manual entries and recurring-journal runs since finance audit A2).
 */
export interface JournalSourceDocument {
  documentType: string;
  label: string;
  /** Null when the entry names its document by number only, or names none. */
  id: string | null;
  number: string | null;
  sourceType: string;
  /** The action that reverses (or corrects) the entry, e.g. "cancel the invoice", "reopen the fiscal period". */
  action: string | null;
  route: string | null;
  /** Web path of the document, when it has a page. */
  path: string | null;
  /** True when this entry is itself the reversal of the document's entry. */
  viaReversal: boolean;
  genericReversal: false;
}

export interface JournalLine {
  id: string;
  description: string | null;
  debit: string;
  credit: string;
  partnerId?: string | null;
  /** Present when the line names a partner. */
  partner?: { id: string; code: string | null; name: string } | null;
  account: { code: string; name: string; controlAccountType?: ControlAccountType | null };
}

export interface JournalEntryDetail extends JournalEntryRow {
  lines: JournalLine[];
}

export type JournalEntryStatus = 'draft' | 'posted' | 'reversed';

export function useJournalEntries(params: {
  page?: number;
  pageSize?: number;
  search?: string;
  journalId?: string;
  status?: JournalEntryStatus;
  /** YYYY-MM-DD, inclusive. */
  from?: string;
  to?: string;
}) {
  return useQuery({
    queryKey: ['journal-entries', params],
    queryFn: async () =>
      (await api.get<PaginatedResult<JournalEntryRow>>('/journal-entries', { params })).data,
  });
}

/** Asked only by those who may read the journal: a bill is open to people who may not. */
export function useJournalEntry(id: string | undefined) {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.journalEntry.read));
  return useQuery({
    queryKey: ['journal-entry', id],
    queryFn: async () => (await api.get<JournalEntryDetail>(`/journal-entries/${id}`)).data,
    enabled: canRead && !!id,
  });
}

export interface Journal {
  id: string;
  code: string;
  name: string;
  journalType: string;
  isActive: boolean;
  defaultDebitAccountId?: string | null;
  defaultCreditAccountId?: string | null;
  sequencePrefix?: string | null;
  _count?: { entries: number };
}

export function useJournals(enabled = true) {
  return useQuery({
    queryKey: ['journals'],
    enabled,
    queryFn: async () =>
      (await api.get<PaginatedResult<Journal>>('/journals', { params: { pageSize: 100 } })).data,
  });
}

/** Company (accounting) settings + reference data for select dropdowns. */
export interface CompanySettingsData {
  defaultSalesJournalId?: string | null;
  exchangeDifferenceJournalId?: string | null;
  _references?: {
    journals?: { id: string; code: string; name: string }[];
  };
}

/** Only for those who may read them: without, a form starts without the company's defaults. */
export function useCompanySettings() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.setting.read));
  return useQuery({
    enabled: canRead,
    // Shares the cache with CompanySettingsPage (same endpoint / invalidations).
    queryKey: ['settings-company'],
    queryFn: async () => (await api.get<CompanySettingsData>('/settings/company')).data,
  });
}

export function useJournal(id: string | undefined) {
  return useQuery({
    queryKey: ['journal', id],
    queryFn: async () => (await api.get<Journal>(`/journals/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateJournal() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: {
      code: string;
      name: string;
      journalType: string;
      defaultDebitAccountId?: string;
      defaultCreditAccountId?: string;
      sequencePrefix?: string;
      isActive?: boolean;
    }) => (await api.post<Journal>('/journals', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['journals'] });
      notify.success(tx('Journal created'));
    },
    onError: (e: any) => notify.error(tx('Failed to create journal'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateJournal() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: {
      id: string;
      code?: string;
      name?: string;
      journalType?: string;
      defaultDebitAccountId?: string | null;
      defaultCreditAccountId?: string | null;
      sequencePrefix?: string | null;
      isActive?: boolean;
    }) => (await api.patch<Journal>(`/journals/${id}`, input)).data,
    onSuccess: (_data, vars) => {
      qc.invalidateQueries({ queryKey: ['journals'] });
      qc.invalidateQueries({ queryKey: ['journal', vars.id] });
      notify.success(tx('Journal updated'));
    },
    onError: (e: any) => notify.error(tx('Failed to update journal'), e?.response?.data?.message ?? e.message),
  });
}

export function useDeleteJournal() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/journals/${id}`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['journals'] });
      notify.success(tx('Journal deleted'));
    },
    onError: (e: any) => notify.error(tx('Failed to delete journal'), e?.response?.data?.message ?? e.message),
  });
}

export interface ManualJournalLineInput {
  accountId: string;
  debit?: number;
  credit?: number;
  partnerId?: string;
  description?: string;
}

export interface CreateJournalEntryInput {
  journalCode: string;
  date: string;
  description?: string;
  lines: ManualJournalLineInput[];
  /** Stage a control-account adjustment (needs journal_entry:control_adjust; a partner on every AR / AP line). */
  controlAdjustment?: boolean;
  controlAdjustmentReason?: string;
}

function invalidateJournalEntry(qc: ReturnType<typeof useQueryClient>, id?: string) {
  qc.invalidateQueries({ queryKey: ['journal-entries'] });
  if (id) qc.invalidateQueries({ queryKey: ['journal-entry', id] });
  qc.invalidateQueries({ queryKey: ['trial-balance'] });
  qc.invalidateQueries({ queryKey: ['general-ledger'] });
  qc.invalidateQueries({ queryKey: ['account-ledger'] });
}

/**
 * Maker step: stages a DRAFT (not in the books until posted). Sent with a stable
 * Idempotency-Key keyed on the payload, so a retry of the same submission replays
 * the first result instead of creating a duplicate; the key is released once the
 * server answers, so the next entry gets a fresh one. The page shows errors inline.
 */
export function useCreateJournalEntry() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CreateJournalEntryInput) => idempotentPost<JournalEntryDetail>('/journal-entries', input),
    onSuccess: () => invalidateJournalEntry(qc),
  });
}

/** Checker step: posts a draft. The server refuses (403) when the creator posts their own entry. */
export function usePostJournalEntry() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => idempotentPost<JournalEntryDetail>(`/journal-entries/${id}/post`),
    onSuccess: (_data, id) => {
      invalidateJournalEntry(qc, id);
      notify.success(tx('Journal entry posted'));
    },
    onError: (e) => toastMutationError(tx('Could not post the entry'), e),
  });
}

/** Discards a draft (never in the books). */
export function useDiscardJournalEntry() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => {
      await api.delete(`/journal-entries/${id}`);
    },
    onSuccess: (_data, id) => {
      qc.removeQueries({ queryKey: ['journal-entry', id] });
      invalidateJournalEntry(qc);
      notify.success(tx('Draft discarded'));
    },
    onError: (e) => toastMutationError(tx('Could not discard the draft'), e),
  });
}

export function useReverseJournalEntry() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => idempotentPost<JournalEntryDetail>(`/journal-entries/${id}/reverse`, {}),
    onSuccess: (_data, id) => {
      invalidateJournalEntry(qc, id);
      notify.success(tx('Journal entry reversed'));
    },
    onError: (e) => toastMutationError(tx('Could not reverse the entry'), e),
  });
}

// ── Cash Accounts / Cash Flow ──

export interface CashAccount {
  id: string;
  code: string;
  name: string;
  accountType: string;
  /** `null`: the drawer of an open shift, for a cashier who has to count it without knowing. */
  balance: string | null;
  bankName: string | null;
  accountNumber: string | null;
  isDefault: boolean;
  currencyId: string | null;
  /** Native currency label; `balance` is always in `baseCurrency`. */
  currencyCode?: string | null;
  baseCurrency?: string | null;
  /** ADR-S076: balance in the account's own currency (foreign accounts only). */
  foreignBalance?: string | null;
  /** `functional`, `designated` (foreign, in FX treasury) or `undesignated` (legacy foreign balances). */
  currencyState?: 'functional' | 'designated' | 'undesignated';
  cashRegister: { id: string; name: string; code: string } | null;
  registers?: { id: string; name: string; code: string; isActive: boolean }[];
  posMethods?: { id: string; code: string; label: string; kind: string; isActive: boolean }[];
  /** `drawer` → money moves only through register shifts. */
  restrictions?: string[];
  lastActivityAt?: string | null;
  todayIn?: string;
  todayOut?: string;
}

export function useCashAccounts(enabled = true) {
  return useQuery({
    queryKey: ['cash-accounts'],
    queryFn: async () => (await api.get<CashAccount[]>('/accounts/cash-flow')).data,
    enabled,
  });
}

export interface CashTransaction {
  id: string;
  journalEntryId: string;
  entryNumber: string;
  postingDate: string;
  description: string | null;
  sourceType: string | null;
  sourceId?: string | null;
  category?: string;
  categoryLabel?: string;
  debit: string;
  credit: string;
  baseDebit: string;
  baseCredit: string;
  runningBalance: string;
  /** Signed, in the account's own currency; null on a company-currency account, "0" when only the book value moved. */
  foreignAmount?: string | null;
  foreignRunningBalance?: string | null;
}

export interface TransactionsResult {
  data: CashTransaction[];
  total: number;
  page: number;
  pageSize: number;
  totalPages: number;
  account: { id: string; code: string; name: string; accountType: string; bankName: string | null; accountNumber: string | null; currencyId: string | null; currentBalance: string; cashRegister?: { id: string; name: string; code: string } | null; registers?: { id: string; name: string; code: string }[] };
}

export function useCashAccountTransactions(id: string | undefined, params: { page?: number; pageSize?: number; from?: string; to?: string }) {
  return useQuery({
    queryKey: ['cash-account-transactions', id, params],
    queryFn: async () =>
      (await api.get<TransactionsResult>(`/accounts/cash-flow/${id}/transactions`, { params })).data,
    enabled: !!id,
  });
}

export interface CashFlowTransaction {
  id: string;
  journalEntryId: string;
  entryNumber: string;
  date: string;
  description: string | null;
  sourceType: string;
  type: 'deposit' | 'withdrawal' | 'transfer';
  amount: string;
  direction: 'in' | 'out';
  accountId: string;
  accountName: string;
  fromName: string | null;
  toName: string | null;
}

export interface CashFlowTransactionsResult {
  data: CashFlowTransaction[];
  total: number;
  page: number;
  pageSize: number;
  totalPages: number;
}

export function useCashFlowTransactions(params: { page?: number; pageSize?: number; type?: 'deposit' | 'withdrawal' | 'transfer'; search?: string }) {
  return useQuery({
    queryKey: ['cash-flow-transactions', params],
    queryFn: async () =>
      (await api.get<CashFlowTransactionsResult>('/accounts/cash-flow/transactions', { params })).data,
  });
}

// ─────────────────────── Cash Flow Report (movements) ───────────────────────

export type CashMovementDirection = 'in' | 'out';
export type CashMovementGrouping = 'day' | 'week' | 'month';

export interface CashMovementRow {
  id: string;
  journalEntryId: string;
  entryNumber: string;
  date: string;
  description: string | null;
  sourceType: string | null;
  sourceId: string | null;
  category: string;
  categoryLabel: string;
  accountId: string;
  accountCode: string;
  accountName: string;
  accountType: string | null;
  branchName: string | null;
  costCenterName: string | null;
  direction: CashMovementDirection;
  inflow: string;
  outflow: string;
  amount: string;
  signedAmount: string;
  counterparties: { code: string; name: string }[];
}

export interface CashFlowReportFilters {
  from?: string;
  to?: string;
  accountIds?: string[];
  accountTypes?: string[];
  categories?: string[];
  direction?: 'in' | 'out' | 'all';
  search?: string;
  minAmount?: number;
  groupBy?: CashMovementGrouping;
  page?: number;
  pageSize?: number;
}

export interface CashFlowReportResult {
  filters: Required<Omit<CashFlowReportFilters, 'page' | 'pageSize'>>;
  summary: {
    openingBalance: string;
    /** The part of `openingBalance` that was entered in this period as an old balance; absent when there is none. */
    oldBalances?: string;
    cashIn: string;
    cashOut: string;
    netChange: string;
    closingBalance: string;
    movementCount: number;
    inflowCount: number;
    outflowCount: number;
    largestInflow: string;
    largestOutflow: string;
    externalIn?: string;
    externalOut?: string;
    internalMoved?: string;
  };
  data: CashMovementRow[];
  byAccount: {
    accountId: string;
    code: string;
    name: string;
    accountType: string | null;
    cashIn: string;
    cashOut: string;
    net: string;
    movementCount: number;
  }[];
  byCategory: {
    category: string;
    label: string;
    cashIn: string;
    cashOut: string;
    net: string;
    movementCount: number;
  }[];
  series: {
    period: string;
    cashIn: string;
    cashOut: string;
    net: string;
    runningBalance: string;
    movementCount: number;
  }[];
  accountOptions: { id: string; code: string; name: string; accountType: string | null }[];
  categoryOptions: { key: string; label: string }[];
  page: number;
  pageSize: number;
  total: number;
  totalPages: number;
}

/**
 * Every filter the screen renders is sent to the server, so the summary cards,
 * the rollups and the row list are always computed over the same movement set.
 */
export function useCashFlowReport(filters: CashFlowReportFilters) {
  const params: Record<string, string | number> = {};
  if (filters.from) params.from = filters.from;
  if (filters.to) params.to = filters.to;
  if (filters.accountIds?.length) params.accountIds = filters.accountIds.join(',');
  if (filters.accountTypes?.length) params.accountTypes = filters.accountTypes.join(',');
  if (filters.categories?.length) params.categories = filters.categories.join(',');
  if (filters.direction && filters.direction !== 'all') params.direction = filters.direction;
  if (filters.search?.trim()) params.search = filters.search.trim();
  if (filters.minAmount) params.minAmount = filters.minAmount;
  if (filters.groupBy) params.groupBy = filters.groupBy;
  params.page = filters.page ?? 1;
  params.pageSize = filters.pageSize ?? 50;

  return useQuery({
    queryKey: ['cash-flow-report', params],
    queryFn: async () =>
      (await api.get<CashFlowReportResult>('/accounts/cash-flow/report', { params })).data,
    placeholderData: (prev) => prev,
  });
}

export interface CashFlowOperationInput {
  accountId: string;
  counterpartAccountId: string;
  operationType: string;
  amount: number;
  description: string;
  date?: string;
  /** Foreign-currency account only (ADR-S076): functional units per 1 unit of the account currency. */
  exchangeRate?: number;
}

export interface TreasuryOperationType {
  key: string;
  label: string;
  accounts: Array<{ id: string; code: string; name: string; classification: string }>;
}

/** Deposit / withdrawal types and the counterpart accounts each one may use. */
export function useCashFlowOperationTypes(enabled = true) {
  return useQuery({
    queryKey: ['cash-flow-operation-types'],
    queryFn: async () =>
      (await api.get<{ deposit: TreasuryOperationType[]; withdrawal: TreasuryOperationType[] }>('/accounts/cash-flow/operation-types')).data,
    enabled,
  });
}

export function useCashFlowDeposit() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CashFlowOperationInput) => idempotentPost('/accounts/cash-flow/deposit', input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['cash-account-transactions'] });
      qc.invalidateQueries({ queryKey: ['trial-balance'] });
      qc.invalidateQueries({ queryKey: ['money-overview'] });
      qc.invalidateQueries({ queryKey: ['money-activity'] });
    },
  });
}

export function useCashFlowWithdraw() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CashFlowOperationInput) => idempotentPost('/accounts/cash-flow/withdraw', input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['cash-account-transactions'] });
      qc.invalidateQueries({ queryKey: ['trial-balance'] });
      qc.invalidateQueries({ queryKey: ['money-overview'] });
      qc.invalidateQueries({ queryKey: ['money-activity'] });
    },
  });
}

export function useTreasuryTransfer() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: {
      fromAccountId: string;
      toAccountId: string;
      amount: number;
      date: string;
      reference?: string;
      /** Cross-currency transfer (ADR-S076): amount received in the destination currency. */
      receivedAmount?: number;
      exchangeRate?: number;
    }) => idempotentPost('/treasury/transfer', input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['cash-account-transactions'] });
      qc.invalidateQueries({ queryKey: ['trial-balance'] });
      qc.invalidateQueries({ queryKey: ['money-overview'] });
      qc.invalidateQueries({ queryKey: ['money-activity'] });
    },
  });
}

export function useCreateCashAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: {
      code: string;
      name: string;
      accountType: string;
      currencyId?: string;
      bankName?: string;
      accountNumber?: string;
      isDefault?: boolean;
    }) => (await api.post('/accounts/cash-flow', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['accounts'] });
    },
  });
}

export function useUpdateCashAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...data }: { id: string; name?: string; bankName?: string; accountNumber?: string; isDefault?: boolean }) =>
      (await api.patch(`/accounts/cash-flow/${id}`, data)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['accounts'] });
    },
  });
}

export function useDeleteCashAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/accounts/cash-flow/${id}`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['accounts'] });
    },
  });
}



/* ── Payment Terms (core master, Odoo-style due-date methods) ──── */

export type PaymentTermMethod = 'immediate' | 'net_days' | 'end_of_following_month';

export interface PaymentTerm {
  id: string;
  organizationId: string;
  code: string;
  name: string;
  method: PaymentTermMethod;
  netDays: number;
  discountDays: number | null;
  /** Decimal serializes as string. */
  discountPercent: string | null;
  isActive: boolean;
  sortOrder: number;
  createdAt: string;
  updatedAt: string;
  deletedAt: string | null;
}

export interface PaymentTermInput {
  code: string;
  name: string;
  method: PaymentTermMethod;
  netDays?: number;
  discountDays?: number | null;
  discountPercent?: number | null;
  isActive?: boolean;
  sortOrder?: number;
}

/** Method display labels + due-date hints shared by the page and pickers. */
export const PAYMENT_METHOD_LABELS: Record<PaymentTermMethod, string> = {
  immediate: tx('Immediate Payment'),
  net_days: tx('Days after invoice date'),
  end_of_following_month: tx('End of following month'),
};

export function usePaymentTerms() {
  return useQuery({
    queryKey: ['payment-terms'],
    queryFn: async () => (await api.get<PaymentTerm[]>('/payment-terms')).data,
  });
}

/** Archived (soft-deleted) terms — the restore list. */
export function useDeletedPaymentTerms() {
  return useQuery({
    queryKey: ['payment-terms', 'deleted'],
    queryFn: async () => (await api.get<PaymentTerm[]>('/payment-terms/deleted')).data,
  });
}

export function useCreatePaymentTerm() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: PaymentTermInput) => (await api.post<PaymentTerm>('/payment-terms', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['payment-terms'] });
      notify.success(tx('Payment term created'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdatePaymentTerm() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: { id: string } & Partial<PaymentTermInput>) =>
      (await api.patch<PaymentTerm>(`/payment-terms/${id}`, input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['payment-terms'] });
      notify.success(tx('Payment term updated'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/** Archive (soft delete). Referencing invoices keep their term-name snapshot. */
export function useArchivePaymentTerm() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/payment-terms/${id}`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['payment-terms'] });
      notify.success(tx('Payment term archived'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useRestorePaymentTerm() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.patch(`/payment-terms/${id}/restore`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['payment-terms'] });
      notify.success(tx('Payment term restored'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/* ── Fiscal Positions (core master, Odoo-style tax-treatment labels) ── */

export interface FiscalPosition {
  id: string;
  organizationId: string;
  code: string;
  name: string;
  isActive: boolean;
  sortOrder: number;
  createdAt: string;
  updatedAt: string;
  deletedAt: string | null;
}

export interface FiscalPositionInput {
  code: string;
  name: string;
  isActive?: boolean;
  sortOrder?: number;
}

export function useFiscalPositions() {
  return useQuery({
    queryKey: ['fiscal-positions'],
    queryFn: async () => (await api.get<FiscalPosition[]>('/fiscal-positions')).data,
  });
}

/** Archived (soft-deleted) fiscal positions — the restore list. */
export function useDeletedFiscalPositions() {
  return useQuery({
    queryKey: ['fiscal-positions', 'deleted'],
    queryFn: async () => (await api.get<FiscalPosition[]>('/fiscal-positions/deleted')).data,
  });
}

export function useCreateFiscalPosition() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: FiscalPositionInput) =>
      (await api.post<FiscalPosition>('/fiscal-positions', input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['fiscal-positions'] });
      notify.success(tx('Fiscal position created'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateFiscalPosition() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...input }: { id: string } & Partial<FiscalPositionInput>) =>
      (await api.patch<FiscalPosition>(`/fiscal-positions/${id}`, input)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['fiscal-positions'] });
      notify.success(tx('Fiscal position updated'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

/** Archive (soft delete). Referencing invoices keep their name snapshot. */
export function useArchiveFiscalPosition() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/fiscal-positions/${id}`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['fiscal-positions'] });
      notify.success(tx('Fiscal position archived'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}

export function useRestoreFiscalPosition() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.patch(`/fiscal-positions/${id}/restore`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['fiscal-positions'] });
      notify.success(tx('Fiscal position restored'));
    },
    onError: (e: any) => notify.error(tx('Failed'), e?.response?.data?.message ?? e.message),
  });
}


// ── POS payment methods (mode → finance account binding) ──

export interface PosPaymentMethodConfig {
  id: string;
  code: string;
  label: string;
  kind: 'cash' | 'mobile_money' | 'card' | 'bank' | 'store_credit';
  provider: string | null;
  accountId: string | null;
  accountName: string | null;
  accountCode: string | null;
  icon: string;
  sortOrder: number;
  requiresReference: boolean;
  trackInShift: boolean;
  isActive: boolean;
}

export type PosPaymentMethodInput = Partial<Omit<PosPaymentMethodConfig, 'id' | 'accountName' | 'accountCode'>>;

/** AccountCategory keys each kind may be bound to — mirrors the server's
 *  ALLOWED_CATEGORIES_BY_METHOD so the picker cannot offer an invalid pairing. */
export const POS_METHOD_ACCOUNT_TYPES: Record<string, string[]> = {
  cash: [],
  mobile_money: ['mobile_money'],
  card: ['bank', 'current_asset'],
  bank: ['bank'],
  store_credit: [],
};

export function usePosPaymentMethodConfig() {
  return useQuery({
    queryKey: ['pos-payment-method-config'],
    queryFn: async () => (await api.get<PosPaymentMethodConfig[]>('/accounts/pos-payment-methods')).data,
  });
}

function invalidatePosMethods(qc: ReturnType<typeof useQueryClient>) {
  qc.invalidateQueries({ queryKey: ['pos-payment-method-config'] });
  // The terminal reads its tiles from a different key.
  qc.invalidateQueries({ queryKey: ['pos-payment-methods'] });
  // Accounts list their linked methods; the overview flags unmapped ones.
  qc.invalidateQueries({ queryKey: ['cash-accounts'] });
  qc.invalidateQueries({ queryKey: ['money-overview'] });
  qc.invalidateQueries({ queryKey: ['settlement-sources'] });
}

export function useCreatePosPaymentMethod() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: PosPaymentMethodInput) =>
      (await api.post<PosPaymentMethodConfig>('/accounts/pos-payment-methods', body)).data,
    onSuccess: () => invalidatePosMethods(qc),
  });
}

export function useUpdatePosPaymentMethod() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...body }: PosPaymentMethodInput & { id: string }) =>
      (await api.patch<PosPaymentMethodConfig>(`/accounts/pos-payment-methods/${id}`, body)).data,
    onSuccess: () => invalidatePosMethods(qc),
  });
}

export function useDeletePosPaymentMethod() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => { await api.delete(`/accounts/pos-payment-methods/${id}`); },
    onSuccess: () => invalidatePosMethods(qc),
  });
}

/* ── Detailed Accounting Report ─────────────────────────────────── */

export interface DetailedReportLine {
  id: string;
  date: string;
  entryId: string;
  entryNumber: string;
  entryStatus: string;
  journalCode: string | null;
  journalName: string | null;
  sourceType: string | null;
  sourceId: string | null;
  partnerName: string | null;
  branchName: string | null;
  costCenterName: string | null;
  description: string | null;
  debit: string;
  credit: string;
  balance: string;
}

export interface DetailedReportAccount {
  accountId: string;
  code: string;
  name: string;
  classification: string | null;
  categoryKey: string | null;
  normalBalance: 'debit' | 'credit';
  opening: string;
  /** The part of `opening` that was entered in this period as an old balance; absent when there is none. */
  oldBalances?: string;
  debit: string;
  credit: string;
  movement: string;
  closing: string;
  lineCount: number;
  lines: DetailedReportLine[];
}

export interface DetailedReportResult {
  period: { from: string | null; to: string | null };
  accounts: DetailedReportAccount[];
  totals: {
    opening: string;
    oldBalances?: string;
    debit: string;
    credit: string;
    movement: string;
    closing: string;
    lineCount: number;
  };
  balanced: boolean;
  filtered: boolean;
  truncated: boolean;
  maxLines: number;
}

export interface DetailedReportParams {
  from?: string;
  to?: string;
  accountIds?: string;
  classification?: string;
  branchId?: string;
  costCenterId?: string;
  journalId?: string;
  partnerId?: string;
  includeZero?: boolean;
  summaryOnly?: boolean;
  maxLines?: number;
}

export function useDetailedAccountingReport(params: DetailedReportParams, enabled = true) {
  return useQuery({
    queryKey: ['accounting-detailed-report', params],
    enabled,
    queryFn: async () =>
      (
        await api.get<DetailedReportResult>('/reports/accounting/detailed', {
          // Booleans travel as the literal strings the controller compares against;
          // dropping the falsy ones keeps the query key and the URL stable.
          params: {
            ...params,
            includeZero: params.includeZero ? 'true' : undefined,
            summaryOnly: params.summaryOnly ? 'true' : undefined,
          },
        })
      ).data,
  });
}

/* ── Analytic dimensions (roadmap 2.4, ADR-S025) ──────────────── */

export interface AnalyticDimensionValue {
  id: string;
  code: string;
  name: string;
  parentId: string | null;
  isActive: boolean;
  validFrom: string | null;
  validTo: string | null;
}

export interface AnalyticDimension {
  id: string;
  code: string;
  name: string;
  description: string | null;
  isActive: boolean;
  sortOrder: number;
  valueCount?: number;
  values?: AnalyticDimensionValue[];
}

export interface AnalyticSummaryRow {
  value: string;
  name: string;
  parent: string | null;
  income: string;
  expense: string;
  net: string;
  rollupIncome: string;
  rollupExpense: string;
  rollupNet: string;
  accounts: { accountId: string; code: string; name: string; section: string; amount: string }[];
}

export interface AnalyticSummary {
  dimension: string;
  dimensionName: string;
  values: AnalyticSummaryRow[];
  unassigned: { income: string; expense: string; net: string };
  totals: { income: string; expense: string; net: string };
}

export interface AnalyticAccountRule {
  accountId: string;
  accountCode: string;
  accountName: string;
  dimension: string;
  rule: 'required' | 'forbidden';
}

export function useAnalyticDimensions() {
  return useQuery({
    queryKey: ['analytic-dimensions'],
    queryFn: async () => (await api.get<AnalyticDimension[]>('/analytic-dimensions', { params: { includeInactive: 'true' } })).data,
  });
}

export function useAnalyticDimension(id: string | undefined) {
  return useQuery({
    queryKey: ['analytic-dimensions', id],
    queryFn: async () => (await api.get<AnalyticDimension>(`/analytic-dimensions/${id}`)).data,
    enabled: !!id,
  });
}

function useDimensionMutation<T>(fn: (input: T) => Promise<unknown>, success: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: fn,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['analytic-dimensions'] });
      notify.success(success);
    },
  });
}

export function useCreateAnalyticDimension() {
  return useDimensionMutation(
    async (input: { code: string; name: string; description?: string }) => (await api.post('/analytic-dimensions', input)).data,
    tx('Dimension created'),
  );
}

export function useUpdateAnalyticDimension() {
  return useDimensionMutation(
    async ({ id, ...input }: { id: string; name?: string; isActive?: boolean }) =>
      (await api.patch(`/analytic-dimensions/${id}`, input)).data,
    tx('Dimension updated'),
  );
}

export function useCreateAnalyticValue() {
  return useDimensionMutation(
    async ({ dimensionId, ...input }: { dimensionId: string; code: string; name: string; parentId?: string }) =>
      (await api.post(`/analytic-dimensions/${dimensionId}/values`, input)).data,
    tx('Value created'),
  );
}

export function useUpdateAnalyticValue() {
  return useDimensionMutation(
    async ({ dimensionId, valueId, ...input }: { dimensionId: string; valueId: string; isActive?: boolean }) =>
      (await api.patch(`/analytic-dimensions/${dimensionId}/values/${valueId}`, input)).data,
    tx('Value updated'),
  );
}

export function useAnalyticAccountRules(dimension?: string) {
  return useQuery({
    queryKey: ['analytic-dimensions', 'account-rules', dimension],
    queryFn: async () =>
      (await api.get<AnalyticAccountRule[]>('/analytic-dimensions/account-rules', { params: { dimension } })).data,
  });
}

export function useSetAnalyticAccountRule() {
  return useDimensionMutation(
    async (input: { accountId: string; dimension: string; rule: 'required' | 'optional' | 'forbidden' }) =>
      (await api.put(`/analytic-dimensions/account-rules/${input.accountId}`, { dimension: input.dimension, rule: input.rule }))
        .data,
    tx('Account rule saved'),
  );
}

export function useAnalyticSummary(params: { dimension?: string; from?: string; to?: string; filter?: string }) {
  return useQuery({
    queryKey: ['analytic-dimensions', 'summary', params],
    queryFn: async () => (await api.get<AnalyticSummary>('/analytic-dimensions/reports/summary', { params })).data,
    enabled: !!params.dimension,
  });
}

// ---------------------------------------------------------------- foreign-currency treasury (R-8, ADR-S076)

export interface FxTreasuryAccount {
  accountId: string;
  code: string;
  name: string;
  currencyCode: string;
  functionalCurrency: string;
  state: 'designated' | 'undesignated';
  designatedAt: string | null;
  foreignBalance: string;
  carryingValue: string;
  carryingRate: string | null;
  unknownCurrencyBalance: string;
}

export interface FxSummary {
  functionalCurrency: string;
  realised: string;
  unrealised: string;
  total: string;
  byOrigin: { kind: 'realised' | 'unrealised'; origin: string; gain: string }[];
}

export function useFxTreasuryAccounts() {
  return useQuery({
    queryKey: ['fx-treasury-accounts'],
    queryFn: async () => (await api.get<FxTreasuryAccount[]>('/fx-treasury/accounts')).data,
  });
}

export function useFxSummary(from: string, to: string) {
  return useQuery({
    queryKey: ['fx-treasury-summary', from, to],
    queryFn: async () => (await api.get<FxSummary>('/fx-treasury/summary', { params: { from, to } })).data,
    enabled: !!from && !!to,
  });
}

export function useDesignateFxAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: { accountId: string; foreignBalance: number; date?: string; note?: string }) =>
      idempotentPost('/fx-treasury/designations', input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['fx-treasury-accounts'] });
      qc.invalidateQueries({ queryKey: ['cash-accounts'] });
      qc.invalidateQueries({ queryKey: ['cash-account-transactions'] });
    },
  });
}

/* ── Ledger integrity (Wave C, C3): nightly findings, run-now, posting-key conflicts ── */

export interface IntegrityCheck {
  key: string;
  ok: boolean;
  skipped: boolean;
  invariant: string;
  tolerance: string | null;
  failures: number;
  truncated: boolean;
  rows: Record<string, unknown>[];
  note: string | null;
}

/** The last recorded run (Wave D7). Before the first run `ok` and `checkedAt` are null and `checks` is empty. */
export interface IntegrityReport {
  ok: boolean | null;
  checkedAt: string | null;
  checks: IntegrityCheck[];
}

export interface LedgerFinding {
  id: string;
  checkKey: string;
  status: 'open' | 'resolved';
  failures: number;
  invariant: string;
  sample: Record<string, unknown>[] | null;
  firstSeenAt: string;
  lastSeenAt: string;
  resolvedAt: string | null;
}

export interface PostingKeyConflict {
  id: string;
  postingKey: string;
  journalEntryId: string;
  entryNumber: string | null;
  sourceType: string | null;
  sourceId: string | null;
  pairCount: number;
  createdAt: string;
}

export function useLedgerIntegrityReport(enabled: boolean) {
  return useQuery({
    queryKey: ['ledger-integrity-report'],
    queryFn: async () => (await api.get<IntegrityReport>('/reports/accounting/integrity')).data,
    enabled,
  });
}

export function useLedgerFindings(enabled = true) {
  return useQuery({
    queryKey: ['ledger-integrity-findings'],
    queryFn: async () => (await api.get<LedgerFinding[]>('/reports/accounting/integrity/findings')).data,
    enabled,
  });
}

export function usePostingKeyConflicts() {
  return useQuery({
    queryKey: ['posting-key-conflicts'],
    queryFn: async () =>
      (await api.get<PostingKeyConflict[]>('/reports/accounting/integrity/posting-key-conflicts')).data,
  });
}

export function useRunLedgerIntegrity() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async () =>
      (await api.post<{ ok: boolean; opened: string[]; resolved: string[] }>('/reports/accounting/integrity/run')).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['ledger-integrity-findings'] });
      qc.invalidateQueries({ queryKey: ['ledger-integrity-report'] });
    },
  });
}

export function useResolvePostingKeyConflict() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, resolution }: { id: string; resolution: string }) =>
      (await api.post(`/reports/accounting/integrity/posting-key-conflicts/${id}/resolve`, { resolution })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['posting-key-conflicts'] }),
  });
}
