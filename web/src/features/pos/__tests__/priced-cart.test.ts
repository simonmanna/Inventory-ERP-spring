import { describe, expect, it } from 'vitest';
import { chargedPrices, pricedCart, pricesMoved } from '../priced-cart';
import type { CartLine } from '../types';

const line = (over: Partial<CartLine>): CartLine => ({
  lineId: 'a', productId: 'p', name: 'Cola', quantity: 1, unitPrice: 5000, discountPercent: 0, ...over,
});

describe('priced cart', () => {
  // The wholesale sale of the shop rehearsal: shelf prices 5,000 / 45,000 / 42,000, price-list prices 4,400 / 38,000 /
  // 39,500, 5 % off the last line and 15 % off the order. The server charges 71,676.
  const lines = [
    line({ lineId: 'a', quantity: 2, unitPrice: 5000 }),
    line({ lineId: 'b', name: 'Vodka', unitPrice: 45000 }),
    line({ lineId: 'c', name: 'Gin', unitPrice: 42000, discountPercent: 5 }),
  ];
  const quote = { baseLines: [{ unitPrice: 4400 }, { unitPrice: '38000' }, { unitPrice: 39500 }], total: 71676 };

  it('shows the price charged, and rows that lead to the total', () => {
    const p = pricedCart({ lines, quote, orderDiscount: { type: 'percentage', percent: 15 }, decimals: 0 });
    expect(p.lines.a).toEqual({ unitPrice: 4400, amount: 8800 });
    expect(p.lines.c).toEqual({ unitPrice: 39500, amount: 37525 });
    expect(p.subtotal).toBe(84325);
    expect(p.total).toBe(71676);
    expect(p.tax).toBe(0);
    expect(p.subtotal - p.discount).toBe(p.total);
  });

  it('keeps the last charged price while the next quote is on its way', () => {
    const known = chargedPrices(lines, quote);
    expect(known).toEqual({ a: 4400, b: 38000, c: 39500 });
    const more = [...lines.map((l) => (l.lineId === 'a' ? { ...l, quantity: 3 } : l)), line({ lineId: 'd', unitPrice: 1000 })];
    const p = pricedCart({ lines: more, known, decimals: 0 });
    expect(p.lines.a.amount).toBe(13200);
    expect(p.lines.d.unitPrice).toBe(1000);
    expect(p.total).toBe(13200 + 38000 + 37525 + 1000);
  });

  it('a price the cashier has just changed wins over the remembered one', () => {
    const p = pricedCart({ lines: [line({ unitPrice: 3000, overridePrice: 3000 })], known: { a: 4400 }, decimals: 0 });
    expect(p.lines.a.unitPrice).toBe(3000);
  });

  it('shows tax on top as its own amount, and tax taken off for an exempt customer', () => {
    const one = [line({ unitPrice: 10000 })];
    expect(pricedCart({ lines: one, quote: { baseLines: [{ unitPrice: 10000 }], total: 11800 }, decimals: 0 }))
      .toMatchObject({ subtotal: 10000, discount: 0, tax: 1800, total: 11800 });
    expect(pricedCart({ lines: one, quote: { baseLines: [{ unitPrice: 10000 }], total: 8475 }, decimals: 0 }))
      .toMatchObject({ subtotal: 10000, tax: -1525, total: 8475 });
  });

  it('a service charge has its own row and is not called tax', () => {
    const one = [line({ unitPrice: 10000 })];
    const p = pricedCart({ lines: one, quote: { baseLines: [{ unitPrice: 10000 }], total: 11000 }, serviceCharge: 1000, decimals: 0 });
    expect(p).toMatchObject({ subtotal: 10000, tax: 0, total: 11000 });
  });

  it('a fixed discount on the order counts, never more than the goods', () => {
    const one = [line({ unitPrice: 10000 })];
    expect(pricedCart({ lines: one, orderDiscount: { type: 'fixed_amount', amount: 2500 }, decimals: 0 }))
      .toMatchObject({ subtotal: 10000, discount: 2500, total: 7500 });
    expect(pricedCart({ lines: one, orderDiscount: { type: 'fixed_amount', amount: 99999 }, decimals: 0 }))
      .toMatchObject({ discount: 10000, total: 0 });
  });

  it('a few cents of rounding go into the discount, or into the subtotal when there is none', () => {
    const thirds = [line({ quantity: 0.333, unitPrice: 1000 })];
    expect(pricedCart({ lines: thirds, quote: { baseLines: [{ unitPrice: 1000 }], total: 334 }, decimals: 0 }))
      .toMatchObject({ subtotal: 334, discount: 0, tax: 0, total: 334 });
    const p = pricedCart({
      lines: [line({ unitPrice: 9999 })], quote: { baseLines: [{ unitPrice: 9999 }], total: 6666 },
      orderDiscount: { type: 'percentage', percent: 33.33 }, decimals: 0,
    });
    expect(p.subtotal - p.discount).toBe(6666);
    expect(p.tax).toBe(0);
  });

  it('an answer without one row per line prices nothing (an older server)', () => {
    expect(chargedPrices(lines, { total: 100 })).toEqual({});
    expect(chargedPrices(lines, { baseLines: [{ unitPrice: 1 }], total: 100 })).toEqual({});
    expect(pricedCart({ lines, quote: { total: 100_000 }, decimals: 0 }).lines.a.unitPrice).toBe(5000);
  });
});

describe('a parked sale called back after its prices moved', () => {
  const saved = { a: 5500, b: 8000 };
  it('has to be saved again', () => expect(pricesMoved(saved, { a: 5800, b: 8000 })).toBe(true));
  it('is left alone at the same prices, and until the server has answered', () => {
    expect(pricesMoved(saved, { a: 5500.000001, b: 8000 })).toBe(false);
    expect(pricesMoved(saved, {})).toBe(false);
    expect(pricesMoved({}, { a: 1 })).toBe(false);
  });
});
