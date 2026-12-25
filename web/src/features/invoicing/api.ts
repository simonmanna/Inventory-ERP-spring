import { idempotentPost } from '@/lib/idempotent-request';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { PaginatedResult } from '@erp/shared';
import type { OldDocument } from '@/features/finance/api';
import { api } from '@/lib/api';

export type InvoiceDiscountType = 'percentage' | 'fixed_amount';
export type InvoiceDiscountSource = 'manual' | 'promotion' | 'loyalty' | 'coupon';

export interface Invoice extends OldDocument {
  id: string;
  documentNumber: string;
  partnerId: string;
  partner?: { id: string; name: string };
  issueDate: string;
  dueDate: string | null;
  /** Payment term master id (loose ref) + name snapshot from sale time. */
  paymentTermId: string | null;
  paymentTermName: string | null;
  status: string;
  subtotal: string;
  discountTotal: string;
  discountType: InvoiceDiscountType;
  discountValue: string;
  discountSource: InvoiceDiscountSource;
  discountReason: string | null;
  discountAppliedBy: string | null;
  discountApprovedBy: string | null;
  discountApprovedAt: string | null;
  taxAmount: string;
  totalAmount: string;
  amountPaid: string;
  amountResidual: string;
  paymentStatus: string;
  paymentMode: string | null;
  fiscalPositionId: string | null;
  fiscalPositionName: string | null;
  invoicingJournalId: string | null;
  invoicingJournalName: string | null;
  salespersonId: string | null;
  salespersonName: string | null;
  deliveryDate: string | null;
  deliveryAddress: string | null;
  incoterm: string | null;
  incotermLocation: string | null;
  sourceDocument: string | null;
  settlementStatus: string;
  branchId: string | null;
  reference: string | null;
  notes: string | null;
  journalEntryId: string | null;
  /** Document currency code (null = functional) and its rate to the functional currency. */
  currencyId?: string | null;
  exchangeRate?: string | number | null;
  documentType?: string;
  /** `opening_balance`: a debt taken over from other books, not an invoice of this company. */
  sourceType?: string | null;
  reversedDocumentId?: string | null;
  cancelledAt?: string | null;
  cancelledBy?: string | null;
  /** Present once the document was reversed by its document-level workflow (cancel / void / reverse). */
  reversal?: DocumentReversal | null;
}

/**
 * The record of a document-level reversal (V520 `DocumentReversal`): who reversed the document, when and why, the
 * journal entries it reversed and posted, and the allocations it released.
 */
export interface DocumentReversal {
  id: string;
  documentType: 'sales_invoice' | 'vendor_bill' | 'credit_note' | 'debit_note' | 'payment';
  documentId: string;
  documentNumber: string | null;
  partnerId: string | null;
  reason: string;
  originalEntryIds: string[];
  reversalEntryIds: string[];
  unwound: Array<Record<string, unknown>>;
  reversedBy: string | null;
  reversedAt: string;
}

export interface InvoiceLine {
  id: string;
  productId?: string | null;
  accountId?: string | null;
  /** Odoo line type: 'product' | 'section' | 'note'. */
  lineType: string;
  /** GL account the line posts to (Odoo Account column). */
  account?: { id: string; code: string; name: string } | null;
  /** Tax row joined by loose ref at read time. */
  tax?: { id: string; name: string; rate: string } | null;
  description: string;
  quantity: string;
  unitPrice: string;
  discountPercent: string;
  discountType: InvoiceDiscountType;
  discountAmount: string;
  discountReason: string | null;
  discountSource: InvoiceDiscountSource;
  discountAppliedBy: string | null;
  discountApprovedBy: string | null;
  discountApprovedAt: string | null;
  subtotal: string;
  taxAmount: string;
  total: string;
  /** Unit the line was entered in and the base units per 1 of it, frozen at entry (ADR-S003). */
  uomId?: string | null;
  uomFactor?: string | null;
}

export interface InvoiceAllocation {
  paymentId: string;
  amount: string;
  payment?: {
    direction: string;
    paymentDate: string;
    paymentMethod: string;
    reference?: string | null;
    paymentNumber?: string | null;
  };
}

export interface InvoiceDetail extends Invoice {
  lines: InvoiceLine[];
  allocations?: InvoiceAllocation[];
  /** Supplier bills only: the total written off (part of `amountPaid`); absent when nothing was written off. */
  writtenOff?: string;
}

export interface InvoiceLineInput {
  productId?: string;
  /** GL account override of a line (vendor bills: a service line without a product). */
  accountId?: string;
  description?: string;
  quantity: number;
  unitPrice?: number;
  discountPercent?: number;
  /** Product unit for this line; the server defaults to the product's sales (bills: purchase) unit. */
  uomId?: string;
  /** ADR-S058: the product variant of the line. */
  variantId?: string;
  /** ADR-S071: several taxes (groups, reverse charge on bills); omitted = the product's tax. */
  taxIds?: string[];
}

export interface CreateInvoiceInput {
  partnerId: string;
  issueDate: string;
  dueDate?: string;
  paymentTermId?: string;
  /** Payment method intent — how the sale will be settled. */
  paymentMode?: string;
  /** Fiscal position (loose ref to core FiscalPosition master). */
  fiscalPositionId?: string;
  /** Invoicing journal (loose ref to Journal master). */
  invoicingJournalId?: string;
  /** Salesperson (loose ref to HrEmployee). */
  salespersonId?: string;
  /** Delivery intent (Odoo Other Info). */
  deliveryDate?: string;
  deliveryAddress?: string;
  incoterm?: string;
  incotermLocation?: string;
  sourceDocument?: string;
  reference?: string;
  notes?: string;
  lines: InvoiceLineInput[];
}

export function useInvoices(params: {
  page?: number;
  pageSize?: number;
  search?: string;
  status?: string;
  paymentStatus?: string;
  settlementStatus?: string;
  dateFrom?: string;
  dateTo?: string;
}) {
  return useQuery({
    queryKey: ['invoices', params],
    queryFn: async () => (await api.get<PaginatedResult<Invoice>>('/invoices', { params })).data,
  });
}

/**
 * The day a document is due. Without a due date an ordinary invoice is due on its own date; an old debt is due on no known
 * day (null), because its date is only the day it was entered here.
 */
export function dueDay(d: Pick<Invoice, 'dueDate' | 'issueDate' | 'sourceType'>): string | null {
  return d.dueDate ?? (d.sourceType === 'opening_balance' ? null : d.issueDate);
}

/**
 * Every posted invoice a customer still owes on, oldest due first, for recording one receipt over several invoices.
 * `/invoices` is paged newest first, so all pages are read: stopping at the first would hide the oldest debts. POS
 * sales are returned apart (`pos`): they are settled on the sale itself, which also closes the till order.
 */
export function useOpenCustomerInvoices(partnerId: string) {
  return useQuery({
    queryKey: ['invoices', 'open-for-receipt', partnerId],
    enabled: !!partnerId,
    queryFn: async () => {
      const rows = new Map<string, Invoice & { source?: string }>();
      for (const paymentStatus of ['unpaid', 'partially_paid']) {
        for (let page = 1; ; page += 1) {
          const { data, meta } = (await api.get<PaginatedResult<Invoice & { source?: string }>>('/invoices', {
            params: { partnerId, status: 'posted', paymentStatus, page, pageSize: 200 },
          })).data;
          data.forEach((d) => rows.set(d.id, d));
          if (page >= meta.totalPages) break;
        }
      }
      const open = [...rows.values()].filter((d) => Number(d.amountResidual) > 0);
      const due = (d: Invoice) => String(d.dueDate ?? d.oldDate ?? d.issueDate);
      return {
        invoices: open.filter((d) => d.source !== 'pos').sort((a, b) => due(a).localeCompare(due(b))),
        pos: open.filter((d) => d.source === 'pos'),
      };
    },
  });
}

export function useInvoice(id: string | undefined) {
  return useQuery({
    queryKey: ['invoice', id],
    queryFn: async () => (await api.get<InvoiceDetail>(`/invoices/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateInvoice() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: CreateInvoiceInput) =>
      idempotentPost<Invoice>('/invoices', input),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['invoices'] }),
  });
}

export function usePostInvoice() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => idempotentPost<Invoice>(`/invoices/${id}/post`),
    onSuccess: (_d, id) => {
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice', id] });
    },
  });
}

// ---- Journal-entry preview (invoices/new "Journal Entry" tab) ----

export interface JournalPreviewAccount {
  id: string;
  code: string;
  name: string;
}

export interface JournalPreviewLine {
  lineNumber: number;
  account: JournalPreviewAccount | null;
  partnerName: string | null;
  description: string | null;
  debit: string | null;
  credit: string | null;
}

export interface InvoiceJournalPreview {
  journal: {
    id: string;
    code: string;
    name: string;
    journalType: string;
  };
  postingDate: string;
  description: string | null;
  lines: JournalPreviewLine[];
  debitTotal: string;
  creditTotal: string;
  balanced: boolean;
}

/** Server-side dry-run of the entry the invoice will post (read-only, writes nothing). */
export function useInvoiceJournalPreview() {
  return useMutation({
    mutationFn: async (input: CreateInvoiceInput) =>
      (await api.post<InvoiceJournalPreview>('/invoices/journal-preview', input)).data,
  });
}

/** Cancel (reverse) a posted invoice; the reason is mandatory (document reversals, owner decision 2026-11-17). */
export function useCancelInvoice() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, reason }: { id: string; reason: string }) =>
      idempotentPost<Invoice>(`/invoices/${id}/cancel`, { reason }),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice', id] });
    },
  });
}

export interface CreatePaymentInput {
  partnerId: string;
  paymentDate: string;
  amount: number;
  paymentMethod?: string;
  reference?: string;
  accountId?: string;
  cashSessionId?: string;
  allowOverpayment?: boolean;
  allocations?: { documentId: string; amount: number }[];
  /** Purchase readiness H7: the supplier's verified bank account a bank transfer goes to (supplier payments). */
  supplierBankAccountId?: string;
  /** SF-14: a receipt in the invoice's foreign currency (ISO code); the rate is optional (blank = rate table). */
  currencyCode?: string;
  exchangeRate?: number;
}

export function useCreatePayment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CreatePaymentInput) => idempotentPost('/payments', input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['payments'] });
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice'] });
    },
  });
}

export interface AgingBuckets {
  current: string;
  d1_30: string;
  d31_60: string;
  d61_90: string;
  d90_plus: string;
}

export interface AgingRow extends OldDocument {
  documentId: string;
  documentNumber: string;
  partnerName: string;
  dueDate: string | null;
  daysOverdue: number;
  residual: string;
  bucket: string;
}

export interface Aging {
  asOf: string;
  buckets: AgingBuckets;
  total: string;
  rows: AgingRow[];
}

export function useArAging(asOf?: string, enabled = true) {
  return useQuery({
    queryKey: ['ar-aging', asOf],
    enabled,
    queryFn: async () =>
      (await api.get<Aging>('/reports/ar/aging', { params: asOf ? { asOf } : {} })).data,
  });
}

// ---- Credit notes (Documents of type credit_note) ----

export interface CreateCreditNoteInput {
  partnerId: string;
  issueDate: string;
  reference?: string;
  notes?: string;
  reversedDocumentId?: string;
  lines: InvoiceLineInput[];
}

export function useCreditNotes(params: { page?: number; pageSize?: number; search?: string }) {
  return useQuery({
    queryKey: ['credit-notes', params],
    queryFn: async () => (await api.get<PaginatedResult<Invoice>>('/credit-notes', { params })).data,
  });
}

export function useCreditNote(id: string | undefined) {
  return useQuery({
    queryKey: ['credit-note', id],
    queryFn: async () => (await api.get<InvoiceDetail>(`/credit-notes/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateCreditNote() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: CreateCreditNoteInput) =>
      idempotentPost<Invoice>('/credit-notes', input),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['credit-notes'] }),
  });
}

/** Post a credit note. `disposition` decides what happens to returned goods:
 *  'restock' (default) puts them back on the shelf and reverses COGS; 'scrap'
 *  writes them off (revenue reversed only). */
export function usePostCreditNote() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (arg: string | { id: string; disposition?: 'restock' | 'scrap' }) => {
      const id = typeof arg === 'string' ? arg : arg.id;
      const disposition = typeof arg === 'string' ? undefined : arg.disposition;
      const qs = disposition ? `?disposition=${disposition}` : '';
      return idempotentPost<Invoice>(`/credit-notes/${id}/post${qs}`);
    },
    onSuccess: (_d, arg) => {
      const id = typeof arg === 'string' ? arg : arg.id;
      qc.invalidateQueries({ queryKey: ['credit-notes'] });
      qc.invalidateQueries({ queryKey: ['credit-note', id] });
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice'] });
    },
  });
}

/**
 * Reverse a posted credit note (document reversals, owner decision 2026-11-17): GL mirrored, its allocations given
 * back to the invoices, restocked goods issued back out. Needs `credit_note:reverse` and a reason.
 */
export function useReverseCreditNote() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, reason }: { id: string; reason: string }) =>
      idempotentPost<InvoiceDetail>(`/credit-notes/${id}/reverse`, { reason }),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['credit-notes'] });
      qc.invalidateQueries({ queryKey: ['credit-note', id] });
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice'] });
    },
  });
}

// ---- Payments / Receipts ----

export interface Payment {
  id: string;
  paymentNumber: string;
  partnerId: string;
  partner?: { id: string; name: string };
  direction: string;
  paymentDate: string;
  paymentMethod: string;
  amount: string;
  allocatedAmount: string;
  unallocatedAmount: string;
  reference: string | null;
  /** Tender account the money went into (cash, bank, mobile money). */
  accountId?: string | null;
  status: string;
  /** Payment currency code (null = functional) and the rate it was booked at. */
  currencyId?: string | null;
  exchangeRate?: string | number | null;
}

export interface PaymentAllocation {
  id: string;
  amount: string;
  document: { id: string; documentNumber: string; documentType: string };
}

export interface PaymentDetail extends Payment {
  allocations: PaymentAllocation[];
}

export function usePayments(params: { page?: number; pageSize?: number; search?: string }) {
  return useQuery({
    queryKey: ['payments', params],
    queryFn: async () => (await api.get<PaginatedResult<Payment>>('/payments', { params })).data,
  });
}

export function usePayment(id: string | undefined) {
  return useQuery({
    queryKey: ['payment', id],
    queryFn: async () => (await api.get<PaymentDetail>(`/payments/${id}`)).data,
    enabled: !!id,
  });
}

/** An order whose goods a supplier bill took over shows whether that bill is open or paid, in the list and on its page. */
function refreshOrders(qc: ReturnType<typeof useQueryClient>) {
  qc.invalidateQueries({ queryKey: ['purchase-orders'] });
  qc.invalidateQueries({ queryKey: ['purchase-order'] });
}

export function useVoidPayment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, reason, correctionSessionId }: { id: string; reason: string; correctionSessionId?: string }) =>
      idempotentPost(`/payments/${id}/void`, { reason, ...(correctionSessionId ? { correctionSessionId } : {}) }),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['payments'] });
      qc.invalidateQueries({ queryKey: ['supplier-payments'] });
      qc.invalidateQueries({ queryKey: ['payment', id] });
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice'] });
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense'] });
      refreshOrders(qc);
    },
  });
}

/** FX-2 F: allocate a posted payment's unallocated remainder (an advance) to open invoices / bills of its partner. */
export function useAllocatePayment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, allocations }: { id: string; allocations: { documentId: string; amount: number }[] }) =>
      idempotentPost<PaymentDetail>(`/payments/${id}/allocations`, { allocations }),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['payment', id] });
      qc.invalidateQueries({ queryKey: ['payments'] });
      qc.invalidateQueries({ queryKey: ['supplier-payments'] });
      qc.invalidateQueries({ queryKey: ['invoices'] });
      qc.invalidateQueries({ queryKey: ['invoice'] });
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense'] });
      refreshOrders(qc);
    },
  });
}

// ---- Vendor bills / Expenses (Accounts Payable) ----

export interface CreateExpenseInput {
  partnerId: string;
  issueDate: string;
  dueDate?: string;
  reference?: string;
  notes?: string;
  lines: InvoiceLineInput[];
  /** ADR-S071: withholding tax applied to every product line; the bill's residual is net of it. */
  withholdingTaxId?: string;
}

export function useExpenses(params: {
  page?: number;
  pageSize?: number;
  search?: string;
  status?: string;
  partnerId?: string;
}) {
  return useQuery({
    queryKey: ['expenses', params],
    queryFn: async () => (await api.get<PaginatedResult<Invoice>>('/vendor-bills', { params })).data,
  });
}

export function useExpense(id: string | undefined) {
  return useQuery({
    queryKey: ['expense', id],
    queryFn: async () => (await api.get<InvoiceDetail>(`/vendor-bills/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateExpense() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CreateExpenseInput) => idempotentPost<Invoice>('/vendor-bills', input),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['expenses'] }),
  });
}

export function useUpdateExpense() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, input }: { id: string; input: CreateExpenseInput }) =>
      (await api.patch<Invoice>(`/vendor-bills/${id}`, input)).data,
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense', id] });
    },
  });
}

/** Override flags need `three_way_match:override` / `approvals:decide`; the API checks them. */
export interface PostExpenseOptions {
  override3WM?: boolean;
  overrideApproval?: boolean;
}

export function usePostExpense() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, options }: { id: string; options?: PostExpenseOptions }) =>
      idempotentPost<Invoice>(`/vendor-bills/${id}/post`, options ?? {}),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense', id] });
      qc.invalidateQueries({ queryKey: ['ap-aging'] });
      refreshOrders(qc);
    },
  });
}

/** Void (reverse) a posted supplier bill; the reason is mandatory (document reversals, owner decision 2026-11-17). */
export function useVoidExpense() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, reason }: { id: string; reason: string }) =>
      idempotentPost<Invoice>(`/vendor-bills/${id}/cancel`, { reason }),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense', id] });
      qc.invalidateQueries({ queryKey: ['ap-aging'] });
      refreshOrders(qc);
    },
  });
}

/** Supplier write-off body: `amount` omitted = the whole open balance, `accountId` omitted = purchase discounts. */
export interface BillWriteOffInput {
  amount?: number;
  accountId?: string;
  reason: string;
}

/**
 * Write off (part of) a posted bill's open balance through the supplier sub-ledger: Dr AP (supplier) / Cr a
 * non-control income or expense account (control-account policy, 2026-11-17).
 */
export function useWriteOffBill() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, body }: { id: string; body: BillWriteOffInput }) =>
      idempotentPost<InvoiceDetail>(`/vendor-bills/${id}/write-off`, body),
    onSuccess: (_d, { id }) => {
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense', id] });
      qc.invalidateQueries({ queryKey: ['ap-aging'] });
      refreshOrders(qc);
    },
  });
}

// ---- Supplier payments (outbound) ----

export function useSupplierPayments(params: { page?: number; pageSize?: number; search?: string }) {
  return useQuery({
    queryKey: ['supplier-payments', params],
    queryFn: async () => (await api.get<PaginatedResult<Payment>>('/supplier-payments', { params })).data,
  });
}

export function useCreateSupplierPayment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (input: CreatePaymentInput) => idempotentPost('/supplier-payments', input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['supplier-payments'] });
      qc.invalidateQueries({ queryKey: ['expenses'] });
      qc.invalidateQueries({ queryKey: ['expense'] });
      qc.invalidateQueries({ queryKey: ['ap-aging'] });
      refreshOrders(qc);
    },
  });
}

export interface ApAgingBucketTotal {
  label: string;
  amount: string | number;
}

export type ApAgingBucketKey = 'current' | 'b1_30' | 'b31_60' | 'b61_90' | 'b90p';

export interface ApAgingPartner {
  partnerId: string;
  partnerName: string;
  total: string | number;
  /** Purchase readiness B2: supplier payments not yet allocated to a bill (total = buckets − unapplied). */
  unapplied?: string | number;
  buckets: Record<ApAgingBucketKey, string | number>;
}

export interface ApAging {
  asOf: string;
  buckets: Record<ApAgingBucketKey, ApAgingBucketTotal>;
  total: string | number;
  unapplied?: string | number;
  partners: ApAgingPartner[];
  source: 'snapshot' | 'live';
}

export function useApAging(asOf?: string, enabled = true) {
  return useQuery({
    queryKey: ['ap-aging', asOf],
    enabled,
    queryFn: async () => (await api.get<ApAging>('/reports/ap/aging', { params: asOf ? { asOf } : {} })).data,
  });
}

export interface PaymentScheduleRow {
  documentId: string;
  documentNumber: string;
  partnerId: string;
  partnerName: string | null;
  reference: string | null;
  issueDate: string;
  dueDate: string | null;
  amountResidual: string;
  plannedDate: string | null;
  plannedAmount: string | null;
  onHold: boolean;
  notes: string | null;
  /** Planned date, else the due date; none for an old balance without a due date. */
  paymentDate: string | null;
  scheduledAmount: string;
  daysOverdue: number;
  bucket: 'overdue' | 'next_7_days' | 'next_30_days' | 'later' | 'on_hold';
}

export interface PaymentSchedule {
  asOf: string;
  totals: { overdue: string; next7Days: string; next30Days: string; later: string; onHold: string; total: string };
  rows: PaymentScheduleRow[];
}

export function usePaymentSchedule(params: { partnerId?: string; from?: string; to?: string }) {
  return useQuery({
    queryKey: ['payment-schedule', params],
    queryFn: async () => (await api.get<PaymentSchedule>('/vendor-bills/payment-schedule', { params })).data,
  });
}

export function usePlanPayment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...plan }: {
      id: string;
      plannedDate?: string;
      plannedAmount?: number;
      onHold: boolean;
      notes?: string;
    }) => (await api.put(`/vendor-bills/${id}/payment-schedule`, plan)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['payment-schedule'] }),
  });
}

export interface SupplierLedger {
  openingBalance: number;
  closingBalance: number;
  transactions: Array<{
    id: string;
    date: string;
    type: string;
    reference: string;
    description: string;
    debit: number;
    credit: number;
    balance: number;
    status: string;
  }>;
}

export function useSupplierLedger(partnerId: string | undefined) {
  return useQuery({
    queryKey: ['supplier-ledger', partnerId],
    queryFn: async () => (await api.get<SupplierLedger>(`/vendor-bills/suppliers/${partnerId}/ledger`)).data,
    enabled: !!partnerId,
  });
}
