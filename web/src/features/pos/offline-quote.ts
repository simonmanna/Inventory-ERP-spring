/**
 * The cart priced on the device while the server cannot be reached (ADR-S083; pure, unit-tested).
 *
 * The server's quote carries the price list, the size and the quantity prices. Without it the till used to charge the
 * shelf price, so a wholesale customer paid too much and a wholesale sale on account was refused when it was sent. This
 * builds the same shape from the synced scopes. The server still prices the sale again when it arrives.
 */
import type { SyncOp } from '@/lib/offline/types';
import { estimatePrice, type CustomerCredit, type PriceList } from '@/features/sales-field/offline-sales';
import type { CreditStanding } from './payment-rules';
import { pricedCart } from './priced-cart';
import type { CartLine } from './types';

type Row = Record<string, unknown>;

/** What a registered till has synced, as far as prices and credit need it. */
export interface OfflineTillData {
  products: Map<string, Row>;
  /** The price of a size, by its id. */
  variantPrices: Map<string, number>;
  /** Base units per unit, by `productId:uomId`. */
  unitFactors: Map<string, number>;
  priceLists: PriceList[];
  credit: Map<string, CustomerCredit>;
  ops: SyncOp[];
}

export interface OfflineQuote {
  baseLines: Array<{ unitPrice: number }>;
  total: number;
}

const finite = (v: unknown): number | undefined => {
  if (v == null || v === '') return undefined;
  const n = Number(v);
  return Number.isFinite(n) ? n : undefined;
};
const at6 = (n: number) => Math.round((n + Number.EPSILON) * 1e6) / 1e6;

/** The price the server would charge for a line, as far as the device can tell. */
export function offlineUnitPrice(line: CartLine, data: OfflineTillData, customerId: string | undefined, today: string): number {
  if (line.overridePrice != null) return Number(line.overridePrice);
  const product = line.productId ? data.products.get(line.productId) : undefined;
  if (!product || line.menuItemId || line.comboId || line.modifiers?.length) return Number(line.unitPrice) || 0;
  const variantPrice = line.variantId ? data.variantPrices.get(line.variantId) : undefined;
  if ((line.variantId ? variantPrice : finite(product.salesPrice)) == null) return Number(line.unitPrice) || 0;
  const e = estimatePrice({
    product, quantity: line.quantity, variantId: line.variantId, variantPrice, today, priceLists: data.priceLists,
    customer: customerId ? data.credit.get(customerId) ?? { id: customerId } : undefined,
    salesUnitFactor: data.unitFactors.get(`${line.productId}:${product.salesUomId}`),
  });
  return at6(e.unitPrice * (1 - e.discountPercent / 100));
}

/** The quote of a cart. `pricelists`: the till uses price lists (`capabilities.pricelists`). */
export function offlineQuote(input: {
  lines: readonly CartLine[]; data: OfflineTillData; customerId?: string; pricelists: boolean; today: string;
  orderDiscount?: { type?: string; percent?: number; amount?: number }; decimals: number;
}): OfflineQuote {
  const baseLines = input.lines.map((l) => ({
    unitPrice: offlineUnitPrice(l, input.pricelists ? input.data : { ...input.data, priceLists: [] }, input.customerId, input.today),
  }));
  const { total } = pricedCart({ lines: input.lines, quote: { baseLines }, orderDiscount: input.orderDiscount, decimals: input.decimals });
  return { baseLines, total };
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
