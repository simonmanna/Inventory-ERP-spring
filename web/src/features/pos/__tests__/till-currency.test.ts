import { describe, expect, it } from 'vitest';
import {
  amountCovering, amountWithin, canGiveChangeIn, changeFromAmounts, changePayload, faces, largestPayable, notesCovering,
  quickTenderAmounts, suggestChange, takesCurrency, tillCurrenciesOn, valueAt, type TillCurrencies,
} from '../till-currency';

/** The till of ADR-S106's examples: company currency SSP; USD bought at 4,500 and sold at 4,600; UGX 1.2 / 1.25. */
function till(over: Partial<TillCurrencies> = {}, usd: Record<string, unknown> = {}, ugx: Record<string, unknown> = {}): TillCurrencies {
  return {
    enabled: true,
    baseCurrency: { currencyCode: 'SSP', decimals: 0, denominations: [1000, 500, 100, 50, 25, 20, 10, 5, 1], drawerHolds: '500000' },
    currencies: [
      {
        currencyCode: 'USD', decimals: 2, denominations: [100, 50, 20, 10, 5, 1], rateMode: 'buy_sell', allowChange: true,
        buy: { rateId: 'usd-buy', rate: 4500 }, sell: { rateId: 'usd-sell', rate: 4600 }, hasDrawer: true, drawerHolds: '0',
        ...usd,
      },
      {
        currencyCode: 'UGX', decimals: 0, denominations: [50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100, 50],
        rateMode: 'buy_sell', allowChange: true, buy: { rateId: 'ugx-buy', rate: '1.2' }, sell: { rateId: 'ugx-sell', rate: '1.25' },
        hasDrawer: true, drawerHolds: '0',
        ...ugx,
      },
    ],
    blind: false,
    ...over,
  };
}

describe('valueAt: the sum the server makes', () => {
  it('values a tender at the buy rate, half up at the company currency decimals', () => {
    expect(valueAt(10, 4500, 2, 0)).toBe(45000);
    expect(valueAt(20000, '1.2', 0, 0)).toBe(24000);
    expect(valueAt(76, 4600, 2, 0)).toBe(349600);
    // 22.23 × 4,500 = 100,035 exactly; a float product would say 100,034.99999999999
    expect(valueAt(22.23, 4500, 2, 0)).toBe(100035);
    expect(valueAt('0.01', '4500.5', 2, 0)).toBe(45);
    expect(valueAt(1, '0.335', 0, 2)).toBe(0.34);
    expect(valueAt(3, '0.335', 0, 2)).toBe(1.01);
  });

  it('is zero for nothing and for text that is not a number', () => {
    expect(valueAt(0, 4500, 2, 0)).toBe(0);
    expect(valueAt('abc', 4500, 2, 0)).toBe(0);
  });
});

describe('what the till still takes', () => {
  it('cash of another currency needs its drawer, any other payment its rate', () => {
    expect(takesCurrency(till(), 'cash', 'USD')).toBe(true);
    expect(takesCurrency(till({}, { hasDrawer: false }), 'cash', 'USD')).toBe(false);
    expect(takesCurrency(till({}, { hasDrawer: false }), 'mobile_money', 'USD')).toBe(true);
    expect(takesCurrency(till({}, { buy: undefined }), 'bank', 'USD')).toBe(false);
  });

  it('a currency switched off, or all of them, is not taken', () => {
    expect(takesCurrency(till({ currencies: till().currencies.slice(1) }), 'cash', 'USD')).toBe(false);
    expect(takesCurrency(till({ enabled: false }), 'cash', 'USD')).toBe(false);
    expect(takesCurrency(undefined, 'cash', 'USD')).toBe(false);
  });
});

describe('what is owed in another currency', () => {
  it('is the smallest amount that covers the bill', () => {
    expect(amountCovering(100000, 4500, 2, 0)).toBe(22.23);
    expect(amountCovering(45000, 4500, 2, 0)).toBe(10);
    expect(amountCovering(24000, '1.2', 0, 0)).toBe(20000);
    expect(amountCovering(0, 4500, 2, 0)).toBe(0);
  });

  it('and the largest that is worth no more, for a payment that cannot give change', () => {
    expect(amountWithin(100000, 4500, 2, 0)).toBe(22.22);
    expect(amountWithin(350000, 4600, 2, 0)).toBe(76.08);
    expect(amountWithin(4000, 4600, 0, 0)).toBe(0);
  });

  it('in cash is what a customer can hand over: whole notes, never 2.98 dollars', () => {
    const cash = (rate: number, denominations: number[]) => ({ currencyCode: 'USD', decimals: 2, denominations, buy: { rateId: 'b', rate } });
    const dollars = cash(3700, [100, 50, 20, 10, 5, 1]);
    const pounds = cash(0.72, [1000, 500, 100, 50]);
    expect(amountCovering(11000, 3700, 2, 0)).toBe(2.98);
    expect(notesCovering(11000, dollars, 0)).toBe(3);
    expect(notesCovering(37000, dollars, 0)).toBe(10); // exactly ten: not one more
    expect(notesCovering(11000, pounds, 0)).toBe(15300);
    expect(notesCovering(11000, cash(3700, [50, 20]), 0)).toBe(20);
    expect(notesCovering(11000, cash(3700, []), 0)).toBe(2.98); // no list of notes: to the cent, as before
    expect(notesCovering(0, dollars, 0)).toBe(0);
    for (const c of [dollars, pounds, cash(3767.5, [100, 50, 20, 10, 5, 1]), cash(4500, [100, 50, 20, 10, 5, 2, 1, 0.25, 0.1, 0.05, 0.01])]) {
      const least = Math.min(...c.denominations);
      for (const bill of [40, 2500, 5500, 11000, 39285, 120875, 215000, 1064276]) {
        const n = notesCovering(bill, c, 0);
        expect(largestPayable(n, c.denominations, 2), `${bill} at ${c.buy.rate}`).toBe(n);
        expect(valueAt(n, c.buy.rate, 2, 0)).toBeGreaterThanOrEqual(bill);
        expect(valueAt(Math.max(0, Number((n - least).toFixed(2))), c.buy.rate, 2, 0)).toBeLessThan(bill); // one note less is too little
      }
    }
    // the buttons start with it too
    expect(quickTenderAmounts(notesCovering(11000, dollars, 0), dollars.denominations, 2, 7)).toEqual([3, 5, 10, 20, 50, 100]);
  });

  it('offers what is owed, then round amounts of the notes above it', () => {
    expect(quickTenderAmounts(22.23, [100, 50, 20, 10, 5, 1], 2)).toEqual([22.23, 23, 25, 30, 40]);
    expect(quickTenderAmounts(20000, [50000, 20000, 10000], 0)).toEqual([20000, 50000]);
    expect(quickTenderAmounts(0, [1], 2)).toEqual([]);
    // small coins are left out; seven buttons show every note a customer may hand over
    expect(quickTenderAmounts(37300, [50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100, 50], 0))
      .toEqual([37300, 37500, 38000, 40000, 50000]);
    expect(quickTenderAmounts(22.23, [100, 50, 20, 10, 5, 1], 2, 7)).toEqual([22.23, 23, 25, 30, 40, 50, 100]);
  });
});

describe('notes and coins', () => {
  it('reads the server list: numbers or text, largest first', () => {
    expect(faces({ denominations: ['1', 100, '5.00', 0, 'x', 5] })).toEqual([100, 5, 1]);
    expect(faces(null)).toEqual([]);
  });

  it('finds the largest amount the notes make', () => {
    expect(largestPayable(76.08, [100, 50, 20, 10, 5, 1], 2)).toBe(76);
    expect(largestPayable(3.5, [100, 50, 20, 10, 5], 2)).toBe(0);
    expect(largestPayable(280000, [50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100, 50], 0)).toBe(280000);
    expect(largestPayable(12.349, [], 2)).toBe(12.34);
    expect(largestPayable(0, [1], 2)).toBe(0);
  });
});

describe('suggestChange', () => {
  it('example B: 100 USD for a 100,000 bill, change 350,000', () => {
    const out = suggestChange({ changeDue: 350000, till: till(), overCurrency: 'USD', cashIn: { USD: 100 } });
    expect(out.map((s) => s.key)).toEqual(['SSP', 'USD']);
    expect(out[0].legs).toEqual([{ currency: 'SSP', amount: 350000, value: 350000 }]);
    // 76 USD at the sell rate are worth 349,600; the drawer holds the 100 USD this sale brought
    expect(out[1].legs).toEqual([
      { currency: 'USD', amount: 76, rateId: 'usd-sell', value: 349600 },
      { currency: 'SSP', amount: 400, value: 400 },
    ]);
  });

  it('with one rate for both directions the same change is 77 USD + 3,500', () => {
    const single = till({}, { rateMode: 'single', sell: { rateId: 'usd-one', rate: 4500 } });
    const out = suggestChange({ changeDue: 350000, till: single, overCurrency: 'USD', cashIn: { USD: 100 } });
    expect(out[1].legs).toEqual([
      { currency: 'USD', amount: 77, rateId: 'usd-one', value: 346500 },
      { currency: 'SSP', amount: 3500, value: 3500 },
    ]);
  });

  it('gives no more of a currency than the drawer holds', () => {
    const out = suggestChange({ changeDue: 350000, till: till({}, { drawerHolds: '30' }), overCurrency: null });
    expect(out.find((s) => s.key === 'USD')?.legs).toEqual([
      { currency: 'USD', amount: 30, rateId: 'usd-sell', value: 138000 },
      { currency: 'SSP', amount: 212000, value: 212000 },
    ]);
    // nothing in the UGX drawer: no UGX suggestion
    expect(out.some((s) => s.key === 'UGX')).toBe(false);
  });

  it('puts the currency of the cash that was too much first and lists every other one that can give change', () => {
    const t = till({}, { drawerHolds: '500' }, { drawerHolds: '1000000' });
    expect(suggestChange({ changeDue: 9000, till: t, overCurrency: 'UGX' }).map((s) => s.key)).toEqual(['SSP', 'UGX', 'USD']);
    // 9,000 are worth 7,200 UGX at 1.25
    expect(suggestChange({ changeDue: 9000, till: t, overCurrency: 'UGX' })[1].legs).toEqual([
      { currency: 'UGX', amount: 7200, rateId: 'ugx-sell', value: 9000 },
    ]);
  });

  it('does not offer a currency that may not be given, has no drawer or has no sell rate', () => {
    const none = till({}, { allowChange: false, drawerHolds: '500' }, { hasDrawer: false, drawerHolds: '900000' });
    expect(suggestChange({ changeDue: 350000, till: none }).map((s) => s.key)).toEqual(['SSP']);
    expect(canGiveChangeIn({ currencyCode: 'USD', decimals: 2, denominations: [], sell: null })).toBe(false);
  });

  it('a blind count hides the drawers: every currency is offered', () => {
    const blind = till({ blind: true }, { drawerHolds: undefined }, { drawerHolds: undefined });
    expect(suggestChange({ changeDue: 350000, till: blind }).map((s) => s.key)).toEqual(['SSP', 'USD', 'UGX']);
  });

  it('is only the company currency when the till takes no other, and empty without change', () => {
    expect(suggestChange({ changeDue: 500, till: till({ enabled: false }) }).map((s) => s.key)).toEqual(['SSP']);
    expect(suggestChange({ changeDue: 0, till: till() })).toEqual([]);
    expect(suggestChange({ changeDue: 500, till: null })).toEqual([]);
    expect(tillCurrenciesOn(till({ currencies: [] }))).toBe(false);
  });
});

describe('change the cashier edits', () => {
  const t = till({}, { drawerHolds: '100' }, { drawerHolds: '100000' });

  it('completes what is typed with the company currency', () => {
    expect(changeFromAmounts({ changeDue: 350000, till: t, amounts: { USD: '50', UGX: '40000' } })).toEqual({
      legs: [
        { currency: 'USD', amount: 50, rateId: 'usd-sell', value: 230000 },
        { currency: 'UGX', amount: 40000, rateId: 'ugx-sell', value: 50000 },
        { currency: 'SSP', amount: 70000, value: 70000 },
      ],
      error: null,
    });
    expect(changeFromAmounts({ changeDue: 9000, till: t, amounts: {} }).legs).toEqual([{ currency: 'SSP', amount: 9000, value: 9000 }]);
  });

  it('says why an amount cannot be given', () => {
    expect(changeFromAmounts({ changeDue: 350000, till: t, amounts: { USD: '77' } }).error).toEqual({ code: 'over', currency: 'SSP' });
    expect(changeFromAmounts({ changeDue: 900000, till: t, amounts: { USD: '120' } }).error).toEqual({ code: 'short', currency: 'USD' });
    expect(changeFromAmounts({ changeDue: 900000, till: t, amounts: { USD: '120' }, cashIn: { USD: 50 } }).error).toBeNull();
    expect(changeFromAmounts({ changeDue: 350000, till: t, amounts: { UGX: '10.5' } }).error).toEqual({ code: 'decimals', currency: 'UGX' });
  });

  it('sends change[] only when part of it is in another currency', () => {
    expect(changePayload([{ currency: 'SSP', amount: 9000, value: 9000 }], 'SSP')).toBeUndefined();
    expect(changePayload([
      { currency: 'USD', amount: 76, rateId: 'usd-sell', value: 349600 },
      { currency: 'SSP', amount: 400, value: 400 },
    ], 'SSP')).toEqual([{ currency: 'USD', amount: 76, rateId: 'usd-sell' }, { currency: 'SSP', amount: 400 }]);
  });
});
