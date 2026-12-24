import { describe, expect, it } from 'vitest';
import { cashRuleFor, cashSteps, dueFor, leftFor, type CashRule, type RoundedTender } from '../retail-money';
import {
  changeFromAmounts, changeGiven, changePayload, largeRateChanges, rateChangePct, rateChangeText, rateIsOld, suggestChange, valueAt,
  type TillCurrencies,
} from '../till-currency';

/** Cash rounded to 100, and money in another currency next to it (ADR-S106). The server's side: PosTillCurrencyRoundingIT. */
const rule: CashRule = { increment: 100, mode: 'nearest' };
const momo = (amount: number): RoundedTender => ({ method: 'mobile_money', amount });
const cash = (amount: number): RoundedTender => ({ method: 'cash', amount });
const usd = (amount: number): RoundedTender => ({ method: 'cash', amount, tenderCurrency: 'USD' });
const USD: RoundedTender = { method: 'cash', tenderCurrency: 'USD' };

const till = (buy: number | string, sell: number | string, code = 'USD', decimals = 2, notes = [100, 50, 20, 10, 5, 1]): TillCurrencies => ({
  enabled: true, blind: false,
  baseCurrency: { currencyCode: 'UGX', decimals: 0, denominations: [50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100], drawerHolds: '900000' },
  currencies: [{
    currencyCode: code, decimals, denominations: notes, rateMode: 'buy_sell', allowChange: true, hasDrawer: true, drawerHolds: '1000000',
    buy: { rateId: 'buy', rate: buy }, sell: { rateId: 'sell', rate: sell },
  }],
});

describe('a bill of 120,875 paid with dollars', () => {
  it('5 USD at 3,750 and the rest by mobile money: nothing is rounded, the bill is covered', () => {
    expect(leftFor('mobile_money', [usd(18750)], 120875, 120900, rule)).toBe(102125);
    expect(dueFor([usd(18750), momo(102125)], 120875, 120900, rule)).toBe(120875);
    expect(leftFor('cash', [usd(18750), momo(102125)], 120875, 120900, rule)).toBe(0);
  });

  it('5 USD and the rest in shillings: the shillings are a round amount', () => {
    expect(leftFor('cash', [usd(18750)], 120875, 120900, rule)).toBe(102100);
    expect(dueFor([usd(18750), cash(102100)], 120875, 120900, rule)).toBe(120850);
    expect(leftFor('cash', [usd(37550)], 120875, 120900, rule)).toBe(83300); // 10 USD at 3,755
  });

  it('dollars count at their value: what is left for them is never rounded', () => {
    expect(leftFor(USD, [], 120875, 120900, rule)).toBe(120875);
    expect(leftFor(USD, [cash(50000)], 120875, 120900, rule)).toBe(70875);
    expect(leftFor('cash', [], 120875, 120900, rule)).toBe(120900);
  });

  it('a rest that no coin can pay is dropped, and only then', () => {
    expect(dueFor([usd(120000)], 120040, 120000, rule)).toBe(120000);
    expect(leftFor('cash', [usd(120000)], 120040, 120000, rule)).toBe(0);
    expect(leftFor('mobile_money', [usd(120000)], 120040, 120000, rule)).toBe(0);
    expect(leftFor('cash', [usd(120000)], 120060, 120100, rule)).toBe(100);
    expect(dueFor([momo(120000)], 120040, 120000, rule)).toBe(120040); // mobile money alone pays to the shilling
    expect(dueFor([usd(120000)], 120040, 120000)).toBe(120040); // a company that does not round
  });

  it('a dollar account counts like the notes', () => {
    const bank: RoundedTender = { method: 'bank', amount: 18750, tenderCurrency: 'USD' };
    expect(leftFor('cash', [bank], 120875, 120900, rule)).toBe(102100);
    expect(leftFor('mobile_money', [bank], 120875, 120900, rule)).toBe(102125);
  });

  it('where every total is rounded, the cash next to dollars is rounded once more', () => {
    const every = cashRuleFor({ cashTotal: 120900, increment: 100, mode: 'nearest', appliesTo: 'all' }, undefined, false)!;
    expect(every).toEqual({ ...rule, everyTotal: true });
    expect(dueFor([cash(120900)], 120900, undefined, every)).toBe(120900);
    expect(dueFor([momo(120900)], 120900, undefined, every)).toBe(120900);
    expect(leftFor('mobile_money', [usd(18750)], 120900, undefined, every)).toBe(102150);
    expect(leftFor('cash', [usd(18750)], 120900, undefined, every)).toBe(102200);
    expect(dueFor([usd(18750), cash(102200)], 120900, undefined, every)).toBe(120950);
    // without a connection the till's own total is not rounded yet
    expect(leftFor(USD, [], 120840, 120800, every)).toBe(120800);
    expect(dueFor([usd(120800)], 120840, 120800, every)).toBe(120800);
  });
});

describe('change next to money in another currency', () => {
  const t = till(3750, 3800);

  it('in shillings it is a round amount, and below half a step it is nothing', () => {
    const all = suggestChange({ changeDue: 10375, till: t, overCurrency: 'USD', rule, paidInOther: true });
    expect(all[0]).toEqual({ key: 'UGX', legs: [{ currency: 'UGX', amount: 10400, value: 10400 }] });
    expect(all[1].legs).toEqual([{ currency: 'USD', amount: 2, rateId: 'sell', value: 7600 }, { currency: 'UGX', amount: 2800, value: 2800 }]);
    expect(changeGiven(all[1].legs, 0)).toBe(10400);
    expect(suggestChange({ changeDue: 40, till: t, rule, paidInOther: true })).toEqual([{ key: 'UGX', legs: [] }]);
  });

  it('shillings handed over and shillings given back stay what they are; a part in dollars rounds the rest', () => {
    const all = suggestChange({ changeDue: 29150, till: t, rule });
    expect(all[0].legs).toEqual([{ currency: 'UGX', amount: 29150, value: 29150 }]);
    expect(all[1].legs).toEqual([{ currency: 'USD', amount: 7, rateId: 'sell', value: 26600 }, { currency: 'UGX', amount: 2600, value: 2600 }]);
    expect(suggestChange({ changeDue: 10375, till: t, paidInOther: true })[0].legs[0].amount).toBe(10375); // no rounding here
  });

  it('typed by the cashier: the rest in shillings is rounded the same way', () => {
    const typed = (amounts: Record<string, string>, paidInOther = true) => changeFromAmounts({ changeDue: 10375, till: t, amounts, rule, paidInOther });
    expect(typed({ USD: '1' })).toEqual({
      legs: [{ currency: 'USD', amount: 1, rateId: 'sell', value: 3800 }, { currency: 'UGX', amount: 6600, value: 6600 }], error: null,
    });
    expect(typed({}).legs).toEqual([{ currency: 'UGX', amount: 10400, value: 10400 }]);
    expect(typed({}, false).legs).toEqual([{ currency: 'UGX', amount: 10375, value: 10375 }]);
    expect(typed({ USD: '3' }).error).toEqual({ code: 'over', currency: 'UGX' });
  });

  it('is named to the server whenever the sale was paid in another currency', () => {
    const own = [{ currency: 'UGX', amount: 10400, value: 10400 }];
    expect(changePayload(own, 'UGX', true)).toEqual([{ currency: 'UGX', amount: 10400 }]);
    expect(changePayload(own, 'UGX')).toBeUndefined();
    expect(changePayload([], 'UGX', true)).toBeUndefined(); // nothing given: the server drops it too
  });
});

/**
 * The till as the payment window works it: some money in another currency, then the rest by `rest`; too much of it gives
 * change. Every sale must come to an end, every shilling amount must be payable, and no bill may move by more than half
 * a step.
 */
describe('every sale can be settled', () => {
  const bills = [1050, 2833, 9999, 12833, 18749, 18751, 37549, 48225, 60040, 83333, 99950, 100049, 120875, 151515, 187500, 249999, 374960];
  const kinds: Array<{ code: string; decimals: number; rates: number[]; amounts: number[]; notes: number[] }> = [
    { code: 'USD', decimals: 2, notes: [100, 50, 20, 10, 5, 1], amounts: [1, 2, 5, 7, 10, 20, 35, 50, 100],
      rates: Array.from({ length: 61 }, (_, i) => 3600 + i * 5).concat([3712.5, 3749.99]) },
    { code: 'SSP', decimals: 0, notes: [1000, 500, 100, 50, 25, 20, 10, 5, 1], amounts: [500, 1250, 5000, 16025, 40000, 100000],
      rates: [0.57, 0.585, 0.6, 0.6125, 0.63, 1.2] },
  ];

  for (const mode of ['nearest', 'down', 'up']) {
    it(`rounded to 100, ${mode}`, () => {
      const r: CashRule = { increment: 100, mode };
      const widest = mode === 'nearest' ? 50 : 100;
      const wrong: string[] = [];
      let sales = 0;
      for (const k of kinds) for (const rate of k.rates) {
        const t = till(rate, Number((rate * 1.01).toFixed(4)), k.code, k.decimals, k.notes);
        for (const amount of k.amounts) for (const bill of bills) for (const rest of ['mobile_money', 'cash']) {
          sales += 1;
          const cashTotal = cashSteps(bill, 100, mode);
          const what = `${k.code} ${amount} at ${rate}, bill ${bill}, rest by ${rest}`;
          const value = valueAt(amount, rate, k.decimals, 0);
          const left = leftFor({ method: 'cash', tenderCurrency: k.code }, [], bill, cashTotal, r);
          const tenders: RoundedTender[] = [{ method: 'cash', amount: Math.min(value, left), tenderCurrency: k.code }];
          const more = leftFor(rest, tenders, bill, cashTotal, r);
          if (more > 0) tenders.push({ method: rest, amount: more });
          const due = dueFor(tenders, bill, cashTotal, r);
          const paid = tenders.reduce((s, x) => s + (x.amount ?? 0), 0);
          if (Math.abs(paid - due) > 1e-6) wrong.push(`${what}: paid ${paid} of ${due}`);
          if (Math.abs(due - bill) > widest) wrong.push(`${what}: the bill moved to ${due}`);
          if (rest === 'cash' && more > 0 && more >= 50 && more % 100 !== 0) wrong.push(`${what}: ${more} in cash`);
          if (value <= left) continue;
          for (const way of suggestChange({ changeDue: value - left, till: t, overCurrency: k.code, rule: r, paidInOther: true })) {
            const own = way.legs.find((l) => l.currency === 'UGX')?.amount ?? 0;
            if (own % 100 !== 0) wrong.push(`${what}: ${own} as change`);
            if (Math.abs(changeGiven(way.legs, 0) - (value - left)) > widest) wrong.push(`${what}: change ${changeGiven(way.legs, 0)} for ${value - left}`);
          }
        }
      }
      expect(wrong.slice(0, 10)).toEqual([]);
      expect(sales).toBeGreaterThan(20000);
    });
  }
});

describe('an old rate', () => {
  const now = new Date('2026-12-23T12:00:00Z');
  it('is one in force for longer than the company says; 0 means it never gets old', () => {
    expect(rateIsOld('2026-12-22T11:59:00Z', undefined, now)).toBe(true);
    expect(rateIsOld('2026-12-22T12:01:00Z', undefined, now)).toBe(false);
    expect(rateIsOld('2026-12-23T03:00:00Z', 8, now)).toBe(true);
    expect(rateIsOld('2020-01-01T00:00:00Z', 0, now)).toBe(false);
    expect(rateIsOld(undefined, 24, now)).toBe(false); // an older server does not say
  });
});

describe('how far a new rate is from the old one', () => {
  it('in percent with one decimal, up or down', () => {
    expect(rateChangePct(3750, '37500')).toBe(900);
    expect(rateChangePct('3750', 3850)).toBe(2.7);
    expect(rateChangeText(3750, 3850)).toBe('+2.7%');
    expect(rateChangeText(3750, 3700)).toBe('-1.3%');
  });

  it('says nothing for the same rate, for a first one and while one is being typed', () => {
    expect(rateChangeText(3750, 3750)).toBe('');
    expect(rateChangeText(null, 3750)).toBe('');
    expect(rateChangeText(3750, '')).toBe('');
    expect(rateChangePct(3750, '')).toBeNull();
    expect(rateChangePct(3750, 3749.9999)).toBe(0);
  });
});

describe('a rate the server wants confirmed', () => {
  const changes = [{ side: 'buy' as const, rate: 37500, comparedWith: 'inForce' as const, other: 3750, changePct: 900 }];
  it('is told apart from every other refusal', () => {
    expect(largeRateChanges({ response: { status: 409, data: { code: 'TILL_RATE_LARGE_CHANGE', changes } } })).toEqual(changes);
    expect(largeRateChanges({ response: { status: 409, data: { code: 'TILL_RATE_CHANGED' } } })).toEqual([]);
    expect(largeRateChanges({ response: { status: 400, data: { message: 'Give the reason for the new rate' } } })).toEqual([]);
    expect(largeRateChanges(new Error('Network Error'))).toEqual([]);
  });
});
