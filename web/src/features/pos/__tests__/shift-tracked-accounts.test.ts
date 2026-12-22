import 'fake-indexeddb/auto';
import { describe, expect, it } from 'vitest';
import { shiftTrackedAccounts } from '../payment-accounts';

describe('the wallet and bank accounts a shift counts', () => {
  it('leaves out an account held in another currency: its provider shows that currency', () => {
    const mode = (accountId: string, label: string, accountCurrency?: string) => ({
      id: accountId, code: accountId, label, kind: 'bank', isActive: true, trackInShift: true, accountId,
      accountName: label, accountCode: accountId, accountCurrency,
    });
    const counted = shiftTrackedAccounts([mode('a', 'Wallet'), mode('b', 'Dollar wallet', 'USD')] as never);
    expect(counted.map((a) => a.accountId)).toEqual(['a']);
  });
});
