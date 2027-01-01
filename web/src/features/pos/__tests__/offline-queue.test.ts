import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const post = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));
vi.mock('idb-keyval', () => ({ get: vi.fn(async () => undefined), set: vi.fn(async () => undefined), del: vi.fn(async () => undefined) }));
vi.mock('@/lib/api', async (original) => ({ ...(await original<object>()), api: { post } }));
// No registered sync device: sales wait in the till's own queue.
vi.mock('../pos-sync', () => ({ offlineOp: async () => undefined, routePosWrite: async (_e: string, body: unknown) => body }));

import { toast } from 'sonner';
import { useAuthStore } from '@/stores/auth.store';
import { useCartStore } from '../cart.store';
import {
  discardFailed, giveUpFailed, isBeingPaid, listFailed, listPending, recoverSaleOperation, replayAll, retryAndSyncFailed, retryFailed, saleRef, submitSaleOperation,
} from '../offline-queue';
import { keptOnDevice } from '../refusal';

const later = <T,>() => { let done!: (v: T) => void; const promise = new Promise<T>((r) => { done = r; }); return { promise, done }; };
const answer = (invoiceNumber: string) => ({ data: { invoiceNumber } });
const stored = (store: string) => new Promise<any[]>((resolve) => {
  const open = indexedDB.open('pos-offline-queue');
  open.onsuccess = () => { const q = open.result.transaction(store).objectStore(store).getAll(); q.onsuccess = () => resolve(q.result); };
});

describe('sales on their way to the server', () => {
  beforeEach(() => {
    const kept = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => kept.get(k) ?? null, setItem: (k: string, v: string) => { kept.set(k, v); }, removeItem: (k: string) => { kept.delete(k); },
    });
    useAuthStore.setState({ organization: { id: 'org' } as any, user: { id: 'u1' } as any });
    post.mockReset();
  });
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it('the background sender leaves the sale alone that is being paid right now', async () => {
    const server = later<any>();
    post.mockReturnValue(server.promise);
    const paying = submitSaleOperation('/pos/orders/o1/settle', { cashSessionId: 's1' }, 'key-1');
    await vi.waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(await listPending()).toHaveLength(1); // on the device before the first attempt
    expect(isBeingPaid('key-1')).toBe(true); // whoever waits for the answer finishes the sale: nobody recovers it meanwhile
    expect(await replayAll()).toEqual([]);
    expect(post).toHaveBeenCalledTimes(1);
    server.done(answer('INV-1'));
    expect(await paying).toEqual({ invoiceNumber: 'INV-1' });
    expect(isBeingPaid('key-1')).toBe(false);
    expect(await listPending()).toEqual([]);
  });

  it('two windows paying the same sale send it once and get the same answer', async () => {
    const server = later<any>();
    post.mockReturnValue(server.promise);
    const both = [submitSaleOperation('/pos/orders/o2/settle', {}, 'key-2'), submitSaleOperation('/pos/orders/o2/settle', {}, 'key-2')];
    await vi.waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    server.done(answer('INV-2'));
    expect(await Promise.all(both)).toEqual([{ invoiceNumber: 'INV-2' }, { invoiceNumber: 'INV-2' }]);
    expect(post).toHaveBeenCalledTimes(1);
  });

  it('a sale without an answer waits, is sent once when the server is back, and never again', async () => {
    post.mockRejectedValueOnce(new Error('Network Error'));
    await expect(submitSaleOperation('/pos/checkout', { lines: [] }, 'key-3')).rejects.toThrow('Network Error');
    const read = await listPending();
    expect(read).toHaveLength(1);
    post.mockResolvedValue(answer('INV-3'));
    const sent = vi.fn();
    await Promise.all([replayAll(sent), replayAll(sent)]);
    expect(post).toHaveBeenCalledTimes(2); // the attempt without an answer, and one more
    await replayAll(sent);
    expect(post).toHaveBeenCalledTimes(2);
    expect(await listPending()).toEqual([]);
    expect(await listFailed()).toEqual([]);
  });

  it('a manager approves what the sale is: what the till asked for, else below cost with its reason, else the discount', async () => {
    post.mockImplementation(async (url: string) => (url === '/pos/operation-approval' ? { data: { approvalToken: 't' } } : answer('INV-9')));
    const asked = () => post.mock.calls.filter(([url]) => url === '/pos/operation-approval').map(([, body]) => body);
    await submitSaleOperation('/pos/checkout', { lines: [], overrideById: 'm1', overridePin: '1234', belowCostReason: 'Short date' }, 'key-bc');
    await submitSaleOperation('/pos/checkout', { lines: [], overrideById: 'm1', overridePin: '1234' }, 'key-dc');
    await submitSaleOperation('/pos/checkout', { lines: [], overrideById: 'm1', overridePin: '1234', _approvedKind: 'price_list' }, 'key-pl');
    expect(asked().map((b) => b.overrideKind)).toEqual(['below_cost', 'discount', 'price_list']);
    expect(asked()[2].payload).not.toHaveProperty('_approvedKind'); // it is no part of what is approved, nor of the payment
    expect(post.mock.calls.filter(([url]) => url === '/pos/checkout').some(([, body]) => '_approvedKind' in body)).toBe(false);
    expect(asked()[0].payload.belowCostReason).toBe('Short date'); // the approval is for this very reason
    const [, paid] = post.mock.calls.find(([url]) => url === '/pos/checkout')!;
    expect(paid).toMatchObject({ belowCostReason: 'Short date', approvalToken: 't' });
    expect(paid.overridePin).toBeUndefined(); // the PIN is not kept with the sale
  });

  describe('a failure says what became of the payment', () => {
    const failure = (key: string, body: object = { lines: [] }) => submitSaleOperation('/pos/checkout', body, key).then(() => null, (e) => e);
    const failing = (method: 'add' | 'put', store: string) => {
      const real = IDBObjectStore.prototype[method];
      return vi.spyOn(IDBObjectStore.prototype, method).mockImplementation(function (this: IDBObjectStore, value: unknown) {
        if (this.name !== store) return real.call(this, value);
        this.transaction.abort(); // as a full device does
        return undefined as never;
      });
    };

    it('sent without an answer: it is on the device and goes out again', async () => {
      post.mockRejectedValueOnce(new Error('Network Error'));
      expect(keptOnDevice(await failure('key-7'))).toBe(true);
      expect(await listPending()).toHaveLength(1);
      post.mockResolvedValueOnce(answer('INV-7'));
      await replayAll();
    });

    it('not kept by a full device: refused, never sent, and the cart is free', async () => {
      useCartStore.setState({ idempotencyKey: 'key-6', operationPending: false });
      failing('add', 'pending-sales');
      const e = await failure('key-6');
      expect(keptOnDevice(e)).toBe(false);
      expect(e).toMatchObject({ message: expect.stringMatching(/could not keep the payment, so it was not sent/), response: { status: 409 } });
      expect(post).not.toHaveBeenCalled();
      expect(useCartStore.getState().operationPending).toBe(false);
      expect(await listPending()).toEqual([]);
    });

    it('a manager\'s PIN nobody could check: refused, and no sale waits on the device', async () => {
      post.mockRejectedValueOnce(new Error('Network Error'));
      const e = await failure('key-8', { lines: [], overrideById: 'm1', overridePin: '0000' });
      expect(keptOnDevice(e)).toBe(false);
      expect(e).toMatchObject({ message: expect.stringMatching(/a manager PIN cannot be checked offline/), response: { status: 409 } });
      expect(post).toHaveBeenCalledTimes(1);
      expect(await listPending()).toEqual([]);
    });

    it('booked stays booked, and refused stays refused, when the device cannot note it', async () => {
      failing('put', 'completed-sales');
      post.mockResolvedValueOnce(answer('INV-9'));
      expect(await submitSaleOperation('/pos/checkout', { lines: [] }, 'key-9')).toEqual({ invoiceNumber: 'INV-9' });
      vi.restoreAllMocks();
      failing('put', 'failed-sales');
      const refused = Object.assign(new Error('HTTP 400'), { response: { status: 400, data: { message: 'No stock', safeToRetry: true } } });
      post.mockRejectedValueOnce(refused);
      expect(await failure('key-10')).toBe(refused);
      expect(await listPending()).toEqual([]);
    });
  });

  it('a queued sale the server refuses does not hold up the next one, even when the device cannot note it', async () => {
    post.mockRejectedValue(new Error('Network Error'));
    for (const key of ['key-11', 'key-12']) await submitSaleOperation('/pos/checkout', { key }, key).catch(() => undefined);
    const real = IDBObjectStore.prototype.put;
    vi.spyOn(IDBObjectStore.prototype, 'put').mockImplementation(function (this: IDBObjectStore, value: unknown) {
      if (this.name !== 'failed-sales') return real.call(this, value);
      this.transaction.abort();
      return undefined as never;
    });
    post.mockReset();
    post.mockRejectedValueOnce(Object.assign(new Error('HTTP 400'), { response: { status: 400, data: { message: 'No' } } })).mockResolvedValueOnce(answer('INV-12'));
    expect((await replayAll()).map((x) => x.idempotencyKey)).toEqual(['key-11']);
    expect((await listPending()).map((x) => x.idempotencyKey)).toEqual(['key-11']);
    vi.restoreAllMocks();
    post.mockResolvedValueOnce(answer('INV-11'));
    expect(await replayAll()).toEqual([]);
  });

  describe('a sale the server refused, sent again', () => {
    const refusal = (data: object) => Object.assign(new Error('HTTP 400'), { response: { status: 400, data: { message: 'Credit limit exceeded', ...data } } });
    /** Sold without a connection, sent later, refused then. */
    const refusedLater = async (key: string, data: object) => {
      post.mockRejectedValueOnce(new Error('Network Error'));
      await submitSaleOperation('/pos/checkout', { expectedTotal: 560_000 }, key).catch(() => undefined);
      post.mockRejectedValueOnce(refusal(data));
      await replayAll();
      const [sale] = await listFailed();
      expect(sale).toMatchObject({ idempotencyKey: key, lastError: 'Credit limit exceeded' });
      post.mockReset();
      return sale!;
    };
    const keyOf = (call: any[]) => call[2].headers['Idempotency-Key'];

    it('goes out under a new key when nothing was booked: the server repeats its refusal under the old one', async () => {
      const sale = await refusedLater('0a1b2c3d-key', { safeToRetry: true });
      post.mockResolvedValueOnce(answer('INV-20'));
      expect(await retryAndSyncFailed(sale)).toEqual({ status: 'ok' });
      expect(post).toHaveBeenCalledTimes(1);
      const [endpoint, body, options] = post.mock.calls[0]!;
      expect([endpoint, body]).toEqual([sale.endpoint, sale.payload]);
      expect(options.headers['X-Offline-Recorded-At']).toBe(new Date(sale.createdAt).toISOString()); // still the time it was sold
      expect(keyOf(post.mock.calls[0]!)).not.toBe('0a1b2c3d-key');
      expect([await listFailed(), await listPending()]).toEqual([[], []]);
    });

    it('keeps its key when the server did not say so: it could be booked already', async () => {
      const sale = await refusedLater('key-21', {});
      post.mockResolvedValueOnce(answer('INV-21'));
      expect(await retryAndSyncFailed(sale)).toEqual({ status: 'ok' });
      expect(keyOf(post.mock.calls[0]!)).toBe('key-21');
    });

    it('pressed twice it moves once, under the name the cashier knows, also when it is refused again', async () => {
      const sale = await refusedLater('4e5f6a7b-key', { safeToRetry: true });
      const moved = (await Promise.all([retryFailed(sale.idempotencyKey), retryFailed(sale.idempotencyKey)])).filter(Boolean);
      expect(moved).toHaveLength(1);
      expect(await listPending()).toEqual(moved);
      expect(saleRef(moved[0]!)).toBe('4E5F6A7B');
      post.mockRejectedValueOnce(refusal({ safeToRetry: true }));
      await replayAll();
      const [again] = await listFailed();
      expect(saleRef(again!)).toBe('4E5F6A7B');
      post.mockResolvedValueOnce(answer('INV-22'));
      expect(await retryAndSyncFailed(again!)).toEqual({ status: 'ok' });
      expect(new Set(post.mock.calls.map(keyOf)).size).toBe(2);
    });

    it('leaves the list when its cart has it back: it cannot be sold from both', async () => {
      const sale = await refusedLater('key-23', { safeToRetry: true });
      useCartStore.setState({ idempotencyKey: 'key-23', operationPending: true });
      await expect(recoverSaleOperation('key-23')).rejects.toThrow('Credit limit exceeded');
      expect(useCartStore.getState().operationPending).toBe(false);
      expect(useCartStore.getState().idempotencyKey).not.toBe('key-23');
      expect(await listFailed()).toEqual([]);
      expect(await retryAndSyncFailed(sale)).toEqual({ status: 'busy' });
      expect(post).not.toHaveBeenCalled();
    });

    it('a manager approved it: the approval does not go along under another key, the server asks for a new one', async () => {
      const token = (call: any[]) => call[1].approvalToken;
      const approvedThenRefused = async (key: string, refused: object) => {
        post.mockResolvedValueOnce({ data: { approvalToken: 'grant' } }).mockRejectedValueOnce(new Error('Network Error'));
        await submitSaleOperation('/pos/checkout', { overrideById: 'm1', overridePin: '1234' }, key).catch(() => undefined);
        post.mockRejectedValueOnce(refused);
        await replayAll();
        expect(token(post.mock.calls.at(-1)!)).toBe('grant');
        return (await listFailed())[0];
      };
      const sale = await approvedThenRefused('key-24', refusal({ safeToRetry: true }));
      post.mockReset();
      post.mockResolvedValueOnce(answer('INV-24'));
      expect(await retryAndSyncFailed(sale!)).toEqual({ status: 'ok' });
      expect(post.mock.calls[0]![1]).toEqual({ overrideById: 'm1', occurredAt: expect.any(String) });
      // It waited longer than the approval holds: for review, instead of being refused every 15 seconds for good.
      const over = Object.assign(new Error('HTTP 403'), { response: { status: 403, data: { message: 'Manager approval expired or does not match this operation' } } });
      expect(await approvedThenRefused('key-25', over)).toMatchObject({ idempotencyKey: 'key-25', httpStatus: 403 });
      expect(await listPending()).toEqual([]);
      await discardFailed('key-25');
    });

    it('a sale nobody approved stays queued while whoever is signed in may not send it', async () => {
      post.mockRejectedValueOnce(new Error('Network Error'));
      await submitSaleOperation('/pos/checkout', {}, 'key-26').catch(() => undefined);
      post.mockRejectedValueOnce(Object.assign(new Error('HTTP 403'), { response: { status: 403, data: { message: 'Missing permission: pos:checkout' } } }));
      expect((await replayAll()).map((s) => s.idempotencyKey)).toEqual(['key-26']);
      post.mockResolvedValueOnce(answer('INV-26'));
      expect(await replayAll()).toEqual([]);
    });
  });

  describe('a cart that waits for the answer to its payment', () => {
    const says = (status: number, data: object) => Object.assign(new Error(`HTTP ${status}`), { response: { status, data } });
    const TAKEN = says(400, { message: 'No open tab to settle on this table' });
    /** Paid at a table; the answer is lost and the cart stays until there is one. */
    const waiting = async (key: string) => {
      useCartStore.setState({ idempotencyKey: key, operationPending: false, tableId: 't1', lines: [{ lineId: 'l1', name: 'Coffee', quantity: 1, unitPrice: 6_500, discountPercent: 0 } as any] });
      post.mockRejectedValueOnce(new Error('Network Error'));
      await submitSaleOperation('/pos/tabs/t1/settle', { cashSessionId: 's1', expectedTotal: 6_500 }, key).catch(() => undefined);
      expect(useCartStore.getState().operationPending).toBe(true);
      post.mockReset();
    };
    const free = (key: string) => {
      expect(useCartStore.getState()).toMatchObject({ operationPending: false, lines: [], tableId: undefined });
      expect(useCartStore.getState().idempotencyKey).not.toBe(key);
    };

    it('is free once the server refuses it for good: the payment waits in the review, as something of it may be booked', async () => {
      await waiting('key-40');
      post.mockRejectedValueOnce(TAKEN);
      await expect(recoverSaleOperation('key-40')).rejects.toMatchObject({ inReview: true, response: { status: 400 } });
      free('key-40');
      expect(await listPending()).toEqual([]);
      expect(await listFailed()).toMatchObject([{ idempotencyKey: 'key-40', httpStatus: 400, lastError: 'No open tab to settle on this table' }]);
      post.mockResolvedValueOnce(answer('INV-40'));
      expect(await retryAndSyncFailed((await listFailed())[0]!)).toEqual({ status: 'ok' });
      expect(post.mock.calls.at(-1)![2].headers['Idempotency-Key']).toBe('key-40'); // the same payment, should it be booked already
    });

    it('is free as well when the background sender was the one the server told', async () => {
      await waiting('key-41');
      post.mockRejectedValueOnce(TAKEN);
      await replayAll();
      expect(useCartStore.getState().operationPending).toBe(true);
      await expect(recoverSaleOperation('key-41')).rejects.toMatchObject({ inReview: true, message: 'No open tab to settle on this table' });
      expect(post).toHaveBeenCalledTimes(1); // it was put back into the queue here, and went round for ever
      free('key-41');
      expect((await listFailed()).map((s) => s.idempotencyKey)).toEqual(['key-41']);
      await discardFailed('key-41');
    });

    it('goes on waiting while the server works on it, or cannot say', async () => {
      await waiting('key-42');
      for (const answered of [says(409, { code: 'OPERATION_PENDING' }), says(500, {}), says(401, {}), new Error('Network Error')]) {
        post.mockRejectedValueOnce(answered);
        await expect(recoverSaleOperation('key-42')).rejects.toBe(answered);
        expect(useCartStore.getState()).toMatchObject({ operationPending: true, idempotencyKey: 'key-42', tableId: 't1' });
      }
      expect(await listFailed()).toEqual([]);
      post.mockResolvedValueOnce(answer('INV-42'));
      expect(await recoverSaleOperation('key-42')).toEqual({ invoiceNumber: 'INV-42' });
    });

    it('keeps its items when the server says that nothing was booked', async () => {
      await waiting('key-43');
      post.mockRejectedValueOnce(says(400, { message: 'The saved order changed. Review it before paying.', safeToRetry: true }));
      await expect(recoverSaleOperation('key-43')).rejects.not.toMatchObject({ inReview: true });
      expect(useCartStore.getState()).toMatchObject({ operationPending: false, tableId: 't1', lines: [{ name: 'Coffee' }] });
      expect([await listPending(), await listFailed()]).toEqual([[], []]); // in the review as well, it could be sold twice
    });
  });

  it('signed out while paying: nothing was booked, and the cashier finds the cart again and can take the payment', async () => {
    useCartStore.setState({ idempotencyKey: 'key-50', operationPending: false, lines: [{ lineId: 'l1', name: 'Gin', quantity: 1, unitPrice: 45_000, discountPercent: 0 } as any] });
    post.mockImplementationOnce(async () => {
      useAuthStore.setState({ user: null }); // the session could not be renewed
      throw Object.assign(new Error('HTTP 401'), { response: { status: 401, data: { message: 'Authentication required' } } });
    });
    await expect(submitSaleOperation('/pos/checkout', { cashSessionId: 's1' }, 'key-50')).rejects.toMatchObject({ response: { status: 401 } });
    expect(useCartStore.getState().lines).toEqual([]); // put away with its cashier
    expect(toast.warning).toHaveBeenCalledWith(expect.stringMatching(/not paid yet/), expect.anything());
    useAuthStore.setState({ user: { id: 'u1' } as any });
    expect(useCartStore.getState()).toMatchObject({ operationPending: false, lines: [{ name: 'Gin' }] });
    expect(useCartStore.getState().idempotencyKey).not.toBe('key-50');
    expect([await listPending(), await listFailed()]).toEqual([[], []]);
    useCartStore.getState().clear();
  });

  it('a payment this device has no record of frees the cart under the same key', async () => {
    useCartStore.setState({ idempotencyKey: 'key-13', operationPending: true });
    await expect(recoverSaleOperation('key-13')).rejects.toThrow(/original operation is missing/);
    expect(useCartStore.getState()).toMatchObject({ idempotencyKey: 'key-13', operationPending: false });
  });

  it('storage that did not open is asked again by the next payment', async () => {
    vi.resetModules();
    const fresh = await import('../offline-queue');
    (await import('@/stores/auth.store')).useAuthStore.setState({ organization: { id: 'org' } as any, user: { id: 'u1' } as any });
    vi.spyOn(indexedDB, 'open').mockImplementationOnce(() => {
      const request: any = { error: new DOMException('busy', 'UnknownError') };
      queueMicrotask(() => request.onerror());
      return request;
    });
    await expect(fresh.submitSaleOperation('/pos/checkout', { lines: [] }, 'key-14')).rejects.toThrow(/could not keep the payment/);
    post.mockResolvedValueOnce(answer('INV-14'));
    expect(await fresh.submitSaleOperation('/pos/checkout', { lines: [] }, 'key-14')).toEqual({ invoiceNumber: 'INV-14' });
  });

  it('a refused sale is given up only once the server has it on record, and no PIN of the sale goes along', async () => {
    const sale: any = { idempotencyKey: 'key-50', endpoint: '/pos/checkout', createdAt: 0, failedAt: 1, lastError: 'Shift is closed',
      payload: { cashSessionId: 's1', overridePin: '1234', tenders: [{ method: 'cash', amount: 500 }] } };
    await new Promise<void>((resolve) => {
      const open = indexedDB.open('pos-offline-queue');
      open.onsuccess = () => {
        const t = open.result.transaction('failed-sales', 'readwrite');
        t.objectStore('failed-sales').put(sale);
        t.oncomplete = () => { open.result.close(); resolve(); };
      };
    });
    const by = { managerId: 'm1', pin: '4826' };
    post.mockRejectedValueOnce(new Error('Network Error'));
    await expect(giveUpFailed(sale, by, 'Test')).rejects.toThrow('Network Error');
    expect((await stored('failed-sales')).map((s) => s.idempotencyKey)).toContain('key-50');
    post.mockResolvedValueOnce({ data: {} });
    await giveUpFailed(sale, by, 'Test');
    const [url, body] = post.mock.calls.at(-1)!;
    expect(url).toBe('/pos/override/discard-refused-sale');
    expect(body).toMatchObject({ operationKey: 'key-50', reason: 'Test', managerId: 'm1', pin: '4826', amount: 500, refusal: 'Shift is closed' });
    expect(JSON.stringify(body.sale)).not.toContain('1234');
    expect((await stored('failed-sales')).map((s) => s.idempotencyKey)).not.toContain('key-50');
  });

  it('finished sales leave the device after a week', async () => {
    const now = Date.now();
    post.mockResolvedValue(answer('INV-4'));
    await submitSaleOperation('/pos/checkout', { lines: [] }, 'key-4');
    vi.spyOn(Date, 'now').mockReturnValue(now + 8 * 24 * 3_600_000);
    await submitSaleOperation('/pos/checkout', { lines: [] }, 'key-5');
    await vi.waitFor(async () => expect((await stored('completed-sales')).map((s) => s.idempotencyKey)).toEqual(['key-5']));
  });
});
