import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const { held, state } = vi.hoisted(() => {
  const rights = new Set<string>();
  return {
    held: rights,
    state: {
      user: { id: 'me' },
      organization: { id: 'org', currencyCode: 'UGX', timezone: 'Africa/Kampala' },
      hasPermission: (p: string) => rights.has(p),
    },
  };
});
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: Object.assign((pick: (s: typeof state) => unknown) => pick(state), { getState: () => state, subscribe: () => () => {} }),
}));
// the offline store needs a browser; here a read is just a read
vi.mock('@/features/pos/pos-sync', () => ({ posEngine: () => null }));
vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));

import type { TillCurrencySetup, TillCurrencySetupRow } from '@/features/pos/till-currency-api';
import { TillRatesCard } from '../TillRatesCard';

const hoursAgo = (h: number) => new Date(Date.now() - h * 3_600_000).toISOString();
const currency = (code: string, over: Partial<TillCurrencySetupRow> = {}): TillCurrencySetupRow => ({
  id: code, currencyCode: code, decimals: 2, denominations: [1, 5], rateMode: 'buy_sell', allowChange: true, isActive: true,
  sortOrder: 0, pendingRates: 0, drawerAccounts: 1, ready: true,
  buy: { rateId: `${code}-b`, rate: 3750, inForceSince: hoursAgo(2) }, sell: { rateId: `${code}-s`, rate: 3800, inForceSince: hoursAgo(2) },
  ...over,
});
const setup = (currencies: TillCurrencySetupRow[], over: Partial<TillCurrencySetup> = {}): TillCurrencySetup => ({
  enabled: true, baseCurrency: { currencyCode: 'UGX', decimals: 0, denominations: [] }, requireRateApproval: true, largeChangePct: 10,
  currencies, ...over,
});

/** The card as a person with `rights` sees it. */
function card(rights: string[], data: TillCurrencySetup, settings: object = {}): string {
  held.clear();
  rights.forEach((r) => held.add(r));
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['pos-till-currency-setup'], data);
  client.setQueryData(['pos-settings'], settings);
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(TillRatesCard)));
}

const READER = ['pos:read', 'currency:read'];
const MANAGER = [...READER, 'currency:update'];

describe('till rates on the Currency page', () => {
  beforeEach(() => held.clear());

  it('a manager enters a rate without the right to change every setting', () => {
    const html = card(MANAGER, setup([currency('USD'), currency('SSP', { rateMode: 'single' })]));
    expect(html.match(/New rate/g)).toHaveLength(2);
    expect(html).toContain('1 USD = 3,750 UGX');
    expect(html).toContain('3,800');
  });

  it('who may only read sees the rates and their history, and enters none', () => {
    const html = card(READER, setup([currency('USD')]));
    expect(html).toContain('1 USD = 3,750 UGX');
    expect(html).toContain('Rate history');
    expect(html).not.toContain('New rate');
  });

  it.each([
    ['the right to read rates', ['pos:read', 'currency:update']],
    ['a right at the till', ['currency:read', 'currency:update']],
  ])('without %s it shows nothing, whatever was read before', (_, rights) => {
    expect(card(rights, setup([currency('USD')]))).toBe('');
  });

  it('a company whose tills take no other currency sees nothing of it', () => {
    expect(card(MANAGER, setup([]))).toBe('');
    expect(card(MANAGER, setup([currency('USD', { isActive: false })]))).toBe('');
    expect(card(MANAGER, setup([currency('USD')], { enabled: false }))).toBe('');
  });

  it('leaves out a currency the tills do not offer any more', () => {
    const html = card(MANAGER, setup([currency('USD'), currency('SSP', { isActive: false })]));
    expect(html).toContain('USD');
    expect(html).not.toContain('SSP');
  });

  it('marks a rate older than the company allows, and none when it set no limit', () => {
    const old = setup([currency('USD', { buy: { rateId: 'b', rate: 3750, inForceSince: hoursAgo(25) } })]);
    expect(card(MANAGER, old)).toContain('text-amber-700');
    expect(card(MANAGER, old, { multiCurrency: { rateOldAfterHours: 48 } })).not.toContain('text-amber-700');
    expect(card(MANAGER, old, { multiCurrency: { rateOldAfterHours: 0 } })).not.toContain('text-amber-700');
    expect(card(MANAGER, setup([currency('USD')]))).not.toContain('text-amber-700');
  });

  it('writes a currency worth less than the company\'s the other way round', () => {
    const html = card(MANAGER, setup([currency('SSP', {
      buy: { rateId: 'b', rate: '0.00013158', inForceSince: hoursAgo(1) }, sell: { rateId: 's', rate: '0.00013333', inForceSince: hoursAgo(1) },
    })], { baseCurrency: { currencyCode: 'USD', decimals: 2, denominations: [] } }));
    expect(html).toContain('1 USD = 7,600 SSP');
    expect(html).toContain('7,500');
    expect(html).not.toContain('0.000');
  });

  it('says why the tills do not offer a currency yet', () => {
    const none = { buy: null, sell: null, ready: false };
    expect(card(MANAGER, setup([currency('USD', none)]))).toContain('No rate yet.');
    expect(card(MANAGER, setup([currency('USD', { ...none, pendingRates: 1 })]))).toContain('Its rate waits for approval.');
  });
});
