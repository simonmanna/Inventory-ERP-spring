/**
 * What a manager has to approve before a sale can be settled (pure, unit-tested).
 *
 * The till asks once, when the cashier goes to payment, about the cart as it stands. It used to ask when a discount was
 * entered, forget the answer, and ask again after the payment had been entered: a price change three times in one sale.
 */
import type { QuoteAuthority } from './use-sale-quote';

export type ApprovalKind = 'discount' | 'price_change';

/** A manager's answer; it holds for the cart it was given for (`key`), and is gone once that cart changes. */
export interface SaleApproval {
  key: string;
  managerId: string;
  pin: string;
}

/** Everything a manager has to approve about the cart, asked for at once; empty when the cashier may settle it. */
export function approvalsNeeded(input: {
  lines: ReadonlyArray<{ overridePrice?: number }>;
  /** The server's reading of the discounts (`authority` of the quote). */
  authority?: QuoteAuthority | null;
  /** The cashier may change prices themselves (`pos:price_override`). */
  mayChangePrice: boolean;
}): ApprovalKind[] {
  const out: ApprovalKind[] = [];
  if (input.authority?.requiresApproval) out.push('discount');
  if (!input.mayChangePrice && input.lines.some((l) => l.overridePrice != null)) out.push('price_change');
  return out;
}

/** The approval to send with the payment: only the one given for this very cart. */
export function approvalFor(approval: SaleApproval | null | undefined, key: string): { overrideById: string; overridePin: string } | undefined {
  return approval && approval.key === key ? { overrideById: approval.managerId, overridePin: approval.pin } : undefined;
}

/** A discount given without a reason, which the server refuses: on the whole sale, or on a line that states none. */
export function reasonMissing(input: {
  lines: ReadonlyArray<{ discountPercent?: number; discountAmount?: number; discountReason?: string }>;
  /** Percent or amount off the whole sale; 0 for none. */
  orderDiscount: number;
  /** The reason given for the sale's discount; it also covers lines without one of their own. */
  reason?: string | null;
}): boolean {
  if (input.reason?.trim()) return false;
  return Number(input.orderDiscount) > 0
    || input.lines.some((l) => (Number(l.discountPercent) > 0 || Number(l.discountAmount) > 0) && !l.discountReason?.trim());
}
