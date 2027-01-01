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
import { offersKind } from '@/features/pos/payment-accounts';
import { useTillCashActions } from '../cash/TillCashDialogs';
import { SafeAndBankButtons } from '../cash/SafeAndBankDialogs';
import { FinancialAccountCounts } from '../FinancialAccountCounts';

/** What `element` shows in a company with these POS settings; without any while they are still being read. */
function shown(element: ReactElement, settings?: { tillBanking?: boolean }, methods: unknown[] = []): string {
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  if (settings) client.setQueryData(['pos-settings'], settings);
  client.setQueryData(['pos-payment-methods', 'org'], methods);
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

  it('has a safe drop button on the register page, and a bank deposit button only once a bank is known', () => {
    const buttons = createElement(SafeAndBankButtons, { sessionId: 's1', onDone: () => {} });
    const withBank = shown(buttons, { tillBanking: true });
    expect(withBank).toContain('Safe drop<');
    expect(withBank).toContain('Bank deposit<');
    for (const settings of [{ tillBanking: false }, undefined]) {
      const without = shown(buttons, settings);
      expect(without).toContain('Safe drop<');
      expect(without).not.toContain('Bank deposit');
    }
  });

  it('offers cash always, and any other way of paying only with an active method behind it', () => {
    const ways = (methods: Parameters<typeof offersKind>[1], banking?: boolean) =>
      ['cash', 'mobile_money', 'card', 'bank'].filter((kind) => offersKind(kind, methods, banking)).join(' ');
    const cash = { kind: 'cash' as const, isActive: true };
    const card = { kind: 'card' as const, isActive: true };
    const bank = { kind: 'bank' as const, isActive: true };
    expect(ways([cash], true)).toBe('cash');
    expect(ways([], true)).toBe('cash');
    expect(ways([cash, card, { kind: 'mobile_money', isActive: false }], true)).toBe('cash card');
    expect(ways([cash, card, bank, { kind: 'mobile_money', isActive: true }], true)).toBe('cash mobile_money card bank');
    // a shop whose tills keep no bank, but which set up a bank method after all
    expect(ways([card], false)).toBe('cash card');
    expect(ways([card, bank], false)).toBe('cash card bank');
    // methods not known yet: every way as before, so nothing is hidden because of a missing answer
    expect(ways(undefined)).toBe('cash mobile_money card bank');
    expect(ways(undefined, false)).toBe('cash mobile_money card');
  });

  it('counts mobile money and card, not bank balances', () => {
    const counts = createElement(FinancialAccountCounts, { value: {}, onChange: () => {}, stage: 'opening' });
    expect(shown(counts, { tillBanking: false })).toContain('Opening mobile money and card balances');
    expect(shown(counts, {})).toContain('Opening bank and wallet balances');
  });

  it('keeps the wallet and card balances of an opening folded, and says on the folded line what is filled in', () => {
    const method = { id: 'm', code: 'mtn', label: 'MTN', kind: 'mobile_money', accountId: 'a', accountName: 'MTN wallet', trackInShift: true, isActive: true };
    const folded = (value: Record<string, number>) =>
      shown(createElement(FinancialAccountCounts, { value, onChange: () => {}, stage: 'opening' }), {}, [method]);
    expect(folded({})).toContain('aria-expanded="false"');
    expect(folded({})).toContain('Optional');
    expect(folded({})).not.toContain('Record the balances shown by each provider');
    expect(folded({ a: 0 })).toContain('1 filled in');
  });
});
