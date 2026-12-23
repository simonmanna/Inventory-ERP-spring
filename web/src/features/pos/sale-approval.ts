/**
 * What a manager has to approve before a sale can be settled (pure, unit-tested).
 *
 * The till asks once, when the cashier goes to payment, about the cart as it stands. It used to ask when a discount was
 * entered, forget the answer, and ask again after the payment had been entered: a price change three times in one sale.
 */
import { tx } from '@/lib/i18n/tx';
import type { PricedCart } from './priced-cart';
import type { QuoteAuthority } from './use-sale-quote';

export type ApprovalKind = 'below_cost' | 'discount' | 'price_change';

/** A manager's answer; it holds for the cart it was given for (`key`), and is gone once that cart changes. */
export interface SaleApproval {
  key: string;
  managerId: string;
  pin: string;
  /** Why the sale goes below cost, which the server wants next to the approval and keeps with the sale. */
  belowCostReason?: string;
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
  // Whoever is at the till: the owner's rule asks a manager for it too.
  if (input.authority?.belowCostLines?.length) out.push('below_cost');
  if (input.authority?.requiresApproval) out.push('discount');
  if (!input.mayChangePrice && input.lines.some((l) => l.overridePrice != null)) out.push('price_change');
  return out;
}

/** The approval to send with the payment: only the one given for this very cart. */
export function approvalFor(approval: SaleApproval | null | undefined, key: string):
  { overrideById: string; overridePin: string; belowCostReason?: string } | undefined {
  if (!approval || approval.key !== key) return undefined;
  return {
    overrideById: approval.managerId, overridePin: approval.pin,
    ...(approval.belowCostReason ? { belowCostReason: approval.belowCostReason } : {}),
  };
}

/**
 * What the server's refusal of a payment wants a manager for; null when it is about something else. The till may not
 * have known: a cost moved since the cart was priced, or a split bill is paid without a quote.
 */
export function approvalAsked(message: string): ApprovalKind | null {
  // Without an approval, or with one (for a discount) that came without the reason.
  if (/selling below cost/i.test(message)) return 'below_cost';
  if (!/manager (override|approval)/i.test(message)) return null;
  return /price/i.test(message) ? 'price_change' : 'discount';
}

/** The reason already given for what takes these lines below cost: their own, else the one of the whole sale. */
export function givenReason(
  lines: ReadonlyArray<{ priceOverrideReason?: string; discountReason?: string }>, below: readonly number[] | undefined, saleReason?: string | null,
): string {
  for (const i of below ?? []) {
    const own = lines[i]?.priceOverrideReason?.trim() || lines[i]?.discountReason?.trim();
    if (own) return own;
  }
  return saleReason?.trim() ?? '';
}

/** A line below cost as the manager reads it: how many of what, and what they bring in after every discount. */
export function belowCostRow(line: { lineId: string; name: string; quantity: number }, priced: PricedCart, fmt: (n: number) => string): string {
  const kept = priced.subtotal > 0 ? 1 - priced.discount / priced.subtotal : 1; // a discount on the whole sale is on this line too
  return tx('{{qty}} × {{name}} for {{amount}}: below cost', {
    qty: line.quantity, name: line.name, amount: fmt(Math.round((priced.lines[line.lineId]?.amount ?? 0) * kept)),
  });
}

/** The items a refusal names after its colon ("…requires manager approval and PIN: Cola, Gin"). */
export const namedIn = (message: string): string => message.includes(': ') ? message.slice(message.indexOf(': ') + 2) : '';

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
