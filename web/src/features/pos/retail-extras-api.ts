/**
 * Retail till extras API (R-series): gift cards, no-receipt returns and the POS fiscal (EFRIS) outbox.
 * Money routes carry an Idempotency-Key that survives a lost answer (idempotentPost).
 */
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';
import type { FiscalOperation, GiftCard } from './retail-extras';

/* ---- gift cards ---- */

export interface SellGiftCardBody {
  code?: string;
  amount: number;
  cashSessionId: string;
  method: 'cash' | 'card' | 'mobile_money';
  accountId?: string;
  partnerId?: string;
  expiresAt?: string;
  note?: string;
}

/** `POST /pos/gift-cards` (pos:checkout, Idempotency-Key). */
export function useSellGiftCard() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: SellGiftCardBody) => idempotentPost<GiftCard>('/pos/gift-cards', body),
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['pos-reports'] }); },
  });
}

/** `GET /pos/gift-cards/{code}` — 404 "Gift card not found". */
export async function fetchGiftCard(code: string): Promise<GiftCard> {
  return (await api.get<GiftCard>(`/pos/gift-cards/${encodeURIComponent(code.trim())}`)).data;
}

/* ---- no-receipt return ---- */

export interface NoReceiptReturnBody {
  cashSessionId: string;
  reason: string;
  lines: Array<{ productId: string; variantId?: string; quantity: number; unitPrice?: number }>;
  refundTo: 'cash' | 'store_credit';
  partnerId?: string;
  stockDisposition: 'restock' | 'no_return';
  overrideById: string;
  overridePin: string;
}

export interface NoReceiptReturnResult {
  id: string;
  number: string;
  amount: number | string;
  taxAmount: number | string;
  refundTo: 'cash' | 'store_credit';
  partnerId: string | null;
}

/** `POST /pos/returns/no-receipt` (pos:refund, Idempotency-Key, manager approval `manual_refund`). */
export function useNoReceiptReturn() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: NoReceiptReturnBody) => idempotentPost<NoReceiptReturnResult>('/pos/returns/no-receipt', body),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['pos-store-credit'] });
      // W2b: a cash refund leaves the drawer, so the shift's expected cash is read again.
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['session-reconciliation'] });
    },
  });
}

/* ---- fiscal (EFRIS) ---- */

/** `GET /pos/invoices/{id}/fiscal` (pos:read): the invoice's fiscal operations (empty without a provider). */
export function useInvoiceFiscal(invoiceId: string | null | undefined) {
  return useQuery({
    queryKey: ['pos-fiscal', invoiceId],
    enabled: !!invoiceId,
    retry: false,
    queryFn: async () => (await api.get<FiscalOperation[]>(`/pos/invoices/${invoiceId}/fiscal`)).data ?? [],
  });
}

export interface FiscalQueueRow {
  id: string;
  invoiceId: string;
  invoiceNumber: string | null;
  operation: string;
  status: string;
  attempts: number;
  lastError: string | null;
  fiscalNumber: string | null;
  createdAt: string;
}

/** `GET /pos/fiscal/queue?status=open|failed|all` (pos:read). */
export function useFiscalQueue(status: 'open' | 'failed' | 'all') {
  return useQuery({
    queryKey: ['pos-fiscal-queue', status],
    queryFn: async () => (await api.get<{ data: FiscalQueueRow[] }>('/pos/fiscal/queue', { params: { status } })).data.data ?? [],
    refetchInterval: 30_000,
  });
}

function useFiscalInvalidate() {
  const qc = useQueryClient();
  return (invoiceId: string) => {
    qc.invalidateQueries({ queryKey: ['pos-fiscal', invoiceId] });
    qc.invalidateQueries({ queryKey: ['pos-fiscal-queue'] });
  };
}

/** `POST /pos/invoices/{id}/fiscal/retry` (pos:override, Idempotency-Key). */
export function useRetryFiscal() {
  const invalidate = useFiscalInvalidate();
  return useMutation({
    mutationFn: (invoiceId: string) => idempotentPost<FiscalOperation[]>(`/pos/invoices/${invoiceId}/fiscal/retry`, {}),
    onSuccess: (_d, invoiceId) => invalidate(invoiceId),
  });
}

export interface ResolveFiscalBody {
  resolution: 'issued' | 'not_received';
  fiscalNumber?: string;
  externalRef?: string;
  note: string;
}

/** `POST /pos/invoices/{id}/fiscal/{fiscalId}/resolve` (pos:override) — only for `review` / `unknown` operations. */
export function useResolveFiscal() {
  const invalidate = useFiscalInvalidate();
  return useMutation({
    mutationFn: async ({ invoiceId, fiscalId, body }: { invoiceId: string; fiscalId: string; body: ResolveFiscalBody }) =>
      (await api.post<FiscalOperation>(`/pos/invoices/${invoiceId}/fiscal/${fiscalId}/resolve`, body)).data,
    onSuccess: (_d, v) => invalidate(v.invoiceId),
  });
}
