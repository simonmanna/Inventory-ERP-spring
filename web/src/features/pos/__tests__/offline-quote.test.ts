import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import type { SyncOp } from '@/lib/offline/types';
import type { CustomerCredit, PriceItem, PriceList } from '@/features/sales-field/offline-sales';
import { offlineCredit, offlineQuote, offlineUnitPrice, unsentCredit, type OfflineTillData } from '../offline-quote';
import type { CartLine } from '../types';

const today = '2026-12-24';
const dayFrom = (n?: number) => (n == null ? null : new Date(Date.parse(`${today}T00:00:00Z`) + n * 86_400_000).toISOString());

/* eslint-disable @typescript-eslint/no-explicit-any */
const examples = JSON.parse(readFileSync(resolve(process.cwd(), '../contract-tests/sync-protocol/parity/till-prices.json'), 'utf8')) as any;

/** The examples as a till has them after a sync. */
function synced(): OfflineTillData {
  const products = new Map<string, any>();
  const variantPrices = new Map<string, number>();
  for (const [id, p] of Object.entries<any>(examples.products)) {
    products.set(id, { id, salesPrice: String(p.salesPrice), uomId: 'bottle' });
    for (const [v, price] of Object.entries<any>(p.variants ?? {})) variantPrices.set(v, price);
  }
  const priceLists = Object.entries<any>(examples.lists).map(([id, l]): PriceList => ({
    id, name: id, isDefault: !!l.isDefault, basePricelistId: l.base ?? null, validTo: dayFrom(l.validTo),
    items: l.items.map((i: any, n: number): PriceItem => ({
      id: `${id}${n}`, scope: i.product ? 'product' : 'all', productId: i.product ?? null, variantId: i.variant ?? null, uomId: i.unit ?? null,
      partnerId: i.customer ?? null, minQuantity: i.minQuantity ?? 0, priority: i.priority ?? 0, compute: i.compute, value: i.value,
      validFrom: dayFrom(i.validFrom), validTo: dayFrom(i.validTo),
    })),
  }));
  const credit = new Map<string, CustomerCredit>(Object.entries<any>(examples.customers).map(([id, l]) => [id, { id, pricelistId: l }]));
  return { products, variantPrices, unitFactors: new Map(), priceLists, credit, ops: [] };
}

const line = (over: Partial<CartLine>): CartLine => ({ lineId: 'l', productId: 'gin', name: 'Gin', quantity: 1, unitPrice: 1000, discountPercent: 0, ...over });
const op = (over: Record<string, unknown>, status: SyncOp['status'] = 'queued') => ({
  type: 'sale.checkout', status, payload: { settleMode: 'credit', partnerId: 'shop', expectedTotal: 300, ...over },
}) as unknown as SyncOp;

describe('a till without a connection charges what the server would', () => {
  for (const c of examples.cases) {
    it(c.name, () => {
      expect(offlineUnitPrice(line({ productId: c.product, variantId: c.variant, quantity: c.quantity }), synced(), c.customer, today)).toBeCloseTo(c.price, 6);
    });
  }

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
