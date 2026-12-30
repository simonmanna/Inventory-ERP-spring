import { describe, expect, it } from 'vitest';
import { foreignTenderAccountsFor, tenderAccountsFor, type TenderAccountCandidate } from './tender-accounts';

const acct = (id: string, accountType: string, extra: Partial<TenderAccountCandidate> = {}): TenderAccountCandidate => ({
  id, accountType, currencyCode: 'UGX', currencyState: 'functional', restrictions: [], ...extra,
});

const accounts = [
  acct('cash', 'cash'),
  acct('petty', 'petty_cash'),
  acct('bank', 'bank'),
  acct('momo', 'mobile_money'),
  acct('drawer', 'cash', { restrictions: ['drawer'] }),
  acct('usd-bank', 'bank', { currencyCode: 'USD', currencyState: 'designated' }),
  acct('legacy', 'bank', { currencyCode: 'EUR', currencyState: 'undesignated' }),
  acct('plain', 'bank', { currencyCode: null, currencyState: undefined }),
];

const ids = (method: string) => tenderAccountsFor(method, accounts, 'UGX').map((a) => a.id);

describe('tenderAccountsFor', () => {
  it('offers the categories the server accepts for each method', () => {
    expect(ids('cash')).toEqual(['cash', 'petty']);
    expect(ids('bank')).toEqual(['bank', 'plain']);
    expect(ids('cheque')).toEqual(['bank', 'plain']);
    expect(ids('mobile_money')).toEqual(['momo']);
  });

  it('offers no account for card (fixed clearing account) or unknown methods', () => {
    expect(ids('card')).toEqual([]);
    expect(ids('store_credit')).toEqual([]);
  });

  it('leaves out register drawers and accounts in another currency', () => {
    expect(ids('cash')).not.toContain('drawer');
    expect(ids('bank')).not.toContain('usd-bank');
    expect(ids('bank')).not.toContain('legacy');
  });
});

describe('foreignTenderAccountsFor', () => {
  const dollars = [
    acct('safe-usd', 'cash', { currencyCode: 'USD', currencyState: 'designated' }),
    acct('drawer-usd', 'cash', { currencyCode: 'USD', currencyState: 'designated', restrictions: ['drawer'] }),
    acct('safe-eur', 'cash', { currencyCode: 'EUR', currencyState: 'designated' }),
    ...accounts,
  ];
  const of = (method: string) => foreignTenderAccountsFor(method, dollars, 'USD').map((a) => a.id);

  it('offers the accounts held in that currency for the method', () => {
    expect(of('bank')).toEqual(['usd-bank']);
    expect(of('card')).toEqual([]);
  });

  it("never offers a till's drawer", () => {
    expect(of('cash')).toEqual(['safe-usd']);
  });
});
