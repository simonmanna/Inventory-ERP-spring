/**
 * #112 review (POS remediation W5) — coordinate a service-worker update across every open tab.
 *
 * Activating a waiting worker (SKIP_WAITING) switches EVERY tab of the origin to the new build, and each tab reloads
 * on `controllerchange`. So one tab may not decide alone: it asks the other tabs first (BroadcastChannel), and any tab
 * mid-sale vetoes. A tab that is switched anyway (e.g. "Update now" elsewhere) defers its own reload until it is safe.
 *
 * Pages from before W5 never post SKIP_WAITING. The worker therefore waits only while an update-aware page is open,
 * which such pages prove by refreshing a timestamp in Cache Storage (shared by pages and the worker).
 */

/** The part of BroadcastChannel this uses (a fake in tests). */
export interface UpdateChannel {
  onmessage: ((e: MessageEvent) => any) | null;
  postMessage(data: any): void;
}

export const CHANNEL_NAME = 'erp-sw-update';
export const AWARE_CACHE = 'erp-sw-meta';
export const AWARE_KEY = '/__sw-update-aware';
/** An awareness stamp older than this counts as "no aware page open" (background tabs run timers slowly). */
export const AWARE_FRESH_MS = 10 * 60 * 1000;

/** Answer other tabs' "may we update?" with a veto while this tab is mid-sale. */
export function answerUpdateQueries(channel: UpdateChannel, localSafe: () => boolean): void {
  channel.onmessage = (e) => {
    if (e.data?.type === 'query' && !localSafe()) channel.postMessage({ type: 'veto', id: e.data.id });
  };
}

/** Ask every other tab; resolves true when none vetoed within {@code timeoutMs}. */
export function askOtherTabs(channel: UpdateChannel, timeoutMs = 750): Promise<boolean> {
  const id = Math.random().toString(36).slice(2);
  return new Promise((resolve) => {
    let vetoed = false;
    const previous = channel.onmessage;
    channel.onmessage = (e) => {
      if (e.data?.type === 'veto' && e.data.id === id) vetoed = true;
      previous?.(e);
    };
    channel.postMessage({ type: 'query', id });
    setTimeout(() => {
      channel.onmessage = previous;
      resolve(!vetoed);
    }, timeoutMs);
  });
}

/** Reload now if safe, otherwise as soon as it becomes safe (checked every {@code intervalMs}). */
export function reloadWhenSafe(localSafe: () => boolean, reload: () => void, intervalMs = 2000): void {
  if (localSafe()) {
    reload();
    return;
  }
  const timer = setInterval(() => {
    if (localSafe()) {
      clearInterval(timer);
      reload();
    }
  }, intervalMs);
}

/** Install-time decision of a new worker: wait only while an update-aware page is open. */
export function shouldSkipWaitingOnInstall(openWindows: number, awareStamp: number | null, now: number): boolean {
  if (openWindows === 0) return true;
  return awareStamp == null || now - awareStamp > AWARE_FRESH_MS;
}

/** Page side: refresh the awareness stamp. */
export async function stampUpdateAware(now = Date.now()): Promise<void> {
  if (typeof caches === 'undefined') return;
  const cache = await caches.open(AWARE_CACHE);
  await cache.put(AWARE_KEY, new Response(String(now)));
}

/** Worker side: the last awareness stamp, or null. */
export async function readUpdateAware(): Promise<number | null> {
  if (typeof caches === 'undefined') return null;
  const hit = await (await caches.open(AWARE_CACHE)).match(AWARE_KEY);
  if (!hit) return null;
  const n = Number(await hit.text());
  return Number.isFinite(n) ? n : null;
}
