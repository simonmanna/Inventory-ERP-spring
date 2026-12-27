import { describe, expect, it } from 'vitest';
import { amountIn, centsShown, dayCurrencies, isZero, paidOtherwise, perCurrency, type BookTransaction } from '../till-cash-book';
import { countedOf, openingFloats, openingMissing, openingState, type CurrencyDrawer } from '../currency-drawers';
import { ccyAmount, smallestWhenNotPayable } from '../till-currency';
import type { DailyReconciliationRow } from '@/pages/pos/types';

const sale = (over: Partial<BookTransaction>): BookTransaction => ({
  id: 'p1', at: '2026-12-26T14:41:00.000Z', kind: 'sale', invoiceId: 'i1', number: 'INV-1', reason: null, amounts: [], other: [], ...over,
});

describe('the cash book of a till with several currencies', () => {
  it('finds what a transaction moved in a drawer, and nothing for a drawer it did not touch', () => {
    const t = sale({ amounts: [{ currency: 'USD', in: '2', out: '0', balance: '16.2' }, { currency: 'SSP', in: '0', out: '7000', balance: '203400' }] });
    expect(amountIn(t, 'SSP')?.out).toBe('7000');
    expect(amountIn(t, 'UGX')).toBeUndefined();
  });

  it('knows nothing from hidden', () => {
    expect(isZero('0')).toBe(true);
    expect(isZero('0.00')).toBe(true);
    expect(isZero(null)).toBe(false);
    expect(isZero(undefined)).toBe(false);
    expect(isZero('0.8')).toBe(false);
  });

  it('adds up what was paid without the drawer, by its name, less what went back on it', () => {
    const other = (label: string, amount: string, out = false) => ({ label, currency: 'SSP', amount, out });
    expect(paidOtherwise([
      sale({ other: [other('MTN', '30000.10')] }), sale({ other: [other('MTN', '0.20'), other('Card', '5000')] }),
      sale({ kind: 'refund', other: [other('MTN', '10000', true)] }), sale({}),
    ])).toEqual([{ label: 'MTN', currency: 'SSP', amount: 20000.3 }, { label: 'Card', currency: 'SSP', amount: 5000 }]);
    expect(paidOtherwise([])).toEqual([]);
  });

  it('states a figure in each currency, the company\'s own last', () => {
    const own = { currency: 'SSP', decimals: 2, value: '100000' };
    expect(perCurrency([{ currency: 'USD', decimals: 2, openingFloat: '0' }], (c) => c.openingFloat, own)).toEqual([
      { currency: 'USD', decimals: 2, value: '0' }, { currency: 'SSP', decimals: 2, value: '100000' },
    ]);
    expect(perCurrency(undefined, () => null, own)).toEqual([own]);
    expect(perCurrency([{ currency: 'USD', decimals: 2 }], () => undefined, { ...own, value: null }).map((f) => f.value)).toEqual([null, null]);
  });
});

describe('how an amount is written', () => {
  it('writes cents in full, and none where there are none', () => {
    expect(ccyAmount('0.8', 'USD')).toBe('USD 0.80');
    expect(ccyAmount('16.20', 'USD')).toBe('USD 16.20');
    expect(ccyAmount('17.00', 'USD')).toBe('USD 17');
    expect(ccyAmount(203400, 'SSP', 0)).toBe('SSP 203,400');
    expect(ccyAmount('1250.5', '', 0)).toBe('1,251');
    expect(ccyAmount('0.8', 'USD', 6)).toBe('USD 0.80');
    expect(ccyAmount('1.1255', 'KWD', 3)).toBe('KWD 1.126');
    expect(ccyAmount('2.9999999', 'USD')).toBe('USD 3');
    expect(ccyAmount('nonsense', 'USD')).toBe('USD 0');
  });

  it('gives every figure of a drawer cents as soon as one of them has some', () => {
    expect(centsShown(['0', '17', '0.8', '16.2'], 2)).toBe(2);
    expect(centsShown(['100000.00', '115000', null, undefined], 2)).toBe(0);
    expect(ccyAmount('6', '', 2, 2)).toBe('6.00');
    expect(ccyAmount('6', '', 0, 2)).toBe('6');
  });
});

describe('the other currencies of a day', () => {
  const usd = (openingFloat: string, salesTotal: string | null, expectedCash: string | null) => ({
    currency: 'USD', decimals: 2, openingFloat, salesTotal, payInsTotal: '0', payOutsTotal: '0', refundsTotal: '0', expectedCash,
    actualCash: null, variance: null, bankedAmount: '0',
  });
  const shift = (till: string, currencies?: ReturnType<typeof usd>[]) =>
    ({ cashRegisterId: till, cashRegisterName: till, currencies }) as DailyReconciliationRow;

  it('counts the cash of a till once, and every sale', () => {
    expect(dayCurrencies([shift('1', [usd('0', '17', '16.2')]), shift('1', [usd('16.2', '20', '36.2')]), shift('2', [usd('5', '0.1', '5.1')])]))
      .toEqual([{ currency: 'USD', decimals: 2, opening: 5, sales: 37.1, expected: 41.3 }]);
  });

  it('says nothing of what is hidden, and has nothing to say for tills with one currency', () => {
    expect(dayCurrencies([shift('1', [usd('10', null, null)])])).toEqual([{ currency: 'USD', decimals: 2, opening: 10, sales: null, expected: null }]);
    expect(dayCurrencies([shift('1'), shift('2')])).toEqual([]);
  });
});

describe('the opening balance of each currency', () => {
  const usd: CurrencyDrawer = { currency: 'USD', decimals: 2, expected: 16.2, faces: [100, 50, 20, 10, 5, 1] };
  const ssp: CurrencyDrawer = { currency: 'SSP', decimals: 2, expected: 203400, faces: [1000, 500] };
  const typed = (totals: Record<string, string>) => ({ totals, pieces: {} });

  it('starts at what each drawer holds, so that an opening that changes nothing posts nothing', () => {
    const counts = openingState([usd, ssp], typed({}));
    expect(counts.totals).toEqual({ USD: '16.2', SSP: '203400' });
    expect(openingFloats([usd], counts)).toEqual({ floats: [{ currency: 'USD', amount: 16.2 }], differs: [], invalid: [] });
    expect(countedOf(ssp, counts)).toBe(203400);
    expect(openingMissing([usd, ssp], counts)).toEqual([]);
  });

  it('keeps what was typed, and asks for a box that was emptied', () => {
    const counts = openingState([usd, ssp], typed({ USD: '20', SSP: '' }));
    expect(counts.totals).toEqual({ USD: '20', SSP: '' });
    expect(openingFloats([usd], counts).differs).toEqual([{ currency: 'USD', difference: 3.8 }]);
    expect(openingMissing([usd, ssp], counts)).toEqual(['SSP']);
  });

  it('asks for a drawer whose amount is not known, and takes a count note by note', () => {
    expect(openingMissing([{ ...usd, expected: null }], openingState([{ ...usd, expected: null }], typed({})))).toEqual(['USD']);
    const byNotes = openingState([ssp], { totals: {}, pieces: { SSP: { '1000': '3', '500': '1' } } });
    expect(openingMissing([ssp], byNotes)).toEqual([]);
    expect(countedOf(ssp, byNotes)).toBe(3500);
  });
});

describe('an amount no notes make', () => {
  const usd = { decimals: 2, denominations: ['100', '50', '20', '10', '5', '1'] };

  it('names the smallest note: nobody hands over 0.80 dollars', () => {
    expect(smallestWhenNotPayable(0.8, usd)).toBe(1);
    expect(smallestWhenNotPayable(12.5, usd)).toBe(1);
    expect(smallestWhenNotPayable(12, usd)).toBeNull();
    expect(smallestWhenNotPayable(0.75, { decimals: 2, denominations: [1, 0.25] })).toBeNull();
  });

  it('says nothing without an amount or a list of notes', () => {
    expect(smallestWhenNotPayable(0, usd)).toBeNull();
    expect(smallestWhenNotPayable(NaN, usd)).toBeNull();
    expect(smallestWhenNotPayable(0.8, { decimals: 2, denominations: [] })).toBeNull();
  });
});
