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
vi.mock('react-router', () => ({ Link: ({ children }: { children: unknown }) => children, useSearchParams: () => [new URLSearchParams()] }));
vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));

import { useTillBanking } from '@/features/pos/api';
import { offersBank } from '@/features/pos/payment-accounts';
import { useTillCashActions } from '../cash/TillCashDialogs';
import { FinancialAccountCounts } from '../FinancialAccountCounts';

/** What `element` shows in a company with these POS settings; without any while they are still being read. */
function shown(element: ReactElement, settings?: { tillBanking?: boolean }): string {
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  if (settings) client.setQueryData(['pos-settings'], settings);
  client.setQueryData(['pos-payment-methods'], []);
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, element));
}

describe('a company whose tills keep no bank', () => {
  const Banking = () => createElement('i', null, String(useTillBanking()));
  const Actions = () => createElement('i', null, useTillCashActions('s1', { onDone: () => {}, basics: true }).actions.map((a) => a.label).join(', '));

  it('is one that says so; what is not known yet is neither yes nor no', () => {
    expect(shown(createElement(Banking), { tillBanking: false })).toContain('false');
    expect(shown(createElement(Banking), { tillBanking: true })).toContain('true');
    expect(shown(createElement(Banking), {})).toContain('true');
    expect(shown(createElement(Banking))).toContain('undefined');
  });

  it('is offered a safe drop at the till, and no bank deposit', () => {
    expect(shown(createElement(Actions), { tillBanking: false })).toContain('Cash In, Cash Out, No sale, Safe drop<');
    expect(shown(createElement(Actions), { tillBanking: true })).toContain('Safe drop, Bank deposit<');
  });

  it('is not asked for a bank payment, unless it set up a bank method after all', () => {
    const card = { kind: 'card' as const, isActive: true };
    expect(offersBank(false, [card])).toBe(false);
    expect(offersBank(false, [card, { kind: 'bank', isActive: false }])).toBe(false);
    expect(offersBank(false, [card, { kind: 'bank', isActive: true }])).toBe(true);
    // every other company sees the button as before, also while the settings are still being read
    expect(offersBank(true, [])).toBe(true);
    expect(offersBank(undefined, [])).toBe(true);
  });

  it('counts mobile money and card, not bank balances', () => {
    const counts = createElement(FinancialAccountCounts, { value: {}, onChange: () => {}, stage: 'opening' });
    expect(shown(counts, { tillBanking: false })).toContain('Opening mobile money and card balances');
    expect(shown(counts, {})).toContain('Opening bank and wallet balances');
  });
});
