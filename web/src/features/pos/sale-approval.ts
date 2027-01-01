/**
 * What a manager has to approve before a sale can be settled (pure, unit-tested).
 *
 * The till asks once, when the cashier goes to payment, about the cart as it stands. It used to ask when a discount was
 * entered, forget the answer, and ask again after the payment had been entered: a price change three times in one sale.
 */
import { tx } from '@/lib/i18n/tx';
import type { PricedCart } from './priced-cart';
import type { QuoteAuthority } from './use-sale-quote';

/** What a manager approves about a sale (`price_list`: ADR-S113, a list its customer does not have anyway). */
export type ApprovalKind = 'below_cost' | 'price_list' | 'discount' | 'price_change';
/** All a manager approves at a till (the server's `APPROVER_PERMISSION` kinds the till asks for). */
export type OverrideKind = ApprovalKind | 'void' | 'manual_refund' | 'no_sale' | 'cash_out' | 'discard_sale';
/** What a registered till can check a manager's PIN for by itself, without a connection. */
export type TillCheckedKind = ApprovalKind | 'void';

/**
 * What a price that is too low is below: the cost of the goods, or only the smallest margin the company wants on them.
 * Both are approved as `below_cost`, with a reason; the words are different.
 */
export type LowPrice = 'cost' | 'margin';

/** A manager's answer; it holds for the cart it was given for (`key`), and is gone once that cart changes. */
export interface SaleApproval {
  key: string;
  managerId: string;
  managerName?: string;
  /** What was approved. */
  kinds: ApprovalKind[];
  /** Goes with the payment; the till never writes it down. */
  pin?: string;
  /**
   * When it was given. Without a `pin`, and not `kept`, the till checked it by itself because it had no connection; that
   * counts as long as it has none (`approved`).
   */
  approvedAt?: string;
  /**
   * The server keeps this approval with the saved sale (ADR-S113, sales on a chosen price list) and finds it itself: no
   * PIN goes with the payment, also not when the sale was parked, or the page was loaded again.
   */
  kept?: boolean;
  /** Why the price is that low, which the server wants next to the approval and keeps with the sale. */
  belowCostReason?: string;
}

/** The lines (from 0) the quote names as too low, and what each is below. */
export function lowLines(authority?: QuoteAuthority | null): Map<number, LowPrice> {
  const out = new Map<number, LowPrice>();
  for (const i of authority?.belowMarginLines ?? []) out.set(i, 'margin');
  for (const i of authority?.belowCostLines ?? []) out.set(i, 'cost');
  return out;
}

/** What to call it: below cost when any line is, by the quote or by the `refusal` of a payment. */
export function lowPrice(authority?: QuoteAuthority | null, refusal = ''): LowPrice {
  const lines = [...lowLines(authority).values()];
  if (lines.length) return lines.includes('cost') ? 'cost' : 'margin';
  return /smallest margin/i.test(refusal) ? 'margin' : 'cost';
}

export const lowPriceTitle = (low: LowPrice): string =>
  low === 'margin' ? tx('Manager approval: below the smallest margin') : tx('Manager approval: selling below cost');

/** Everything a manager has to approve about the cart, asked for at once; empty when the cashier may settle it. */
export function approvalsNeeded(input: {
  lines: ReadonlyArray<{ overridePrice?: number }>;
  /** The server's reading of the discounts (`authority` of the quote). */
  authority?: QuoteAuthority | null;
  /** The price list of the sale, as the quote has it. */
  priceList?: { needsApproval?: boolean } | null;
  /** The cashier may change prices themselves (`pos:price_override`), and so choose any price list. */
  mayChangePrice: boolean;
}): ApprovalKind[] {
  const out: ApprovalKind[] = [];
  // Whoever is at the till: the owner's rule asks a manager for it too.
  if (lowLines(input.authority).size > 0) out.push('below_cost');
  if (!input.mayChangePrice && input.priceList?.needsApproval) out.push('price_list');
  if (input.authority?.requiresApproval) out.push('discount');
  if (!input.mayChangePrice && input.lines.some((l) => l.overridePrice != null)) out.push('price_change');
  return out;
}

/**
 * The question after the server refused a payment for want of `kind`: that and everything else the sale needs, in the
 * order of the till. The reason for a low price is only asked when it comes first, and a new approval replaces the last.
 */
export function approvalsAfterRefusal(kind: ApprovalKind, needed: readonly ApprovalKind[]): ApprovalKind[] {
  return (['below_cost', 'price_list', 'discount', 'price_change'] as const).filter((k) => k === kind || needed.includes(k));
}

/**
 * True when this very cart was approved for all of `kinds`; a low price also needs its reason. One that the till checked
 * by itself is good for a sale it keeps for later: once `connected` again, the server asks for the PIN as for every sale.
 */
export function approved(approval: SaleApproval | null | undefined, key: string, kinds: readonly ApprovalKind[], connected = true): boolean {
  return !!approval && approval.key === key && kinds.every((k) => approval.kinds.includes(k))
    && (!kinds.includes('below_cost') || !!approval.belowCostReason)
    && (!connected || !!approval.pin || !!approval.kept);
}

/** The approval the server keeps with a sale that was called back, for the cart it is now (`key`). */
export function keptApproval(
  kept: { managerId: string; managerName: string; kinds: ApprovalKind[]; reason?: string | null; approvedAt?: string } | null | undefined, key: string,
): SaleApproval | undefined {
  return kept ? {
    key, managerId: kept.managerId, managerName: kept.managerName, kinds: kept.kinds, kept: true,
    ...(kept.approvedAt ? { approvedAt: kept.approvedAt } : {}),
    ...(kept.reason ? { belowCostReason: kept.reason } : {}),
  } : undefined;
}

/** A manager's approval as a payment carries it to the server. */
export interface PaymentApproval {
  overrideById: string;
  overridePin: string;
  belowCostReason?: string;
  /** For this device only (`submitSaleOperation`): what the manager is asked about with the PIN. */
  _approvedKind: ApprovalKind;
}

/** The approval to send with the payment: only the one given for this very cart, by a PIN. */
export function approvalFor(approval: SaleApproval | null | undefined, key: string): PaymentApproval | undefined {
  if (!approval?.pin || approval.key !== key) return undefined;
  return {
    overrideById: approval.managerId, overridePin: approval.pin, _approvedKind: approval.kinds[0],
    ...(approval.belowCostReason ? { belowCostReason: approval.belowCostReason } : {}),
  };
}

/** What a sale that a till makes without a connection says about its approval (ADR-S113): the till's word, never the PIN. */
export interface TillApproval {
  approvedById: string;
  kinds: ApprovalKind[];
  approvedAt?: string;
  reason?: string;
}

/**
 * The approval that goes with a sale the till keeps for later: the one given for this very cart, also when the server
 * keeps it with the parked sale. There the server goes by its own, which it has checked, unless a price changed since:
 * then this is all it has.
 */
export function tillApprovalFor(approval: SaleApproval | null | undefined, key: string): TillApproval | undefined {
  if (!approval || approval.key !== key) return undefined;
  return {
    approvedById: approval.managerId, kinds: approval.kinds, approvedAt: approval.approvedAt,
    ...(approval.belowCostReason ? { reason: approval.belowCostReason } : {}),
  };
}

/**
 * What the server's refusal of a payment wants a manager for; null when it is about something else. The till may not
 * have known: a cost moved since the cart was priced, or a split bill is paid without a quote. An approval that another
 * sale has used up is asked for again as it was: `needed` is what the till knows the sale to need.
 */
export function approvalAsked(message: string, needed: readonly ApprovalKind[] = []): ApprovalKind | null {
  if (/approval of this sale was used/i.test(message)) return needed[0] ?? 'price_list';
  // Without an approval, or with one (for a discount) that came without the reason.
  if (/selling below cost/i.test(message)) return 'below_cost';
  if (!/manager (override|approval)/i.test(message)) return null;
  if (/price list/i.test(message)) return 'price_list';
  return /price/i.test(message) ? 'price_change' : 'discount';
}

/** The reason already given for what makes these lines so cheap: their own, else the one of the whole sale. */
export function givenReason(
  lines: ReadonlyArray<{ priceOverrideReason?: string; discountReason?: string }>, below: readonly number[] | undefined, saleReason?: string | null,
): string {
  for (const i of below ?? []) {
    const own = lines[i]?.priceOverrideReason?.trim() || lines[i]?.discountReason?.trim();
    if (own) return own;
  }
  return saleReason?.trim() ?? '';
}

/** A line that is too cheap as the manager reads it: how many of what, and what they bring in after every discount. */
export function lowPriceRow(
  line: { lineId: string; name: string; quantity: number }, priced: PricedCart, fmt: (n: number) => string, low: LowPrice = 'cost',
): string {
  const kept = priced.subtotal > 0 ? 1 - priced.discount / priced.subtotal : 1; // a discount on the whole sale is on this line too
  const row = { qty: line.quantity, name: line.name, amount: fmt(Math.round((priced.lines[line.lineId]?.amount ?? 0) * kept)) };
  return low === 'margin' ? tx('{{qty}} × {{name}} for {{amount}}: below the smallest margin', row)
    : tx('{{qty}} × {{name}} for {{amount}}: below cost', row);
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
