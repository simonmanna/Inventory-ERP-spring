import { describe, expect, it } from 'vitest';

// The dialog's module opens the browser's offline store when it loads.
import 'fake-indexeddb/auto';
import { decodeError } from '@/pages/pos/ShiftCloseDialog';

describe('blind session closing', () => {
  it('a refused blind close names the account that is off without its expected figure', () => {
    const blind = decodeError({ code: 'PROVIDER_BALANCE_VARIANCE', accounts: [{ name: 'MTN wallet', expected: null, observed: '5000', difference: null }] });
    expect(blind.detail).toContain('MTN wallet');
    expect(blind.detail).not.toContain('expected');
    const open = decodeError({ code: 'PROVIDER_BALANCE_VARIANCE', accounts: [{ name: 'MTN wallet', expected: '7000', observed: '5000', difference: '-2000' }] });
    expect(open.detail).toContain('expected 7,000');
  });
});
