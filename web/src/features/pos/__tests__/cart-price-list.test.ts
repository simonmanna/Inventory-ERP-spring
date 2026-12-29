import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));

import { chosenPricelist, draftRestore } from '../cart-payload';
import type { SaleApproval } from '../sale-approval';

const mem = new Map<string, string>();
beforeAll(() => {
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => mem.get(k) ?? null,
    setItem: (k: string, v: string) => void mem.set(k, v),
    removeItem: (k: string) => void mem.delete(k),
  });
});

/** The cart as this device has written it down. */
const written = () => [...mem].filter(([k]) => k.startsWith('pos-cart:')).map(([, v]) => v).join('');

describe('the price list of the cart (ADR-S113)', () => {
  beforeEach(async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.setState({ operationPending: false });
    useCartStore.getState().clear();
  });

  it('is sent once it was chosen, also to go back to none; never by a till without price lists', async () => {
    const { useCartStore } = await import('../cart.store');
    expect(chosenPricelist(useCartStore.getState())).toEqual({});
    useCartStore.getState().setPricelist('government');
    expect(chosenPricelist(useCartStore.getState())).toEqual({ pricelistId: 'government' });
    useCartStore.getState().setPricelist(null);
    expect(chosenPricelist(useCartStore.getState())).toEqual({ pricelistId: null });
  });

  it('comes back with a parked sale and does not outlive the sale', async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.getState().load([], draftRestore({ pricelistId: 'government', customer: { id: 'c', code: 'C1', name: 'Ministry' } }));
    expect(useCartStore.getState()).toMatchObject({ pricelistId: 'government', customer: { id: 'c' } });
    useCartStore.getState().load([], draftRestore({ pricelistId: null }));
    expect(chosenPricelist(useCartStore.getState())).toEqual({});
    useCartStore.getState().setPricelist('government');
    useCartStore.getState().clear();
    expect(chosenPricelist(useCartStore.getState())).toEqual({});
  });
});

describe('a manager\'s approval of the cart', () => {
  const given: SaleApproval = { key: 'cart-1', managerId: 'm', managerName: 'Sara', kinds: ['price_list'], pin: '73915' };

  it('is not written to the device with its PIN, nor at all while only this window has it', async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.getState().clear();
    useCartStore.setState({ approval: given });
    expect(written()).toContain('"lines"');
    expect(written()).not.toContain('Sara');
    expect(written()).not.toContain('73915');
    useCartStore.setState({ approval: { ...given, kept: true } });
    expect(written()).toContain('Sara'); // the server has it: a reload asks for no second PIN
    expect(written()).not.toContain('73915');
  });

  it('ends with the sale, and when another sale is opened', async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.setState({ approval: { ...given, kept: true } });
    useCartStore.getState().load([]);
    expect(useCartStore.getState().approval).toBeUndefined();
    useCartStore.setState({ approval: given });
    useCartStore.getState().clear();
    expect(useCartStore.getState().approval).toBeUndefined();
  });
});
