import { describe, expect, it } from 'vitest';
import { perBaseFromStored, perBaseUnit, quotedRate, shownRate, storedFromPerBase, valueAt } from '../till-currency';

/** Books in USD, pounds at the till: people say "1 USD = 7,600 SSP"; kept is what one pound is worth (ADR-S106). */
describe('which way round a rate is written', () => {
  it('per 1 unit of the stronger currency', () => {
    expect(quotedRate('0.00013158', 'SSP', 'USD')).toEqual({ one: 'USD', other: 'SSP', rate: '7,600' });
    expect(quotedRate('3750.00000000', 'USD', 'UGX')).toEqual({ one: 'USD', other: 'UGX', rate: '3,750' });
    // the rate for receipts may come with more decimals than a till rate
    expect(quotedRate(1 / 7600, 'SSP', 'USD').rate).toBe('7,600');
    expect(perBaseUnit(1)).toBe(false);
    expect(perBaseUnit(null)).toBe(false);
  });

  it('is kept as before: 7,600 is the 0.00013158 that is in force today', () => {
    expect(storedFromPerBase('7600')).toBe(0.00013158);
    expect(valueAt(7600, storedFromPerBase('7600'), 2, 2)).toBe(1);
  });

  it('every whole rate up to 10,000 comes back as it was typed', () => {
    for (let n = 2; n <= 10_000; n++) {
      if (perBaseFromStored(storedFromPerBase(n)) !== n) throw new Error(`${n} came back as ${perBaseFromStored(storedFromPerBase(n))}`);
    }
  });

  it('what is shown is always kept as the very rate it was read from', () => {
    for (const n of [1.0835, 1.37, 3.6725, 129.5, 7612.5, 12_345, 89_500, 1_500_000]) {
      const kept = storedFromPerBase(n);
      expect(storedFromPerBase(perBaseFromStored(kept))).toBe(kept);
    }
  });

  it('nothing typed, nothing kept', () => {
    expect(storedFromPerBase('')).toBe(0);
    expect(storedFromPerBase('-5')).toBe(0);
    expect(storedFromPerBase('1000000000')).toBe(0); // too small to keep with 8 decimals
    expect(shownRate(null)).toBeNull();
  });
});
