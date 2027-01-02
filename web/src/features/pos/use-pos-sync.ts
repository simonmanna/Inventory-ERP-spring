/**
 * ADR-S083 O2 — keeps a registered POS device in sync while a terminal is open.
 *
 * Each pass first finishes REST attempts that never got an answer (legacy write-ahead queue, same key and body), then
 * runs one engine pass (push ops, pull). That order keeps device order across the two paths: anything sent over REST
 * before the outage posts before the ops recorded during it. Passes run on mount, every 15 s, when the browser comes
 * back online and when the tab becomes visible.
 *
 * Back online with a cashier who signed in offline: they sign in with their PIN again, so later REST writes carry a
 * server-issued POS token.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import type { SyncEngine } from '@/lib/offline/engine';
import { offlineWindow } from '@/lib/offline/session';
import { checkStorage, requestPersistence } from '@/lib/offline/storage';
import { DEFAULT_POLICY, type OfflinePolicy, type SyncOp, type SyncStatus } from '@/lib/offline/types';
import { syncEngineFor } from '@/lib/offline/web';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { keepOfflineUntil } from './kept-shift';
import { replayAll } from './offline-queue';
import { usePosAuthStore } from './pos-auth.store';
import { posEngine } from './pos-sync';

export interface PosSyncState {
  registered: boolean;
  /** This browser was registered and its offline store is gone: whatever was waiting in it is lost. */
  storageLost: boolean;
  status: SyncStatus | null;
  ops: SyncOp[];
  syncNow: () => Promise<void>;
}

const PASS_MS = 15_000;

/** Was this browser registered before, and has the browser thrown its offline store away since? */
async function lostStorage(): Promise<boolean> {
  const org = useAuthStore.getState().organization?.id;
  if (!org || typeof indexedDB === 'undefined') return false;
  return checkStorage(syncEngineFor(org).store).then((h) => h.evicted).catch(() => false);
}

/** Note until when this till may sell on its own, so that its open shift survives a restart for as long. */
async function noteOfflineWindow(engine: SyncEngine, s: SyncStatus): Promise<void> {
  const org = useAuthStore.getState().organization?.id;
  if (!org) return;
  if (s.state === 'revoked' || s.state === 'unregistered') { keepOfflineUntil(org, null); return; }
  if (s.lastSyncAt === null) return;
  const policy = { ...DEFAULT_POLICY, ...(await engine.store.getMeta<OfflinePolicy>('offlinePolicy')) };
  const w = offlineWindow(s.lastSyncAt, policy, s.lastSyncAt);
  if (w.writable) keepOfflineUntil(org, w.expiresAt);
}

export function usePosSync(): PosSyncState {
  const qc = useQueryClient();
  const [engine, setEngine] = useState<SyncEngine | null>(null);
  const [status, setStatus] = useState<SyncStatus | null>(null);
  const [ops, setOps] = useState<SyncOp[]>([]);
  const [storageLost, setStorageLost] = useState(false);
  const running = useRef(false);

  useEffect(() => {
    let alive = true;
    void posEngine().then(async (e) => {
      // Asked again at every start: a browser may refuse at first and agree once the site is used daily.
      if (e) void requestPersistence();
      const lost = !e && await lostStorage();
      if (alive) { setEngine(e); setStorageLost(lost); }
    });
    return () => { alive = false; };
  }, []);

  const refreshOps = useCallback(async (e: SyncEngine) => {
    setOps(await e.store.listOps());
  }, []);

  const syncNow = useCallback(async () => {
    if (!engine || running.current) return;
    running.current = true;
    try {
      const before = (await engine.store.listOps(['queued', 'in_flight'])).length;
      await replayAll().catch(() => undefined);
      const s = await engine.sync();
      await refreshOps(engine);
      if (s?.state === 'idle') {
        if (before > 0) {
          qc.invalidateQueries({ queryKey: ['cash-session'] });
          qc.invalidateQueries({ queryKey: ['pos-orders'] });
        }
        if (usePosAuthStore.getState().user?.offline) {
          usePosAuthStore.setState({ user: null, error: null });
          toast.info(tx('The connection is back. Sign in with your PIN again.'));
        }
      }
    } finally {
      running.current = false;
    }
  }, [engine, qc, refreshOps]);

  useEffect(() => {
    if (!engine) return;
    const unsubscribe = engine.subscribe((s) => { setStatus(s); void refreshOps(engine); void noteOfflineWindow(engine, s).catch(() => undefined); });
    void syncNow();
    const timer = setInterval(() => void syncNow(), PASS_MS);
    const onOnline = () => void syncNow();
    const onVisible = () => { if (document.visibilityState === 'visible') void syncNow(); };
    window.addEventListener('online', onOnline);
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      unsubscribe();
      clearInterval(timer);
      window.removeEventListener('online', onOnline);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [engine, syncNow, refreshOps]);

  return { registered: !!engine, storageLost, status, ops, syncNow };
}
