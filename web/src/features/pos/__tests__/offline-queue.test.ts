import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const post = vi.hoisted(() => vi.fn());
vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));
vi.mock('idb-keyval', () => ({ get: vi.fn(async () => undefined), set: vi.fn(async () => undefined), del: vi.fn(async () => undefined) }));
vi.mock('@/lib/api', async (original) => ({ ...(await original<object>()), api: { post } }));
// No registered sync device: sales wait in the till's own queue.
vi.mock('../pos-sync', () => ({ offlineOp: async () => undefined, routePosWrite: async (_e: string, body: unknown) => body }));

import { useAuthStore } from '@/stores/auth.store';
import { listFailed, listPending, replayAll, submitSaleOperation } from '../offline-queue';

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
    expect(await replayAll()).toEqual([]);
    expect(post).toHaveBeenCalledTimes(1);
    server.done(answer('INV-1'));
    expect(await paying).toEqual({ invoiceNumber: 'INV-1' });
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

  it('a device that cannot keep the payment says so, and nothing is sent', async () => {
    vi.spyOn(IDBObjectStore.prototype, 'add').mockImplementation(function (this: IDBObjectStore) {
      this.transaction.abort();
      return undefined as never;
    });
    await expect(submitSaleOperation('/pos/checkout', { lines: [] }, 'key-6')).rejects.toThrow('Could not preserve payment');
    expect(post).not.toHaveBeenCalled();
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
