import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { beforeAll, describe, expect, it, vi } from 'vitest';

const { state } = vi.hoisted(() => {
  const rights: string[] = [];
  return {
    state: {
      rights,
      user: { id: 'me' },
      organization: { id: 'org', currencyCode: 'UGX', timezone: 'Africa/Kampala' },
      hasPermission: (p: string) => rights.includes(p),
    },
  };
});
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: Object.assign((pick: (s: typeof state) => unknown) => pick(state), { getState: () => state, subscribe: () => () => {} }),
}));
// the offline store needs a browser; here a read is just a read
vi.mock('@/features/pos/pos-sync', () => ({ posEngine: () => null }));
vi.mock('react-router', () => ({ Link: ({ children }: { children: unknown }) => children, useSearchParams: () => [new URLSearchParams()] }));
vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));

import CashRegistersPage from '../cash/CashRegistersPage';

/** The page of a user with these rights, while their own shift is open on the first register. */
function page(...rights: string[]): string {
  state.rights.splice(0, Infinity, ...rights);
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['pos-till-registers'], [{ id: 'r1', code: 'TILL', name: 'Front till', branchId: null, locationId: null }]);
  client.setQueryData(['cash-registers'], [{ id: 'r1', code: 'OFFICE', name: 'All registers', isActive: true }]);
  client.setQueryData(['cash-session', 'open', 'org', undefined, 'r1'], { id: 's1', cashRegisterId: 'r1', openedAt: '2026-12-28T06:00:00Z', openingFloat: '1000' });
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(CashRegistersPage)));
}

describe('the Cash Register page of a cashier', () => {
  beforeAll(() => { vi.stubGlobal('localStorage', { getItem: () => 'r1', setItem: () => {}, removeItem: () => {} }); });

  it('offers a handover only to whoever may close a shift for another', () => {
    const cashier = page('cash_session:read', 'cash_session:open', 'cash_session:close');
    expect(cashier).toContain('Close register');
    expect(cashier).not.toContain('Handover');
    expect(page('cash_session:read', 'cash_session:open', 'pos:close_session')).toContain('Handover');
  });

  it('names the registers from the list of the till for staff who may not read the office list', () => {
    expect(page('cash_session:read', 'cash_session:open')).toContain('TILL — Front till');
    expect(page('cash_session:read', 'cash_register:read')).toContain('OFFICE — All registers');
  });
});
