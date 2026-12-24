import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { PaginatedResult } from '@erp/shared';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';

export interface StatementLineRow {
  id: string;
  postedAt: string;
  externalRef: string | null;
  description: string;
  amount: string;
  currencyCode: string;
  status: 'unmatched' | 'matched' | 'excluded' | 'partial';
  note: string | null;
  matchedPaymentId: string | null;
  matchedPaymentNumber: string | null;
  /** Entry number when the line is matched to a ledger line that has no payment. */
  matchedEntryNumber?: string | null;
  /** ADR-S073: rule that matched the line and the entry a posting rule made. */
  matchedRuleId?: string | null;
  journalEntryId?: string | null;
}

export interface BankReconciliationSummary {
  bookBalance: string;
  statementTotal: string;
  matchedTotal: string;
  unmatchedTotal: string;
  unmatchedCount: number;
  excludedTotal: string;
  excludedCount: number;
  outstandingInbound: string;
  outstandingOutbound: string;
  outstandingPayments: number;
}

export interface PaymentCandidate {
  id: string;
  paymentNumber: string;
  paymentDate: string;
  amount: string;
  direction: string;
  reference: string | null;
  partnerName: string | null;
}

/** A posted ledger line no statement line is matched to and no payment stands behind. */
export interface LedgerItem {
  id: string;
  journalEntryId: string;
  entryNumber: string;
  postingDate: string;
  description: string | null;
  sourceType: string | null;
  amount: string;
}

export interface ReconciliationRun {
  id: string;
  startedAt: string;
  finishedAt: string | null;
  matched: number;
  unmatched: number;
  totalAmount: string;
  notes: string | null;
}

const KEY = 'bank-reconciliation';

export function useStatementLines(params: {
  bankAccountId: string;
  status?: string;
  search?: string;
  page: number;
  pageSize: number;
}) {
  return useQuery({
    queryKey: [KEY, 'lines', params],
    queryFn: async () =>
      (await api.get<PaginatedResult<StatementLineRow>>('/bank-reconciliation/lines', { params })).data,
    enabled: !!params.bankAccountId,
  });
}

export function useBankReconciliationSummary(bankAccountId: string) {
  return useQuery({
    queryKey: [KEY, 'summary', bankAccountId],
    queryFn: async () =>
      (await api.get<BankReconciliationSummary>('/bank-reconciliation/summary', { params: { bankAccountId } })).data,
    enabled: !!bankAccountId,
  });
}

export function useReconciliationRuns(bankAccountId: string) {
  return useQuery({
    queryKey: [KEY, 'runs', bankAccountId],
    queryFn: async () =>
      (await api.get<ReconciliationRun[]>('/bank-reconciliation/runs', { params: { bankAccountId } })).data,
    enabled: !!bankAccountId,
  });
}

export function usePaymentCandidates(lineId: string | undefined) {
  return useQuery({
    queryKey: [KEY, 'candidates', lineId],
    queryFn: async () => (await api.get<PaymentCandidate[]>(`/bank-reconciliation/lines/${lineId}/candidates`)).data,
    enabled: !!lineId,
  });
}

export function useLedgerCandidates(lineId: string | undefined) {
  return useQuery({
    queryKey: [KEY, 'ledger-candidates', lineId],
    queryFn: async () => (await api.get<LedgerItem[]>(`/bank-reconciliation/lines/${lineId}/ledger-candidates`)).data,
    enabled: !!lineId,
  });
}

/** Unreconciled ledger lines up to a day, to state which are still on their way to the bank. */
export function useLedgerItems(bankAccountId: string, asOf: string, enabled: boolean) {
  return useQuery({
    queryKey: [KEY, 'ledger-items', bankAccountId, asOf],
    queryFn: async () =>
      (
        await api.get<{ data: LedgerItem[]; truncated: boolean }>('/bank-reconciliation/ledger-items', {
          params: { bankAccountId, asOf },
        })
      ).data,
    enabled: enabled && !!bankAccountId && !!asOf,
  });
}

function useReconciliationMutation<V, R>(fn: (vars: V) => Promise<R>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: fn,
    onSuccess: () => qc.invalidateQueries({ queryKey: [KEY] }),
  });
}

export function useAutoMatch() {
  return useReconciliationMutation((input: { bankAccountId: string; dateToleranceDays: number }) =>
    idempotentPost<{ matched: number; unmatched: number }>(
      `/bank-reconciliation/match?bankAccountId=${encodeURIComponent(input.bankAccountId)}`,
      { dateToleranceDays: input.dateToleranceDays, signed: true },
    ),
  );
}

export function useMatchLine() {
  return useReconciliationMutation(({ lineId, ...target }: { lineId: string; paymentId?: string; journalLineId?: string }) =>
    idempotentPost(`/bank-reconciliation/lines/${lineId}/match`, target),
  );
}

export function useExcludeLine() {
  return useReconciliationMutation((input: { lineId: string; note: string }) =>
    idempotentPost(`/bank-reconciliation/lines/${input.lineId}/exclude`, { note: input.note }),
  );
}

export function useUnmatchLine() {
  return useReconciliationMutation((lineId: string) => idempotentPost(`/bank-reconciliation/unmatch/${lineId}`));
}

/** ACC-6 statement proof: closing + outstanding book items vs ledger + unrecorded statement lines. */
export interface ReconciliationStatement {
  bankAccountId: string;
  asOf: string;
  closingBalance: string;
  ledgerBalance: string;
  outstandingBook: string;
  unrecordedStatement: string;
  /** Statement lines up to the day that nothing in the books is matched to. */
  openStatementLines: number;
  difference: string;
  reconciled: boolean;
  lockedThrough: string | null;
  id?: string;
}

export function useReconciliationStatement(params: {
  bankAccountId: string;
  asOf: string;
  closingBalance: string;
  inTransitLineIds: string[];
}) {
  const closing = params.closingBalance.trim();
  const inTransit = params.inTransitLineIds.join(',');
  return useQuery({
    queryKey: [KEY, 'statement', params.bankAccountId, params.asOf, closing, inTransit],
    queryFn: async () =>
      (
        await api.get<ReconciliationStatement>('/bank-reconciliation/statement', {
          params: {
            bankAccountId: params.bankAccountId,
            asOf: params.asOf,
            closingBalance: closing,
            inTransitLineIds: inTransit || undefined,
          },
        })
      ).data,
    enabled: !!params.bankAccountId && !!params.asOf && closing !== '' && Number.isFinite(Number(closing)),
  });
}

/** Lock a reconciled statement (refused by the server unless the difference is zero). */
export function useLockStatement() {
  return useReconciliationMutation(
    (input: { bankAccountId: string; asOf: string; closingBalance: number; notes?: string; inTransitLineIds?: string[]; acceptOpenLines?: boolean }) =>
      idempotentPost<ReconciliationStatement>('/bank-reconciliation/statement', input),
  );
}

/** One lock of the account; a reopened one stays in the list with who reopened it and why. */
export interface StatementLock {
  id: string;
  statementDate: string;
  closingBalance: string;
  lockedAt: string;
  lockedByName: string | null;
  reopenedAt: string | null;
  reopenedByName: string | null;
  reopenReason: string | null;
  /** The lock in force: the only one that can be reopened. */
  latest: boolean;
}

export function useStatementLocks(bankAccountId: string) {
  return useQuery({
    queryKey: [KEY, 'statements', bankAccountId],
    queryFn: async () => (await api.get<StatementLock[]>('/bank-reconciliation/statements', { params: { bankAccountId } })).data,
    enabled: !!bankAccountId,
  });
}

/** Reopen the latest lock, with a reason (may be refused until somebody approves it). */
export function useReopenStatement() {
  return useReconciliationMutation((input: { id: string; reason: string }) =>
    idempotentPost<{ statementDate: string; lockedThrough: string | null; withdrawnSignOffs: number }>(
      `/bank-reconciliation/statements/${input.id}/reopen`,
      { reason: input.reason },
    ),
  );
}
