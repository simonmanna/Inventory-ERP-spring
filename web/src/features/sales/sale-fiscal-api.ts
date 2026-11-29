import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import type { FiscalOperation, FiscalOperationStatus, SalePaymentMode } from './api';

// ADR-S094 C4b: each invoice and credit note of a sale is registered through the fiscal outbox
// (`/sales/orders/:id/fiscal`). Cash sales are retired (ADR-S095).

/** Settle by hand a fiscal operation whose outcome is unknown, after checking with the provider (§5.5). */
export interface ResolveBody {
  resolution: 'issued' | 'not_received';
  fiscalNumber?: string;
  externalRef?: string;
  note: string;
}

export const saleFiscalApi = {
  retryFiscal: async (id: string) => (await api.post<FiscalOperation[]>(`/sales/orders/${id}/fiscal/retry`, {})).data,
  resolveFiscal: async ({ id, fiscalId, body }: { id: string; fiscalId: string; body: ResolveBody }) =>
    (await api.post<FiscalOperation>(`/sales/orders/${id}/fiscal/${fiscalId}/resolve`, body)).data,
};

export function useSaleFiscal(id: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['sales', 'order', id, 'fiscal'],
    queryFn: async () => (await api.get<FiscalOperation[]>(`/sales/orders/${id}/fiscal`)).data,
    enabled: !!id && enabled,
  });
}

/** The organization's payment modes (cash, mobile money, bank), e.g. a customer's preferred payment method. */
export function useSalePaymentModes(enabled = true) {
  return useQuery({
    queryKey: ['sales', 'payment-modes'],
    queryFn: async () => (await api.get<SalePaymentMode[]>('/sales/orders/payment-modes')).data,
    staleTime: 60_000,
    retry: false,
    enabled,
  });
}

export const FISCAL_OPERATION_LABEL: Record<FiscalOperation['operation'], string> = {
  issue: tx('Issue'), cancel: tx('Cancel'), correct: tx('Correction'), credit_note: tx('Credit note'),
};
export const FISCAL_STATUS_LABEL: Record<FiscalOperationStatus, string> = {
  pending: tx('Queued'), sent: tx('Sending'), unknown: tx('Outcome unknown'), review: tx('Needs reconciliation'),
  succeeded: tx('Registered'), failed: tx('Failed'),
};
/** Fiscal operations that are still open: the job, or "Send again", carries them on. */
export const FISCAL_OPEN: FiscalOperationStatus[] = ['pending', 'sent', 'unknown', 'review'];

/** The invoice or credit note a fiscal operation registers, from its request. */
export function fiscalDocumentNumber(op: FiscalOperation): string | null {
  const p = op.requestPayload ?? {};
  const v = p.creditNoteNumber ?? p.invoiceNumber ?? p.number;
  return typeof v === 'string' && v ? v : null;
}
