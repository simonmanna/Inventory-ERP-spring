/**
 * ADR-S083 O5 — field sales on a registered device (pure: no React, no axios; tested in isolation).
 *
 * The device estimates prices from the synced price lists so the rep can quote a figure offline; the server reprices
 * every order and quote, and anything beyond the tolerance goes to review (the price audit). Credit is a local
 * warning from the synced snapshot plus this device's unsynced orders; the rep's offline order cap is enforced here
 * and again on the server. Payments record what was actually received.
 */
import type { SyncOp } from '@/lib/offline/types';

type Row = Record<string, unknown>;

const num = (v: unknown, d = 0): number => {
  const n = typeof v === 'number' ? v : typeof v === 'string' && v.trim() !== '' ? Number(v) : NaN;
  return Number.isFinite(n) ? n : d;
};
const at6 = (n: number) => Math.round((n + Number.EPSILON) * 1e6) / 1e6;
/** An estimated price less its discount. */
const net = (e: { unitPrice: number; discountPercent: number }) => at6(e.unitPrice * (1 - e.discountPercent / 100));
const round2 = (n: number) => Math.round((n + Number.EPSILON) * 100) / 100;

export interface PriceItem {
  id: string; scope: 'product' | 'category' | 'all' | string; productId?: string | null; productCategoryId?: string | null;
  partnerId?: string | null; partnerCategoryId?: string | null; variantId?: string | null; uomId?: string | null;
  minQuantity?: number; branchId?: string | null; validFrom?: string | null; validTo?: string | null;
  compute: 'fixed' | 'discount' | 'surcharge' | string; value: number; priority?: number;
}
export interface PriceList {
  id: string; name: string; isDefault?: boolean; currencyCode?: string | null; items: PriceItem[]; branchId?: string | null;
  customerSiteId?: string | null; basePricelistId?: string | null; validFrom?: string | null; validTo?: string | null;
  /** A cashier may choose the list for a sale at a till (ADR-S113); absent where an older server sent it. */
  tillSelectable?: boolean;
}
export interface CustomerCredit {
  id: string; pricelistId?: string | null; paymentTermId?: string | null; salespersonId?: string | null;
  /** The list of the customer's category, which prices them when they have none of their own. */
  categoryPricelistId?: string | null;
  creditHold?: boolean; limit?: number; exposure?: number | null; headroom?: number | null; overdue?: number; asOf?: string;
}

export interface Estimate {
  /** `pack_price`: the normal price, with full packs (ADR-S115). */
  unitPrice: number; discountPercent: number; source: 'price_list' | 'pack_price' | 'list';
  /** Only the server knows the price: it follows from what the goods cost, or a rule for some category of customers fits. */
  guess?: true;
}

const day = (s?: string | null) => (s ? s.slice(0, 10) : null);
/** Whether a list or a rule is valid on this day. */
export const validOn = (i: { validFrom?: string | null; validTo?: string | null }, today: string): boolean =>
  (!day(i.validFrom) || day(i.validFrom)! <= today) && (!day(i.validTo) || day(i.validTo)! >= today);
const scopeRank = (s: string) => (s === 'product' ? 3 : s === 'category' ? 2 : 1);

/** A unit that holds more than one base unit; `price`: its own normal price (that of the size for a size), or null. */
export interface Pack { uomId: string; factor: number; price: number | null }

/** What a pack must save on each piece to count: the server's `SMALLEST_SAVING`. */
const SMALLEST_SAVING = 0.00001;

export interface EstimateInput {
  product: Row; quantity: number; variantId?: string | null;
  /** The price of the size (`productVariants`), which replaces the product's as the list price. */
  variantPrice?: number | null;
  customer?: CustomerCredit; priceLists: PriceList[]; branchId?: string | null; today: string;
  /** The list chosen for the sale at a till (ADR-S113): it stands in for the customer's own and that of their category. */
  chosenListId?: string | null;
  /** Base units in one sales unit (`uomConversions`), for a product sold in another unit than its base unit. */
  salesUnitFactor?: number;
  /** The packs of the product, when full ones have the pack price in this company (ADR-S115); none otherwise. */
  packs?: readonly Pack[];
}

/**
 * The device's best estimate of a line price, in the order of the server (`SalesPricingEngine`): rules bound to the
 * customer in any list; the list chosen for the sale, else the customer's own and the one of their category; then the
 * default one. Within a list the best matching rule wins (priority, size, product > category > all, customer, larger
 * quantity break); it is computed as fixed / discount / surcharge on the list price or on the base list. A rule for
 * another unit (a carton) never prices this one. Anything else (agreements, promotions, rules for a customer category,
 * cost-plus) is the server's: the price audit catches the difference.
 * With `packs` as many pieces as fill a pack have its price and the rest the single one, on the normal prices and on every
 * list alike (`byPieces`, the server's method of the same name).
 * `contract-tests/sync-protocol/parity/till-prices.json` holds examples that the server and this function both pass.
 */
export function estimatePrice(input: EstimateInput): Estimate {
  const { product, priceLists, today } = input;
  const list = input.variantId && input.variantPrice != null ? num(input.variantPrice) : num(product.salesPrice);
  const unit = String(product.salesUomId ?? product.uomId ?? '');
  const baseUnit = String(product.uomId ?? '');
  const factor = unit && unit !== baseUnit ? input.salesUnitFactor ?? 1 : 1;
  const partner = input.customer?.id;

  type Hit = { rule: PriceItem; list: PriceList };
  /** The pieces of the line in one unit, and what one of that unit costs normally. */
  type Unit = { uomId: string; factor: number; list: number };
  const pieces = input.quantity * factor;
  const line: Unit = { uomId: unit, factor, list };
  /** Every rule that fits these goods, whoever it is for: the goods, the day, the size, the unit and quantity, the branch. */
  const fittingIn = (u: Unit): Hit[] => priceLists.filter((l) => !l.customerSiteId && validOn(l, today)).flatMap((l) => l.items
    .filter((i) => validOn(i, today)
      && ((i.scope === 'product' && i.productId === product.id)
        || (i.scope === 'category' && !!i.productCategoryId && i.productCategoryId === product.categoryId)
        || i.scope === 'all')
      && (!i.variantId || i.variantId === input.variantId)
      && (i.uomId ? i.uomId === u.uomId && num(i.minQuantity) <= pieces / u.factor : num(i.minQuantity) <= pieces)
      && (!i.branchId || i.branchId === input.branchId))
    .map((rule) => ({ rule, list: l })));
  const own = ({ rule }: Hit) => !!partner && rule.partnerId === partner;
  const best = (of: (h: Hit) => boolean, u: Unit): Hit | undefined => fittingIn(u).filter(of)
    .sort(({ rule: a }, { rule: b }) => num(b.priority) - num(a.priority)
      || Number(!!b.variantId) - Number(!!a.variantId) || scopeRank(b.scope) - scopeRank(a.scope)
      || Number(!!b.partnerId) - Number(!!a.partnerId)
      || Number(!!b.uomId && b.uomId !== baseUnit) - Number(!!a.uomId && a.uomId !== baseUnit) // the unit sold before the stock unit
      || num(b.minQuantity) - num(a.minQuantity))[0];
  const onList = (l: PriceList) => (h: Hit) => h.list === l && (own(h) || (!h.rule.partnerId && !h.rule.partnerCategoryId));
  const price = (h: Hit, depth: number, u: Unit): Estimate => {
    const v = num(h.rule.value);
    if (h.rule.compute === 'fixed') return { unitPrice: v * (h.rule.uomId ? 1 : u.factor), discountPercent: 0, source: 'price_list' };
    const baseList = h.list.basePricelistId && depth < 3 ? priceLists.find((l) => l.id === h.list.basePricelistId) : undefined;
    const baseHit = baseList && best(onList(baseList), u);
    const b = baseHit && price(baseHit, depth + 1, u);
    const base = b ? net(b) : u.list;
    const unsure = b?.guess ? { guess: true as const } : {};
    if (h.rule.compute === 'discount') return { unitPrice: base, discountPercent: v, source: 'price_list', ...unsure };
    if (h.rule.compute === 'surcharge') return { unitPrice: base * (1 + v / 100), discountPercent: 0, source: 'price_list', ...unsure };
    return { unitPrice: u.list, discountPercent: 0, source: 'list', guess: true }; // cost-plus: the server knows the cost
  };

  const piece = list / factor;
  const packs = [...(input.packs ?? [])].filter((p) => p.factor > 1).sort((a, b) => b.factor - a.factor
    || (a.price ?? Infinity) - (b.price ?? Infinity) || (a.uomId < b.uomId ? -1 : 1));
  const normal = (u: Unit): Estimate => ({ unitPrice: u.list, discountPercent: 0, source: 'list' });
  /** A pack without a normal price of its own costs what its pieces do; it is then no pack on the normal prices. */
  const packUnit = (p: Pack): Unit => ({ uomId: p.uomId, factor: p.factor, list: p.price ?? piece * p.factor });
  /** The line as single pieces and full packs, where `level` says what one unit costs; undefined when packs change nothing. */
  const byPieces = (level: (u: Unit) => Estimate | undefined): Omit<Estimate, 'source'> | undefined => {
    if (!packs.length || !(pieces > 0)) return undefined;
    const one: Unit = { uomId: baseUnit, factor: 1, list: piece };
    const single = level(one);
    const each = single ? net(single) : piece;
    const entered = factor === 1 ? single : level(line);
    const saved = entered ? each * factor - net(entered) : 0;
    if (saved <= -SMALLEST_SAVING * factor) return undefined; // a pack dearer than single ones: its price was set on purpose
    const parts: Array<{ count: number; price: Estimate }> = [];
    let rest = pieces;
    for (const p of packs) {
      const count = Math.floor(rest / p.factor + 1e-9);
      const e = count > 0 ? level(packUnit(p)) : undefined;
      if (!e || each * p.factor - net(e) < SMALLEST_SAVING * p.factor) continue;
      parts.push({ count, price: e });
      rest -= count * p.factor;
    }
    if (!parts.length && saved < SMALLEST_SAVING * factor) return undefined;
    if (rest > 1e-9) parts.push({ count: rest, price: single ?? normal(one) });
    const same = parts.every((p) => p.price.discountPercent === parts[0].price.discountPercent);
    const total = parts.reduce((s, p) => s + p.count * (same ? p.price.unitPrice : net(p.price)), 0);
    return {
      unitPrice: at6(total / input.quantity), discountPercent: same ? parts[0].price.discountPercent : 0,
      ...(parts.some((p) => p.price.guess) ? { guess: true as const } : {}),
    };
  };

  const normalPacks = byPieces(normal);
  // The normal price of this quantity: what a percentage is taken from.
  const lineNow: Unit = normalPacks ? { ...line, list: normalPacks.unitPrice } : line;
  const tier = (of: (h: Hit) => boolean): Estimate | undefined => {
    const level = (u: Unit) => { const h = best(of, u === line ? lineNow : u); return h && price(h, 0, u === line ? lineNow : u); };
    const full = byPieces(level);
    return full ? { ...full, source: 'price_list' } : level(line);
  };
  const only = (l?: PriceList) => (l ? tier(onList(l)) : undefined);
  const listed = (id?: string | null) => (id ? only(priceLists.find((l) => l.id === id)) : undefined);
  const estimate: Estimate = tier(own)
    ?? (input.chosenListId ? listed(input.chosenListId)
      : listed(input.customer?.pricelistId) ?? listed(input.customer?.categoryPricelistId))
    ?? (input.branchId ? only(priceLists.find((l) => l.isDefault && l.branchId === input.branchId)) : undefined)
    ?? only(priceLists.find((l) => l.isDefault && !l.branchId && !l.customerSiteId))
    ?? (normalPacks ? { ...normalPacks, source: 'pack_price' } : normal(line));
  const forSomeCategory = !!partner && [line, ...packs.map(packUnit)].some((u) => fittingIn(u)
    .some((h) => !!h.rule.partnerCategoryId && !own(h)));
  return forSomeCategory ? { ...estimate, guess: true } : estimate;
}

/**
 * The packs of a product out of the synced units (`uomConversions`), by product. A size has only its own pack prices, never
 * the product's. An older server sends no `pack`: then there are none.
 */
export function packsOf(units: readonly Row[] | undefined, variantId?: string | null): Pack[] {
  return (units ?? []).filter((u) => u.pack === true).map((u) => {
    const own = variantId ? (u.variantPrices as Record<string, unknown> | undefined)?.[variantId] : u.salePrice;
    return { uomId: String(u.uomId), factor: num(u.factor), price: own == null ? null : num(own) };
  });
}

/** The synced units (`uomConversions`) of each product. */
export function unitsByProduct(units: readonly Row[]): Map<string, Row[]> {
  const out = new Map<string, Row[]>();
  for (const u of units) {
    const own = out.get(String(u.productId));
    if (own) own.push(u); else out.set(String(u.productId), [u]);
  }
  return out;
}

export interface OrderLine {
  productId: string; variantId?: string | null; name: string; quantity: number; unitPrice: number;
  /** The rule's discount (part of the estimate). */
  ruleDiscountPercent: number;
  /** A discount the rep grants by hand; sent to the server (its approval rules apply). */
  manualDiscountPercent?: number;
  taxRate: number; taxInclusive: boolean;
}

/** Line total as the server would compute it: net of discounts, plus exclusive tax. */
export function lineTotal(l: OrderLine): number {
  const disc = l.manualDiscountPercent != null && l.manualDiscountPercent > 0 ? l.manualDiscountPercent : l.ruleDiscountPercent;
  const net = l.quantity * l.unitPrice * (1 - disc / 100);
  return l.taxInclusive ? net : net * (1 + l.taxRate / 100);
}

export const orderTotal = (lines: OrderLine[]) => round2(lines.reduce((s, l) => s + lineTotal(l), 0));

/** A line for a product from the synced scopes. */
export function lineFor(product: Row, quantity: number, est: Estimate, variantId?: string | null): OrderLine {
  const tax = (product.tax ?? null) as Row | null;
  return { productId: String(product.id), variantId: variantId ?? null, name: String(product.name ?? ''), quantity,
    unitPrice: round2(est.unitPrice), ruleDiscountPercent: est.discountPercent, taxRate: num(tax?.rate),
    taxInclusive: tax?.isInclusive === true };
}

export interface CreditView { state: 'ok' | 'warn' | 'blocked'; message?: string; headroomAfter: number | null }

/**
 * Local credit warning: the snapshot's headroom less this device's orders for the customer not yet synced, less this
 * order. A hold blocks; going over warns (the server decides: hold, credit request or refusal).
 */
export function creditView(c: CustomerCredit | undefined, orderTotalAmount: number, unsyncedForCustomer: number): CreditView {
  if (!c) return { state: 'ok', headroomAfter: null };
  if (c.creditHold) return { state: 'blocked', message: 'This customer is on credit hold.', headroomAfter: null };
  if (c.headroom == null || num(c.limit) <= 0) return { state: 'ok', headroomAfter: null };
  const after = round2(num(c.headroom) - unsyncedForCustomer - orderTotalAmount);
  if (after < 0) {
    return { state: 'warn', headroomAfter: after,
      message: `Over the credit limit by ${round2(-after)}; the order will be held or need a credit approval.` };
  }
  return { state: 'ok', headroomAfter: after };
}

/** Totals of this device's unsynced offline orders (all, and per customer) — from the op queue. */
export function unsyncedOrders(ops: SyncOp[]): { total: number; byCustomer: Record<string, number> } {
  const byCustomer: Record<string, number> = {};
  let total = 0;
  for (const o of ops) {
    if (o.type !== 'salesOrder.create' || o.status === 'applied' || o.status === 'rejected') continue;
    const t = num(o.payload.expectedTotal);
    total += t;
    const c = String(o.payload.partnerId ?? '');
    byCustomer[c] = (byCustomer[c] ?? 0) + t;
  }
  return { total: round2(total), byCustomer };
}

/** The rep's offline order cap (0 = none): unsynced orders + this one must stay within it. */
export function capView(cap: number | undefined, unsyncedTotal: number, thisOrder: number): { ok: boolean; message?: string } {
  if (!cap || cap <= 0) return { ok: true };
  if (unsyncedTotal + thisOrder > cap) {
    return { ok: false, message: `Offline orders would reach ${round2(unsyncedTotal + thisOrder)}, over your cap of ${cap}. Sync first.` };
  }
  return { ok: true };
}

export interface OpDraft { type: string; payload: Record<string, unknown> }

function linePayload(lines: OrderLine[]) {
  return lines.filter((l) => l.quantity > 0).map((l) => ({
    productId: l.productId, variantId: l.variantId ?? undefined, quantity: l.quantity,
    discountPercent: l.manualDiscountPercent != null && l.manualDiscountPercent > 0 ? l.manualDiscountPercent : undefined,
    expectedUnitPrice: l.unitPrice,
  }));
}

/** `salesOrder.create` (the server prices it; `expectedTotal` is what the rep saw, for the price audit). */
export function orderOp(input: { clientId: string; partnerId: string; lines: OrderLine[]; paymentMode?: 'cash' | 'credit';
    paymentTermId?: string; requestedDate?: string; customerRef?: string; notes?: string; deliveryAddress?: string;
    confirm?: boolean }): OpDraft {
  if (!input.partnerId) throw new Error('Choose the customer.');
  const lines = linePayload(input.lines);
  if (!lines.length) throw new Error('Add at least one item.');
  if (input.lines.some((l) => (l.manualDiscountPercent ?? 0) < 0 || (l.manualDiscountPercent ?? 0) > 100)) {
    throw new Error('A discount must be between 0 and 100%.');
  }
  return { type: 'salesOrder.create', payload: { clientId: input.clientId, partnerId: input.partnerId, lines,
    expectedTotal: orderTotal(input.lines.filter((l) => l.quantity > 0)), paymentMode: input.paymentMode,
    paymentTermId: input.paymentTermId || undefined, requestedDate: input.requestedDate || undefined,
    customerRef: input.customerRef || undefined, notes: input.notes || undefined,
    deliveryAddress: input.deliveryAddress || undefined, confirm: input.confirm ?? true } };
}

/** `quote.create`. */
export function quoteOp(input: { clientId: string; partnerId: string; lines: OrderLine[]; validUntil?: string; notes?: string;
    submit?: boolean }): OpDraft {
  if (!input.partnerId) throw new Error('Choose the customer.');
  const lines = linePayload(input.lines);
  if (!lines.length) throw new Error('Add at least one item.');
  return { type: 'quote.create', payload: { clientId: input.clientId, partnerId: input.partnerId, lines,
    expectedTotal: orderTotal(input.lines.filter((l) => l.quantity > 0)), validUntil: input.validUntil || undefined,
    notes: input.notes || undefined, submit: input.submit ?? true } };
}

export interface OpenInvoice { id: string; documentNumber: string; partnerId: string; amountResidual: number; dueDate?: string | null;
  totalAmount?: number; currencyId?: string | null }

/** Spread an amount over invoices oldest-due first (the rep can change it). */
export function autoAllocate(amount: number, invoices: OpenInvoice[]): Record<string, number> {
  let left = round2(amount);
  const out: Record<string, number> = {};
  const sorted = [...invoices].sort((a, b) => String(a.dueDate ?? '9999').localeCompare(String(b.dueDate ?? '9999')));
  for (const i of sorted) {
    if (left <= 0) break;
    const take = round2(Math.min(left, num(i.amountResidual)));
    if (take > 0) {
      out[i.id] = take;
      left = round2(left - take);
    }
  }
  return out;
}

/** `payment.receive`: the amount actually received (no tolerance), and how the rep wants it allocated. */
export function paymentOp(input: { clientId: string; partnerId: string; amount: number; paymentMethod: string;
    reference?: string; allocations: Record<string, number> }): OpDraft {
  if (!input.partnerId) throw new Error('Choose the customer.');
  if (!(input.amount > 0)) throw new Error('Enter the amount received.');
  const allocations = Object.entries(input.allocations).filter(([, a]) => a > 0)
    .map(([documentId, amount]) => ({ documentId, amount: round2(amount) }));
  const sum = round2(allocations.reduce((s, a) => s + a.amount, 0));
  if (sum > round2(input.amount)) throw new Error('The allocations add up to more than the amount received.');
  return { type: 'payment.receive', payload: { clientId: input.clientId, partnerId: input.partnerId, amount: round2(input.amount),
    paymentMethod: input.paymentMethod, reference: input.reference || undefined, allocations } };
}

export const SALES_OP_TYPES = ['salesOrder.create', 'quote.create', 'payment.receive'];

const LABELS: Record<string, string> = {
  confirmed: 'Confirmed',
  on_hold: 'On hold',
  pending_approval: 'Waiting for approval',
  credit_approval: 'Waiting for a credit approval',
  draft: 'Saved as draft — back office to confirm',
  price_review: 'Price differs — in review',
  approved: 'Approved',
  posted: 'Posted',
  partly_unallocated: 'Posted — part left on account',
};

/** A one-line status for a field-sales op on this device. */
export function describeSale(op: SyncOp): { label: string; tone: 'ok' | 'wait' | 'warn' | 'bad'; detail?: string } {
  if (op.status === 'rejected') return { label: 'Refused — see Sync dead letters', tone: 'bad', detail: op.lastError };
  if (op.status === 'held') return { label: 'Held — the device needs attention', tone: 'bad', detail: op.lastError };
  if (op.status !== 'applied') return { label: 'Waiting to sync', tone: 'wait' };
  const state = op.result?.outcome?.state;
  if (!state) return { label: 'Synced', tone: 'ok' };
  const tone = ['confirmed', 'approved', 'posted'].includes(state) ? 'ok'
    : ['pending_approval', 'credit_approval', 'draft'].includes(state) ? 'wait' : 'warn';
  return { label: LABELS[state] ?? state, tone, detail: op.result?.outcome?.reason };
}
