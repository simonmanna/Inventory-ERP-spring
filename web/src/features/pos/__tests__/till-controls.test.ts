/** The controls of a company over its tills: a PIN for removed items, the lock of an idle till, registered tills only. */
import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));
import { heldDeviceToken, holdDeviceToken, showsDevice } from '@/lib/offline/device-token';
import { idleTooLong } from '../idle-lock';
import { putBack, removalRefused } from '../retail-sale';
import type { CartLine } from '../types';

const line = (lineId: string, productId: string | undefined, quantity: number, over: Partial<CartLine> = {}): CartLine =>
  ({ lineId, productId, name: lineId, quantity, unitPrice: 100, discountPercent: 0, ...over }) as CartLine;
const brief = (lines: CartLine[]) => lines.map((l) => [l.productId ?? l.name, l.quantity]);

describe('items taken off a saved sale', () => {
  it('come back when the manager says no, and what was added stays', () => {
    const saved = [line('a', 'gin', 3), line('b', 'beer', 1), line('c', 'wine', 2)];
    const cart = [line('a', 'gin', 1), line('c', 'wine', 5), line('d', 'rum', 1)];
    expect(brief(putBack(cart, saved))).toEqual([['gin', 3], ['wine', 5], ['rum', 1], ['beer', 1]]);
    expect(brief(cart)).toEqual([['gin', 1], ['wine', 5], ['rum', 1]]); // the cart itself is not touched
  });

  it('counts an item on several lines together', () => {
    const saved = [line('a', 'gin', 2), line('b', 'gin', 2)];
    expect(brief(putBack([line('a', 'gin', 4)], saved))).toEqual([['gin', 4]]);
    expect(brief(putBack([line('a', 'gin', 1)], saved))).toEqual([['gin', 4]]);
    expect(brief(putBack([], saved))).toEqual([['gin', 4]]);
  });

  it('keeps variants, and items without a product, apart', () => {
    const saved = [line('a', 'gin', 1, { variantId: 'v1' }), line('Delivery', undefined, 1)];
    const back = putBack([line('b', 'gin', 1, { variantId: 'v2' }), line('Bag', undefined, 1)], saved);
    expect(back.map((l) => [l.variantId ?? l.name, l.quantity])).toEqual([['v2', 1], ['Bag', 1], ['v1', 1], ['Delivery', 1]]);
  });

  it('only a refusal for want of a manager asks for one', () => {
    const e = (status: number, message: string) => ({ response: { status, data: { message } } });
    expect(removalRefused(e(403, 'A manager approval and PIN are required to give up this sale'))).toBe(true);
    expect(removalRefused(e(403, 'Missing permission'))).toBe(false);
    expect(removalRefused(e(409, 'A manager approval and PIN are required'))).toBe(false);
    expect(removalRefused(new Error('Network Error'))).toBe(false);
  });
});

describe('a till that is left alone', () => {
  it('locks after the minutes set, and never without any', () => {
    expect(idleTooLong(0, 5 * 60_000, 5)).toBe(true);
    expect(idleTooLong(0, 5 * 60_000 - 1, 5)).toBe(false);
    for (const off of [null, undefined, 0]) expect(idleTooLong(0, 1e12, off)).toBe(false);
  });
});

describe('which till a request comes from', () => {
  it('is shown on the writes of the till only', () => {
    expect(showsDevice('post', '/pos/checkout')).toBe(true);
    expect(showsDevice('put', 'pos/orders/1/items')).toBe(true);
    expect(showsDevice('get', '/pos/orders')).toBe(false);
    expect(showsDevice('post', '/invoices')).toBe(false);
    holdDeviceToken('t');
    expect(heldDeviceToken()).toBe('t');
    holdDeviceToken(undefined);
    expect(heldDeviceToken()).toBeNull();
  });
});
