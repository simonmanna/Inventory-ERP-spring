/**
 * ADR-S100 — restaurant tips. A tip is not revenue: it rides on the payment
 * (`tip` on checkout / settle / split-bill settle), never on the invoice, and is
 * paid out to staff from the shift's drawer (POST /pos/tips/payout).
 */
import type { PaymentTender } from '@/pages/pos/types';

export type TipMethod = 'cash' | 'card' | 'mobile_money' | 'bank';
export const TIP_METHODS: TipMethod[] = ['cash', 'card', 'mobile_money', 'bank'];

export interface TipInput { amount: number; method: TipMethod; accountId?: string }

/** Tip methods offered: cash always, plus each non-cash method already used on the bill. */
export function tipMethodsFor(tenders: Pick<PaymentTender, 'method'>[]): TipMethod[] {
  const used = new Set<string>(tenders.map((t) => t.method));
  return TIP_METHODS.filter((m) => m === 'cash' || used.has(m));
}

/** The `tip` body field, or undefined when no (positive) tip was entered. A non-cash tip goes to the account the bill used. */
export function tipPayload(amount: number, method: TipMethod, tenders: PaymentTender[]): TipInput | undefined {
  if (!Number.isFinite(amount) || amount <= 0) return undefined;
  const accountId = method === 'cash' ? undefined : tenders.find((t) => t.method === method)?.accountId;
  return accountId ? { amount, method, accountId } : { amount, method };
}

/**
 * Cash handed over and change once a cash tip is kept from it. The server computes
 * change = amountTendered − tenders − cash tip, so the handed amount must cover the tip.
 */
export function settleWithTip(paid: number, change: number, tip?: TipInput): { amountTendered?: number; change: number } {
  const cashTip = tip?.method === 'cash' ? tip.amount : 0;
  if (cashTip <= 0) return { amountTendered: change > 0 ? paid + change : undefined, change };
  const handed = paid + Math.max(change, cashTip);
  return { amountTendered: handed, change: Math.max(0, change - cashTip) };
}

/** Outstanding tips for the shift (what may still be paid out). */
export function tipsOutstanding(summary?: { collected?: string | number; paidOut?: string | number } | null): number {
  if (!summary) return 0;
  return Math.max(0, Number(summary.collected ?? 0) - Number(summary.paidOut ?? 0));
}
