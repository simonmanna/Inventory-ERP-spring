/**
 * Payment dialog rules shared by the retail and the restaurant till (POS readiness W2b). Pure, unit-tested.
 */
import { idempotencyOf } from '@/lib/idempotent-request';
import { apiErrorMessage } from '@/lib/api-error';

/**
 * What to show when a payment failed: what the request layer knows about an unanswered payment first, then the
 * server's own words, then a refusal made at the till itself (no HTTP answer), then `fallback`. The transport's
 * "Request failed with status code 400" is never shown in front of the server's reason.
 */
export function paymentErrorMessage(e: unknown, fallback: string): string {
  const known = idempotencyOf(e)?.message;
  if (known) return known;
  const server = apiErrorMessage(e, '');
  if (server) return server;
  const err = e as { response?: unknown; message?: unknown } | null | undefined;
  if (err && !err.response && typeof err.message === 'string' && err.message.trim()) return err.message;
  return fallback;
}

/** The method is set up with "reference required" and none was typed: the tender cannot be added yet. */
export function referenceMissing(method: { requiresReference?: boolean } | null | undefined, reference: string): boolean {
  return !!method?.requiresReference && !reference.trim();
}

/**
 * Offer "Request manager override" in the payment dialog: the discount is above the organisation's own approval
 * tier (`discountApproval.tier1`), not a fixed 10 %.
 */
export function overrideOffered(effectiveDiscountPercent: number, tierPercent: number | null | undefined): boolean {
  const tier = Number(tierPercent);
  return effectiveDiscountPercent > (Number.isFinite(tier) && tier >= 0 ? tier : 10);
}

/** What a recovered payment returned, as far as the receipt needs it. */
export interface RecoveredSale {
  invoiceId?: string;
  invoiceNumber?: string;
  receiptHtml?: string;
}

/** The receipt fields of a payment confirmed after a reload (`recoverSaleOperation`), or null when it names no bill. */
export function recoveredSale(result: unknown): RecoveredSale | null {
  const r = (result ?? {}) as Record<string, unknown>;
  const invoiceId = typeof r.invoiceId === 'string' && r.invoiceId ? r.invoiceId : undefined;
  if (!invoiceId) return null;
  return {
    invoiceId,
    invoiceNumber: typeof r.invoiceNumber === 'string' ? r.invoiceNumber : undefined,
    receiptHtml: typeof r.receiptHtml === 'string' ? r.receiptHtml : undefined,
  };
}

/** What a customer owes on account: the unpaid part of their credit sales (`GET /pos/credit/open?partnerId=`). */
export function creditOwed(rows: Array<{ amountResidual: number | string }> | null | undefined): { total: number; count: number } {
  let total = 0;
  let count = 0;
  for (const r of rows ?? []) {
    const left = Number(r.amountResidual);
    if (Number.isFinite(left) && left > 0.005) { total += left; count += 1; }
  }
  return { total: Math.round(total * 100) / 100, count };
}
