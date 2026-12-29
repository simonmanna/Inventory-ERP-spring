import type { CartLine } from './types';

/** Full persisted meaning of a line; use this for both save and quote. */
export function cartLinePayload(l: CartLine) {
  return {
    productId: l.productId, menuItemId: l.menuItemId, sku: l.sku, description: l.name,
    quantity: l.quantity,
    unitPrice: l.unitPrice - (l.modifiers ?? []).reduce((s, m) => s + (m.modifierId ? Number(m.priceDelta) : 0), 0) - Number(l.accompanimentPriceImpact ?? 0),
    taxId: l.taxId, taxInclusive: l.taxInclusive,
    discountPercent: l.discountType === 'fixed_amount' ? 0 : l.discountPercent,
    discountType: l.discountType, discountAmount: l.discountAmount, discountReason: l.discountReason,
    note: l.note, modifiers: l.modifiers, comboId: l.comboId, variantId: l.variantId,
    accompanimentOptionIds: l.accompanimentOptionIds, course: l.course,
    // R-series contract fields: present only when set, so an older server never receives them.
    ...(l.serialNumbers?.length ? { serialNumbers: l.serialNumbers } : {}),
    ...(l.lotId ? { lotId: l.lotId } : {}),
    ...(l.overridePrice != null ? { overridePrice: l.overridePrice, priceOverrideReason: l.priceOverrideReason } : {}),
  };
}

export const cartSignature = (lines: CartLine[]) => JSON.stringify(lines.map(cartLinePayload));

export function draftPricing(state: any) {
  return { transactionDiscountPercent: Number(state.transactionDiscountPercent ?? 0), transactionDiscountType: state.transactionDiscountType ?? 'percentage', transactionDiscountAmount: Number(state.transactionDiscountAmount ?? 0), discountReason: state.transactionDiscountReason ?? state.discountReason };
}
/**
 * What a manager approves about a cart: the goods, their prices and discounts, the customer and the price list. A note, a
 * serial number or a reason added later does not ask again; the server leaves them out as well (`PosSaleApprovals`).
 */
export function approvalKey(state: { lines: CartLine[]; customer?: { id: string } | null; pricelistId?: string | null }): string {
  const lines = state.lines.map((l) => {
    const { description: _name, note: _note, course: _course, serialNumbers: _serials, lotId: _lot, discountReason: _why,
      priceOverrideReason: _because, ...sold } = cartLinePayload(l);
    return sold;
  });
  const { discountReason: _why, ...discount } = draftPricing(state);
  return JSON.stringify([lines, discount, state.customer?.id ?? null, state.pricelistId ?? null]);
}
/**
 * Whether the order that was just opened is this cart for certain. A request that is repeated because its answer was lost
 * gets the order first made of the sale, whatever the cart is by now.
 */
export function orderIsCart(order: any, sent: { lines: CartLine[]; customer?: { id: string } | null; pricelistId?: string | null }): boolean {
  const { items } = order;
  return (!Array.isArray(items) || (items.length === sent.lines.length && items.every((it, i) => Number(it.quantity) === Number(sent.lines[i].quantity))))
    && (order.pricelistId ?? null) === (sent.pricelistId ?? null)
    && (!sent.customer || order.partnerId === sent.customer.id); // a sale to nobody is saved on the walk-in customer
}
/** The price list chosen for the sale (ADR-S113), as a create or a save sends it: only a till with price lists has one. */
export const chosenPricelist = (state: { pricelistId?: string | null }): { pricelistId?: string | null } =>
  (state.pricelistId === undefined ? {} : { pricelistId: state.pricelistId });
/** The saved order's discount, customer and chosen price list. A sale to nobody in particular is stored on the walk-in customer: for the till that is no customer (no credit, no e-mail). */
export function draftRestore(view: any) { return { ...draftPricing(view ?? {}), transactionDiscountReason: view?.discountReason, customer: view?.customer?.code === 'WALKIN' ? null : view?.customer ?? null, pricelistId: view?.pricelistId ?? undefined }; }
export function serverLineToCart(l: any): CartLine {
  return { lineId: l.id ?? crypto.randomUUID(), productId: l.productId ?? undefined, menuItemId: l.menuItemId ?? undefined,
    comboId: l.comboId ?? undefined,
    name: l.description, quantity: Number(l.quantity), unitPrice: Number(l.unitPrice),
    discountPercent: Number(l.discountPercent ?? 0), discountType: l.discountType ?? 'percentage', discountAmount: Number(l.discountAmount ?? 0), discountReason: l.discountReason ?? undefined,
    taxId: l.taxId ?? undefined, taxInclusive: l.taxInclusive ?? undefined, note: l.note ?? undefined,
    modifiers: (l.modifiers ?? []).map((m: any) => ({ modifierId: m.modifierId ?? '', name: m.name, priceDelta: Number(m.priceDelta ?? 0) })),
    variantId: l.variantId ?? undefined, variantName: l.variantName ?? undefined, variantPrice: l.variantPrice == null ? undefined : Number(l.variantPrice),
    accompanimentOptionIds: l.accompanimentOptionIds ?? [], accompanimentNames: l.accompanimentNames ?? [], accompanimentPriceImpact: Number(l.accompanimentPriceImpact ?? 0), course: l.course ?? undefined,
    kitchenPrintedQty: Number(l.kitchenPrintedQty ?? 0),
    billPrintedQty: Number(l.billPrintedQty ?? 0),
    // Server-owned: who punched this line (never sent back on save — the API
    // rejects body fields it does not whitelist, and the first puncher wins).
    punchedById: l.punchedById ?? undefined,
    punchedByName: l.punchedByName ?? undefined,
    serialNumbers: Array.isArray(l.serialNumbers) && l.serialNumbers.length ? l.serialNumbers : undefined,
    lotId: l.lotId ?? undefined,
    overridePrice: l.overridePrice == null ? undefined : Number(l.overridePrice),
    priceOverrideReason: l.priceOverrideReason ?? undefined,
  };
}
