import { describe, expect, it } from 'vitest';
import { tillOffer } from './till-offer';

describe('offering a price list at the till', () => {
  const list = { currencyCode: null, isDefault: false };

  it('says what a tick does', () => {
    expect(tillOffer(list, 'UGX')).toEqual({ possible: true, hint: expect.stringContaining('a manager\'s PIN is asked before payment') });
    expect(tillOffer({ ...list, currencyCode: ' ugx ' }, 'UGX').possible).toBe(true);
    expect(tillOffer({ ...list, currencyCode: 'USD' }, '').possible).toBe(true); // the company's currency is not known yet
  });

  it('says that the default list needs none, but the one of a branch does', () => {
    expect(tillOffer({ ...list, isDefault: true }, 'UGX').hint).toContain('always there');
    expect(tillOffer({ ...list, isDefault: true, branchId: 'b1' }, 'UGX').hint).toContain('A cashier can choose it');
  });

  it('refuses a list the tills cannot use', () => {
    expect(tillOffer({ ...list, currencyCode: 'USD' }, 'UGX')).toEqual({ possible: false, hint: expect.stringContaining('in UGX') });
    expect(tillOffer({ ...list, customerSiteId: 's1' }, 'UGX')).toEqual({ possible: false, hint: expect.stringContaining('one site') });
  });
});
