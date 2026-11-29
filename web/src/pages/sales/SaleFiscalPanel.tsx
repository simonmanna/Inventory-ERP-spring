import { useState } from 'react';
import { toast } from 'sonner';
import { RefreshCw } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { useAuthStore } from '@/stores/auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useSalesMutation, type FiscalOperation, type SalesOrder } from '@/features/sales/api';
import {
  FISCAL_OPEN, FISCAL_OPERATION_LABEL, FISCAL_STATUS_LABEL, fiscalDocumentNumber, saleFiscalApi, useSaleFiscal,
} from '@/features/sales/sale-fiscal-api';
import { Field } from '@/pages/crm/crm-ui';

const P = PERMISSIONS.sales;
const pill = 'inline-flex items-center rounded-full px-2 py-0.5 text-xs font-medium';
const select = 'h-9 w-full rounded-md border bg-background px-2 text-sm';

/**
 * The sale's fiscal operations (ADR-S094 §5.5, C4b): each invoice and credit note of the sale. Open operations can be
 * sent again; an outcome the provider cannot report is reconciled by hand.
 */
export function FiscalPanel({ order: o, hideEmpty }: { order: SalesOrder; hideEmpty?: boolean }) {
  const has = useAuthStore((s) => s.hasPermission);
  const { data, isLoading } = useSaleFiscal(o.id);
  const retry = useSalesMutation(saleFiscalApi.retryFiscal);
  const [resolving, setResolving] = useState<FiscalOperation | null>(null);
  const canResolve = has(P.invoiceCreate);
  const ops = data ?? [];
  const open = ops.some((d) => d.status === 'pending' || d.status === 'sent' || d.status === 'unknown');
  if (hideEmpty && !isLoading && ops.length === 0) return null;
  return (
    <section className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h3 className="flex items-center gap-2 text-sm font-semibold">{tx('Fiscal registration')}</h3>
        {open && <Button size="sm" variant="outline" disabled={retry.isPending} onClick={() => retry.mutate(o.id, { onSuccess: () => toast.success(tx('Sent again')), onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))) })}><RefreshCw className="mr-1 h-4 w-4" />{tx('Send again')}</Button>}
      </div>
      <div className="overflow-x-auto">
        <table className="w-full min-w-[760px] text-sm">
          <thead className="text-left text-xs uppercase text-muted-foreground">
            <tr><th className="py-1">{tx('Operation')}</th><th className="py-1">{tx('Document')}</th><th className="py-1">{tx('Provider')}</th><th className="py-1">{tx('Status')}</th>
              <th className="py-1">{tx('Fiscal number')}</th><th className="py-1">{tx('Details')}</th><th className="py-1">{tx('Date')}</th><th /></tr>
          </thead>
          <tbody>
            {ops.map((d) => (
              <tr key={d.id} className="border-t align-top">
                <td className="py-1.5">{FISCAL_OPERATION_LABEL[d.operation] ?? d.operation}</td>
                <td className="py-1.5 text-xs">{fiscalDocumentNumber(d) ?? '—'}</td>
                <td className="py-1.5 text-xs">{d.provider}</td>
                <td className="py-1.5"><FiscalStatusPill status={d.status} /></td>
                <td className="py-1.5 text-xs font-medium">{d.fiscalNumber ?? '—'}</td>
                <td className="py-1.5 text-xs text-muted-foreground">
                  {d.lastError && <div className="text-rose-700">{d.lastError}</div>}
                  {d.resolution && <div>{tx('Reconciled')}: {d.resolution}</div>}
                  {(d.submissions ?? 0) > 1 && <div>{tx('Sent')} {d.submissions}×</div>}
                </td>
                <td className="py-1.5 text-xs whitespace-nowrap">{dateTime(d.createdAt)}</td>
                <td className="py-1.5 text-right">{(d.status === 'unknown' || d.status === 'review') && canResolve && <Button size="sm" variant="outline" onClick={() => setResolving(d)}>{tx('Reconcile')}</Button>}</td>
              </tr>
            ))}
            {!isLoading && ops.length === 0 && <tr><td colSpan={8} className="py-3 text-center text-muted-foreground">{tx('No fiscal operations.')}</td></tr>}
          </tbody>
        </table>
      </div>
      {ops.some((d) => d.status === 'review') && <p className="text-xs text-muted-foreground">{tx('The provider can neither report on this request nor ignore a repeat, so nothing is sent again automatically. Check with the provider, then reconcile it.')}</p>}
      {resolving && <ResolveDialog order={o} op={resolving} onClose={() => setResolving(null)} />}
    </section>
  );
}

function FiscalStatusPill({ status }: { status: FiscalOperation['status'] }) {
  const tone = status === 'succeeded' ? 'border-emerald-300 text-emerald-800 dark:text-emerald-300' : status === 'failed' ? 'border-rose-300 text-rose-800 dark:text-rose-300'
    : FISCAL_OPEN.includes(status) && status !== 'pending' ? 'border-amber-300 text-amber-800 dark:text-amber-300' : 'border-slate-300 text-slate-700 dark:text-slate-300';
  return <span className={cn(pill, 'border', tone)}>{FISCAL_STATUS_LABEL[status] ?? status}</span>;
}

function ResolveDialog({ order: o, op, onClose }: { order: SalesOrder; op: FiscalOperation; onClose: () => void }) {
  const resolve = useSalesMutation(saleFiscalApi.resolveFiscal);
  const [resolution, setResolution] = useState<'issued' | 'not_received'>('issued');
  const [fiscalNumber, setFiscalNumber] = useState('');
  const [externalRef, setExternalRef] = useState('');
  const [note, setNote] = useState('');
  const needsNumber = resolution === 'issued' && (op.operation === 'issue' || op.operation === 'credit_note');
  const ready = !!note.trim() && (!needsNumber || !!fiscalNumber.trim());
  const submit = () => resolve.mutate({ id: o.id, fiscalId: op.id, body: { resolution, note: note.trim(), ...(resolution === 'issued' && fiscalNumber.trim() ? { fiscalNumber: fiscalNumber.trim() } : {}), ...(resolution === 'issued' && externalRef.trim() ? { externalRef: externalRef.trim() } : {}) } }, {
    onSuccess: () => { toast.success(tx('Fiscal operation reconciled')); onClose(); },
    onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))),
  });
  return (
    <Dialog open onOpenChange={(v) => !v && !resolve.isPending && onClose()}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader><DialogTitle>{tx('Reconcile fiscal operation')}</DialogTitle></DialogHeader>
        <div className="space-y-3 text-sm">
          <p className="text-xs text-muted-foreground">{FISCAL_OPERATION_LABEL[op.operation]} · {fiscalDocumentNumber(op) ?? op.requestRef} · {op.provider}</p>
          <Field label={tx('What the provider says')}>
            <select className={select} value={resolution} onChange={(e) => setResolution(e.target.value as 'issued' | 'not_received')}>
              <option value="issued">{tx('Registered: the provider has it')}</option>
              <option value="not_received">{tx('Not received: send it again under the same reference')}</option>
            </select>
          </Field>
          {resolution === 'issued' && <>
            <Field label={needsNumber ? `${tx('Fiscal number')} *` : tx('Fiscal number')}><Input value={fiscalNumber} onChange={(e) => setFiscalNumber(e.target.value)} /></Field>
            <Field label={tx('Provider reference')}><Input value={externalRef} onChange={(e) => setExternalRef(e.target.value)} /></Field>
          </>}
          <Field label={`${tx('Note')} *`}><Textarea rows={2} value={note} placeholder={tx('How you checked with the provider')} onChange={(e) => setNote(e.target.value)} /></Field>
        </div>
        <DialogFooter>
          <Button variant="outline" disabled={resolve.isPending} onClick={onClose}>{tx('Back')}</Button>
          <Button disabled={!ready || resolve.isPending} onClick={submit}>{tx('Reconcile')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
