import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/api', () => ({ api: { get: vi.fn() } }));

import { fmtQty, stockLevelsQuery } from './stock-levels';

const base = { search: '', locationId: 'all', view: 'all' as const, page: 1, pageSize: 25 };

describe('stockLevelsQuery (IIP D1 / D6)', () => {
  it('always pages and asks for stock-tracked goods only', () => {
    const q = new URLSearchParams(stockLevelsQuery(base));
    expect(q.get('stockOnly')).toBe('true');
    expect(q.get('page')).toBe('1');
    expect(q.get('pageSize')).toBe('25');
    expect(q.has('locationId')).toBe(false);
    expect(q.has('search')).toBe(false);
    expect(q.has('lowStock')).toBe(false);
    expect(q.has('outOfStock')).toBe(false);
  });

  it('sends the page the pager asks for (was always the first 25 products)', () => {
    const q = new URLSearchParams(stockLevelsQuery({ ...base, page: 3, pageSize: 100 }));
    expect(q.get('page')).toBe('3');
    expect(q.get('pageSize')).toBe('100');
  });

  it('maps the filters', () => {
    const q = new URLSearchParams(stockLevelsQuery({ ...base, search: 'flour', locationId: 'loc-1', view: 'low' }));
    expect(q.get('search')).toBe('flour');
    expect(q.get('locationId')).toBe('loc-1');
    expect(q.get('lowStock')).toBe('true');
    expect(new URLSearchParams(stockLevelsQuery({ ...base, view: 'out' })).get('outOfStock')).toBe('true');
  });
});

describe('fmtQty (IIP D5)', () => {
  it('drops float noise and keeps up to four decimals', () => {
    expect(fmtQty(0.1 + 0.2)).toBe((0.3).toLocaleString(undefined, { maximumFractionDigits: 4 }));
    expect(fmtQty(2.5)).toBe((2.5).toLocaleString(undefined, { maximumFractionDigits: 4 }));
  });
});
