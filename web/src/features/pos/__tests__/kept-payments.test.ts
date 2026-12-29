import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const post = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));
vi.mock('idb-keyval', () => ({ get: vi.fn(async () => undefined), set: vi.fn(async () => undefined), del: vi.fn(async () => undefined) }));
vi.mock('@/lib/api', async (original) => ({ ...(await original<object>()), api: { post } }));
// No registered sync device: payments wait in the till's own queue.
vi.mock('../pos-sync', () => ({ offlineOp: async () => undefined, routePosWrite: async (_e: string, body: unknown) => body }));

import { useAuthStore } from '@/stores/auth.store';
import {
  blockingOperationsForSession, discardFailed, listFailed, listPending, pendingEntityOperationKey, recoverEntitySaleOperation,
  recoverSaleOperation, replayAll, retryAndSyncFailed, submitEntitySaleOperation, submitSaleOperation, unansweredEntityOperation,
} from '../offline-queue';

const answered = (...paymentIds: string[]) => ({ data: { paymentIds } });
const refused = (status: number, data: object) => Object.assign(new Error(`HTTP ${status}`), { response: { status, data } });
const headers = (n = -1) => post.mock.calls.at(n)![2].headers as Record<string, string>;
const SOLD_AT = 'X-Offline-Recorded-At';
/** The rate moved while the till had no connection; the server keeps its answer under the key of the sale. */
const rateChanged = () => refused(409, { code: 'TILL_RATE_CHANGED', message: 'The USD rate has changed', safeToRetry: true });

describe('payments the till had no answer to', () => {
  beforeEach(() => {
    const kept = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => kept.get(k) ?? null, setItem: (k: string, v: string) => { kept.set(k, v); }, removeItem: (k: string) => { kept.delete(k); },
    });
    useAuthStore.setState({ organization: { id: 'org' } as any, user: { id: 'u1' } as any });
    post.mockReset();
  });
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  /** Sold without a connection: the money is taken, the sale waits on the device. */
  const soldOffline = async (key: string, body: object = { cashSessionId: 's1' }) => {
    post.mockRejectedValueOnce(new Error('Network Error'));
    await submitSaleOperation('/pos/checkout', body, key).catch(() => undefined);
    const sale = (await listPending()).find((s) => s.idempotencyKey === key)!;
    expect(headers()[SOLD_AT]).toBeUndefined(); // the first attempt: the cashier still has the customer at the till
    return sale;
  };

  it('say when the money changed hands, whoever sends them again', async () => {
    const one = await soldOffline('kp-1');
    post.mockResolvedValueOnce(answered('p1'));
    await recoverSaleOperation('kp-1'); // the till, asking for its own cart
    expect(headers()).toEqual({ 'Idempotency-Key': 'kp-1', [SOLD_AT]: new Date(one.createdAt).toISOString() });
    const two = await soldOffline('kp-2');
    post.mockResolvedValueOnce(answered('p2'));
    await replayAll();
    expect(headers()).toEqual({ 'Idempotency-Key': 'kp-2', [SOLD_AT]: new Date(two.createdAt).toISOString() });
  });

  it('go to the review when the server refuses them for good, and out again under a new key', async () => {
    const sale = await soldOffline('kp-3');
    post.mockRejectedValueOnce(rateChanged());
    expect(await replayAll()).toEqual([]); // not every 15 seconds for good: the server would repeat its answer
    const [held] = await listFailed();
    expect(held).toMatchObject({ idempotencyKey: 'kp-3', httpStatus: 409, lastError: 'The USD rate has changed' });
    post.mockResolvedValueOnce(answered('p3'));
    expect(await retryAndSyncFailed(held!)).toEqual({ status: 'ok' });
    expect(headers()['Idempotency-Key']).not.toBe('kp-3');
    expect(headers()[SOLD_AT]).toBe(new Date(sale.createdAt).toISOString());
  });

  it('stay queued while the server still works on them', async () => {
    await soldOffline('kp-4');
    post.mockRejectedValueOnce(refused(409, { code: 'OPERATION_PENDING', message: 'Being processed' }));
    expect((await replayAll()).map((s) => s.idempotencyKey)).toEqual(['kp-4']);
    expect(await listFailed()).toEqual([]);
    post.mockResolvedValueOnce(answered('p4'));
    expect(await replayAll()).toEqual([]);
  });

  it('are named at the close of their shift, a refused one too: its money is in the drawer', async () => {
    await soldOffline('kp-5', { cashSessionId: 's5' });
    post.mockRejectedValueOnce(rateChanged());
    await replayAll();
    await soldOffline('kp-6', { cashSessionId: 's5' });
    await soldOffline('kp-7', { cashSessionId: 'another' });
    expect((await blockingOperationsForSession('s5')).map((s) => s.idempotencyKey).sort()).toEqual(['kp-5', 'kp-6']);
    await discardFailed('kp-5');
    post.mockResolvedValue(answered('p6'));
    await replayAll();
    expect(await blockingOperationsForSession('s5')).toEqual([]);
  });

  describe('on a credit bill', () => {
    const part = (amount: number) => ({ cashSessionId: 's1', allowPartial: true, change: undefined, tenders: [{ method: 'cash', amount }] });
    const bill = (id: string) => `/pos/invoices/${id}/payments`;
    /** The first part got no answer; its key, which its window keeps. */
    const firstPart = async (route: string): Promise<string> => {
      post.mockRejectedValueOnce(new Error('Network Error'));
      const error = await submitEntitySaleOperation(route, part(20_000), null).catch((e) => e);
      expect(error.operationKey).toBe(headers()['Idempotency-Key']);
      expect(pendingEntityOperationKey(route)).toBe(error.operationKey);
      return error.operationKey;
    };

    it('the next part is a payment of its own once the first one was sent in the background', async () => {
      const first = await firstPart(bill('b1'));
      post.mockResolvedValueOnce(answered('part-1'));
      await replayAll();
      post.mockClear();
      expect(await unansweredEntityOperation(bill('b1'))).toBeNull(); // the window opens for the next part, of the same amount
      expect(pendingEntityOperationKey(bill('b1'))).toBeNull();
      post.mockResolvedValueOnce(answered('part-2'));
      expect(await submitEntitySaleOperation(bill('b1'), part(20_000), null)).toEqual({ paymentIds: ['part-2'] });
      expect(post).toHaveBeenCalledTimes(1);
      expect(headers()['Idempotency-Key']).not.toBe(first);
    });

    it('the next part is not taken while the first one has no answer, however alike they are', async () => {
      const first = await firstPart(bill('b0'));
      post.mockClear();
      expect(await unansweredEntityOperation(bill('b0'))).toMatchObject({ payload: { tenders: part(20_000).tenders }, createdAt: expect.any(Number) });
      for (const amount of [20_000, 30_000]) { // it was opened before, so it does not know: "received", and never booked
        await expect(submitEntitySaleOperation(bill('b0'), part(amount), null)).rejects.toThrow(/has no answer yet/);
      }
      expect(post).not.toHaveBeenCalled();
      expect(pendingEntityOperationKey(bill('b0'))).toBe(first);
      post.mockResolvedValueOnce(answered('part-1'));
      expect(await recoverEntitySaleOperation(bill('b0'))).toEqual({ paymentIds: ['part-1'] }); // asked for first
      expect(headers()['Idempotency-Key']).toBe(first);
      post.mockResolvedValueOnce(answered('part-2'));
      expect(await submitEntitySaleOperation(bill('b0'), part(20_000), null)).toEqual({ paymentIds: ['part-2'] });
      expect(headers()['Idempotency-Key']).not.toBe(first);
    });

    it('in a window that stayed open, the same amounts are the same payment, and others are not taken for it', async () => {
      const tried = await firstPart(bill('b2'));
      post.mockResolvedValueOnce(answered('part-1'));
      await replayAll();
      post.mockClear();
      expect(await submitEntitySaleOperation(bill('b2'), part(20_000), tried)).toEqual({ paymentIds: ['part-1'] }); // tried again
      await unansweredEntityOperation(bill('b2')); // another window on the bill opened meanwhile
      expect(await submitEntitySaleOperation(bill('b2'), part(20_000), tried)).toEqual({ paymentIds: ['part-1'] }); // never twice
      // What a manager was asked about is for the question only: it makes no other payment of it.
      expect(await submitEntitySaleOperation(bill('b2'), { ...part(20_000), _approvedKind: 'discount' }, tried)).toEqual({ paymentIds: ['part-1'] });
      const other = await firstPart(bill('b3'));
      post.mockResolvedValueOnce(answered('part-1'));
      await replayAll();
      post.mockClear();
      const error = await submitEntitySaleOperation(bill('b3'), part(30_000), other).catch((e) => e);
      expect(error.message).toMatch(/has been saved in the meantime/);
      expect(post).not.toHaveBeenCalled(); // the 30,000 were not said to be received either
      post.mockResolvedValueOnce(answered('part-2'));
      expect(await submitEntitySaleOperation(bill('b3'), part(30_000), error.operationKey ?? null)).toEqual({ paymentIds: ['part-2'] });
    });

    it('a refused one that is sent again from the review is still the payment its window asks for', async () => {
      await firstPart(bill('b4'));
      post.mockRejectedValueOnce(rateChanged());
      await replayAll();
      const [held] = await listFailed();
      post.mockRejectedValueOnce(new Error('Network Error'));
      expect((await retryAndSyncFailed(held!)).status).toBe('stuck');
      const [waiting] = await listPending();
      expect(waiting!.idempotencyKey).not.toBe(held!.idempotencyKey);
      expect(pendingEntityOperationKey(bill('b4'))).toBe(waiting!.idempotencyKey);
      post.mockResolvedValueOnce(answered('part-1'));
      expect(await recoverEntitySaleOperation(bill('b4'))).toEqual({ paymentIds: ['part-1'] });
      expect(pendingEntityOperationKey(bill('b4'))).toBeNull();
    });

    it('one that its window tried again and that was refused is not in the review as well: it could be taken twice', async () => {
      const tried = await firstPart(bill('b6'));
      post.mockRejectedValueOnce(rateChanged());
      await expect(submitEntitySaleOperation(bill('b6'), part(20_000), tried)).rejects.toThrow();
      expect([await listFailed(), await listPending(), pendingEntityOperationKey(bill('b6'))]).toEqual([[], [], null]);
    });

    it('one that was discarded does not keep its window waiting', async () => {
      await firstPart(bill('b5'));
      post.mockRejectedValueOnce(rateChanged());
      await replayAll();
      expect(await unansweredEntityOperation(bill('b5'))).not.toBeNull();
      await discardFailed((await listFailed())[0]!.idempotencyKey);
      expect(await unansweredEntityOperation(bill('b5'))).toBeNull();
      expect(pendingEntityOperationKey(bill('b5'))).toBeNull();
    });
  });
});
