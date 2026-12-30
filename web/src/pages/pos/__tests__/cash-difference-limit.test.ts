import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';

const { state } = vi.hoisted(() => ({
  state: { user: { id: 'me' }, organization: { id: 'org', currencyCode: 'USD', timezone: 'Africa/Juba' }, hasPermission: () => true },
}));
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: Object.assign((pick: (s: typeof state) => unknown) => pick(state), { getState: () => state, subscribe: () => () => {} }),
}));
vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));

import { cashDifferenceLimit } from '@/features/pos/cash-difference-limit';
import { CashDifferenceLimitCard } from '../CashDifferenceLimitCard';

function shown(rows: Array<{ key: string; value: unknown }>): string {
  const client = new QueryClient({ defaultOptions: { queries: { staleTime: Infinity, retry: false } } });
  client.setQueryData(['settings-effective', 'accounting'], rows);
  return renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(CashDifferenceLimitCard)));
}

describe('the cash difference that needs a manager', () => {
  it('is an amount above 0', () => {
    expect(cashDifferenceLimit(' 10 ')).toBe(10);
    expect(cashDifferenceLimit('7.5')).toBe(7.5);
    for (const wrong of ['', '0', '0.00', '-5', 'ten', '1e3', '1,000']) expect(cashDifferenceLimit(wrong)).toBeNull();
  });

  it('is shown in the currency of the company', () => {
    const page = shown([{ key: 'cash.varianceApprovalThreshold', value: 10 }]);
    expect(page).toContain('Approval needed from (USD)');
    expect(page).toContain('value="10"');
  });

  it('is not offered by a server that does not list it', () => {
    expect(shown([])).toBe('');
  });
});
