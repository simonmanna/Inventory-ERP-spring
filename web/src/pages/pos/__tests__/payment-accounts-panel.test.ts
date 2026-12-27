import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';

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
vi.mock('react-router', () => ({ Link: ({ children }: { children: unknown }) => children }));
vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));

import type { CashSession } from '../types';
import { PaymentAccountsPanel } from '../cash/PaymentAccountsPanel';

const shift = { id: 's1', openingFloat: '200000', openedAt: '2026-12-26T06:00:00.000Z' } as unknown as CashSession;

/** The panel on the cash register page as a person with `rights` sees it. */
function panel(rights: string[], session: CashSession | null, props: { accounts?: boolean; drawersShown?: boolean } = {}): string {
  held.clear();
  rights.forEach((r) => held.add(r));
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  if (rights.includes('account:read')) client.setQueryData(['cash-accounts'], [{ id: 'a1', code: 'BANK-1', name: 'Shop bank', accountType: 'bank', balance: '5000' }]);
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(PaymentAccountsPanel, { session, registerId: 'r1', ...props })));
}

describe('payment accounts on the cash register page', () => {
  it('who may read the accounts sees each of them, also between two shifts', () => {
    expect(panel(['account:read'], null)).toContain('Shop bank');
    expect(panel(['account:read'], shift)).toMatch(/Opening float.*Shop bank/s);
  });

  it('a cashier without that right sees the figures of the shift, and is not told that there are no accounts', () => {
    const open = panel([], shift);
    expect(open).toContain('Opening float');
    expect(open).toContain('200,000');
    expect(open).not.toContain('No cash accounts yet');
    expect(open).not.toContain('accepted in POS');
    expect(panel([], null)).toBe('');
  });

  it('a company whose tills keep no bank sees the figures of the shift, and no list of accounts, whoever looks', () => {
    const open = panel(['account:read'], shift, { accounts: false });
    expect(open).toContain('200,000');
    expect(open).not.toMatch(/Shop bank|accepted in POS/);
    expect(panel(['account:read'], null, { accounts: false })).toBe('');
  });

  it('leaves the opening float to the drawers when the page states each of them', () => {
    const open = panel(['account:read'], shift, { drawersShown: true });
    expect(open).not.toContain('Opening float');
    expect(open).toMatch(/Cash sales.*all currencies together, in UGX.*Shop bank/s);
  });
});
