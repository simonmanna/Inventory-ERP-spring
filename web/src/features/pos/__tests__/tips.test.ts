import { describe, expect, it } from 'vitest';
import { settleWithTip, tipMethodsFor, tipPayload, tipsOutstanding } from '../tips';

describe('tips (ADR-S100)', () => {
  it('offers cash plus the non-cash methods used on the bill', () => {
    expect(tipMethodsFor([{ method: 'card' }, { method: 'cash' }])).toEqual(['cash', 'card']);
    expect(tipMethodsFor([])).toEqual(['cash']);
  });

  it('builds the tip body; nothing for an empty tip; a card tip goes to the card account used', () => {
    expect(tipPayload(0, 'cash', [])).toBeUndefined();
    expect(tipPayload(Number.NaN, 'cash', [])).toBeUndefined();
    expect(tipPayload(5000, 'cash', [])).toEqual({ amount: 5000, method: 'cash' });
    expect(tipPayload(3000, 'card', [{ method: 'card', amount: 118000, accountId: 'acc-1' }]))
      .toEqual({ amount: 3000, method: 'card', accountId: 'acc-1' });
  });

  it('a cash tip comes out of the change; when larger, the cash handed over covers it', () => {
    const tip = { amount: 5000, method: 'cash' as const };
    expect(settleWithTip(118000, 12000, tip)).toEqual({ amountTendered: 130000, change: 7000 });
    expect(settleWithTip(118000, 0, tip)).toEqual({ amountTendered: 123000, change: 0 });
    expect(settleWithTip(118000, 0, { amount: 3000, method: 'card' })).toEqual({ amountTendered: undefined, change: 0 });
    expect(settleWithTip(118000, 2000)).toEqual({ amountTendered: 120000, change: 2000 });
  });

  it('outstanding = collected − paid out, never negative', () => {
    expect(tipsOutstanding({ collected: '10000', paidOut: '6000' })).toBe(4000);
    expect(tipsOutstanding({ collected: 1, paidOut: 5 })).toBe(0);
    expect(tipsOutstanding(null)).toBe(0);
  });
});
