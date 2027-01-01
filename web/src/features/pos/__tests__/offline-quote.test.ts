import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import type { SyncOp } from '@/lib/offline/types';
import type { CustomerCredit, PriceItem, PriceList } from '@/features/sales-field/offline-sales';
import { catalogueTill, offlineCredit, offlineQuote, offlineUnitPrice, unsentCredit, type DiscountLimit, type OfflineTillData } from '../offline-quote';
import type { CartLine } from '../types';

const today = '2026-12-24';
const dayFrom = (n?: number) => (n == null ? null : new Date(Date.parse(`${today}T00:00:00Z`) + n * 86_400_000).toISOString());

/* eslint-disable @typescript-eslint/no-explicit-any */
const examples = JSON.parse(readFileSync(resolve(process.cwd(), '../contract-tests/sync-protocol/parity/till-prices.json'), 'utf8')) as any;

/** The examples as a till has them after a sync; `examples.packs` is a company where full packs have the pack price. */
function synced(from: any = examples): OfflineTillData {
  const products = new Map<string, any>();
  const variantPrices = new Map<string, number>();
  const units = new Map<string, any[]>();
  for (const [id, p] of Object.entries<any>(from.products)) {
    units.set(id, Object.entries<any>(p.packs ?? {}).map(([u, k]) => ({
      productId: id, uomId: `${id}.${u}`, factor: k.factor, pack: k.sold !== false, salePrice: k.sold === false ? null : k.price ?? null,
      variantPrices: Object.fromEntries(Object.entries<any>(p.variantPacks ?? {}).filter(([, own]) => u in own).map(([v, own]) => [v, own[u]])),
    })));
    products.set(id, { id, salesPrice: String(p.salesPrice), uomId: 'bottle' });
    for (const [v, price] of Object.entries<any>(p.variants ?? {})) variantPrices.set(v, price);
  }
  const priceLists = Object.entries<any>(from.lists).map(([id, l]): PriceList => ({
    id, name: id, isDefault: !!l.isDefault, basePricelistId: l.base ?? null, validTo: dayFrom(l.validTo), tillSelectable: !!l.offered,
    // the server keeps a rule for one delivery zone to itself
    items: l.items.filter((i: any) => !i.zone).map((i: any, n: number): PriceItem => ({
      id: `${id}${n}`, scope: i.product ? 'product' : 'all', productId: i.product ?? null, variantId: i.variant ?? null, uomId: i.unit ?? null,
      partnerId: i.customer ?? null, minQuantity: i.minQuantity ?? 0, priority: i.priority ?? 0, compute: i.compute, value: i.value,
      validFrom: dayFrom(i.validFrom), validTo: dayFrom(i.validTo),
    })),
  }));
  const credit = new Map<string, CustomerCredit>(Object.entries<any>(from.customers ?? {}).map(([id, l]) =>
    [id, { id, pricelistId: l, categoryPricelistId: from.categories?.[id] ?? null }]));
  return { products, variantPrices, unitFactors: new Map(), units, priceLists, credit, ops: [] };
}

const line = (over: Partial<CartLine>): CartLine => ({ lineId: 'l', productId: 'gin', name: 'Gin', quantity: 1, unitPrice: 1000, discountPercent: 0, ...over });
const op = (over: Record<string, unknown>, status: SyncOp['status'] = 'queued') => ({
  type: 'sale.checkout', status, payload: { settleMode: 'credit', partnerId: 'shop', expectedTotal: 300, ...over },
}) as unknown as SyncOp;

describe('a till without a connection charges what the server would', () => {
  for (const c of examples.cases) {
    it(c.name, () => {
      expect(offlineUnitPrice(line({ productId: c.product, variantId: c.variant, quantity: c.quantity }), synced(), c.customer, today, c.chosen)).toBeCloseTo(c.price, 6);
    });
  }

  describe('with full packs at the pack price', () => {
    for (const c of examples.packs.cases) {
      it(c.name, () => {
        const each = offlineUnitPrice(line({ productId: c.product, variantId: c.variant, quantity: c.quantity }), synced(examples.packs), undefined, today, c.chosen);
        // one unit price of six decimals for the whole line
        expect(Math.abs(each * c.quantity - c.total)).toBeLessThanOrEqual(c.quantity * 1e-6);
      });
    }

    it('also at a till that uses no price lists', () => {
      const base = { data: synced(examples.packs), pricelists: false, today, decimals: 2, chosenListId: 'trade' };
      expect(offlineQuote({ ...base, lines: [line({ productId: 'cola', quantity: 13 })] }).total).toBe(9.15);
    });

    it('not when an older server says nothing about packs', () => {
      const d = synced(examples.packs);
      d.units = new Map([...d.units!].map(([id, rows]) => [id, rows.map(({ productId, uomId, factor }) => ({ productId, uomId, factor }))]));
      expect(offlineUnitPrice(line({ productId: 'cola', quantity: 12 }), d, undefined, today)).toBe(0.75);
    });

    it('counts the pieces of a product that is sold by the carton', () => {
      const d = synced(examples.packs);
      d.products.set('cola', { id: 'cola', salesPrice: 8.4, uomId: 'bottle', salesUomId: 'cola.case12' });
      d.unitFactors.set('cola:cola.case12', 12);
      expect(offlineUnitPrice(line({ productId: 'cola', quantity: 1 }), d, undefined, today)).toBe(8.4);
      expect(offlineUnitPrice(line({ productId: 'cola', quantity: 2 }), d, undefined, today)).toBe(7.8);
    });
  });

  it('totals the cart with line and sale discounts, whole shillings', () => {
    const q = offlineQuote({ data: synced(), customerId: 'shop', pricelists: true, today, decimals: 0,
      lines: [line({ quantity: 2 }), line({ lineId: 'w', productId: 'wine', quantity: 12, discountPercent: 10 })],
      orderDiscount: { type: 'percentage', percent: 10 } });
    expect(q.baseLines.map((l) => l.unitPrice)).toEqual([850, 2999.7]);
    expect(q.total).toBe(30687); // (1,700 + 32,396.76) less 10 %
  });

  it('keeps the shelf price when the till uses no price lists, and a price the cashier changed', () => {
    const base = { data: synced(), customerId: 'shop', today, decimals: 0 };
    expect(offlineQuote({ ...base, pricelists: false, lines: [line({ unitPrice: 850 })] }).total).toBe(1000);
    expect(offlineQuote({ ...base, pricelists: true, lines: [line({ overridePrice: 700 })] }).total).toBe(700);
  });

  it('prices the whole cart on the chosen list, and says what a changed price was before', () => {
    const q = offlineQuote({ data: synced(), customerId: 'shop', pricelists: true, chosenListId: 'staff', today, decimals: 0,
      lines: [line({}), line({ lineId: 'b', overridePrice: 700 }), line({ lineId: 'c', overridePrice: 935 })] });
    expect(q.baseLines).toEqual([
      { unitPrice: 935, originalUnitPrice: null }, { unitPrice: 700, originalUnitPrice: 935 }, { unitPrice: 935, originalUnitPrice: null },
    ]);
    expect(q.total).toBe(2570);
    expect(q.authority).toBeUndefined(); // nobody said what a cashier may take off
  });

  it('leaves a combo and an unknown product at the price of the cart', () => {
    expect(offlineUnitPrice(line({ productId: undefined, comboId: 'c', unitPrice: 42 }), synced(), 'shop', today)).toBe(42);
    expect(offlineUnitPrice(line({ productId: 'new', unitPrice: 43 }), synced(), 'shop', today)).toBe(43);
  });

  it('counts a base-unit rule per unit sold when the product is sold by the carton', () => {
    const d = synced();
    d.products.set('gin', { id: 'gin', salesPrice: 10000, uomId: 'bottle', salesUomId: 'carton' });
    d.unitFactors.set('gin:carton', 12);
    expect(offlineUnitPrice(line({}), d, 'shop', today)).toBe(9600);
  });
});

describe('a discount without a connection', () => {
  const judged = (lines: CartLine[], orderDiscount?: { type?: string; percent?: number; amount?: number }, limit: Partial<DiscountLimit> = {}) =>
    offlineQuote({ data: synced(), pricelists: false, today, decimals: 0, lines, orderDiscount, limit: { percent: 10, amount: 0, mayDiscount: true, ...limit } }).authority!;

  it('needs a manager above the limit of the company: the one of a line and its share of the one on the sale together', () => {
    expect(judged([line({})])).toEqual({ maxDiscountPercent: 0, discountAmount: 0, requiresApproval: false });
    expect(judged([line({ discountPercent: 10 })]).requiresApproval).toBe(false);
    expect(judged([line({ discountPercent: 11 })]).requiresApproval).toBe(true);
    const both = judged([line({ discountPercent: 6 }), line({ lineId: 'w', productId: 'wine' })], { type: 'percentage', percent: 5 });
    expect(both.requiresApproval).toBe(true);
    expect(both.maxDiscountPercent).toBeCloseTo(10.7, 6); // 60 of the line's own, and 47 of the sale's, of 1,000
  });

  it('counts an amount like a percentage, shared by what the lines bring in', () => {
    const lines = [line({}), line({ lineId: 'w', productId: 'wine', quantity: 3 })]; // 1,000 and 9,999
    const a = judged(lines, { type: 'fixed_amount', amount: 1000 });
    expect(a.maxDiscountPercent).toBeCloseTo(100_000 / 10_999, 4);
    expect(a.discountAmount).toBeCloseTo(1000, 6);
    expect(a.requiresApproval).toBe(false);
    expect(judged([line({ discountType: 'fixed_amount', discountAmount: 101 })]).requiresApproval).toBe(true);
  });

  it('needs one above the amount too, where there is a limit for it, and always for a cashier who may give none', () => {
    const big = [line({ quantity: 100, discountPercent: 5 })]; // 5,000 off
    expect(judged(big, undefined, { amount: 5000 }).requiresApproval).toBe(false);
    expect(judged(big, undefined, { amount: 4999 }).requiresApproval).toBe(true);
    expect(judged([line({ discountPercent: 1 })], undefined, { mayDiscount: false }).requiresApproval).toBe(true);
    expect(judged([line({})], undefined, { mayDiscount: false }).requiresApproval).toBe(false);
  });

  it('is not what a changed price is: that is asked for by itself', () => {
    expect(judged([line({ overridePrice: 100 })]).requiresApproval).toBe(false);
  });
});

describe('credit without a connection', () => {
  const data = (c: Partial<CustomerCredit>, ops: SyncOp[] = []): OfflineTillData =>
    ({ ...synced(), credit: new Map([['shop', { id: 'shop', ...c }]]), ops });

  it('is what was left at the last sync less the sales this till has not sent', () => {
    const ops = [op({}), op({}, 'in_flight'), op({}, 'applied'), op({}, 'rejected'), op({ settleMode: 'full' }), op({ partnerId: 'other' })];
    expect(unsentCredit(ops, 'shop')).toBe(600);
    expect(offlineCredit(data({ limit: 1000, exposure: 200, headroom: 800 }, ops), 'shop'))
      .toEqual({ creditLimit: 1000, creditHold: false, allowUnlimited: false, outstanding: 800, available: 200 });
  });

  it('is nothing without a limit, for an unknown customer and on hold', () => {
    expect(offlineCredit(data({ limit: 0 }), 'shop')).toMatchObject({ creditLimit: 0, allowUnlimited: false, available: null });
    expect(offlineCredit(data({}), 'nobody')).toMatchObject({ creditLimit: 0, allowUnlimited: false });
    expect(offlineCredit(data({ limit: 1000, headroom: 1000, creditHold: true }), 'shop').creditHold).toBe(true);
  });

  it('never exceeds the limit, also when the customer has paid ahead', () => {
    expect(offlineCredit(data({ limit: 1000, exposure: -500, headroom: 1500 }), 'shop')).toMatchObject({ available: 1000, outstanding: 0 });
  });
});

describe('a browser that is no registered till, without a connection', () => {
  const pack = (uomId: string, factor: string, salePrice: string | null, over = {}) => ({ uomId, factor, salePrice, isSales: true, isActive: true, pack: true, ...over });
  const products = [
    { id: 'cig', uomId: 'pcs', salesPrice: '1100', units: [pack('carton', '200', '195100'), pack('packet', '20', '20500')] },
    { id: 'beer', uomId: 'pcs', salesPrice: '9000', units: [pack('crate', '25', '200000', { pack: false })] },
    { id: 'rum', uomId: 'pcs', salesPrice: '5000' },
  ];
  const quote = (lines: Partial<CartLine>[]) => offlineQuote({
    lines: lines.map((l, i) => line({ lineId: `l${i}`, ...l })), data: catalogueTill(products), pricelists: false, today, decimals: 2,
  });

  it('charges full packs what the window said, out of the products it has', () => {
    expect(quote([{ productId: 'cig', quantity: 20, unitPrice: 1100 }]).total).toBe(20500);
    expect(quote([{ productId: 'cig', quantity: 223, unitPrice: 1100 }]).total).toBe(195100 + 20500 + 3300);
  });

  it('keeps every other price: no pack prices in the company, no units, a size, a changed price, an unknown product', () => {
    expect(quote([{ productId: 'beer', quantity: 25, unitPrice: 9000 }]).total).toBe(225000);
    expect(quote([{ productId: 'rum', quantity: 2, unitPrice: 5000 }]).total).toBe(10000);
    expect(quote([{ productId: 'cig', variantId: 'long', quantity: 20, unitPrice: 1200 }]).total).toBe(24000);
    expect(quote([{ productId: 'cig', quantity: 20, unitPrice: 900, overridePrice: 900 }]).total).toBe(18000);
    expect(quote([{ productId: 'new', quantity: 3, unitPrice: 700 }]).total).toBe(2100);
  });
});
