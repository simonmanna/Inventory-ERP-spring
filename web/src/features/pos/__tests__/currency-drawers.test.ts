import { describe, expect, it } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import {
  cashDifferences, closingCounts, counterpartsOf, differenceKind, countedOf, drawerDifference, drawersOffline, drawersOfRegister, drawersOfShift,
  openingFloats,
  piecesTotal, type CurrencyDrawer, type DrawerCountState,
} from '../currency-drawers';
import { changeShortIn, changeText, type TillCurrencies } from '../till-currency';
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

describe('the drawers that are off at a close', () => {
  it('names each one a shortage or an overage and leaves out the exact and the unknown', () => {
    expect(cashDifferences([
      { currency: 'SSP', difference: -5000 }, { currency: 'USD', difference: 0.5 },
      { currency: 'UGX', difference: 0 }, { currency: 'KES', difference: null },
    ])).toEqual([{ currency: 'SSP', amount: 5000, kind: 'shortage' }, { currency: 'USD', amount: 0.5, kind: 'overage' }]);
    expect(differenceKind('-0.000000')).toBeNull();
    expect(differenceKind(undefined)).toBeNull();
  });
});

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

describe('change a drawer cannot give', () => {
  const shift = (base: string | null, usd: string | null, blind = false): TillCurrencies => ({
    ...till, blind,
    baseCurrency: { ...till.baseCurrency, drawerHolds: base },
    currencies: till.currencies.map((c) => (c.currencyCode === 'USD' ? { ...c, drawerHolds: usd } : c)),
  } as TillCurrencies);
  const legs = [{ currency: 'USD', amount: 76, value: 349600 }, { currency: 'SSP', amount: 400, value: 400 }];

  it('names the drawer that is short', () => {
    expect(changeShortIn(legs, shift('0', '0'), { USD: 100 })).toBe('SSP');
    expect(changeShortIn(legs, shift('400', '0'), {})).toBe('USD');
  });

  it('counts the cash this sale puts in, the company\'s own too', () => {
    expect(changeShortIn(legs, shift('0', '0'), { USD: 100, SSP: 400 })).toBeNull();
    expect(changeShortIn(legs, shift('500000', '0'), { USD: 100 })).toBeNull();
  });

  it('says nothing when the drawers are hidden or unknown', () => {
    expect(changeShortIn(legs, shift('0', '0', true), {})).toBeNull();
    expect(changeShortIn(legs, till, {})).toBeNull();
    expect(changeShortIn(legs, null, {})).toBeNull();
  });
});

describe('the counterpart of a cash movement', () => {
  const accounts = [
    { id: 'usd-safe', currencyId: 'USD', cash: true },
    { id: 'ssp-safe', currencyId: 'SSP', cash: true },
    { id: 'petty', currencyId: null, cash: true },
    { id: 'bank', currencyId: 'UGX', cash: true },
    { id: 'expense', currencyId: null, cash: false },
  ];
  const ids = (ccy: string) => counterpartsOf(accounts, ccy, 'UGX').map((a) => a.id);

  it('the company\'s own drawer moves against every account that is not held in another currency', () => {
    expect(ids('')).toEqual(['petty', 'bank', 'expense']);
    expect(counterpartsOf([{ id: 'x', currencyId: null }], '', 'UGX')).toHaveLength(1);
  });

  it('a drawer of another currency moves against money in that currency, or against an account that holds none', () => {
    expect(ids('USD')).toEqual(['usd-safe', 'expense']);
    expect(ids('SSP')).toEqual(['ssp-safe', 'expense']);
  });

  it('an account whose kind is unknown is not offered for another currency', () => {
    expect(counterpartsOf([{ id: 'x', currencyId: null }], 'USD', 'UGX')).toEqual([]);
  });
});

describe('the closing statement', () => {
  it('takes the drawers from the frozen report and the count from the close', () => {
    const rows = statementCurrencies(
      [{ currency: 'USD', openingFloat: '0', cashCollected: '110', changeGiven: '76', cashRefunds: '22', expectedCash: '47' }],
      [{ currency: 'USD', expected: '47', counted: '46', difference: '-1' }],
    );
    expect(rows).toEqual([{
      currency: 'USD', openingFloat: '0', cashCollected: '110', changeGiven: '76', cashRefunds: '22', cashIn: 0, cashOut: 0,
      expected: '47', counted: '46', difference: '-1',
    }]);
  });

  it('adds up: what was put in and taken out by hand is on the paper too', () => {
    const [usd] = statementCurrencies([{
      currency: 'USD', openingFloat: '10', cashCollected: '673', changeGiven: '133', cashRefunds: '45',
      payInsTotal: '5', payOutsTotal: '200', adjustments: '-2', closingExpected: '308', closingCounted: '308', closingDifference: '0',
    }], null);
    expect(usd).toMatchObject({ cashIn: 5, cashOut: 202 });
    const text = buildClosingStatementText({ openingFloat: 0, counted: 0, expected: 0, difference: 0, currencies: [usd] });
    expect(text).toMatch(/Cash in\s+USD 5/);
    expect(text).toMatch(/Cash out\s+-USD 202/);
    const n = (x: unknown) => Number(x);
    expect(n(usd.openingFloat) + n(usd.cashCollected) - n(usd.changeGiven) - n(usd.cashRefunds) + n(usd.cashIn) - n(usd.cashOut))
      .toBe(n(usd.expected));
  });

  it('names what was sold on credit and what came in for older sales: with them the modes add up to the sales', () => {
    const text = buildClosingStatementText({
      openingFloat: 0, counted: 0, expected: 0, difference: 0,
      totals: { salesTotal: '468000', saleCount: 5, refundedTotal: '85000', netSalesAfterRefunds: '383000', unpaidTotal: '45000', olderDebtsPaid: '30000' },
      byMethod: [{ method: 'cash', count: 5, total: '264000' }, { method: 'mobile_money', count: 1, total: '50000' }, { method: 'card', count: 1, total: '54000' }],
    });
    expect(text).toMatch(/On credit, not paid yet\s+45,000/);
    expect(text).toMatch(/Paid on older sales\s+- 30,000/);
    expect(264000 + 50000 + 54000 + 45000 - 30000).toBe(383000);
    expect(buildClosingStatementText({ openingFloat: 0, totals: { salesTotal: '5000' } })).not.toMatch(/credit|older/);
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
    expect(text).toMatch(/Shortage\s+USD 1\n/);
    const plain = buildClosingStatementText({ openingFloat: 0, counted: 1, expected: 1, difference: 0 });
    expect(plain).not.toContain('DRAWER');
  });

  it('says shortage or overage with a plain amount, and why', () => {
    useAuthStore.setState({ organization: { id: 'o', name: 'Corner Shop', currencyCode: 'SSP' } as any });
    const short = buildClosingStatementText({
      openingFloat: 0, counted: 95000, expected: 100000, difference: '-5000',
      varianceReason: 'Gave wrong change to a customer late in the evening, noticed at the count',
    });
    expect(short).toMatch(/Shortage\s+SSP 5,000\n/);
    expect(short).not.toMatch(/Difference|Overage/);
    expect(short.replace(/\s+/g, ' ')).toContain('Reason: Gave wrong change to a customer late in the evening, noticed at the count');
    expect(Math.max(...short.split('\n').map((l) => l.length))).toBeLessThanOrEqual(44);

    const over = buildClosingStatementText({ openingFloat: 0, counted: 105000, expected: 100000, difference: '5000' });
    expect(over).toMatch(/Overage\s+SSP 5,000\n/);
    expect(over).not.toMatch(/Difference|Shortage|Reason/);

    const exact = buildClosingStatementText({ openingFloat: 0, counted: 100000, expected: 100000, difference: '0.000000' });
    expect(exact).toMatch(/Difference\s+SSP 0\n/);
    expect(exact).not.toMatch(/Shortage|Overage|Reason/);
  });

  it('shows how the drawer of the company adds up when other money was taken', () => {
    useAuthStore.setState({ organization: { id: 'o', name: 'Corner Shop', currencyCode: 'UGX' } as any });
    // 20 USD (78,000) on a bill of 45,000, change in UGX, and a bill of 45,000 in UGX: 90,000 of cash sales, 12,000 more in it
    const shift = {
      openingFloat: 592276, counted: 604276, expected: 604276, difference: 0,
      totals: { salesTotal: 90000, saleCount: 2, cashCollected: '45000', cashRefunds: '0', payInsTotal: '0', payOutsTotal: '0', changeForOtherCurrencies: '33000' },
      byMethod: [{ method: 'cash', count: 2, total: '90000' }],
      currencies: [{ currency: 'USD', openingFloat: 294, cashCollected: 20, expected: 314, counted: 314, difference: 0 }],
    };
    const text = buildClosingStatementText(shift);
    const own = text.slice(text.indexOf('UGX DRAWER'), text.indexOf('USD DRAWER'));
    expect(own).toMatch(/Opening Float\s+UGX 592,276\nCash received\s+UGX 45,000\nChange given\s+-UGX 33,000\nCash Expected\s+UGX 604,276\nCash Counted\s+UGX 604,276\nDifference\s+UGX 0/);
    expect(text.match(/Cash Expected/g)).toHaveLength(2);
    // money put in and taken out, a supplier paid from the drawer and a correction are part of the sum
    const more = buildClosingStatementText({ ...shift, expected: 600776, totals: { ...shift.totals, cashRefunds: '1000', payInsTotal: '500', payOutsTotal: '2000', supplierPayouts: '1500', adjustments: '500' } });
    expect(more).toMatch(/Refunds\s+-UGX 1,000\nCash in\s+UGX 1,000\nCash out\s+-UGX 3,500\nCash Expected\s+UGX 600,776/);
    // the figures of a shift that is still blind are not made up
    expect(buildClosingStatementText({ ...shift, totals: { ...shift.totals, cashCollected: null } })).not.toContain('UGX DRAWER');
    useAuthStore.setState({ organization: null });
  });

  it('leads from the float to the cash expected: cash after refunds, cash in and cash out', () => {
    const text = buildClosingStatementText({
      openingFloat: 300000, counted: 603132, expected: 603132, difference: 0,
      totals: { salesTotal: 823820, saleCount: 5, refundedTotal: 131870, netSalesAfterRefunds: 691950, payInsTotal: 100000, payOutsTotal: 232000 },
      byMethod: [{ method: 'cash', count: 7, total: '435132' }, { method: 'mobile_money', count: 2, total: '161818' }],
    });
    expect(text).toMatch(/\(refunds taken off\)\n\s*Cash\s+435,132/);
    expect(text).toMatch(/Cash in\s+100,000/);
    expect(text).toMatch(/Cash out\s+232,000/);
  });
});
