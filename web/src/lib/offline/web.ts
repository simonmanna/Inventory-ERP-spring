/**
 * ADR-S083 O1 — browser wiring of the sync engine: one engine per organization, device registration through the
 * admin's session, and automatic passes.
 */
import { api, getApiBaseUrl } from '@/lib/api';
import { wipeQueryCache } from '@/lib/query-client';
import { SyncEngine } from './engine';
import { requestPersistence } from './storage';
import { SyncStore } from './store';
import { ALL_SCOPES, SALES_SCOPES, WAREHOUSE_SCOPES } from './types';
import { FetchTransport } from './transport';

const engines = new Map<string, SyncEngine>();

export function syncEngineFor(organizationId: string): SyncEngine {
  let e = engines.get(organizationId);
  if (!e) {
    e = new SyncEngine({
      store: SyncStore.forOrganization(organizationId),
      transport: new FetchTransport(getApiBaseUrl()),
      // Everything a pull without `scopes` returns, plus the warehouse (O4) and field-sales (O5) scopes (ADR-S083).
      scopes: [...ALL_SCOPES, ...WAREHOUSE_SCOPES, ...SALES_SCOPES],
    });
    engines.set(organizationId, e);
    // ADR-S083 S2/S3: a revoked device keeps no cached data either.
    e.subscribe((s) => {
      if (s.state === 'revoked') void wipeQueryCache();
    });
  }
  return e;
}

/**
 * Register this browser as a sync device (`POST /sync/devices/register`, needs `organization:update`) and keep its
 * token in the encrypted vault. Asks for persistent storage so the outbox is not evicted under storage pressure.
 */
export async function registerThisBrowser(organizationId: string, name: string, branchId?: string): Promise<void> {
  const body: Record<string, unknown> = { name, platform: 'web' };
  if (branchId) body.branchId = branchId;
  const { data } = await api.post<{ id: string; deviceToken: string; prefix?: string }>('/sync/devices/register', body);
  await syncEngineFor(organizationId).adopt({ id: data.id, name, organizationId, prefix: data.prefix }, data.deviceToken);
  await requestPersistence();
}

export interface AutoSyncOptions {
  intervalMs?: number;
  /** Ask the server for changes at least this often, also with nothing to send: it keeps the offline window fresh. */
  staleMs?: number;
  /** Answers true while something else has to be sent first; the pass then waits for the next round. */
  hold?: () => Promise<boolean>;
}

/**
 * Send what waits on this device from any page, not only from an open till: work recorded on the warehouse tablet or
 * the field sales page would otherwise stay here until somebody records something else. Looks at once, when the
 * connection returns, when the tab becomes visible and every `intervalMs`, and runs a pass only when something waits
 * or the last one is older than `staleMs`. Returns a stop function.
 */
export function startAutoSync(engine: SyncEngine, opts: AutoSyncOptions = {}): () => void {
  const { intervalMs = 30_000, staleMs = 5 * 60_000, hold } = opts;
  let running = false;
  const run = async () => {
    if (running) return;
    running = true;
    try {
      const waiting = (await engine.store.listOps(['queued', 'in_flight'])).length > 0;
      const last = (await engine.store.getMeta<number>('lastSyncAt')) ?? 0;
      if (!waiting && Date.now() - last < staleMs) return;
      if (await hold?.()) return;
      await engine.sync();
    } catch {
      /* the next round tries again */
    } finally {
      running = false;
    }
  };
  const look = () => void run();
  const onVisible = () => {
    if (document.visibilityState === 'visible') look();
  };
  window.addEventListener('online', look);
  document.addEventListener('visibilitychange', onVisible);
  const interval = setInterval(look, intervalMs);
  look();
  return () => {
    window.removeEventListener('online', look);
    document.removeEventListener('visibilitychange', onVisible);
    clearInterval(interval);
  };
}
