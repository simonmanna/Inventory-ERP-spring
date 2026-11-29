/**
 * Keep the till on the latest deployed build — without reloading it in the middle of a sale.
 *
 * The browser only checks the service worker for updates on navigation. A register tab that stays open for days
 * (which is exactly how a till is used) would otherwise keep running an old bundle indefinitely, even after a fix
 * ships: a stuck-payment incident (Sept 27) happened precisely this way.
 *
 * - Poll `registration.update()` every 30 minutes and whenever the window regains focus / becomes visible.
 * - POS remediation W5: a new worker installs and WAITS (src/sw.ts). The page lets it take over only when it is safe —
 *   not on a POS screen, or on a POS screen with an empty cart and no payment in flight — checked every 15 s, so a till
 *   updates between sales within seconds instead of mid-payment. "Update now" in the toast forces it.
 * - When the new worker takes control, reload once so the cashier runs code that matches the server.
 */
import { toast } from 'sonner';
import { useCartStore } from '@/features/pos/cart.store';

/** May the page reload onto a new build right now? */
export function safeToApplyUpdate(state: { pathname: string; cartLines: number; operationPending: boolean }): boolean {
  if (state.operationPending) return false;
  if (!state.pathname.startsWith('/pos')) return true;
  return state.cartLines === 0;
}

export function installServiceWorkerUpdater() {
  if (typeof navigator === 'undefined' || !('serviceWorker' in navigator)) return;

  let refreshing = false;
  let hadController = Boolean(navigator.serviceWorker.controller);
  let toasted = false;

  navigator.serviceWorker.addEventListener('controllerchange', () => {
    // A first-ever install also claims clients; only reload for real updates.
    if (hadController && !refreshing) {
      refreshing = true;
      window.location.reload();
    }
    hadController = true;
  });

  const activate = (worker: ServiceWorker | null | undefined) => worker?.postMessage({ type: 'SKIP_WAITING' });

  void navigator.serviceWorker.ready.then((registration) => {
    const check = () => void registration.update().catch(() => { /* offline till: next tick retries */ });
    window.setInterval(check, 30 * 60 * 1000);
    window.addEventListener('focus', check);
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'visible') check();
    });

    window.setInterval(() => {
      const waiting = registration.waiting;
      if (!waiting || !hadController) return;
      const cart = useCartStore.getState();
      if (safeToApplyUpdate({ pathname: window.location.pathname, cartLines: cart.lines.length,
        operationPending: cart.operationPending })) {
        activate(waiting);
      } else if (!toasted) {
        toasted = true;
        toast.info('An update is ready — it installs after this sale.', {
          duration: 15_000,
          action: { label: 'Update now', onClick: () => activate(registration.waiting) },
        });
      }
    }, 15_000);
  });
}
