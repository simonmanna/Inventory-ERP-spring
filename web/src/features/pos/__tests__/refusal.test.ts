import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const post = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));
vi.mock('idb-keyval', () => ({ get: vi.fn(async () => undefined), set: vi.fn(async () => undefined), del: vi.fn(async () => undefined) }));
vi.mock('@/lib/api', async (original) => ({ ...(await original<object>()), api: { post } }));
vi.mock('../pos-sync', () => ({ offlineOp: async () => undefined, routePosWrite: async (_e: string, body: unknown) => body }));

import { useAuthStore } from '@/stores/auth.store';
import { useCartStore } from '../cart.store';
import { pendingCashOperations, recoverCashOperation, submitCashOperation } from '../cash-operation';
import { listFailed, listPending, submitSaleOperation } from '../offline-queue';
import { nothingBooked, stillRunning } from '../refusal';

const refused = (status: number, data: object = {}) => Object.assign(new Error(`HTTP ${status}`), { response: { status, data } });
const HANDOVER = '/pos/shift/handover';

describe('a money request the server turned down', () => {
  beforeEach(() => {
    const kept = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      get length() { return kept.size; }, key: (i: number) => [...kept.keys()][i] ?? null,
      getItem: (k: string) => kept.get(k) ?? null, setItem: (k: string, v: string) => { kept.set(k, v); }, removeItem: (k: string) => { kept.delete(k); },
    });
    useAuthStore.setState({ organization: { id: 'org' } as any, user: { id: 'u1' } as any });
    post.mockReset();
  });
  afterEach(() => { vi.unstubAllGlobals(); });

  it('is over when a check before the booking stopped its first attempt, and open in every other case', () => {
    for (const status of [401, 402, 403, 429]) {
      expect(nothingBooked(refused(status), true)).toBe(true);
      expect(nothingBooked(refused(status), false)).toBe(false);
    }
    expect(nothingBooked(refused(400, { safeToRetry: true }), false)).toBe(true);
    const neverSent = Object.assign(refused(503), { needsConnection: true }); // the back office without a connection
    expect([nothingBooked(neverSent, true), nothingBooked(neverSent, false)]).toEqual([true, false]);
    for (const e of [refused(400), refused(409, { code: 'OPERATION_PENDING' }), refused(502), new Error('Network Error')]) {
      expect(nothingBooked(e, true)).toBe(false);
    }
  });

  it('is told apart from one that is still running', () => {
    expect(stillRunning(refused(409, { code: 'OPERATION_PENDING' }))).toBe(true);
    expect(stillRunning(refused(409, { message: "Idempotency-Key 'k' is being processed concurrently; retry shortly" }))).toBe(true);
    for (const e of [refused(409, { message: 'This needs a connection.' }), refused(400), new Error('Network Error'), null]) {
      expect(stillRunning(e)).toBe(false);
    }
  });

  it('a cashier who may not hand over can go on: nothing waits for confirmation', async () => {
    post.mockRejectedValueOnce(refused(403));
    await expect(submitCashOperation(HANDOVER, { closingCounted: 100 })).rejects.toThrow('HTTP 403');
    expect(pendingCashOperations()).toEqual([]);
    post.mockResolvedValueOnce({ data: { ok: true } });
    expect(await submitCashOperation(HANDOVER, { closingCounted: 120 })).toEqual({ ok: true });
  });

  it('an unanswered cash operation stays until it is known, whatever refuses the next attempt', async () => {
    post.mockRejectedValueOnce(new Error('Network Error'));
    await expect(submitCashOperation(HANDOVER, { closingCounted: 100 })).rejects.toThrow('Network Error');
    post.mockRejectedValueOnce(refused(401));
    await expect(submitCashOperation(HANDOVER, { closingCounted: 100 })).rejects.toThrow('HTTP 401');
    // the windows of the till show `response.data.message`: a reason kept elsewhere read as "Handover failed"
    await expect(submitCashOperation(HANDOVER, { closingCounted: 120 })).rejects.toMatchObject({
      response: { data: { message: expect.stringMatching(/awaiting confirmation/) } },
    });
    expect(pendingCashOperations()).toHaveLength(1);
    post.mockResolvedValueOnce({ data: { ok: true } });
    expect(await recoverCashOperation(pendingCashOperations()[0].slot)).toEqual({ ok: true });
    expect(pendingCashOperations()).toEqual([]);
  });

  it('a payment stopped by the licence or a limit gives the cart back; one without an answer keeps it', async () => {
    useCartStore.setState({ idempotencyKey: 'k1', operationPending: false });
    post.mockRejectedValueOnce(refused(402));
    await expect(submitSaleOperation('/pos/checkout', { lines: [] }, 'k1')).rejects.toThrow('HTTP 402');
    expect(useCartStore.getState().operationPending).toBe(false);
    expect([...await listPending(), ...await listFailed()]).toEqual([]);
    const key = useCartStore.getState().idempotencyKey;
    post.mockRejectedValueOnce(new Error('Network Error'));
    await expect(submitSaleOperation('/pos/checkout', { lines: [] }, key)).rejects.toThrow('Network Error');
    expect(useCartStore.getState().operationPending).toBe(true);
    expect(await listPending()).toHaveLength(1);
  });
});
