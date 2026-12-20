import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';

interface TimelineRow {
  at: string; source: 'audit' | 'event'; entity: string; entityId: string; action: string;
  actorName: string | null; detail: unknown; status: string | null; error: string | null;
}

const ENTITY: Record<string, string> = {
  SalesOrder: 'Order', Document: 'Invoice / credit note', SalesReturn: 'Return', CustomerDeposit: 'Advance payment',
  Invoice: 'Invoice', invoice: 'Invoice', document: 'Document', Payment: 'Receipt', payment: 'Receipt', fleet: 'Delivery',
};

/** SF-19: every audited change of the order and of its documents, and the events it received, newest first. */
export function OrderTimeline({ orderId }: { orderId: string }) {
  const { data } = useQuery({
    queryKey: ['sales', 'order-timeline', orderId],
    queryFn: async () => (await api.get<TimelineRow[]>(`/sales/orders/${orderId}/timeline`)).data,
  });
  if (!data?.length) return null;
  return (
    <div className="rounded-xl border bg-card p-4 text-sm shadow-sm lg:col-span-2">
      <h2 className="mb-2 font-semibold">{tx('Activity')}</h2>
      <ol className="max-h-96 space-y-1.5 overflow-y-auto">
        {data.map((r, i) => (
          <li key={i} className="flex flex-wrap items-baseline gap-x-2 border-b pb-1.5 last:border-0">
            <span className="w-36 shrink-0 text-xs tabular-nums text-muted-foreground">{dateTime(r.at)}</span>
            <span className="font-medium">{tx(ENTITY[r.entity] ?? r.entity)}</span>
            <span>{r.action}</span>
            {r.actorName && <span className="text-muted-foreground">· {r.actorName}</span>}
            {r.status === 'failed' && <span className="rounded bg-red-100 px-1.5 text-xs text-red-800 dark:bg-red-900/40 dark:text-red-200" title={r.error ?? ''}>{tx('update failed, retried automatically')}</span>}
            {r.detail != null && r.source === 'audit' && (
              <span className="min-w-0 basis-full truncate pl-[9.5rem] text-xs text-muted-foreground" title={JSON.stringify(r.detail)}>{JSON.stringify(r.detail)}</span>
            )}
          </li>
        ))}
      </ol>
    </div>
  );
}

interface Redeliverable { lineId: string; description: string; lost: number; credited: number; sentAgain: number; redeliverable: number }

/** SF-26: units lost on a delivery (damaged, short) and not credited can be sent again on this order. */
export function SendAgainPanel({ orderId, canWrite }: { orderId: string; canWrite: boolean }) {
  const qc = useQueryClient();
  const qk = ['sales', 'order-redeliverable', orderId];
  const { data } = useQuery({ queryKey: qk, queryFn: async () => (await api.get<Redeliverable[]>(`/sales/orders/${orderId}/redeliverable`)).data });
  const [qty, setQty] = useState<Record<string, string>>({});
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState<string | null>(null);
  if (!data?.length) return null;
  const send = (l: Redeliverable) => {
    setBusy(l.lineId);
    idempotentPost(`/sales/orders/${orderId}/redeliver`, { lineId: l.lineId, quantity: Number(qty[l.lineId] || l.redeliverable), reason })
      .then(() => { toast.success(tx('Added back to the delivery plan')); qc.invalidateQueries({ queryKey: ['sales'] }); })
      .catch((e) => toast.error(apiErrorMessage(e, tx('Action failed'))))
      .finally(() => setBusy(null));
  };
  return (
    <div className="rounded-lg border p-3 text-sm">
      <h4 className="mb-1 font-semibold">{tx('Lost on delivery')}</h4>
      <p className="mb-2 text-xs text-muted-foreground">{tx('Damaged or short units that were not credited can be sent again on this order.')}</p>
      <table className="w-full text-sm">
        <thead className="text-left text-xs text-muted-foreground"><tr><th className="py-1">{tx('Line')}</th><th className="text-right">{tx('Lost')}</th><th className="text-right">{tx('Credited')}</th><th className="text-right">{tx('Sent again')}</th><th /></tr></thead>
        <tbody>
          {data.map((l) => (
            <tr key={l.lineId} className="border-t">
              <td className="py-1.5">{l.description}</td>
              <td className="text-right tabular-nums">{l.lost}</td>
              <td className="text-right tabular-nums">{l.credited}</td>
              <td className="text-right tabular-nums">{l.sentAgain}</td>
              <td className="whitespace-nowrap pl-2 text-right">
                {canWrite && l.redeliverable > 0 && (
                  <span className="inline-flex items-center gap-1">
                    <Input className="h-8 w-20" type="number" min={0} max={l.redeliverable} placeholder={String(l.redeliverable)} value={qty[l.lineId] ?? ''} onChange={(e) => setQty({ ...qty, [l.lineId]: e.target.value })} />
                    <Button size="sm" variant="outline" disabled={busy === l.lineId || !reason.trim()} onClick={() => send(l)}>{tx('Send again')}</Button>
                  </span>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {canWrite && data.some((l) => l.redeliverable > 0) && (
        <Input className="mt-2" placeholder={tx('Reason (required)')} value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} />
      )}
    </div>
  );
}
