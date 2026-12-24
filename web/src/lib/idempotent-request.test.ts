import { beforeEach, describe, expect, it, vi } from 'vitest';

const { request } = vi.hoisted(() => ({ request: vi.fn() }));
vi.mock('@/lib/api', () => ({ api: { request } }));
vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));

import { idempotencyOf, idempotentPost } from './idempotent-request';

const URL = '/inventory/direct-stock/in';
const body = { locationId: 'L1', items: [{ productId: 'P1', quantity: 5 }] };
const keys = () => request.mock.calls.map((c) => c[0].headers['Idempotency-Key'] as string);

const lostAnswer = () => new Error('Network Error');
/** What `lib/api.ts` raises while the server is unreachable: the request never left the browser. */
const refusedOffline = () => Object.assign(new Error('Needs connection'), {
  needsConnection: true,
  response: { status: 503, data: { statusCode: 503, code: 'NEEDS_CONNECTION', message: 'Needs connection' } },
});
const answered = (status: number, data: object = {}) =>
  Object.assign(new Error(String(status)), { response: { status, data: { statusCode: status, ...data } } });

describe('idempotentPost', () => {
  beforeEach(() => {
    request.mockReset();
    const m = new Map<string, string>();
    vi.stubGlobal('window', {
      sessionStorage: {
        getItem: (k: string) => m.get(k) ?? null,
        setItem: (k: string, v: string) => { m.set(k, v); },
        removeItem: (k: string) => { m.delete(k); },
      },
    });
  });

  it('keeps the key over a lost answer and an offline refusal, so the stock is posted once', async () => {
    request.mockRejectedValueOnce(lostAnswer()).mockRejectedValueOnce(refusedOffline())
      .mockResolvedValueOnce({ data: { code: 'DSI-00001' } });
    await expect(idempotentPost(URL, body)).rejects.toThrow();
    await expect(idempotentPost(URL, body)).rejects.toThrow();
    await expect(idempotentPost(URL, body)).resolves.toEqual({ code: 'DSI-00001' });
    expect(new Set(keys()).size).toBe(1);
  });

  it('never offers a fresh attempt when an earlier answer was lost, even after an offline refusal', async () => {
    request.mockRejectedValueOnce(lostAnswer()).mockRejectedValueOnce(refusedOffline())
      .mockRejectedValueOnce(answered(409, { code: 'OPERATION_PENDING' }));
    await expect(idempotentPost(URL, body)).rejects.toThrow();
    await expect(idempotentPost(URL, body)).rejects.toThrow();
    const pending = await idempotentPost(URL, body).catch((e) => e);
    expect(idempotencyOf(pending)?.outcome).toBe('pending');
    expect(idempotencyOf(pending)?.startFreshAttempt).toBeUndefined();
  });

  it('keeps the key over a server error', async () => {
    request.mockRejectedValueOnce(answered(500)).mockResolvedValueOnce({ data: {} });
    await expect(idempotentPost(URL, body)).rejects.toThrow();
    await idempotentPost(URL, body);
    expect(new Set(keys()).size).toBe(1);
  });

  it('uses a new key after a refusal, a success, and for other content', async () => {
    request.mockRejectedValueOnce(answered(400)).mockResolvedValue({ data: {} });
    await expect(idempotentPost(URL, body)).rejects.toThrow();
    await idempotentPost(URL, body);
    await idempotentPost(URL, body);
    await idempotentPost(URL, { ...body, locationId: 'L2' });
    expect(new Set(keys()).size).toBe(4);
  });
});
