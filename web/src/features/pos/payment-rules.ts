/**
 * Payment dialog rules shared by the retail and the restaurant till (POS readiness W2b). Pure, unit-tested.
 */
import type { QueryClient } from '@tanstack/react-query';
import { idempotencyOf } from '@/lib/idempotent-request';
import { apiErrorMessage } from '@/lib/api-error';
import { keptOnDevice } from './refusal';
import { tx } from '@/lib/i18n/tx';

/**
 * What to show when a payment failed: what the request layer knows about an unanswered payment first, then the
 * server's own words, then a refusal made at the till itself (no HTTP answer), then `fallback`. The transport's
 * "Request failed with status code 400" is never shown in front of the server's reason.
 */
export function paymentErrorMessage(e: unknown, fallback: string): string {
  const known = idempotencyOf(e)?.message;
  if (known) return known;
  if (keptOnDevice(e)) return tx('The server has not answered, so this may already be saved. Try again with the same amounts: it is never booked twice.');
  const err = e as { response?: { status?: number }; message?: unknown; operationKey?: string } | null | undefined;
  // `operationKey`: the payment was sent, and the next press asks for the same one again.
  if (err?.operationKey && Number(err.response?.status) >= 500) {
    return tx('The server reported an error, so this may already be saved. Try again with the same amounts: it is never booked twice.');
  }
  const server = apiErrorMessage(e, '');
  if (server) return server;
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

/** A customer's standing on account, as `GET /pos/customers/:id/credit` gives it. */
export interface CreditStanding {
  /** 0 = no limit configured. */
  creditLimit: number;
  available: number | null;
  creditHold: boolean;
  /** False: a customer without a limit may not buy on account. Absent on an older server. */
  allowUnlimited?: boolean;
}

/** Key of a customer's standing; `orderId` is the saved sale being charged, which the server then leaves out. */
export const creditStatusKey = (partnerId?: string, orderId?: string | null) => ['pos-credit', 'status', partnerId, orderId ?? null] as const;

/**
 * The newest standing this till has read of a customer, for whichever sale: shown until the server answers, and all
 * there is while the connection is gone.
 */
export function lastKnownCredit<T extends CreditStanding>(qc: QueryClient, partnerId?: string): T | undefined {
  const read = qc.getQueryCache().findAll({ queryKey: ['pos-credit', 'status', partnerId] }).filter((q) => q.state.data);
  return read.sort((a, b) => b.state.dataUpdatedAt - a.state.dataUpdatedAt)[0]?.state.data as T | undefined;
}

/**
 * Why this sale cannot go on the customer's account, null when it can. The server decides; the till says it before the
 * cashier tries. `money` prints an amount.
 */
export function creditProblem(info: CreditStanding | null | undefined, total: number, money: (n: number) => string): string | null {
  if (!info) return null;
  if (info.creditHold) return tx('This customer is on credit hold — new credit sales are blocked.');
  if (!(info.creditLimit > 0) && info.allowUnlimited === false) {
    return tx('This customer has no credit limit, so they cannot buy on account. Ask the office to set one, or take payment now.');
  }
  if (info.available != null && info.available + 0.01 < total) {
    return tx('Over the credit limit: only {{v1}} of credit is left.', { v1: money(info.available) });
  }
  return null;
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
