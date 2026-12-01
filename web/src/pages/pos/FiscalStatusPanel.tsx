// POS fiscal (EFRIS) status of one invoice, with Retry / Resolve for pos:override holders.
import React, { useState } from 'react';
import { toast } from 'sonner';
import { RefreshCw, ShieldCheck } from 'lucide-react';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { describeApiError } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import {
  fiscalCanResolve, fiscalCanRetry, fiscalResolveBlocker, fiscalStatusTone,
} from '@/features/pos/retail-extras';
import { useInvoiceFiscal, useResolveFiscal, useRetryFiscal } from '@/features/pos/retail-extras-api';

const OPERATION_LABEL: Record<string, string> = { issue: tx('Invoice'), credit_note: tx('Credit note') };
const STATUS_LABEL: Record<string, string> = {
  pending: tx('Pending'), sent: tx('Sent'), unknown: tx('Outcome unknown'), review: tx('Needs review'),
  succeeded: tx('Registered'), failed: tx('Failed'),
};

export const FiscalStatusBadge: React.FC<{ status: string }> = ({ status }) => (
  <span className={`inline-flex items-center rounded border px-1.5 py-0.5 text-[11px] font-semibold ${fiscalStatusTone(status)}`}>
    {STATUS_LABEL[status] ?? status}
  </span>
);

/** Reconcile an operation whose outcome is unknown by hand (`review` / `unknown` only). */
export const FiscalResolveDialog: React.FC<{
  target: { invoiceId: string; fiscalId: string; label?: string } | null;
  onClose: () => void;
}> = ({ target, onClose }) => {
  const [resolution, setResolution] = useState<'issued' | 'not_received'>('issued');
  const [fiscalNumber, setFiscalNumber] = useState('');
  const [externalRef, setExternalRef] = useState('');
  const [note, setNote] = useState('');
  const [error, setError] = useState<string | null>(null);
  const resolve = useResolveFiscal();
  const close = () => { setResolution('issued'); setFiscalNumber(''); setExternalRef(''); setNote(''); setError(null); onClose(); };
  const blocker = fiscalResolveBlocker(resolution, fiscalNumber, note);

  const submit = async () => {
    if (!target) return;
    if (blocker) { setError(blocker); return; }
    try {
      await resolve.mutateAsync({
        invoiceId: target.invoiceId, fiscalId: target.fiscalId,
        body: {
          resolution, note: note.trim(),
          ...(resolution === 'issued' ? { fiscalNumber: fiscalNumber.trim() } : {}),
          ...(externalRef.trim() ? { externalRef: externalRef.trim() } : {}),
        },
      });
      toast.success(tx('Fiscal operation resolved'));
      close();
    } catch (e) {
      setError(describeApiError(e, tx('Could not resolve the fiscal operation')));
    }
  };

  return (
    <Dialog open={!!target} onOpenChange={(o) => !o && close()}>
      <DialogContent className="sm:max-w-[460px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><ShieldCheck className="h-4 w-4" /> {tx('Resolve fiscal operation')}</DialogTitle>
          <DialogDescription>
            {tx('Check the tax authority portal, then record what it shows for this document.')}{target?.label ? ` (${target.label})` : ''}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <div className="space-y-1 text-sm">
            <label className="flex items-center gap-2 cursor-pointer">
              <input type="radio" checked={resolution === 'issued'} onChange={() => setResolution('issued')} />
              {tx('The authority issued it')}
            </label>
            <label className="flex items-center gap-2 cursor-pointer">
              <input type="radio" checked={resolution === 'not_received'} onChange={() => setResolution('not_received')} />
              {tx('The authority never received it')}
            </label>
          </div>
          {resolution === 'issued' ? (
            <div>
              <Label>{tx('Fiscal document number (FDN)')}</Label>
              <Input value={fiscalNumber} onChange={(e) => setFiscalNumber(e.target.value)} className="font-mono" />
            </div>
          ) : null}
          <div>
            <Label>{tx('External reference (optional)')}</Label>
            <Input value={externalRef} onChange={(e) => setExternalRef(e.target.value)} />
          </div>
          <div>
            <Label>{tx('Note')}</Label>
            <Input value={note} onChange={(e) => setNote(e.target.value)} maxLength={500} placeholder={tx('How was this checked?')} />
          </div>
          {error ? <p className="text-sm text-rose-600">{error}</p> : null}
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={close}>{tx('Cancel')}</Button>
          <Button onClick={submit} disabled={resolve.isPending || !!blocker}>{resolve.isPending ? tx('Saving...') : tx('Resolve')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};

/** Fiscal operations of one POS invoice. Renders nothing when there are none (no provider set / older API). */
export const FiscalStatusPanel: React.FC<{ invoiceId: string | null | undefined; canOverride: boolean; className?: string }> = ({
  invoiceId, canOverride, className,
}) => {
  const { data: rows = [], isError } = useInvoiceFiscal(invoiceId);
  const retry = useRetryFiscal();
  const [resolveTarget, setResolveTarget] = useState<{ invoiceId: string; fiscalId: string; label?: string } | null>(null);
  if (!invoiceId || isError || rows.length === 0) return null;

  const onRetry = async () => {
    try {
      await retry.mutateAsync(invoiceId);
      toast.success(tx('Fiscal submission queued again'));
    } catch (e) {
      toast.error(describeApiError(e, tx('Could not retry the fiscal submission')));
    }
  };

  return (
    <div className={className ?? 'border-t border-slate-200 bg-white px-4 py-2 text-xs'} data-testid="fiscal-status">
      <div className="flex items-center justify-between gap-2">
        <span className="font-semibold">{tx('Fiscal (EFRIS)')}</span>
        {canOverride && fiscalCanRetry(rows) ? (
          <Button size="sm" variant="outline" className="h-7" disabled={retry.isPending} onClick={onRetry}>
            <RefreshCw className="h-3.5 w-3.5 mr-1" /> {tx('Retry')}
          </Button>
        ) : null}
      </div>
      <ul className="mt-1 space-y-1">
        {rows.map((r) => (
          <li key={r.id} className="flex flex-wrap items-center gap-2">
            <span>{OPERATION_LABEL[r.operation] ?? r.operation}</span>
            <FiscalStatusBadge status={r.status} />
            {r.fiscalNumber ? <span>{tx('FDN')}: <span className="font-mono">{r.fiscalNumber}</span></span> : null}
            {r.attempts ? <span className="text-slate-500">{tx('{{n}} attempt(s)', { n: r.attempts })}</span> : null}
            {r.lastError && r.status !== 'succeeded' ? <span className="text-rose-600 break-all">{r.lastError}</span> : null}
            {canOverride && fiscalCanResolve(r) ? (
              <Button size="sm" variant="outline" className="h-6 px-2 text-[11px]"
                onClick={() => setResolveTarget({ invoiceId, fiscalId: r.id, label: OPERATION_LABEL[r.operation] ?? r.operation })}>
                {tx('Resolve')}
              </Button>
            ) : null}
          </li>
        ))}
      </ul>
      <FiscalResolveDialog target={resolveTarget} onClose={() => setResolveTarget(null)} />
    </div>
  );
};
