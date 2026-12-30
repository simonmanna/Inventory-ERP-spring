import { describe, expect, it } from 'vitest';

// The dialog's module opens the browser's offline store when it loads.
import 'fake-indexeddb/auto';
import { decodeError } from '@/pages/pos/ShiftCloseDialog';
import { canBookIntoShift } from '@/pages/pos/DeadLettersPage';

describe('blind session closing', () => {
  it('a refused blind close names the account that is off without its expected figure', () => {
    const blind = decodeError({ code: 'PROVIDER_BALANCE_VARIANCE', accounts: [{ name: 'MTN wallet', expected: null, observed: '5000', difference: null }] });
    expect(blind.detail).toContain('MTN wallet');
    expect(blind.detail).not.toContain('expected');
    const open = decodeError({ code: 'PROVIDER_BALANCE_VARIANCE', accounts: [{ name: 'MTN wallet', expected: '7000', observed: '5000', difference: '-2000' }] });
    expect(open.detail).toContain('expected 7,000');
  });
});

describe('sales the server refused', () => {
  it('closing over them leads to the step that shows them, not to a bare error', () => {
    expect(decodeError({ code: 'SYNC_DEAD_LETTERS_OPEN', message: 'x', deadLetterIds: ['a'] } as any)).toMatchObject({ tone: 'warn', goTo: 'check' });
  });

  it('can be booked into an open shift when only their own shift was in the way', () => {
    const dl = (over: object) => canBookIntoShift({ opType: 'sale.checkout', error: 'Not enough stock', failureCode: 'BUSINESS_RULE', ...over });
    expect(dl({})).toBe(false);
    expect(dl({ error: 'The original register session is not open' })).toBe(true);
    expect(dl({ failureCode: 'DEPENDENCY_FAILED' })).toBe(true);
    expect(dl({ error: "Period '2026-11' is locked; cannot post on 2026-11-30" })).toBe(true);
    expect(dl({ opType: 'sale.refund', error: 'The original register session is not open' })).toBe(false);
  });
});
