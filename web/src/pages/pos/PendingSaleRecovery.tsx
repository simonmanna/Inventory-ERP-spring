import { useEffect, useRef } from 'react';
import { useCartStore } from '@/features/pos/cart.store';
import { isBeingPaid, recoverSaleOperation } from '@/features/pos/offline-queue';
import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import { recoveredSale, type RecoveredSale } from '@/features/pos/payment-rules';

/** Grace period before retrying: a normal settle is still in flight by then. */
const RETRY_AFTER_MS = 10_000;

/**
 * Silent recovery for a payment whose response never arrived. `operationPending`
 * is raised for every settle while its request is in flight, so no banner is
 * shown — if it is still pending after the grace period, the saved original
 * operation is replayed under its idempotency key (the server returns the
 * committed sale instead of charging twice) until it confirms.
 *
 * POS readiness W2b: the confirmed sale is handed to the till (`onRecovered`) so its receipt opens and can be
 * printed. Before, a payment confirmed after a reload only showed a toast and the cashier had to look the receipt up.
 *
 * `onSetAside`: the server refused it for good without saying that nothing was booked. It is in the review now and the
 * cart is empty: the till goes on to the next customer instead of asking for ever.
 */
export function PendingSaleRecovery({ onRecovered, onSetAside }: {
  onRecovered?: (sale: RecoveredSale) => void;
  onSetAside?: () => void;
} = {}) {
  const pending = useCartStore((s) => s.operationPending);
  const handler = useRef({ onRecovered, onSetAside });
  handler.current = { onRecovered, onSetAside };
  useEffect(() => {
    if (!pending) return;
    let stopped = false;
    let timer: ReturnType<typeof setTimeout>;
    const attempt = async () => {
      const { operationPending, idempotencyKey: key } = useCartStore.getState();
      if (stopped || !operationPending) return;
      // The till itself still waits for the answer, and finishes the sale with it.
      if (isBeingPaid(key)) { timer = setTimeout(attempt, RETRY_AFTER_MS); return; }
      try {
        const result = await recoverSaleOperation(key);
        // The answer lifts `operationPending`, so `stopped` is up by now: what counts is that this is still that cart.
        if (useCartStore.getState().idempotencyKey !== key) return;
        useCartStore.getState().clear();
        const sale = recoveredSale(result);
        if (sale && handler.current.onRecovered) {
          toast.success(tx('Payment confirmed: {{v1}}. Its receipt is open.', { v1: sale.invoiceNumber ?? sale.invoiceId ?? '' }));
          handler.current.onRecovered(sale);
        } else {
          toast.success(tx('Confirmed {{v1}}. Receipt is available in Sales.', { v1: result.invoiceNumber ?? result.invoiceId }));
        }
      } catch (e: any) {
        const cart = useCartStore.getState();
        if (e?.inReview) {
          toast.error(tx('The server refused this payment ({{reason}}). It is kept under Rejected offline sales: try it again there, or discard it if no money was taken.',
            { reason: e.response?.data?.message || e.message }), { duration: 15_000 });
          handler.current.onSetAside?.();
          return;
        }
        // Nothing was booked, or nothing on this device tells what was sent: the cart is free again. Say why, once.
        if (e?.response?.data?.safeToRetry || (cart.idempotencyKey === key && !cart.operationPending)) {
          toast.error(e.response?.data?.message || e.message, { duration: 10_000 });
        } else if (!stopped) timer = setTimeout(attempt, RETRY_AFTER_MS);
      }
    };
    timer = setTimeout(attempt, RETRY_AFTER_MS);
    return () => { stopped = true; clearTimeout(timer); };
  }, [pending]);
  return null;
}
