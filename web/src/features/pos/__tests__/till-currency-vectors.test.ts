import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { cashRound, dueFor, leftFor, type CashRule, type RoundedTender } from '../retail-money';
import { amountCovering, amountWithin, largestPayable, suggestChange, valueAt, type TillCurrencies } from '../till-currency';

/**
 * The test cases server, web till and Android till share (ADR-S106): tools/till-currency-vectors/generate.py works the
 * results out on its own. The others are TillCurrencyVectorParityTest (server) and TillCurrencyEngineTest (Android).
 */
interface Rule { increment: string; mode: string; appliesTo: string }
interface Currency {
  code: string; decimals: number; buy: string; sell: string; allowChange: boolean; hasDrawer: boolean; holds: string | null; faces: string[];
}
interface Vectors {
  values: Array<{ amount: string; decimals: number; rate: string; baseDecimals: number; value: string }>;
  bounds: Array<{ value: string; rate: string; decimals: number; baseDecimals: number; covering: string; within: string }>;
  payables: Array<{ limit: string; faces: string[]; decimals: number; amount: string }>;
  payments: Array<{
    total: string; baseDecimals: number; rule: Rule | null; tenders: Array<{ method: string; amount: string; foreign: boolean }>;
    due: string; leftInCash: string; leftOtherwise: string;
  }>;
  changes: Array<{
    base: { code: string; decimals: number }; changeDue: string; overCurrency: string | null; paidInOther: boolean; rule: Rule | null;
    cashIn: Record<string, string>; currencies: Currency[];
    suggestions: Array<{ key: string; legs: Array<{ currency: string; amount: string; value: string }> }>;
  }>;
}

const vectors = JSON.parse(readFileSync(
  path.resolve(__dirname, '../../../../../android/app/src/test/resources/till-currency-vectors.json'), 'utf8')) as Vectors;

const ruleOf = (r: Rule | null): CashRule | undefined =>
  r ? { increment: Number(r.increment), mode: r.mode, ...(r.appliesTo === 'all' ? { everyTotal: true } : {}) } : undefined;

/** Every case is run; what differs is listed together. */
function same<T>(cases: T[], check: (c: T) => [unknown, unknown]) {
  expect(cases.length).toBeGreaterThan(0);
  const wrong = cases.flatMap((c) => {
    const [is, should] = check(c);
    return JSON.stringify(is) === JSON.stringify(should) ? [] : [{ case: c, is, should }];
  });
  expect(wrong).toEqual([]);
}

describe('the web till reckons like the server and the Android till', () => {
  it('what an amount of another currency is worth', () => {
    same(vectors.values, (c) => [valueAt(c.amount, c.rate, c.decimals, c.baseDecimals), Number(c.value)]);
  });

  it('the smallest amount that covers a bill, and the largest within it', () => {
    same(vectors.bounds, (c) => [
      [amountCovering(Number(c.value), c.rate, c.decimals, c.baseDecimals), amountWithin(Number(c.value), c.rate, c.decimals, c.baseDecimals)],
      [Number(c.covering), Number(c.within)]]);
  });

  it('the largest amount the notes make', () => {
    same(vectors.payables, (c) => [largestPayable(Number(c.limit), c.faces.map(Number), c.decimals), Number(c.amount)]);
  });

  it('what a bill is due at and what is left of it, with cash rounded', () => {
    same(vectors.payments, (c) => {
      const rule = ruleOf(c.rule);
      const whole = Number(Number(c.total).toFixed(c.baseDecimals));
      const cashTotal = rule ? cashRound(whole, rule.increment, rule.mode) : whole;
      const total = rule?.everyTotal ? cashTotal : whole; // as the server's quote gives them
      const tenders: RoundedTender[] = c.tenders.map((t) => ({
        method: t.method, amount: Number(t.amount), ...(t.foreign ? { tenderCurrency: 'USD' } : {}) }));
      return [
        [dueFor(tenders, total, cashTotal, rule), leftFor('cash', tenders, total, cashTotal, rule),
          leftFor('mobile_money', tenders, total, cashTotal, rule)],
        [Number(c.due), Number(c.leftInCash), Number(c.leftOtherwise)]];
    });
  });

  it('the ways to give the change', () => {
    same(vectors.changes, (c) => {
      const till: TillCurrencies = {
        enabled: true, blind: false, baseCurrency: { currencyCode: c.base.code, decimals: c.base.decimals, denominations: [] },
        currencies: c.currencies.map((x) => ({
          currencyCode: x.code, decimals: x.decimals, denominations: x.faces, allowChange: x.allowChange, hasDrawer: x.hasDrawer,
          drawerHolds: x.holds ?? undefined, buy: { rateId: 'b', rate: x.buy }, sell: { rateId: 's', rate: x.sell },
        })),
      };
      const ways = suggestChange({
        changeDue: Number(c.changeDue), till, overCurrency: c.overCurrency, rule: ruleOf(c.rule), paidInOther: c.paidInOther,
        cashIn: Object.fromEntries(Object.entries(c.cashIn).map(([k, v]) => [k, Number(v)])),
      });
      return [
        ways.map((w) => ({ key: w.key, legs: w.legs.map((l) => ({ currency: l.currency, amount: l.amount, value: l.value })) })),
        c.suggestions.map((s) => ({ key: s.key, legs: s.legs.map((l) => ({ ...l, amount: Number(l.amount), value: Number(l.value) })) }))];
    });
  });
});
