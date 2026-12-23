import { describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { info: vi.fn() } }));
vi.mock('@/features/pos/cart.store', () => ({ useCartStore: { getState: () => ({ lines: [], operationPending: false }) } }));
import { safeToApplyUpdate } from '../sw-update';

// W5: a new build never reloads a till mid-sale.
describe('safeToApplyUpdate', () => {
  it('outside the POS: apply at once', () => {
    expect(safeToApplyUpdate({ pathname: '/inventory', cartLines: 3, operationPending: false })).toBe(true);
  });
  it('on the POS: only between sales', () => {
    expect(safeToApplyUpdate({ pathname: '/pos', cartLines: 0, operationPending: false })).toBe(true);
    expect(safeToApplyUpdate({ pathname: '/pos', cartLines: 2, operationPending: false })).toBe(false);
  });
  it('never while a payment is in flight', () => {
    expect(safeToApplyUpdate({ pathname: '/settings', cartLines: 0, operationPending: true })).toBe(false);
  });
  it('not while a window is open: the receipt still to be printed, a cash count, a return being entered', () => {
    expect(safeToApplyUpdate({ pathname: '/pos/terminal', cartLines: 0, operationPending: false, windowOpen: true })).toBe(false);
    expect(safeToApplyUpdate({ pathname: '/inventory', cartLines: 0, operationPending: false, windowOpen: true })).toBe(false);
  });
});
