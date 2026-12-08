import { describe, expect, it } from 'vitest';
import { stockByLocation, variantQty, type VariantStockRow } from './variant-stock';
import type { StockItemWithLocation } from './api';

const loc = (id: string) => ({ id, code: id.toUpperCase(), name: `Store ${id}`, type: 'warehouse' });
const row = (id: string, l: string, quantity: number, variant?: { id: string; name: string; isActive?: boolean }): StockItemWithLocation => ({
  id, quantity, runningAverageCost: null, location: loc(l),
  variantId: variant?.id ?? null,
  variant: variant ? { id: variant.id, name: variant.name, sku: null, isActive: variant.isActive ?? true } : null,
});

describe('variantQty', () => {
  const rows: VariantStockRow[] = [
    { variantId: 'r', name: 'Red', sku: null, isActive: true, quantity: 5 },
    { variantId: null, name: null, sku: null, isActive: true, quantity: 3 },
  ];
  it('reads a variant, the stock without a variant, and 0 for a variant not listed', () => {
    expect(variantQty(rows, 'r')).toBe(5);
    expect(variantQty(rows, null)).toBe(3);
    expect(variantQty(rows, 'blue')).toBe(0);
  });
  it('is undefined until the rows are loaded', () => {
    expect(variantQty(undefined, 'r')).toBeUndefined();
  });
});

describe('stockByLocation', () => {
  it('groups the quants of a product with variants per location, variants by name, no-variant stock last', () => {
    const out = stockByLocation([
      row('1', 'a', 5, { id: 'r', name: 'Red' }),
      row('2', 'b', 2, { id: 'b', name: 'Blue' }),
      row('3', 'a', 3),
      row('4', 'a', 1, { id: 'bl', name: 'Black', isActive: false }),
    ], true);
    expect(out.map((l) => [l.location.id, l.quantity])).toEqual([['a', 9], ['b', 2]]);
    expect(out[0].variants.map((v) => [v.name, v.quantity, v.isActive])).toEqual([
      ['Black', 1, false], ['Red', 5, true], [null, 3, true],
    ]);
  });
  it('keeps one plain entry per location for a product without variants', () => {
    const out = stockByLocation([row('1', 'a', 4), row('2', 'b', 6)], false);
    expect(out.map((l) => [l.location.id, l.quantity, l.variants.length])).toEqual([['a', 4, 0], ['b', 6, 0]]);
  });
});
