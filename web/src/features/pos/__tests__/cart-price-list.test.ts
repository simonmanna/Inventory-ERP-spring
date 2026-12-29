import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));

import { approvalKey, chosenPricelist, draftRestore, orderIsCart } from '../cart-payload';
import type { SaleApproval } from '../sale-approval';
import type { CartLine } from '../types';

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

  it('ends when the last item is taken off: the same goods rung up again are another sale', async () => {
    const { useCartStore } = await import('../cart.store');
    const store = () => useCartStore.getState();
    const gin = { productId: 'gin', name: 'Gin', quantity: 1, unitPrice: 850 };
    for (const takeOff of [(id: string) => store().removeLine(id), (id: string) => store().setQuantity(id, 0)]) {
      store().clear();
      store().addLine(gin);
      store().addLine({ ...gin, productId: 'wine' });
      useCartStore.setState({ approval: given });
      takeOff(store().lines[1].lineId);
      expect(store().approval).toEqual(given); // that the cart changed ends it by its key
      takeOff(store().lines[0].lineId);
      expect(store()).toMatchObject({ lines: [], approval: undefined });
    }
    store().addLine(gin);
    useCartStore.setState({ approval: given });
    store().setQuantity(store().lines[0].lineId, 0, { allowZero: true }); // the digits were cleared, to type others
    expect(store().approval).toEqual(given);
  });

  it('ends when the order it was given for is gone', async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.getState().clear();
    useCartStore.getState().setOrderId('order-1');
    useCartStore.setState({ approval: { ...given, kept: true } });
    useCartStore.getState().setOrderId(undefined);
    expect(useCartStore.getState().approval).toBeUndefined();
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

const gin = (over: Partial<CartLine> = {}): CartLine => ({ lineId: 'l1', productId: 'gin', name: 'Gin', quantity: 2, unitPrice: 850, discountPercent: 0, ...over });
const sale = (over: object = {}) => ({ lines: [gin()], customer: { id: 'ministry' }, pricelistId: 'government', ...over });

describe('what a manager approves about a cart', () => {
  const key = approvalKey(sale());

  it('is the goods, their prices and discounts, the customer and the price list', () => {
    const others = [
      sale({ lines: [gin({ quantity: 3 })] }), sale({ lines: [gin({ unitPrice: 800 })] }), sale({ lines: [gin({ overridePrice: 850 })] }),
      sale({ lines: [gin({ variantId: 'large' })] }), sale({ lines: [gin({ discountPercent: 5 })] }), sale({ lines: [gin(), gin({ lineId: 'l2' })] }),
      sale({ transactionDiscountPercent: 5 }), sale({ transactionDiscountType: 'fixed_amount', transactionDiscountAmount: 100 }),
      sale({ customer: null }), sale({ customer: { id: 'other' } }), sale({ pricelistId: null }), sale({ pricelistId: 'staff' }),
    ];
    expect(others.map((s) => approvalKey(s) === key)).toEqual(others.map(() => false));
    expect(approvalKey(sale({ pricelistId: null }))).toBe(approvalKey(sale({ pricelistId: undefined }))); // no list is no list
  });

  it('is not a note, a serial number or a reason: the server asks for no second PIN for these either', () => {
    expect(approvalKey(sale({ lines: [gin({ lineId: 'other', name: 'Gin 1 l', note: 'cold', serialNumbers: ['S1'], lotId: 'lot' })] }))).toBe(key);
    expect(approvalKey(sale({ transactionDiscountReason: 'Regular customer' }))).toBe(key);
    const typed = (why: string) => approvalKey(sale({ lines: [gin({ overridePrice: 800, priceOverrideReason: why, discountPercent: 5, discountReason: why })] }));
    expect(typed('Dented')).toBe(typed('Price match'));
  });
});

describe('an order that was just opened', () => {
  const order = { items: [{ quantity: '2.000000' }], pricelistId: 'government', partnerId: 'ministry' };

  it('is the cart when it holds what was sent', () => {
    expect(orderIsCart(order, sale())).toBe(true);
    expect(orderIsCart({ ...order, pricelistId: null, partnerId: 'walk-in' }, sale({ customer: null, pricelistId: undefined }))).toBe(true);
    expect(orderIsCart({ id: 'o' }, sale({ customer: null, pricelistId: null }))).toBe(true); // an older server says neither
  });

  it('is not when it is the one made of an earlier request: then the cart is saved once more', () => {
    expect(orderIsCart({ ...order, items: [{ quantity: '1' }] }, sale())).toBe(false);
    expect(orderIsCart({ ...order, items: [...order.items, { quantity: '1' }] }, sale())).toBe(false);
    expect(orderIsCart({ ...order, pricelistId: null }, sale())).toBe(false);
    expect(orderIsCart(order, sale({ pricelistId: null }))).toBe(false);
    expect(orderIsCart({ ...order, partnerId: 'walk-in' }, sale())).toBe(false);
  });
});
