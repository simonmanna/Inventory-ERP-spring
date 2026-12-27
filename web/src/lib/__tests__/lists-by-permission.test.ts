import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';

const { held, state } = vi.hoisted(() => {
  const rights = new Set<string>();
  return { held: rights, state: { organization: { currencyCode: 'UGX' }, hasPermission: (p: string) => rights.has(p) } };
});
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: Object.assign((pick: (s: typeof state) => unknown) => pick(state), { getState: () => state, subscribe: () => () => {} }),
}));
vi.mock('@/lib/api', () => ({ api: { get: vi.fn() } }));

import { useCurrencies, useJournalEntry } from '@/features/accounting/api';
import { useBranchChoices, useDepartmentChoices } from '@/features/approval-controls/api';
import { useTaskAssignees, useTaskBranches } from '@/features/tasks/api';
import { useUomCode, useUoms } from '@/features/uom/api';
import { api } from '@/lib/api';

/** Would a page that uses this list ask the server for it? */
function asks(list: () => { fetchStatus: string }, ...rights: string[]): boolean {
  held.clear();
  rights.forEach((r) => held.add(r));
  let status = '';
  const Page = () => {
    status = list().fetchStatus;
    return null;
  };
  renderToStaticMarkup(createElement(QueryClientProvider, { client: new QueryClient() }, createElement(Page)));
  return status === 'fetching';
}

/** Pages open to people who may not read every list on them: a refused list was a red message on a page that works. */
describe('a list is asked for only by those who may read it', () => {
  it.each([
    ['units, on orders and bills', useUoms, 'uom:read'],
    ['branches, on orders and approvals', useBranchChoices, 'branch:read'],
    ['departments, on purchases and approvals', useDepartmentChoices, 'hr:read'],
    ['branches, on tasks', useTaskBranches, 'branch:read'],
    ['staff, on tasks', useTaskAssignees, 'user:read'],
    ['currencies, on the money accounts', useCurrencies, 'currency:read'],
    ['the journal entry, on the bill', () => useJournalEntry('an-entry'), 'journal_entry:read'],
  ])('%s', (_name, list, right) => {
    expect(asks(list as () => { fetchStatus: string }, right)).toBe(true);
    expect(asks(list as () => { fetchStatus: string }, 'purchase_order:read')).toBe(false);
  });

  it('the departments the server sends fill the list', async () => {
    held.clear();
    held.add('hr:read');
    vi.mocked(api.get).mockResolvedValue({ data: { rows: [{ id: 'd1', name: 'Sales' }], total: 1 } });
    const client = new QueryClient();
    const Page = () => {
      useDepartmentChoices();
      return null;
    };
    renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(Page)));
    const list = client.getQueryCache().find({ queryKey: ['approval-controls', 'departments'] })!;
    expect(await list.fetch()).toEqual([{ id: 'd1', name: 'Sales' }]);
  });

  it('a line without its unit stays readable', () => {
    held.clear();
    let code = '';
    const Line = () => {
      code = useUomCode()('a-unit');
      return null;
    };
    renderToStaticMarkup(createElement(QueryClientProvider, { client: new QueryClient() }, createElement(Line)));
    expect(code).toBe('');
  });
});
