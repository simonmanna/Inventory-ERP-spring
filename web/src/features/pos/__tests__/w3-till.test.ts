import { describe, expect, it, vi } from 'vitest';

vi.mock('@/stores/auth.store', () => ({
  useAuthStore: { getState: () => ({ organization: { currencyCode: 'UGX' } }) },
}));

import { LOW_STOCK_AT, badgeQty, menuStockIndex, productStockIndex, shortLines, stockBadge } from '../stock-badge';
import { cashAmountProblem, counterpartGroups, counterpartKind, dropReason } from '../till-cash';

describe('W3 stock badge', () => {
  it('adds the variants of a product up and ignores unreadable figures', () => {
    const index = productStockIndex({
      products: [
        { productId: 'a', variantId: 'v1', available: '3' },
        { productId: 'a', variantId: 'v2', available: 4.5 },
        { productId: 'b', variantId: null, available: '0' },
        { productId: 'c', variantId: null, available: 'n/a' },
      ],
    });
    expect(index.get('a')).toBe(7.5);
    expect(index.get('b')).toBe(0);
    expect(index.has('c')).toBe(false);
    expect(productStockIndex(undefined).size).toBe(0);
  });

  it('names the cart lines that ask for more than there is, all lines of one size together', () => {
    const levels = {
      products: [
        { productId: 'gin', variantId: 'small', available: '2' },
        { productId: 'gin', variantId: 'large', available: '9' },
        { productId: 'cola', variantId: null, available: '-1' },
      ],
    };
    const lines = [
      { lineId: '1', productId: 'gin', variantId: 'small', quantity: 1 },
      { lineId: '2', productId: 'gin', variantId: 'small', quantity: 2 },
      { lineId: '3', productId: 'gin', variantId: 'large', quantity: 9 },
      { lineId: '4', productId: 'cola', quantity: 1 },
      { lineId: '5', productId: 'not-tracked', quantity: 100 },
      { lineId: '6', quantity: 1 },
    ];
    expect([...shortLines(lines, levels)]).toEqual([['1', 2], ['2', 2], ['4', 0]]);
    expect(shortLines(lines, undefined).size).toBe(0);
  });

  it('indexes the servings of menu items', () => {
    const index = menuStockIndex({ menuItems: [{ menuItemId: 'm', servings: 4 }] });
    expect(index.get('m')).toBe(4);
    expect(index.get('other')).toBeUndefined();
  });

  it('shows no badge for an item that is not stock-tracked', () => {
    expect(stockBadge(undefined)).toBeNull();
    expect(stockBadge(Number.NaN)).toBeNull();
  });

  it('marks out, low and in stock', () => {
    expect(stockBadge(0)?.tone).toBe('out');
    expect(stockBadge(-2)?.tone).toBe('out');
    expect(stockBadge(LOW_STOCK_AT)).toEqual({ tone: 'low', text: `${LOW_STOCK_AT} left` });
    expect(stockBadge(LOW_STOCK_AT + 1)).toEqual({ tone: 'ok', text: `${LOW_STOCK_AT + 1} in stock` });
    expect(stockBadge(2, 1)?.tone).toBe('ok');
  });

  it('prints whole numbers as they are and cuts others to two decimals, never rounding up', () => {
    expect(badgeQty(12)).toBe('12');
    expect(badgeQty(2.999)).toBe('2.99');
    expect(badgeQty(0.5)).toBe('0.5');
  });
});

describe('W3 till cash dialogs', () => {
  it('refuses an empty, zero, negative or unreadable amount', () => {
    for (const raw of ['', '  ', '0', '-5', 'abc']) expect(cashAmountProblem(raw)).toBeTruthy();
    expect(cashAmountProblem('1500')).toBeNull();
    expect(cashAmountProblem('0.5')).toBeNull();
  });

  it('always sends a reason for a safe drop and appends the note', () => {
    expect(dropReason('')).toBe('Safe drop');
    expect(dropReason('  bag 14 ')).toBe('Safe drop: bag 14');
  });
});

describe('the other side of a cash in / cash out', () => {
  const account = (classification: string, over: Record<string, unknown> = {}) => ({ category: { key: 'x', classification, isCashEquivalent: false, ...over } });

  it('is named in shop words, and nothing the server refuses is offered', () => {
    expect(counterpartKind(account('expense'))).toBe('expense');
    expect(counterpartKind(account('asset', { key: 'petty_cash', isCashEquivalent: true }))).toBe('safe');
    expect(counterpartKind(account('asset', { key: 'bank', isCashEquivalent: true }))).toBe('bank');
    expect(counterpartKind(account('equity'))).toBe('owner');
    expect(counterpartKind(account('liability'))).toBe('owed');
    expect(counterpartKind(account('revenue'))).toBeNull();
    expect(counterpartKind(account('asset'))).toBeNull();
    expect(counterpartKind({ ...account('liability'), controlAccountType: 'ap' })).toBeNull();
    expect(counterpartKind({ category: null })).toBeNull();
  });

  it('lists expenses first for money out, and none for money in', () => {
    const rows = [{ id: 'b', kind: 'bank' as const }, { id: 'e', kind: 'expense' as const }, { id: 's', kind: 'safe' as const }];
    expect(counterpartGroups(rows, 'pay_out').map((g) => g.kind)).toEqual(['expense', 'safe', 'bank']);
    expect(counterpartGroups(rows, 'pay_in').map((g) => g.kind)).toEqual(['safe', 'bank']);
  });
});
