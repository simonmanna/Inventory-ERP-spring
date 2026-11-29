import { describe, expect, it } from 'vitest';
import { changeDue, tenderLeg } from '../tender-math';

// W6: tender legs always sum to the bill; only cash over-tender becomes change.
describe('tender math', () => {
  it('cash over-tender: the leg is clamped, the excess is change', () => {
    const leg = tenderLeg({ entered: 50000, remaining: 37000, method: 'cash' })!;
    expect(leg).toEqual({ amount: 37000, raw: 50000 });
    expect(changeDue([leg], [leg.raw])).toBe(13000);
  });
  it('card never makes change', () => {
    const leg = tenderLeg({ entered: 50000, remaining: 37000, method: 'card' })!;
    expect(leg).toEqual({ amount: 37000, raw: 37000 });
    expect(changeDue([leg], [leg.raw])).toBe(0);
  });
  it('split tender: card part then cash with change', () => {
    const card = tenderLeg({ entered: 20000, remaining: 37000, method: 'card' })!;
    const cash = tenderLeg({ entered: 20000, remaining: 17000, method: 'cash' })!;
    expect(card.amount + cash.amount).toBe(37000);
    expect(changeDue([card, cash], [card.raw, cash.raw])).toBe(3000);
  });
  it('store credit is capped by the balance; nothing owed or nothing entered → no leg', () => {
    expect(tenderLeg({ entered: 30000, remaining: 37000, method: 'store_credit', availableCredit: 12000 })?.amount)
      .toBe(12000);
    expect(tenderLeg({ entered: 30000, remaining: 37000, method: 'store_credit', availableCredit: 0 })).toBeNull();
    expect(tenderLeg({ entered: 1000, remaining: 0, method: 'cash' })).toBeNull();
    expect(tenderLeg({ entered: Number.NaN, remaining: 100, method: 'cash' })).toBeNull();
  });
});
