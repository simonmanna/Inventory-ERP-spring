/**
 * ADR-S083 — a registered browser sends what waits on it from every page of the office app. An open till sends by itself
 * (`usePosSync`), so this stays off on its page. Nothing is loaded in a browser that was never registered.
 */
import { useEffect } from 'react';
import { wasRegistered } from '@/lib/offline/storage';
import { dbName } from '@/lib/offline/store';

export function useDeviceAutoSync(organizationId: string | undefined, onTill: boolean): void {
  useEffect(() => {
    if (!organizationId || onTill || typeof indexedDB === 'undefined' || !wasRegistered(dbName(organizationId))) return;
    let stop: (() => void) | undefined;
    let left = false;
    void (async () => {
      const [{ startAutoSync, syncEngineFor }, { listPending }] = await Promise.all([
        import('@/lib/offline/web'), import('./offline-queue'),
      ]);
      const engine = syncEngineFor(organizationId);
      if (left || !(await engine.device()) || left) return;
      // Payments the till sent without getting an answer go first, and only the till may finish them (its cashier's rights).
      stop = startAutoSync(engine, { hold: async () => (await listPending()).length > 0 });
    })().catch(() => undefined);
    return () => { left = true; stop?.(); };
  }, [organizationId, onTill]);
}
