import { describe, expect, it } from 'vitest';
import { stillOut } from './still-out';
import type { RentalReturnLine } from './api';

const back = (quantity: number, quantityMissing = 0, isMissing = false, agreementLineId = 'a') =>
  ({ lines: [{ agreementLineId, quantity, quantityMissing, isMissing } as RentalReturnLine] });

describe('what of a rental line is still out', () => {
  const line = { id: 'a', quantity: 5 };

  it('is everything before the first return', () => expect(stillOut(line, [])).toBe(5));

  it('leaves the rest after a part return, and ignores other lines', () =>
    expect(stillOut(line, [back(3), back(2, 0, false, 'b')])).toBe(2));

  it('keeps a missing unit out until it is found', () => {
    expect(stillOut(line, [back(5, 1)])).toBe(1);
    expect(stillOut(line, [back(5, 5, true)])).toBe(5);
    expect(stillOut(line, [back(5, 1), back(1)])).toBe(0);
  });
});
