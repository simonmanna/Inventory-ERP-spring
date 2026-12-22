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
 * - An open window holds it back too: after a payment the cart is empty but the receipt is still to be printed, and a
 *   reload would throw away a cash count or a return that is being entered.
 * - #112 review: the decision covers every tab (lib/sw-coordination.ts) — any tab mid-sale vetoes, and a tab switched
 *   anyway reloads only once its sale is over. The page also stamps "update-aware" so a new worker knows to wait.
 * - When the new worker takes control, reload once so the cashier runs code that matches the server.
 */
import { toast } from 'sonner';
import { useCartStore } from '@/features/pos/cart.store';
import { tx } from '@/lib/i18n/tx';
import {
  CHANNEL_NAME,
  answerUpdateQueries,
  askOtherTabs,
  reloadWhenSafe,
  stampUpdateAware,
} from '@/lib/sw-coordination';

/** May the page reload onto a new build right now? */
export function safeToApplyUpdate(state: { pathname: string; cartLines: number; operationPending: boolean; windowOpen?: boolean }): boolean {
  if (state.operationPending || state.windowOpen) return false;
  if (!state.pathname.startsWith('/pos')) return true;
  return state.cartLines === 0;
}

export function installServiceWorkerUpdater() {
  if (typeof navigator === 'undefined' || !('serviceWorker' in navigator)) return;

  let refreshing = false;
  let hadController = Boolean(navigator.serviceWorker.controller);
  let toasted = false;
  let asking = false;

  /** Is THIS tab between sales? */
  const localSafe = () => {
    const cart = useCartStore.getState();
    return safeToApplyUpdate({ pathname: window.location.pathname, cartLines: cart.lines.length,
      operationPending: cart.operationPending, windowOpen: !!document.querySelector('[role="dialog"], [role="alertdialog"]') });
  };
  const channel = typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel(CHANNEL_NAME) : null;
  if (channel) answerUpdateQueries(channel, localSafe);
  const stamp = () => void stampUpdateAware().catch(() => { /* storage unavailable: the worker just won't wait */ });
  stamp();

  navigator.serviceWorker.addEventListener('controllerchange', () => {
    // A first-ever install also claims clients; only reload for real updates — and never mid-sale (another tab may
    // have activated the new build).
    if (hadController && !refreshing) {
      refreshing = true;
      reloadWhenSafe(localSafe, () => window.location.reload());
    }
    hadController = true;
  });

  const activate = (worker: ServiceWorker | null | undefined) => worker?.postMessage({ type: 'SKIP_WAITING' });

  void navigator.serviceWorker.ready.then((registration) => {
    const check = () => void registration.update().catch(() => { /* offline till: next tick retries */ });
    window.setInterval(check, 30 * 60 * 1000);
    window.addEventListener('focus', () => { stamp(); check(); });
    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'visible') check();
    });

    window.setInterval(async () => {
      stamp();
      const waiting = registration.waiting;
      if (!waiting || !hadController || asking) return;
      if (localSafe()) {
        asking = true;
        try {
          if (!channel || await askOtherTabs(channel)) activate(registration.waiting);
        } finally {
          asking = false;
        }
      } else if (!toasted) {
        toasted = true;
        toast.info(window.location.pathname.startsWith('/pos') ? tx('An update is ready — it installs after this sale.')
          : tx('An update is ready — it installs when you close this window.'), {
          duration: 15_000,
          action: { label: tx('Update now'), onClick: () => activate(registration.waiting) },
        });
      }
    }, 15_000);
  });
}
