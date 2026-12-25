import { describe, expect, it } from 'vitest';
import { MONEY_SECTIONS, moneySectionOf } from './money-sections';

describe('moneySectionOf', () => {
  it('names the section of each Cash and Banks page', () => {
    for (const path of Object.values(MONEY_SECTIONS)) {
      expect(moneySectionOf(path)).toBe(path);
      expect(moneySectionOf(`${path}/`)).toBe(path);
    }
  });

  it('puts a single account under Accounts', () => {
    expect(moneySectionOf('/accounts/cash-accounts/ad09f7fd-2b2d')).toBe(MONEY_SECTIONS.accounts);
  });

  it('ignores pages outside Cash and Banks', () => {
    for (const path of ['/', '/accounts', '/accounts/categories', '/accounts/cash-accounts-x']) {
      expect(moneySectionOf(path)).toBeNull();
    }
  });
});
