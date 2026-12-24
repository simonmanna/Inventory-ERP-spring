/** What the till says about a sale waiting on the device or refused by the server: its name, its worth, how sending it went. */
import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import type { QueuedSale, ReplayOutcome } from './offline-queue';

type Waiting = Pick<QueuedSale, 'endpoint' | 'payload'>;

export function waitingLabel(op: Waiting): string {
  const ep: string = op.endpoint ?? '/pos/checkout';
  if (/checkout$|\/orders\/[^/]+\/settle$/.test(ep)) return tx('Sale payment');
  if (/settle$/.test(ep)) return tx('Table settlement');
  if (/refund$/.test(ep)) return tx('Refund');
  if (/items$/.test(ep)) return tx('Kitchen round');
  if (/payments$/.test(ep)) return tx('Credit collection');
  if (/write-off$/.test(ep)) return tx('Write-off');
  return ep.replace(/^\/+|\/+$/g, '') || tx('Operation');
}

/** A sale on account has no payment in it: its total is what counts. */
export function waitingAmount(op: Waiting): number | null {
  const tenders = op.payload?.tenders;
  if (Array.isArray(tenders) && tenders.length > 0) {
    return tenders.reduce((s: number, t: any) => s + (Number(t?.amount) || 0), 0);
  }
  for (const k of ['amount', 'grossAmount', 'totalAmount', 'expectedTotal']) {
    const n = Number(op.payload?.[k]);
    if (Number.isFinite(n) && n > 0) return n;
  }
  return null;
}

/** Says how sending it by hand went. `again`: it had been refused before. */
export function tellOutcome(outcome: ReplayOutcome, again: boolean): void {
  switch (outcome.status) {
    case 'ok': toast.success(tx('Payment synced')); break;
    case 'rejected':
      toast.info(again ? tx('The server rejected it again — see the reason in the list.') : tx('The server rejected it — review it in the list.'));
      break;
    case 'identity':
      toast.warning(tx('This payment was queued under a different organization — it cannot be synced from this sign-in.'));
      break;
    case 'stuck': toast.error(tx('Could not reach the server. The payment stays queued.')); break;
    case 'busy': break; // the window that sends it says so
  }
}
