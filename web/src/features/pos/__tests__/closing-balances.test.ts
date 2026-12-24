import { describe, expect, it } from 'vitest';
import { closingBalances, tenderAccountRows } from '../session-reconciliation';

const accounts = ['mtn', 'airtel', 'card'].map((id) => ({ accountId: id, label: id, accountName: id, accountCode: id }));
const figures = { accounts: [
  { accountId: 'mtn', receipts: '5000', refunds: '0', expected: '5000' },
  { accountId: 'card', receipts: '9000', refunds: '9000', expected: '0' },
] } as never;

describe('the wallet and bank balances a shift is closed with', () => {
  it('fills in nothing before the figures of the shift are there', () => {
    expect(closingBalances(tenderAccountRows({ accounts }), {}, {}, false)).toEqual({});
  });

  it('counts an account nothing went through as checked, and leaves one with takings to the cashier', () => {
    const rows = tenderAccountRows({ accounts, recon: figures });
    expect(closingBalances(rows, {}, {}, true)).toEqual({ airtel: 0, card: 0 });
    expect(closingBalances(rows, { mtn: 5000, card: 10 }, {}, true)).toEqual({ airtel: 0, card: 10, mtn: 5000 });
  });

  it('names no balance for an account that could not be checked', () => {
    const rows = tenderAccountRows({ accounts, recon: figures });
    expect(closingBalances(rows, { mtn: 5000 }, { airtel: 'phone is off', mtn: '' }, true)).toEqual({ card: 0 });
  });
});
