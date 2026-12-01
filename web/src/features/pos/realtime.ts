// ADR-S097 — POS live updates. Streams open with a one-time ticket (POST /pos/stream-ticket) instead of the access
// token in the URL; every reconnect fetches a fresh ticket, backs off, and resyncs (signals sent while disconnected are
// lost). Signals carry no state: they only say "this kind of record changed", and the hook invalidates the matching
// queries so screens refetch from the API. Polling stays as the fallback, slower while the stream is healthy.
import { useEffect, useSyncExternalStore } from 'react';
import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { api, getApiBaseUrl } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';
import { getPosToken } from '@/features/pos/pos-session';
import { tx } from '@/lib/i18n/tx';

export interface PosSignal {
  type: 'signal' | 'hello' | 'status';
  /** hello / status: false while the replica has lost its LISTEN connection (signals are not arriving). */
  listening?: boolean;
  kind: string;
  id?: string | null;
  branchId?: string | null;
  status?: string;
  label?: string;
  orderId?: string | null;
  station?: string | null;
  at?: number;
}

/**
 * A ticket for one stream connect; null when the API predates tickets (404) or the user may not hold one (403, e.g. a
 * tables-only role) — then the legacy query token is used on the streams that still accept it.
 */
export async function fetchStreamTicket(ticketPath = '/pos/stream-ticket'): Promise<string | null> {
  try {
    const res = await api.post<{ ticket: string }>(ticketPath, {}, { silentForbidden: true } as any);
    return res.data?.ticket ?? null;
  } catch (e: any) {
    const status = e?.response?.status;
    if (status === 404 || status === 403) return null;
    throw e;
  }
}

/** Streams that accept the legacy access_token when no ticket can be had; others need a ticket (ADR-S097 §4). */
export const LEGACY_TOKEN_STREAMS = ['/pos/tables/stream', '/pos/kds/stream', '/communication/stream'];

/** Build the stream URL: ticket when available, else the legacy access_token / pos_token query (older API, C5). */
export function streamUrl(path: string, ticket: string | null, params: Record<string, string | undefined> = {}): string {
  const origin = typeof window !== 'undefined' ? window.location.origin : 'http://localhost';
  const url = new URL(`${getApiBaseUrl()}${path}`, origin);
  if (ticket) {
    url.searchParams.set('ticket', ticket);
  } else {
    const token = useAuthStore.getState().accessToken;
    if (token) url.searchParams.set('access_token', token);
    const pos = getPosToken();
    if (pos) url.searchParams.set('pos_token', pos);
  }
  for (const [k, v] of Object.entries(params)) if (v) url.searchParams.set(k, v);
  return url.toString();
}

/** Reconnect delay: 1 s, 2 s, 4 s … capped at 30 s. */
export function backoffMs(attempt: number): number {
  return Math.min(30_000, 1000 * 2 ** Math.max(0, attempt));
}

export interface StreamHandle { close(): void }

/**
 * Open an SSE stream that re-authenticates on every reconnect. `onMessage` gets each parsed `data:` payload;
 * `onReconnect` runs after every connect but the first (resync point). `onState` reports connected / disconnected.
 */
export function openTicketStream(
  path: string,
  params: Record<string, string | undefined>,
  handlers: { onMessage: (msg: any) => void; onReconnect?: () => void; onState?: (connected: boolean) => void },
  /** AI-2: another module's ticket route (e.g. `/loss-prevention/stream-ticket`). */
  ticketPath?: string,
): StreamHandle {
  let es: EventSource | null = null;
  let closed = false;
  let attempt = 0;
  let opened = 0;
  let timer: ReturnType<typeof setTimeout> | null = null;

  const schedule = () => {
    if (closed) return;
    timer = setTimeout(connect, backoffMs(attempt++));
  };

  const connect = async () => {
    if (closed) return;
    let ticket: string | null;
    try {
      ticket = await fetchStreamTicket(ticketPath);
    } catch {
      handlers.onState?.(false);
      schedule();
      return;
    }
    if (closed) return;
    if (!ticket && !LEGACY_TOKEN_STREAMS.includes(path)) {
      // No ticket and no legacy fallback on this stream: stop (polling stays on) instead of retrying forever.
      handlers.onState?.(false);
      return;
    }
    es = new EventSource(streamUrl(path, ticket, params));
    es.onopen = () => {
      attempt = 0;
      handlers.onState?.(true);
      if (opened++ > 0) handlers.onReconnect?.();
    };
    es.onmessage = (evt) => {
      try { handlers.onMessage(JSON.parse(evt.data)); } catch { /* malformed — ignore */ }
    };
    es.onerror = () => {
      // A ticket is single-use: never let EventSource retry with the same URL — reconnect with a new ticket.
      es?.close();
      es = null;
      handlers.onState?.(false);
      schedule();
    };
  };

  connect();
  return {
    close() {
      closed = true;
      if (timer) clearTimeout(timer);
      es?.close();
      handlers.onState?.(false);
    },
  };
}

// ── connection state shared by screens (slower polling while connected) ──
let connected = false;
const listeners = new Set<() => void>();
function setConnected(v: boolean) {
  if (v === connected) return;
  connected = v;
  listeners.forEach((l) => l());
}
export function usePosRealtimeConnected(): boolean {
  return useSyncExternalStore((l) => { listeners.add(l); return () => listeners.delete(l); }, () => connected);
}

/** hello / status messages say whether the replica is receiving signals; null for any other message. */
export function listeningOf(msg: any): boolean | null {
  return (msg?.type === 'hello' || msg?.type === 'status') && typeof msg.listening === 'boolean' ? msg.listening : null;
}

/** Query keys refreshed for each signal kind. */
export const SIGNAL_KEYS: Record<string, string[][]> = {
  order: [['pos-orders'], ['pos-order'], ['pos-tab'], ['pos-tables']],
  table: [['pos-tables']],
  kitchen: [['pos-kds-tickets'], ['pos-kds-live'], ['pos-order'], ['pos-orders']],
  print: [['pos-print-health'], ['pos-print-jobs']],
};

const ALL_POS_PREFIXES = ['pos-orders', 'pos-order', 'pos-tab', 'pos-tables', 'pos-kds-tickets', 'pos-kds-live',
  'pos-print-health', 'pos-print-jobs', 'pos-holds'];

/** Apply one signal to the query cache; returns the toast text for a ready ticket (or null). */
export function applySignal(qc: QueryClient, msg: PosSignal, opts: { readyToasts?: boolean } = {}): string | null {
  if (msg?.type !== 'signal') return null;
  if (msg.kind === 'resync') {
    ALL_POS_PREFIXES.forEach((k) => qc.invalidateQueries({ queryKey: [k] }));
    return null;
  }
  (SIGNAL_KEYS[msg.kind] ?? []).forEach((key) => qc.invalidateQueries({ queryKey: key }));
  if (opts.readyToasts && msg.kind === 'kitchen' && msg.status === 'ready') {
    return msg.label ? tx('Ready: {{label}}', { label: msg.label }) : tx('An order is ready');
  }
  return null;
}

/**
 * Subscribe a screen to POS change signals (terminal, floor, KDS). `branchId` limits signals to one branch
 * (cloud with many branches); `readyToasts` shows the waiter a "Ready" toast when the kitchen bumps a ticket.
 */
export function usePosSignals(opts: { branchId?: string | null; readyToasts?: boolean; enabled?: boolean } = {}) {
  const qc = useQueryClient();
  const { branchId, readyToasts = false, enabled = true } = opts;
  useEffect(() => {
    if (!enabled || !useAuthStore.getState().accessToken) return;
    const handle = openTicketStream('/pos/events/stream', { branchId: branchId ?? undefined }, {
      onMessage: (msg) => {
        // A replica that lost its LISTEN connection says so: poll at the fast rate until it is back.
        const listening = listeningOf(msg);
        if (listening !== null) setConnected(listening);
        const text = applySignal(qc, msg, { readyToasts });
        if (text) toast.success(text);
      },
      onReconnect: () => applySignal(qc, { type: 'signal', kind: 'resync' }),
      onState: (up) => { if (!up) setConnected(false); },
    });
    return () => handle.close();
  }, [qc, branchId, readyToasts, enabled]);
}
