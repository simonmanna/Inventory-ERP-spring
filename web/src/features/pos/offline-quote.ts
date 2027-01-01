/**
 * The cart priced on the device while the server cannot be reached (ADR-S083; pure, unit-tested).
 *
 * The server's quote carries the price list, the size and the quantity prices. Without it the till used to charge the
 * shelf price, so a wholesale customer paid too much and a wholesale sale on account was refused when it was sent. This
 * builds the same shape from the synced scopes. The server still prices the sale again when it arrives.
 *
 * It also says whether a manager has to approve the discounts (ADR-S113). What the goods cost never goes to a till, so a
 * price that is too low is only found by the server.
 */
import type { SyncOp } from '@/lib/offline/types';
import { estimatePrice, packsOf, type CustomerCredit, type PriceList } from '@/features/sales-field/offline-sales';
import type { CreditStanding } from './payment-rules';
import { pricedCart } from './priced-cart';
import type { CartLine } from './types';
import type { QuoteAuthority } from './use-sale-quote';

type Row = Record<string, unknown>;

/** What a registered till has synced, as far as prices and credit need it. */
export interface OfflineTillData {
  products: Map<string, Row>;
  /** The price of a size, by its id. */
  variantPrices: Map<string, number>;
  /** Base units per unit, by `productId:uomId`. */
  unitFactors: Map<string, number>;
  /** The synced units of each product, for its full packs (ADR-S115). */
  units?: Map<string, Row[]>;
  priceLists: PriceList[];
  credit: Map<string, CustomerCredit>;
  ops: SyncOp[];
}

/**
 * What a browser that is no registered till knows for its prices: the products of the till and their units, so that full
 * packs have the pack price without a connection too. No price lists and no credit: those come with the registration.
 */
export function catalogueTill(products: readonly Row[]): OfflineTillData {
  const units = new Map(products.map((p) => [String(p.id), (Array.isArray(p.units) ? (p.units as Row[]) : [])
    .filter((u) => u.isSales !== false && u.isActive !== false)]));
  return {
    products: new Map(products.map((p) => [String(p.id), p])), variantPrices: new Map(), units,
    unitFactors: new Map([...units].flatMap(([id, own]) => own.map((u): [string, number] => [`${id}:${u.uomId}`, Number(u.factor)]))),
    priceLists: [], credit: new Map(), ops: [],
  };
}

export interface OfflineQuote {
  /** The price charged, and for one the cashier changed the one before, where the device knows it. */
  baseLines: Array<{ unitPrice: number; originalUnitPrice: number | null }>;
  total: number;
  authority?: QuoteAuthority;
}

/** What a cashier may take off without a manager: the company's limits (`GET /pos/settings`) and their own right to it. */
export interface DiscountLimit {
  percent: number;
  /** In money, for the whole sale; 0 for none. */
  amount: number;
  mayDiscount: boolean;
}

type OrderDiscount = { type?: string; percent?: number; amount?: number };

const finite = (v: unknown): number | undefined => {
  if (v == null || v === '') return undefined;
  const n = Number(v);
  return Number.isFinite(n) ? n : undefined;
};
const at6 = (n: number) => Math.round((n + Number.EPSILON) * 1e6) / 1e6;

/** The price the server would charge for a line, as far as the device can tell. `chosenListId`: the sale's own list (ADR-S113). */
export function offlineUnitPrice(line: CartLine, data: OfflineTillData, customerId: string | undefined, today: string,
    chosenListId?: string | null): number {
  if (line.overridePrice != null) return Number(line.overridePrice);
  const product = line.productId ? data.products.get(line.productId) : undefined;
  if (!product || line.menuItemId || line.comboId || line.modifiers?.length) return Number(line.unitPrice) || 0;
  const variantPrice = line.variantId ? data.variantPrices.get(line.variantId) : undefined;
  if ((line.variantId ? variantPrice : finite(product.salesPrice)) == null) return Number(line.unitPrice) || 0;
  const e = estimatePrice({
    product, quantity: line.quantity, variantId: line.variantId, variantPrice, today, priceLists: data.priceLists, chosenListId,
    customer: customerId ? data.credit.get(customerId) ?? { id: customerId } : undefined,
    salesUnitFactor: data.unitFactors.get(`${line.productId}:${product.salesUomId}`),
    packs: packsOf(data.units?.get(String(product.id)), line.variantId),
  });
  return at6(e.unitPrice * (1 - e.discountPercent / 100));
}

/**
 * Whether a manager has to approve what is taken off the sale: the server's rule (`PricingPolicy.evaluate`), worked out in
 * the same steps, so that a till without a connection asks for the same sales. The discount on the sale counts on every
 * line by its share.
 */
export function discountAuthority(lines: readonly CartLine[], prices: readonly number[], order: OrderDiscount | undefined,
    limit: DiscountLimit): QuoteAuthority {
  const rows = lines.map((l, i) => {
    const gross = (Number(l.quantity) || 0) * prices[i];
    const own = l.discountType === 'fixed_amount' ? Number(l.discountAmount) || 0 : (gross * (Number(l.discountPercent) || 0)) / 100;
    return { gross, own, net: Math.max(0, gross - own) };
  });
  const net = rows.reduce((s, r) => s + r.net, 0);
  const fixed = order?.type === 'fixed_amount' ? Math.min(Number(order.amount) || 0, net) : null;
  let maxDiscountPercent = 0, discountAmount = 0, shared = 0;
  rows.forEach((r, i) => {
    const share = fixed == null ? (r.net * (Number(order?.percent) || 0)) / 100
      : net === 0 ? 0 : i === rows.length - 1 ? fixed - shared : at6((fixed * r.net) / net);
    shared += share;
    const off = r.own + share;
    discountAmount += off;
    if (r.gross > 0) maxDiscountPercent = Math.max(maxDiscountPercent, (off / r.gross) * 100);
  });
  const requiresApproval = maxDiscountPercent > 0
    && (!limit.mayDiscount || maxDiscountPercent > limit.percent || (limit.amount > 0 && discountAmount > limit.amount));
  return { maxDiscountPercent, discountAmount, requiresApproval };
}

/**
 * The quote of a cart. `pricelists`: the till uses price lists (`capabilities.pricelists`); `chosenListId`: the one chosen
 * for this sale. Whether its discounts need a manager is only said when the `limit` for them is given.
 */
export function offlineQuote(input: {
  lines: readonly CartLine[]; data: OfflineTillData; customerId?: string; pricelists: boolean; chosenListId?: string | null; today: string;
  orderDiscount?: OrderDiscount; decimals: number; limit?: DiscountLimit;
}): OfflineQuote {
  const data = input.pricelists ? input.data : { ...input.data, priceLists: [] };
  const priceOf = (l: CartLine) => offlineUnitPrice(l, data, input.customerId, input.today, input.chosenListId);
  const baseLines = input.lines.map((l) => {
    const unitPrice = priceOf(l);
    const before = l.overridePrice == null ? unitPrice : priceOf({ ...l, overridePrice: undefined });
    return { unitPrice, originalUnitPrice: before === unitPrice ? null : before };
  });
  const { total } = pricedCart({ lines: input.lines, quote: { baseLines }, orderDiscount: input.orderDiscount, decimals: input.decimals });
  const prices = baseLines.map((l) => l.unitPrice);
  return { baseLines, total, authority: input.limit && discountAuthority(input.lines, prices, input.orderDiscount, input.limit) };
}

/** Sales on account of this till for a customer that the server has not booked yet. */
export function unsentCredit(ops: readonly SyncOp[], customerId: string): number {
  return ops.filter((o) => (o.type === 'sale.checkout' || o.type === 'tab.settle') && o.status !== 'applied' && o.status !== 'rejected'
    && o.payload.settleMode === 'credit' && o.payload.partnerId === customerId)
    .reduce((s, o) => s + (finite(o.payload.expectedTotal) ?? 0), 0);
}

/**
 * What a customer may still take on account without a connection: what was left at the last sync, less what this till has
 * sold them since. Without a limit nothing: more than the limit needs a manager, and a manager's PIN needs the server.
 */
export function offlineCredit(data: OfflineTillData, customerId: string): CreditStanding & { outstanding: number } {
  const c = data.credit.get(customerId);
  const limit = finite(c?.limit) ?? 0;
  const unsent = unsentCredit(data.ops, customerId);
  const left = Math.min(limit, finite(c?.headroom) ?? 0) - unsent;
  return {
    creditLimit: limit, creditHold: c?.creditHold === true, allowUnlimited: false,
    outstanding: Math.max(0, finite(c?.exposure) ?? 0) + unsent, available: limit > 0 ? Math.max(0, left) : null,
  };
}
