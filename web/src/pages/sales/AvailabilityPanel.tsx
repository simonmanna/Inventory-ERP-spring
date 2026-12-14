import { toast } from 'sonner';
import { PackageCheck, PackageX, RefreshCw } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { useAuthStore } from '@/stores/auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { atpApi, useOrderAtp, useSalesMutation, type SalesOrder } from '@/features/sales/api';
import { isCovered } from './delivery/delivery-view';

/** Stock availability, reservations and incoming supply per order line (ADR-S011 S4): content of the Availability row of the Deliveries tab. */
export function AvailabilityPanel({ order }: { order: SalesOrder }) {
  const open = order.status === 'confirmed';
  const { data } = useOrderAtp(order.id, order.status !== 'cancelled');
  const canReserve = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.orderConfirm));
  const reserve = useSalesMutation(atpApi.reserve);
  if (!data?.lines.length) return null;
  return (
    <div className="space-y-2 text-sm">
      <ul className="divide-y rounded-lg border">
        {data.lines.map((l) => {
          const desc = order.lines?.find((x) => x.id === l.lineId)?.description ?? '';
          const full = isCovered(l);
          return (
            <li key={l.lineId} className="flex flex-wrap items-center gap-x-4 gap-y-0.5 px-3 py-2">
              <p className="flex min-w-0 flex-1 basis-48 items-center gap-1.5 font-medium">{full ? <PackageCheck className="h-4 w-4 text-emerald-600" /> : <PackageX className="h-4 w-4 text-rose-600" />}{desc}</p>
              <p className="text-xs text-muted-foreground">{tx('Open')} {l.quantity} · {tx('reserved')} {l.reserved ?? 0} · {tx('free now')} {l.availableNow}</p>
              {l.shortage > 0 && <p className="text-xs text-rose-700">{tx('Short')} {l.shortage}{l.earliestDate ? ` · ${tx('full by')} ${date(l.earliestDate)}` : ` · ${tx('no supply planned')}`}</p>}
              {l.promiseAtRisk && <p className="text-xs font-medium text-rose-700">{tx('Promised date at risk')}</p>}
              {(l.pegs ?? []).map((p) => <p key={p.supplyNumber} className="text-xs text-muted-foreground">↳ {p.supplyNumber}: {p.quantity} {p.expectedDate ? date(p.expectedDate) : ''}</p>)}
            </li>
          );
        })}
      </ul>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-[11px] text-muted-foreground">{!data.production.connected && tx('Production supply is not connected yet: promises use stock and purchases only.')}</p>
        {open && canReserve && (
          <Button size="sm" variant="outline" className="h-7 text-xs" disabled={reserve.isPending} onClick={() => reserve.mutate(order.id, {
            onSuccess: (r) => toast.success(`${tx('Reserved')} ${r.reserved} · ${tx('backorder')} ${r.backorder}`),
            onError: (e) => toast.error(apiErrorMessage(e, tx('Could not reserve'))),
          })}><RefreshCw className="mr-1 h-3.5 w-3.5" />{tx('Re-plan')}</Button>
        )}
      </div>
    </div>
  );
}
