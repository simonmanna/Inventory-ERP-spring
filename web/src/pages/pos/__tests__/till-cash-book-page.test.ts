import { createElement, type ReactElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';

const { state } = vi.hoisted(() => ({
  state: {
    user: { id: 'me' },
    organization: { id: 'org', currencyCode: 'SSP', timezone: 'Africa/Juba' },
    hasPermission: () => true,
  },
}));
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: Object.assign((pick: (s: typeof state) => unknown) => pick(state), { getState: () => state, subscribe: () => () => {} }),
}));
// the offline store needs a browser; here a read is just a read
vi.mock('@/features/pos/pos-sync', () => ({ posEngine: () => null }));
vi.mock('react-router', () => ({ Link: ({ to, children }: { to: string; children: unknown }) => createElement('a', { href: to }, children as never) }));
vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));

import type { BookDrawer, BookTransaction } from '@/features/pos/till-cash-book';
import type { ReceiptCashLine } from '../types';
import { CashBook, DrawerCards, openingText, PerCurrency, RegisterDrawers } from '../cash/TillCashBook';
import { ReceiptCash } from '../ReceiptCash';

const drawer = (over: Partial<BookDrawer>): BookDrawer => ({
  currency: 'USD', decimals: 2, own: false, accountName: 'Cash Drawer USD - Till 1', opening: '0', received: '17', changeGiven: '0.8',
  refunded: '0', cashIn: '0', cashOut: '0', in: '17', out: '0.8', expected: '16.2', counted: null, difference: null, ...over,
});
const usd = drawer({});
const ssp = drawer({
  currency: 'SSP', own: true, accountName: 'Cash Drawer - Till 1', opening: '100000', received: '115000', changeGiven: '11600', in: '115000',
  out: '11600', expected: '203400',
});
const sale: BookTransaction = {
  id: 'p4', at: '2026-12-26T14:41:00.000Z', kind: 'sale', invoiceId: 'i4', number: 'INV-4', reason: null,
  amounts: [{ currency: 'USD', in: '2', out: '0', balance: '16.2' }, { currency: 'SSP', in: '0', out: '7000', balance: '203400' }], other: [],
};

/** The text a page shows, one space between its parts. */
function text(element: ReactElement, client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } })): string {
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, element)).replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim();
}

describe('the drawers of a till', () => {
  it('each says what it opened with, what came in, what went out and what it holds, in its own currency', () => {
    const page = text(createElement(DrawerCards, { drawers: [usd, ssp] }));
    expect(page).toContain('USD Cash Drawer USD - Till 1 Opening balance USD 0.00 Money in + USD 17.00 From customers 17.00 Money out − USD 0.80 Change given 0.80 In the drawer now USD 16.20');
    expect(page).toContain('SSP Cash Drawer - Till 1 Opening balance SSP 100,000 Money in + SSP 115,000 From customers 115,000 Money out − SSP 11,600 Change given 11,600 In the drawer now SSP 203,400');
    expect(page).not.toMatch(/Refunds|Cash In|Cash Out|Counted|Difference/);
    expect(openingText([usd, ssp])).toBe('USD 0 · SSP 100,000');
  });

  it('a closed shift has the count and the difference', () => {
    const page = text(createElement(DrawerCards, { drawers: [drawer({ counted: '15', difference: '-1.2' })], closed: true }));
    expect(page).toContain('Expected at the close USD 16.20 Counted USD 15.00 Difference USD -1.20');
  });

  it('a cashier who closes blind is told once per total, never a zero', () => {
    const page = text(createElement(DrawerCards, {
      drawers: [drawer({ opening: '20', received: null, changeGiven: null, refunded: null, cashIn: '5', in: null, out: null, expected: null })],
    }));
    expect(page).toBe('USD Cash Drawer USD - Till 1 Opening balance USD 20 Money in Hidden until the count Cash In 5 Money out Hidden until the count In the drawer now Hidden until the count');
  });
});

describe('the transactions of a till', () => {
  const book = (transactions: BookTransaction[], drawers = [usd, ssp]) => {
    const page = renderToStaticMarkup(createElement(CashBook, { drawers, transactions, openedAt: '2026-12-26T14:28:47.000Z' }));
    // the table of a wide screen; a phone has the same rows as a list
    return { page, rows: [...page.matchAll(/<tr[^>]*>(.*?)<\/tr>/gs)].map((m) => m[1].replace(/<\/td>|<\/th>/g, '|').replace(/<[^>]+>/g, '').replace(/&#x27;/g, "'")) };
  };

  it('a sale paid in dollars with change in pounds stands on one line: 2 in here, 7,000 out there', () => {
    const { page, rows } = book([sale]);
    expect(rows[0]).toBe('Time|Transaction|USD|SSP|');
    expect(rows[1]).toBe('Money in|Money out|Balance|Money in|Money out|Balance|');
    expect(rows[2]).toMatch(/\| Opening balance\|\|\|0\.00\|\|\|100,000\|$/);
    expect(rows[3]).toMatch(/\|SaleINV-4\|2\.00\|\|16\.20\|\|7,000\|203,400\|$/);
    expect(rows[4]).toBe('|Total|17.00|0.80|16.20|115,000|11,600|203,400|');
    expect(page).toContain('href="/pos/receipts/i4"');
  });

  it('money that is in no drawer is named on its line and added up below', () => {
    const { page, rows } = book([{ ...sale, amounts: [], other: [{ label: 'MTN', currency: 'SSP', amount: '20000', out: false }] }]);
    expect(rows[3]).toMatch(/\|SaleINV-4MTN SSP 20,000 \(not in the drawer\)\|\|\|\|\|\|\|$/);
    expect(page).toContain('Paid in another way, not in the drawer:');
  });

  it('hidden amounts are a dash, a movement by hand says why, and a new shift says it has none', () => {
    const { rows } = book([
      { ...sale, amounts: [{ currency: 'USD', in: null, out: null, balance: null }] },
      { ...sale, id: 'm1', kind: 'pay_in', invoiceId: null, number: null, reason: 'Change money', amounts: [{ currency: 'USD', in: '20', out: '0', balance: null }] },
    ]);
    expect(rows[3]).toMatch(/\|SaleINV-4\|—\|—\|—\|\|\|\|$/);
    expect(rows[4]).toMatch(/\|Cash InChange money\|20\.00\|\|—\|\|\|\|$/);
    expect(book([]).page).toContain('No transactions yet');
  });
});

describe('a figure of a shift in each currency', () => {
  it('has a line per currency, and a dash for what is not known', () => {
    expect(text(createElement(PerCurrency, { figures: [{ currency: 'USD', decimals: 2, value: '-1' }, { currency: 'SSP', decimals: 2, value: null }], signed: true })))
      .toBe('USD -1 —');
  });
});

describe('the drawers of a closed register', () => {
  const page = (answer: object, always: boolean) => {
    const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
    client.setQueryData(['cash-register-drawer-balance', 'r1'], answer);
    return text(createElement(RegisterDrawers, { registerId: 'r1', registerName: 'Till 1', always }), client);
  };

  it('are all of them for a till with several, and one for a shop that keeps no bank', () => {
    const drawers = [
      { currency: 'USD', decimals: 2, own: false, accountName: 'Cash Drawer USD - Till 1', ledger: '16.2' },
      { currency: 'SSP', decimals: 2, own: true, accountName: 'Cash Drawer - Till 1', ledger: '203400' },
    ];
    expect(page({ ledger: 203400, drawers }, false))
      .toBe('USD Cash Drawer USD - Till 1 In the drawer now USD 16.20 SSP Cash Drawer - Till 1 In the drawer now SSP 203,400');
    expect(page({ ledger: 500 }, true)).toBe('SSP Till 1 In the drawer now SSP 500');
    expect(page({ ledger: 500 }, false)).toBe('');
  });
});

describe('the money of a receipt', () => {
  const line = (over: Partial<ReceiptCashLine>): ReceiptCashLine => ({
    at: '2026-12-26T14:41:00.000Z', kind: 'received', currency: 'USD', amount: '2', rate: '7600', value: '15200', drawer: true, ...over,
  });

  it('2 dollars in at the rate of the sale, 7,000 pounds back', () => {
    const page = text(createElement(ReceiptCash, {
      currency: 'SSP',
      lines: [line({}), line({ kind: 'change', currency: 'SSP', amount: '7000', rate: undefined, value: undefined })],
      totals: [{ currency: 'USD', decimals: 2, in: '2', out: '0', net: '2' }, { currency: 'SSP', decimals: 2, in: '0', out: '7000', net: '-7000' }],
    }));
    expect(page).toContain('Received + USD 2 1 USD = SSP 7,600 · SSP 15,200 Change given − SSP 7,000');
    expect(page).toContain('USD 2 0 + USD 2 SSP 0 7,000 − SSP 7,000');
  });

  it('names what was paid without the drawer, says when for a later refund, and is absent for other sales', () => {
    const page = text(createElement(ReceiptCash, {
      currency: 'SSP', totals: [],
      lines: [line({ currency: 'SSP', amount: '100000', rate: undefined, value: undefined, drawer: false, label: 'MTN' }),
        line({ at: '2026-12-28T08:00:00.000Z', kind: 'refund', currency: 'SSP', amount: '100000', rate: undefined, value: undefined, drawer: false, label: 'MTN' })],
    }));
    expect(page).toMatch(/Received · MTN .*2026.* \+ SSP 100,000 Refund · MTN .*2026.* − SSP 100,000$/);
    expect(renderToStaticMarkup(createElement(ReceiptCash, { currency: 'SSP', lines: [], totals: [] }))).toBe('');
  });
});
