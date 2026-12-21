import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { ShieldAlert } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ListPageHeader } from '@/components/list';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { Field } from '@/pages/crm/crm-ui';
import { useAuthStore } from '@/stores/auth.store';
import { useHeaderOptions } from './OrderHeaderFields';
import { LoadError } from '@/components/money/money-ui';

interface Held {
  productId: string; variantId: string | null; locationId: string; locationName: string; productName: string;
  sku: string | null; quantity: number; lastInAt: string | null; serialTracking?: boolean;
  /** Only for users who may see cost. */
  unitCost?: number; value?: number;
}
const th = 'px-3 py-2';

/** SF-26: goods the customer rejected at delivery, waiting in the sales quarantine: release them or scrap them. */
export function QuarantinePage() {
  const qc = useQueryClient();
  const qk = ['sales', 'quarantine'];
  const { data, isError, isFetching, refetch } = useQuery({ queryKey: qk, queryFn: async () => (await api.get<Held[]>('/sales/quarantine')).data });
  const canRelease = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.returnWrite));
  const canScrap = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.returnWriteOff));
  const [acting, setActing] = useState<{ row: Held; kind: 'release' | 'scrap' } | null>(null);
  return (
    <div className="space-y-4">
      <ListPageHeader icon={ShieldAlert} title={tx('Rejected goods')} description={tx('Goods the customer rejected at delivery wait here. Release them back to stock after checking them, or scrap them.')} />
      {isError && <LoadError message={tx('The rejected goods could not be loaded.')} onRetry={() => void refetch()} retrying={isFetching} />}
      <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
        <table className="w-full min-w-[720px] text-sm">
          <thead className="bg-muted/40 text-left text-xs font-semibold uppercase text-muted-foreground"><tr><th className={th}>{tx('Product')}</th><th className={th}>{tx('Location')}</th><th className={th}>{tx('Since')}</th><th className={`${th} text-right`}>{tx('Quantity')}</th><th className={`${th} text-right`}>{tx('Value')}</th><th /></tr></thead>
          <tbody>
            {(data ?? []).map((r) => (
              <tr key={`${r.productId}|${r.variantId ?? ''}|${r.locationId}`} className="border-t">
                <td className={`${th} font-medium`}>{r.productName}{r.sku && <span className="ml-1 text-xs text-muted-foreground">{r.sku}</span>}</td>
                <td className={th}>{r.locationName}</td>
                <td className={th}>{r.lastInAt ? date(r.lastInAt) : '—'}</td>
                <td className={`${th} text-right tabular-nums`}>{Number(r.quantity)}</td>
                <td className={`${th} text-right tabular-nums`}>{r.value == null ? '—' : money(r.value)}</td>
                <td className={`${th} whitespace-nowrap text-right`}>
                  {canRelease && <Button size="sm" variant="outline" onClick={() => setActing({ row: r, kind: 'release' })}>{tx('Release')}</Button>}{' '}
                  {canScrap && <Button size="sm" variant="outline" onClick={() => setActing({ row: r, kind: 'scrap' })}>{tx('Scrap')}</Button>}
                </td>
              </tr>
            ))}
            {data && !data.length && <tr><td colSpan={6} className="p-6 text-center text-muted-foreground">{tx('Nothing is waiting in quarantine.')}</td></tr>}
          </tbody>
        </table>
      </div>
      {acting && <ActDialog {...acting} onClose={() => setActing(null)} onDone={() => qc.invalidateQueries({ queryKey: qk })} />}
    </div>
  );
}

function ActDialog({ row, kind, onClose, onDone }: { row: Held; kind: 'release' | 'scrap'; onClose: () => void; onDone: () => void }) {
  const { locations } = useHeaderOptions();
  const targets = locations.filter((l) => l.id !== row.locationId && l.code !== 'SALES-QUARANTINE');
  const [qty, setQty] = useState(String(Number(row.quantity)));
  const [locationId, setLocationId] = useState('');
  const [notes, setNotes] = useState('');
  const [serialText, setSerialText] = useState('');
  const serials = serialText.split(/[\s,;]+/).filter(Boolean);
  const [busy, setBusy] = useState(false);
  const submit = () => {
    setBusy(true);
    idempotentPost(`/sales/quarantine/${kind}`, { productId: row.productId, variantId: row.variantId, fromLocationId: row.locationId, quantity: Number(qty), notes, ...(row.serialTracking ? { serialNumbers: serials } : {}), ...(kind === 'release' ? { locationId } : {}) })
      .then(() => { toast.success(kind === 'release' ? tx('Released to stock') : tx('Scrapped')); onDone(); onClose(); })
      .catch((e) => toast.error(apiErrorMessage(e, tx('Action failed'))))
      .finally(() => setBusy(false));
  };
  const ok = (!row.serialTracking || serials.length === Number(qty)) && Number(qty) > 0 && Number(qty) <= Number(row.quantity) && (kind === 'release' ? !!locationId : !!notes.trim());
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader><DialogTitle>{kind === 'release' ? tx('Release {{v1}}', { v1: row.productName }) : tx('Scrap {{v1}}', { v1: row.productName })}</DialogTitle></DialogHeader>
        <div className="space-y-3">
          <Field label={tx('Quantity')}><Input type="number" min={0} max={Number(row.quantity)} value={qty} onChange={(e) => setQty(e.target.value)} /></Field>
          {row.serialTracking && <Field label={`${tx('Serial numbers, comma separated')} (${serials.length}/${Number(qty) || 0})`}><Input value={serialText} onChange={(e) => setSerialText(e.target.value)} /></Field>}
          {kind === 'release' && (
            <Field label={tx('Back to location')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={locationId} onChange={(e) => setLocationId(e.target.value)}>
                <option value="">{tx('Choose…')}</option>
                {targets.map((l) => <option key={l.id} value={l.id}>{l.name ?? l.code}</option>)}
              </select>
            </Field>
          )}
          <Field label={kind === 'release' ? tx('Notes') : tx('Reason (required)')}><Input value={notes} maxLength={300} onChange={(e) => setNotes(e.target.value)} /></Field>
          {kind === 'scrap' && row.unitCost != null && <p className="text-xs text-muted-foreground">{tx('Scrapped goods are issued as waste at their cost ({{v1}} each).', { v1: money(row.unitCost) })}</p>}
        </div>
        <DialogFooter><Button variant="outline" onClick={onClose} disabled={busy}>{tx('Cancel')}</Button><Button disabled={busy || !ok} onClick={submit}>{kind === 'release' ? tx('Release') : tx('Scrap')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
