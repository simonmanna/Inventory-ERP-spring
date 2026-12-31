import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';

vi.mock('@/stores/auth.store', () => ({ useAuthStore: () => null }));
vi.mock('@/features/pos/pos-sync', () => ({ posEngine: () => null }));
vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));

import { RateStatus } from '../TillRateDialogs';

const said = (row: Parameters<typeof RateStatus>[0]['row']) => renderToStaticMarkup(createElement(RateStatus, { row })).replace(/<[^>]+>/g, '');

describe('the state of a till rate', () => {
  it('names the one that is used, and every other approved one inactive', () => {
    expect(said({ status: 'approved', use: 'active' })).toBe('Active');
    expect(said({ status: 'approved', use: 'inactive' })).toBe('Inactive');
    expect(said({ status: 'approved', use: 'planned' })).toBe('Starts later');
  });

  it('says first that a rate waits or was rejected, and does not guess for a server that sends no use', () => {
    expect(said({ status: 'pending', use: null })).toBe('Waits for approval');
    expect(said({ status: 'rejected', use: null })).toBe('Rejected');
    expect(said({ status: 'approved' })).toBe('Approved');
  });
});
