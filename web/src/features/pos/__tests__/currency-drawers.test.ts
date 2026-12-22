import { describe, expect, it } from 'vitest';
import {
  closingCounts, countedOf, drawerDifference, drawersOffline, drawersOfRegister, drawersOfShift, openingFloats,
  piecesTotal, type CurrencyDrawer, type DrawerCountState,
} from '../currency-drawers';
import { changeText, type TillCurrencies } from '../till-currency';
import { buildClosingStatementText, statementCurrencies } from '@/pages/pos/closing-statement';

const till: TillCurrencies = {
  enabled: true,
  baseCurrency: { currencyCode: 'SSP', name: 'South Sudanese Pound', symbol: 'SSP', decimals: 2, denominations: [1000, 500, 100] },
  currencies: [
    { currencyCode: 'USD', name: 'US Dollar', symbol: '$', decimals: 2, denominations: [100, 50, 20, 10, 5, 1],
      rateMode: 'buy_sell', allowChange: true, hasDrawer: true,
      buy: { rateId: 'b', rate: 4500, inForceSince: '2026-12-22T06:00:00Z' },
      sell: { rateId: 's', rate: 4600, inForceSince: '2026-12-22T06:00:00Z' } },
    { currencyCode: 'UGX', name: 'Uganda Shilling', symbol: 'USh', decimals: 0, denominations: [50000, 20000, 10000],
      rateMode: 'single', allowChange: false, hasDrawer: false,
      buy: { rateId: 'u', rate: 1.2, inForceSince: '2026-12-22T06:00:00Z' },
      sell: { rateId: 'u', rate: 1.2, inForceSince: '2026-12-22T06:00:00Z' } },
  ],
} as TillCurrencies;

const state = (totals: Record<string, string>, pieces: DrawerCountState['pieces'] = {}): DrawerCountState => ({ totals, pieces });

describe('the drawers a shift counts', () => {
  it('reads them from the shift reconciliation with the notes of each currency', () => {
    const drawers = drawersOfShift([
      { currency: 'USD', decimals: 2, expectedCash: '47' },
      { currency: 'UGX', decimals: 0, expectedCash: '20000' },
    ], till);
    expect(drawers).toEqual([
      { currency: 'USD', decimals: 2, expected: 47, faces: [100, 50, 20, 10, 5, 1] },
      { currency: 'UGX', decimals: 0, expected: 20000, faces: [50000, 20000, 10000] },
    ]);
  });

  it('keeps a hidden amount hidden: null is never read as zero', () => {
    const [usd] = drawersOfShift([{ currency: 'USD', decimals: 2, expectedCash: null }], till);
    expect(usd.expected).toBeNull();
    expect(drawerDifference(usd, state({ USD: '46' }))).toBeNull();
  });

  it('has no drawer for a shift without another currency', () => {
    expect(drawersOfShift(undefined, till)).toEqual([]);
    expect(drawersOfShift([], null)).toEqual([]);
  });

  it('reads a register\'s drawers before a shift opens', () => {
    expect(drawersOfRegister([{ currencyCode: 'USD', decimals: 2, ledger: '30' }], till)).toEqual([
      { currency: 'USD', decimals: 2, expected: 30, faces: [100, 50, 20, 10, 5, 1] },
    ]);
  });

  it('offers only the currencies with a drawer to a till that is offline', () => {
    expect(drawersOffline(till).map((d) => d.currency)).toEqual(['USD']);
    expect(drawersOffline(till)[0].expected).toBeNull();
    expect(drawersOffline({ ...till, enabled: false })).toEqual([]);
    expect(drawersOffline(undefined)).toEqual([]);
  });
});

describe('a count', () => {
  const usd: CurrencyDrawer = { currency: 'USD', decimals: 2, expected: 47, faces: [100, 50, 20, 10, 5, 1] };
  const empty: CurrencyDrawer = { currency: 'UGX', decimals: 0, expected: 0, faces: [] };

  it('is the total typed, or the notes when counted note by note', () => {
    expect(countedOf(usd, state({ USD: '46' }))).toBe(46);
    expect(countedOf(usd, state({ USD: '46' }, { USD: { 20: '2', 5: '1', 1: '1' } }))).toBe(46);
    expect(piecesTotal({ 0.5: '3' }, 2)).toBe(1.5);
    expect(countedOf(usd, state({}))).toBeNull();
    expect(countedOf(usd, state({ USD: '-1' }))).toBeNull();
  });

  it('gives the difference in the currency', () => {
    expect(drawerDifference(usd, state({ USD: '46' }))).toBe(-1);
    expect(drawerDifference(usd, state({ USD: '47' }))).toBe(0);
    expect(drawerDifference(usd, state({ USD: '47.5' }))).toBe(0.5);
  });

  it('must name every drawer that should hold money at the close', () => {
    expect(closingCounts([usd, empty], state({}))).toEqual({ counts: [], missing: ['USD'], invalid: [] });
    expect(closingCounts([usd, empty], state({ USD: '46' }))).toEqual({
      counts: [{ currency: 'USD', counted: 46 }], missing: [], invalid: [],
    });
  });

  it('must be given when the amount is hidden, also for an empty drawer', () => {
    const hidden: CurrencyDrawer = { ...empty, expected: null };
    expect(closingCounts([hidden], state({})).missing).toEqual(['UGX']);
    expect(closingCounts([hidden], state({ UGX: '0' })).counts).toEqual([{ currency: 'UGX', counted: 0 }]);
  });

  it('carries the notes of a note-by-note count and leaves out the empty rows', () => {
    const res = closingCounts([usd], state({}, { USD: { 20: '2', 5: '1', 1: '1', 100: '' } }));
    expect(res.counts).toEqual([{ currency: 'USD', counted: 46, denomination: { 1: 1, 5: 1, 20: 2 } }]);
  });

  it('refuses more decimals than the currency has', () => {
    expect(closingCounts([empty], state({ UGX: '100.5' })).invalid).toEqual(['UGX']);
    expect(closingCounts([usd], state({ USD: '46.123' })).invalid).toEqual(['USD']);
  });
});

describe('opening floats', () => {
  const usd: CurrencyDrawer = { currency: 'USD', decimals: 2, expected: 30, faces: [100, 50, 20, 10, 5, 1] };

  it('sends nothing for a drawer the cashier did not count', () => {
    expect(openingFloats([usd], state({}))).toEqual({ floats: [], differs: [], invalid: [] });
  });

  it('sends the count and says when it is not what the drawer holds', () => {
    expect(openingFloats([usd], state({ USD: '30' }))).toEqual({ floats: [{ currency: 'USD', amount: 30 }], differs: [], invalid: [] });
    expect(openingFloats([usd], state({ USD: '25' })).differs).toEqual([{ currency: 'USD', difference: -5 }]);
    expect(openingFloats([usd], state({ USD: '40' })).differs).toEqual([{ currency: 'USD', difference: 10 }]);
  });

  it('names a count it cannot read', () => {
    expect(openingFloats([usd], state({ USD: 'abc' })).invalid).toEqual(['USD']);
  });
});

describe('change in the cashier\'s words', () => {
  const fmt = (n: number) => `SSP ${n.toLocaleString('en-US')}`;

  it('is one amount when all of it is in the company\'s currency', () => {
    expect(changeText({ change: 9000 }, fmt)).toBe('SSP 9,000');
    expect(changeText({ change: '0', changeLines: [] }, fmt)).toBe('SSP 0');
    expect(changeText(undefined, fmt)).toBe('SSP 0');
  });

  it('names each currency when part of it is in another one', () => {
    const text = changeText({ change: 350000, changeLines: [{ currency: 'USD', amount: 76 }, { currency: 'SSP', amount: 400 }] }, fmt);
    expect(text).toBe('USD 76 + SSP 400');
  });
});

describe('the closing statement', () => {
  it('takes the drawers from the frozen report and the count from the close', () => {
    const rows = statementCurrencies(
      [{ currency: 'USD', openingFloat: '0', cashCollected: '110', changeGiven: '76', cashRefunds: '22', expectedCash: '47' }],
      [{ currency: 'USD', expected: '47', counted: '46', difference: '-1' }],
    );
    expect(rows).toEqual([{
      currency: 'USD', openingFloat: '0', cashCollected: '110', changeGiven: '76', cashRefunds: '22',
      expected: '47', counted: '46', difference: '-1',
    }]);
  });

  it('falls back to what the close answered', () => {
    expect(statementCurrencies(undefined, [{ currency: 'USD', expected: '47', counted: '46', difference: '-1' }])).toEqual([
      { currency: 'USD', expected: '47', counted: '46', difference: '-1' },
    ]);
    expect(statementCurrencies(undefined, undefined)).toEqual([]);
  });

  it('prints a block per currency, in that currency', () => {
    const text = buildClosingStatementText({
      openingFloat: 0, counted: 129600, expected: 129600, difference: 0,
      currencies: [{ currency: 'USD', openingFloat: 0, cashCollected: 110, changeGiven: 76, cashRefunds: 22, expected: 47, counted: 46, difference: -1 }],
    });
    expect(text).toContain('USD DRAWER');
    expect(text).toMatch(/Change given\s+-USD 76/);
    expect(text).toMatch(/Difference\s+USD -1/);
    const plain = buildClosingStatementText({ openingFloat: 0, counted: 1, expected: 1, difference: 0 });
    expect(plain).not.toContain('DRAWER');
  });
});
