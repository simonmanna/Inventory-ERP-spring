import { describe, expect, it } from 'vitest';
import { tillOffer } from './till-offer';

describe('offering a price list at the till', () => {
  const list = { currencyCode: null, isDefault: false, isActive: true };
  const of = (over: object = {}, own = 'UGX') => tillOffer({ ...list, ...over }, own, '2026-12-29');

  it('says what a tick does', () => {
    expect(of()).toEqual({ possible: true, now: true, hint: expect.stringContaining('a manager\'s PIN is asked before payment') });
    expect(of({ currencyCode: ' ugx ' }).possible).toBe(true);
    expect(of({ currencyCode: 'USD' }, '').possible).toBe(true); // the company's currency is not known yet
  });

  it('says that the default list needs none, but the one of a branch does', () => {
    expect(of({ isDefault: true }).hint).toContain('always there');
    expect(of({ isDefault: true, branchId: 'b1' }).hint).toContain('A cashier can choose it');
  });

  it('refuses a list the tills cannot use', () => {
    expect(of({ currencyCode: 'USD' })).toEqual({ possible: false, now: false, hint: expect.stringContaining('in UGX') });
    expect(of({ customerSiteId: 's1' })).toEqual({ possible: false, now: false, hint: expect.stringContaining('one site') });
  });

  it('may be ticked for later, and says that no till has the list yet', () => {
    expect(of({ isActive: false })).toEqual({ possible: true, now: false, hint: expect.stringContaining('not active') });
    for (const days of [{ validFrom: '2026-12-30' }, { validTo: '2026-12-28T00:00:00.000Z' }]) {
      expect(of(days)).toEqual({ possible: true, now: false, hint: expect.stringContaining('not valid today') });
    }
    expect(of({ validFrom: '2026-12-29', validTo: '2026-12-29' }).now).toBe(true);
    expect(of({ isDefault: true, isActive: false }).now).toBe(false);
  });
});
