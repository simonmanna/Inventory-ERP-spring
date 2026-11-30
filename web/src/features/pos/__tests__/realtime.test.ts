import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { QueryClient } from '@tanstack/react-query';

const post = vi.fn();
vi.mock('@/lib/api', () => ({
  api: { post: (...a: unknown[]) => post(...a) },
  getApiBaseUrl: () => '/api/v1',
}));
vi.mock('sonner', () => ({ toast: { success: vi.fn() } }));
vi.mock('@/features/pos/pos-session', () => ({ getPosToken: () => 'POS' }));
vi.mock('@/stores/auth.store', () => ({ useAuthStore: { getState: () => ({ accessToken: 'ACCESS' }) } }));

import { applySignal, backoffMs, listeningOf, openTicketStream, streamUrl } from '../realtime';

class FakeEventSource {
  static all: FakeEventSource[] = [];
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onerror: (() => void) | null = null;
  closed = false;
  constructor(public url: string) { FakeEventSource.all.push(this); }
  close() { this.closed = true; }
}

// ADR-S097: tickets instead of tokens in the URL, a fresh ticket per reconnect, resync after reconnect.
describe('POS realtime client', () => {
  beforeEach(() => {
    FakeEventSource.all = [];
    (globalThis as any).EventSource = FakeEventSource;
    post.mockReset();
    vi.useFakeTimers();
  });
  afterEach(() => vi.useRealTimers());

  it('uses the ticket and never the access token when the API issues tickets', () => {
    const url = streamUrl('/pos/events/stream', 'T1', { branchId: 'B1' });
    expect(url).toContain('ticket=T1');
    expect(url).toContain('branchId=B1');
    expect(url).not.toContain('access_token');
  });

  it('falls back to the legacy query tokens on an older API (C5)', () => {
    const url = streamUrl('/pos/tables/stream', null);
    expect(url).toContain('access_token=ACCESS');
    expect(url).toContain('pos_token=POS');
  });

  it('backs off 1 s, 2 s, 4 s … up to 30 s', () => {
    expect([0, 1, 2, 10].map(backoffMs)).toEqual([1000, 2000, 4000, 30000]);
  });

  it('reconnects with a NEW ticket after an error and resyncs', async () => {
    post.mockResolvedValueOnce({ data: { ticket: 'A' } }).mockResolvedValueOnce({ data: { ticket: 'B' } });
    const onReconnect = vi.fn();
    const states: boolean[] = [];
    const h = openTicketStream('/pos/events/stream', {}, { onMessage: () => {}, onReconnect, onState: (s) => states.push(s) });
    await vi.waitFor(() => expect(FakeEventSource.all).toHaveLength(1));
    const first = FakeEventSource.all[0];
    expect(first.url).toContain('ticket=A');
    first.onopen?.();
    first.onerror?.();
    expect(first.closed).toBe(true);
    await vi.advanceTimersByTimeAsync(1000);
    await vi.waitFor(() => expect(FakeEventSource.all).toHaveLength(2));
    const second = FakeEventSource.all[1];
    expect(second.url).toContain('ticket=B');
    second.onopen?.();
    expect(onReconnect).toHaveBeenCalledTimes(1);
    expect(states).toEqual([true, false, true]);
    h.close();
    expect(second.closed).toBe(true);
  });

  it('a 404 on the ticket route uses the legacy URL', async () => {
    post.mockRejectedValueOnce({ response: { status: 404 } });
    const h = openTicketStream('/pos/tables/stream', {}, { onMessage: () => {} });
    await vi.waitFor(() => expect(FakeEventSource.all).toHaveLength(1));
    expect(FakeEventSource.all[0].url).toContain('access_token=ACCESS');
    h.close();
  });

  // #110 review: a tables-only role cannot hold a ticket; it keeps the legacy stream, quietly and without retrying.
  it('a 403 on the ticket route uses the legacy URL on the tables stream, without a toast', async () => {
    post.mockRejectedValueOnce({ response: { status: 403 } });
    const h = openTicketStream('/pos/tables/stream', {}, { onMessage: () => {} });
    await vi.waitFor(() => expect(FakeEventSource.all).toHaveLength(1));
    expect(FakeEventSource.all[0].url).toContain('access_token=ACCESS');
    expect(post.mock.calls[0][2]).toMatchObject({ silentForbidden: true });
    h.close();
  });

  it('without a ticket the events stream stops instead of retrying forever', async () => {
    post.mockRejectedValue({ response: { status: 403 } });
    const states: boolean[] = [];
    const h = openTicketStream('/pos/events/stream', {}, { onMessage: () => {}, onState: (s) => states.push(s) });
    await vi.advanceTimersByTimeAsync(120_000);
    expect(FakeEventSource.all).toHaveLength(0);
    expect(post).toHaveBeenCalledTimes(1);
    expect(states).toEqual([false]);
    h.close();
  });

  it('a replica that lost LISTEN reports listening=false, so screens poll fast', () => {
    expect(listeningOf({ type: 'hello', listening: false })).toBe(false);
    expect(listeningOf({ type: 'status', listening: true })).toBe(true);
    expect(listeningOf({ type: 'signal', kind: 'order' })).toBeNull();
  });

  it('signals invalidate the matching queries; a kitchen "ready" names the order for the waiter', () => {
    const qc = new QueryClient();
    const spy = vi.spyOn(qc, 'invalidateQueries');
    expect(applySignal(qc, { type: 'signal', kind: 'print', id: 'j' })).toBeNull();
    expect(spy).toHaveBeenCalledWith({ queryKey: ['pos-print-health'] });
    spy.mockClear();
    const text = applySignal(qc, { type: 'signal', kind: 'kitchen', status: 'ready', label: 'T5' }, { readyToasts: true });
    expect(text).toContain('T5');
    expect(spy).toHaveBeenCalledWith({ queryKey: ['pos-kds-tickets'] });
    expect(applySignal(qc, { type: 'signal', kind: 'kitchen', status: 'preparing' }, { readyToasts: true })).toBeNull();
    spy.mockClear();
    applySignal(qc, { type: 'signal', kind: 'resync' });
    expect(spy.mock.calls.length).toBeGreaterThan(5);
    expect(applySignal(qc, { type: 'hello', kind: 'hello' })).toBeNull();
  });
});
