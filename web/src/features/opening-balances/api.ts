import { useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { PERMISSIONS, type PaginatedResult } from '@erp/shared';
import { api } from '@/lib/api';
import { idempotentPost, idempotentPut } from '@/lib/idempotent-request';
import { useAuthStore } from '@/stores/auth.store';

// ADR-S108: the move from the old books. Old balances are entered, approved and posted as opening balance entries.

/** Any of these opens the entries; without one a user sees only what belongs to a customer they may see anyway. */
export const OPENING_ENTRY_PERMISSIONS: string[] = [
  PERMISSIONS.openingBalance.read, PERMISSIONS.openingBalance.create, PERMISSIONS.openingBalance.approve, PERMISSIONS.openingBalance.close,
];

/** What an old balance is about: a customer or supplier (a debt, or money paid in advance), or an account of the company. */
export type OpeningArea = 'customer_debt' | 'customer_advance' | 'supplier_debt' | 'supplier_advance' | 'bank' | 'cash' | 'tax' | 'account';
/** Of an account: the company has it or is owed it (`debit`), or it owes it (`credit`). */
export type OpeningSide = 'debit' | 'credit';
export type VatStatus = 'not_declared' | 'not_applicable' | 'declared' | 'unknown';
export type EntryStatus = 'waiting_approval' | 'returned' | 'posted' | 'reversed' | 'cancelled';
export type LineStatus = 'waiting' | 'posted' | 'reversed' | 'cancelled';

/** The cut-off date of the company, and what lies before it (or before the date that was asked for). */
export interface OpeningMigration {
  /** False: the installation has not switched the feature on, and every page looks as it did before. */
  enabled: boolean;
  declaredVatEnabled: boolean;
  cutOffDate: string | null;
  status: 'open' | 'finished' | null;
  round: number | null;
  timezone: string;
  booksLockedThrough: string | null;
  postedEntries: number;
  canChange: boolean;
  /** What keeps the date from changing: the move is finished, opening stock is posted, or other old balances are. */
  fixedBy: 'finished' | 'stock' | 'entries' | null;
  equityAccount: { id: string; code: string; name: string } | null;
  journalCode: string | null;
  /** On: nobody who entered or corrected an entry can approve it. */
  twoPersonRule: boolean;
  entriesBefore: number;
  firstEntriesBefore: Array<{ id: string; entryNumber: string | null; postingDate: string; description: string | null; sourceType: string | null; status: string }>;
}

export interface OpeningVatInput {
  status: VatStatus;
  taxId?: string;
  amount?: number;
  invoiceNumber?: string;
  month?: string;
}

export interface OpeningLineInput {
  area: OpeningArea;
  partnerId?: string;
  accountId?: string;
  side?: OpeningSide;
  amount?: number;
  currencyCode?: string;
  exchangeRate?: number;
  reference?: string;
  oldDate?: string;
  dueDate?: string;
  description?: string;
  addToExisting?: boolean;
  vat?: OpeningVatInput;
}

/** Something to correct, or worth a second look. `line` counts from 1; `field` is named as in {@link OpeningLineInput}. */
export interface OpeningFinding {
  line: number;
  field: string;
  message: string;
}

/** In the company's currency. `assets` is all it has or is owed, `liabilities` all it owes, customers and suppliers included. */
export interface OpeningTotals {
  customerDebt: string | number;
  customerAdvance: string | number;
  supplierDebt: string | number;
  supplierAdvance: string | number;
  assets: string | number;
  liabilities: string | number;
}

export interface OpeningPreview {
  valid: boolean;
  problems: OpeningFinding[];
  warnings: OpeningFinding[];
  cutOffDate: string;
  balanceDate: string;
  /** False while the cut-off date is not reached or its period is closed for good. */
  canPostNow: boolean;
  /** The day it would be posted on. */
  postingDate: string;
  currencyCode: string;
  totals: OpeningTotals;
  journal: Array<{ accountId: string | null; code: string; name: string; debit: string | number | null; credit: string | number | null }>;
}

export interface OpeningEntryRow extends OpeningTotals {
  id: string;
  number: string;
  status: EntryStatus;
  version: number;
  cutOffDate: string;
  reference: string | null;
  notes: string | null;
  createdByName: string | null;
  createdAt: string;
  approvedByName: string | null;
  approvedAt: string | null;
  returnedByName: string | null;
  returnedAt: string | null;
  returnReason: string | null;
  cancelledByName: string | null;
  cancelledAt: string | null;
  cancelReason: string | null;
  reversedByName: string | null;
  reversedAt: string | null;
  reversalReason: string | null;
  approvalRequestId: string | null;
  approvalStatus: 'pending' | 'approved' | 'rejected' | 'cancelled' | null;
  lineCount: number;
  partnerCount: number;
  partnerName: string | null;
  accountCount: number;
  accountName: string | null;
  /** On the accounts of the company itself, by side. */
  otherAssets: string | number;
  otherLiabilities: string | number;
  reversedAmount: string | number;
}

export interface OpeningEntryLine {
  id: string;
  lineNumber: number;
  area: OpeningArea;
  status: LineStatus;
  /** Null on a line of an account. */
  partnerId: string | null;
  partnerCode: string | null;
  partnerName: string | null;
  accountId?: string;
  accountCode?: string;
  accountName?: string;
  side?: OpeningSide;
  amount: string | number;
  currencyCode: string;
  exchangeRate: string | number;
  baseAmount: string | number;
  reference: string | null;
  oldDate: string | null;
  dueDate: string | null;
  description: string | null;
  addToExisting: boolean;
  vat: { status: VatStatus; taxId: string | null; amount: string | number | null; invoiceNumber: string | null; month: string | null; decidedAt: string | null } | null;
  document: { id: string; number: string; type: string; status: string; amountPaid: string | number; amountResidual: string | number } | null;
  deposit: { id: string; number: string; status: string; available: string | number } | null;
  /** What we had paid a supplier in advance. */
  payment?: { id: string; number: string; status: string; available: string | number };
  journalEntry: { id: string; entryNumber: string; postingDate: string; balanceDate: string } | null;
  reversal: { reversedAt: string; reversedById: string | null; reason: string | null } | null;
}

export interface OpeningEntry extends OpeningEntryRow {
  /** Who entered or corrected it. */
  makerIds: string[];
  lines: OpeningEntryLine[];
}

/** Something that was done with an entry, from the audit trail. */
export interface OpeningEntryStep {
  what: 'entered' | 'corrected' | 'returned' | 'approved' | 'vat_decided' | 'cancelled' | 'reversed';
  at: string;
  byName: string | null;
  reason: string | null;
  vatStatus: VatStatus | null;
  /** The numbers of the lines it was about; empty when it was about the whole entry. */
  lines: number[];
}

/** An entry as it is opened on its own; what an action answers with has no history. */
export interface OpeningEntryWithHistory extends OpeningEntry {
  history: OpeningEntryStep[];
}

export interface OpeningSummary {
  customers: number;
  receivables: string | number;
  advances: string | number;
  /** Suppliers, and accounts of the company itself: only for a user who may see them (`openKinds`). */
  suppliers?: number;
  payables?: string | number;
  supplierAdvances?: string | number;
  accounts?: number;
  /** In the bank and in cash. */
  money?: string | number;
  otherAssets?: string | number;
  otherLiabilities?: string | number;
  waiting: number;
  waitingAmount: string | number;
  returned: number;
  /** Posted advances nobody has decided the VAT of: they cannot be used yet. */
  vatToDecide: number;
  currencyCode: string;
}

/** The posted old balances of one kind, in the company's currency at the rate of each balance. */
export interface OldBalanceTotals {
  count: number;
  total: string | number;
  left: string | number;
  /** Entered, but not posted yet; in no other figure. */
  waiting: string | number;
  paid?: string | number;
  credited?: string | number;
  used?: string | number;
  refunded?: string | number;
  /** By debit notes to the customer; only when there are some. */
  added?: string | number;
  /** What nothing above explains. */
  other?: string | number;
  overdue?: { amount: string | number; days: number };
}

export interface OldBalanceLine {
  id: string;
  area: OpeningArea;
  status: LineStatus;
  /** Null for a balance of the older page. */
  entryId: string | null;
  number: string;
  reference: string | null;
  oldDate: string | null;
  dueDate: string | null;
  description: string | null;
  amount: string | number;
  currencyCode: string;
  documentId: string | null;
  depositId: string | null;
  paymentId?: string;
  left?: string | number;
  daysOverdue?: number;
  vatStatus?: VatStatus | null;
  reversalReason?: string;
}

/** `advance`: an old debt was paid from an advance; `used`: an old advance paid something. */
export type OldBalanceEventKind =
  | 'opened' | 'payment' | 'advance' | 'credit_note' | 'debit_note' | 'write_off' | 'used' | 'refunded' | 'given_back' | 'reversed';

/** One step in the life of an old balance; `amount` is what it changed, up is positive. */
export interface OldBalanceEvent {
  at: string;
  kind: OldBalanceEventKind;
  area: OpeningArea;
  reference: string | null;
  oldNumber: string | null;
  amount: string | number;
  reason?: string;
}

/** What a customer or supplier brought along from the old books, and what became of it. */
export interface PartnerOldBalances {
  partnerId: string;
  cutOffDate: string | null;
  status: 'open' | 'finished' | null;
  currencyCode: string;
  debt: OldBalanceTotals | null;
  advance: OldBalanceTotals | null;
  entries: Array<{ id: string; number: string; status: EntryStatus; createdAt: string; createdByName: string | null; approvedAt: string | null; approvedByName: string | null }>;
  lines: OldBalanceLine[];
  history: OldBalanceEvent[];
}

/** An account that takes an old balance of its own. */
export interface OpeningAccount {
  id: string;
  code: string;
  name: string;
  area: OpeningArea;
  /** The side it usually stands on. */
  side: OpeningSide;
  /** Of an account of money: the one currency it is kept in. */
  currencyCode: string | null;
}

// Entries wait for a decision, so they are never kept for the offline view; what a customer brought along may be.
const LIVE = 'opening-balance-entries';
const KEPT = 'opening-balances';

/** A payment or a cancelled invoice changes an old balance as well, and those pages do not know about it: read again. */
const ALWAYS_READ = { staleTime: 0 };

export function useOpeningMigration(enabled = true) {
  return useQuery({
    queryKey: [LIVE, 'migration'],
    enabled,
    staleTime: 5 * 60_000,
    queryFn: async () => (await api.get<OpeningMigration>('/opening-balances/migration')).data,
  });
}

/** Whether this installation takes opening balance entries, for users who could work with them. Nobody else is asked for. */
export function useOpeningEntriesOn(): boolean {
  const may = useAuthStore((s) => OPENING_ENTRY_PERMISSIONS.some((p) => s.permissions.includes(p)));
  return useOpeningMigration(may).data?.enabled === true;
}

/**
 * Whether an approval rule can be set for a document type. Opening balances are offered where they are used, and wherever
 * there is a rule for them already.
 */
export function useApprovalTypes(ruled: string[] = []): (type: string) => boolean {
  const on = useOpeningEntriesOn();
  return (type) => type !== 'opening_balance' || on || ruled.includes(type);
}

/** What lies before a date somebody is thinking of. */
export function useCutOffCandidate(candidate: string, enabled: boolean) {
  return useQuery({
    queryKey: [LIVE, 'migration', candidate],
    enabled: enabled && !!candidate,
    queryFn: async () => (await api.get<OpeningMigration>('/opening-balances/migration', { params: { candidate } })).data,
  });
}

export function useOpeningSummary(enabled: boolean) {
  return useQuery({
    queryKey: [LIVE, 'summary'],
    enabled,
    ...ALWAYS_READ,
    queryFn: async () => (await api.get<OpeningSummary>('/opening-balances/summary')).data,
  });
}

export function useOpeningEntries(params: { status?: EntryStatus; partnerId?: string; page?: number; pageSize?: number }, enabled = true) {
  return useQuery({
    queryKey: [LIVE, 'list', params],
    enabled,
    ...ALWAYS_READ,
    queryFn: async () => (await api.get<PaginatedResult<OpeningEntryRow>>('/opening-balances/entries', { params })).data,
  });
}

export function useOpeningEntry(id: string | undefined) {
  return useQuery({
    queryKey: [LIVE, 'one', id],
    enabled: !!id,
    ...ALWAYS_READ,
    queryFn: async () => (await api.get<OpeningEntryWithHistory>(`/opening-balances/entries/${id}`)).data,
  });
}

export function usePartnerOldBalances(whose: 'customer' | 'supplier', partnerId: string | undefined, enabled = true) {
  return useQuery({
    queryKey: [KEPT, whose, partnerId],
    enabled: enabled && !!partnerId,
    ...ALWAYS_READ,
    queryFn: async () => (await api.get<PartnerOldBalances>(`/opening-balances/${whose}s/${partnerId}`)).data,
  });
}

/** The accounts an old balance can be entered on: money, taxes and everything no register of its own is kept for. */
export function useOpeningAccounts(enabled: boolean) {
  return useQuery({
    queryKey: [LIVE, 'accounts'],
    enabled,
    queryFn: async () => (await api.get<OpeningAccount[]>('/opening-balances/accounts')).data,
  });
}

export interface OpeningPreviewBody {
  lines: OpeningLineInput[];
  /** The entry that is corrected: its own lines are no duplicates. */
  entryId?: string;
  /** The customer or supplier on a form that is not saved yet; the lines without one are theirs. */
  newPartner?: { name?: string; receivableAccountId?: string; payableAccountId?: string };
}

/** What the lines would post, and what is wrong with them; writes nothing. */
export const previewOpeningBalance = async (body: OpeningPreviewBody) => (await api.post<OpeningPreview>('/opening-balances/preview', body)).data;

export function useOpeningPreview(body: OpeningPreviewBody | null) {
  return useQuery({
    queryKey: ['opening-balance-preview', body],
    enabled: !!body && body.lines.length > 0,
    staleTime: 0,
    retry: false,
    placeholderData: (previous: OpeningPreview | undefined) => previous,
    queryFn: () => previewOpeningBalance(body!),
  });
}

/** An old balance changes what somebody owes or what an account holds, so everything that shows it is read again. */
export function refreshAfterOpeningBalance(qc: QueryClient) {
  for (const key of [
    LIVE, KEPT, 'trial-balance', 'balance-sheet', 'general-ledger', 'account-ledger', 'journal-entries', 'statement', 'invoices', 'invoice',
    'customer-deposits', 'credit', 'ar-aging', 'sales', 'partners', 'partner', 'partners-stats',
    'expenses', 'expense', 'vendor-bills', 'payments', 'payment', 'supplier-payments', 'supplier-balances', 'supplier-ledger', 'supplier-stats',
    'ap-aging', 'payment-schedule', 'cash-accounts', 'cash-account-transactions', 'money-overview', 'money-activity',
  ]) {
    void qc.invalidateQueries({ queryKey: [key] });
  }
}

export const createOpeningEntry = (body: { reference?: string; notes?: string; lines: OpeningLineInput[] }) =>
  idempotentPost<OpeningEntry>('/opening-balances/entries', body);

export const approveOpeningEntry = (entry: Pick<OpeningEntry, 'id' | 'version'>) =>
  idempotentPost<OpeningEntry>(`/opening-balances/entries/${entry.id}/approve`, { version: entry.version });

/** A change to one entry, or to the cut-off date; whatever happens, the pages read the state again. */
export function useOpeningAction<T, V>(run: (v: V) => Promise<T>) {
  const qc = useQueryClient();
  return useMutation({ mutationFn: run, onSettled: () => refreshAfterOpeningBalance(qc) });
}

export const setCutOffDate = (cutOffDate: string) => idempotentPut<OpeningMigration>('/opening-balances/migration', { cutOffDate });

export const correctOpeningEntry = ({ id, ...body }: { id: string; version: number; reference?: string; notes?: string; lines: OpeningLineInput[] }) =>
  idempotentPut<OpeningEntry>(`/opening-balances/entries/${id}`, body);

export const returnOpeningEntry = ({ id, reason }: { id: string; reason: string }) =>
  idempotentPost<OpeningEntry>(`/opening-balances/entries/${id}/return`, { reason });

export const cancelOpeningEntry = ({ id, reason }: { id: string; reason: string }) =>
  idempotentPost<OpeningEntry>(`/opening-balances/entries/${id}/cancel`, { reason });

export const reverseOpeningEntry = ({ id, reason, lineIds }: { id: string; reason: string; lineIds?: string[] }) =>
  idempotentPost<OpeningEntry>(`/opening-balances/entries/${id}/reverse`, lineIds ? { reason, lineIds } : { reason });

export const decideOpeningVat = ({ id, lineId, status }: { id: string; lineId: string; status: VatStatus }) =>
  idempotentPost<OpeningEntry>(`/opening-balances/entries/${id}/lines/${lineId}/vat`, { status });
