import { describe, expect, it } from 'vitest';
import { closingAmount, creditCashRule, creditPayment } from '../credit-payment';
import { cashSteps, type CashRule } from '../retail-money';
import type { TillCurrency } from '../till-currency';

/** Old credit bills, in shillings and in dollars (ADR-S106 section 18). The server's side: PosCreditBillCurrencyIT. */
const rule: CashRule = { increment: 100, mode: 'nearest' };
const dollars = (rate: number | string): TillCurrency => ({
  currencyCode: 'USD', decimals: 2, denominations: [100, 50, 20, 10, 5, 1], buy: { rateId: 'buy', rate },
});
const own = (open: number, entered: number, method = 'cash', r: CashRule | undefined = rule) =>
  creditPayment({ open, method, entered, rule: r, baseDecimals: 0 });
const usd = (open: number, entered: number, rate: number | string = 3750, r: CashRule | undefined = rule, method = 'cash') =>
  creditPayment({ open, method, entered, currency: dollars(rate), rule: r, baseDecimals: 0 });

describe('a bill of 39,285 paid in shillings', () => {
  it('is closed with 39,300 where cash is rounded to 100, and with the exact amount', () => {
    expect(closingAmount({ open: 39285, method: 'cash', rule, baseDecimals: 0 })).toBe(39300);
    expect(own(39285, 39300)).toEqual({ pays: 39300, value: 39300, closes: true, left: 0, change: 0, rounding: 15, tooMuch: false });
    expect(own(39285, 39285)).toMatchObject({ closes: true, left: 0, rounding: 0, tooMuch: false });
    expect(own(39235, 39200)).toMatchObject({ pays: 39200, closes: true, left: 0, rounding: -35 });
  });

  it('less is a part of it, anything else above is too much', () => {
    expect(own(39285, 20000)).toMatchObject({ pays: 20000, closes: false, left: 19285, tooMuch: false });
    expect(own(39285, 39200)).toMatchObject({ closes: false, left: 85 });
    expect(own(39285, 39290)).toMatchObject({ closes: false, left: 0, tooMuch: true });
    expect(own(39285, 392850)).toMatchObject({ closes: false, tooMuch: true });
  });

  it('is paid to the shilling by mobile money, and by a company that does not round', () => {
    expect(closingAmount({ open: 39285, method: 'mobile_money', rule, baseDecimals: 0 })).toBe(39285);
    expect(own(39285, 39300, 'mobile_money')).toMatchObject({ closes: false, tooMuch: true });
    expect(closingAmount({ open: 39285, method: 'cash', baseDecimals: 0 })).toBe(39285);
    expect(creditPayment({ open: 39285, method: 'cash', entered: 39300, baseDecimals: 0 })).toMatchObject({ closes: false, tooMuch: true });
  });
});

describe('a bill of 120,875 paid with dollars', () => {
  it('some of it: the dollars pay what they are worth', () => {
    expect(usd(120875, 20)).toEqual({ pays: 75000, value: 75000, closes: false, left: 45875, change: 0, rounding: 0, tooMuch: false });
  });

  it('all of it: what they are worth more is given back', () => {
    expect(closingAmount({ open: 120875, method: 'cash', currency: dollars(3750), rule, baseDecimals: 0 })).toBe(33); // 32.24, in notes
    expect(usd(120875, 35)).toMatchObject({ pays: 120875, value: 131250, closes: true, left: 0, change: 10375, rounding: 0 });
  });

  it('a rest that no coin can pay is dropped, but not where cash is not rounded', () => {
    expect(usd(120040, 32)).toMatchObject({ pays: 120000, closes: true, left: 0, change: 0, rounding: -40 });
    expect(usd(120060, 32)).toMatchObject({ pays: 120000, closes: false, left: 60 });
    expect(creditPayment({ open: 120040, method: 'cash', entered: 32, currency: dollars(3750), baseDecimals: 0 })).toMatchObject({ closes: false, left: 40 });
  });

  it('a transfer to a dollar account may not be worth more than the bill', () => {
    const most = closingAmount({ open: 120875, method: 'bank', currency: dollars(3750), rule, baseDecimals: 0 });
    expect(most).toBe(32.23);
    expect(usd(120875, most, 3750, rule, 'bank')).toMatchObject({ pays: 120863, closes: true, rounding: -12, change: 0, tooMuch: false });
    expect(usd(120875, 33, 3750, rule, 'bank')).toMatchObject({ change: 0, tooMuch: true });
  });
});

describe('the rule for old bills', () => {
  it('rounds the cash also where every total is rounded when it is sold', () => {
    expect(creditCashRule({ increment: 100, mode: 'nearest', appliesTo: 'all' })).toEqual(rule);
    expect(creditCashRule({ increment: 100, mode: 'up', appliesTo: 'cash' })).toEqual({ increment: 100, mode: 'up' });
    expect(creditCashRule({ increment: 0 })).toBeUndefined();
    expect(creditCashRule(undefined)).toBeUndefined();
  });
});

describe('every old bill can be closed', () => {
  const bills = [40, 1050, 2833, 9999, 12833, 18749, 39235, 39285, 48225, 60040, 99950, 100049, 120875, 151515, 249999];
  for (const mode of ['nearest', 'down', 'up']) {
    it(`rounded to 100, ${mode}`, () => {
      const r: CashRule = { increment: 100, mode };
      const widest = mode === 'nearest' ? 50 : 100;
      for (const open of bills) {
        const cash = closingAmount({ open, method: 'cash', rule: r, baseDecimals: 0 });
        expect(cash === open || cash % 100 === 0, `${open} in cash`).toBe(true); // 40 is never rounded to nothing
        expect(own(open, cash, 'cash', r)).toMatchObject({ closes: true, left: 0, tooMuch: false });
        expect(Math.abs(cash - open)).toBeLessThanOrEqual(widest);
        for (const rate of [3600, 3725, 3750, 3767.5, 3812.25]) {
          for (const given of [1, 5, 20, 32, 35, 50, 100]) {
            const p = usd(open, given, rate, r);
            // money comes to something: it pays the bill (and gives back), or a part of it
            expect(p.pays + p.left - p.rounding, `${given} USD at ${rate} for ${open}`).toBeCloseTo(open, 6);
            expect(p.value - p.pays).toBeCloseTo(p.change, 6);
            if (!p.closes) expect(cashSteps(p.left, 100, mode)).toBeGreaterThan(0);
          }
          const all = closingAmount({ open, method: 'cash', currency: dollars(rate), rule: r, baseDecimals: 0 });
          expect(usd(open, all, rate, r)).toMatchObject({ closes: true, left: 0, tooMuch: false });
        }
      }
    });
  }
});
