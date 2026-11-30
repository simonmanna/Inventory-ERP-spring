// ADR-S096 — no silent print failures: a red banner on the terminal and the KDS while any kitchen ticket is failed,
// uncertain (may have printed) or stuck in the queue, with the safe action for each.
import React, { useState } from 'react';
import { AlertTriangle, ChevronDown, ChevronUp, RotateCcw, CheckCircle2, Copy } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { Button } from '@/components/ui/button';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import {
  usePrintHealth, useRetryPrintJob, useConfirmPrintJob, useReprintPrintJob, type PrintJobFE,
} from './print-jobs-api';

const label = (j: PrintJobFE) => {
  const where = j.printerName || j.stationCode || tx('printer');
  const kot = j.kotNumber ? ` #${j.kotNumber}` : '';
  return `${j.kind === 'kot_cancel' ? tx('Cancel slip') : tx('KOT')}${kot} → ${where}`;
};

export const PrintHealthBanner: React.FC = () => {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canRead = hasPermission(PERMISSIONS.pos.read);
  const canAct = hasPermission(PERMISSIONS.pos.checkout);
  const canReprint = hasPermission(PERMISSIONS.pos.override);
  const { data } = usePrintHealth(canRead);
  const retry = useRetryPrintJob();
  const confirm = useConfirmPrintJob();
  const reprint = useReprintPrintJob();
  const [open, setOpen] = useState(false);

  const jobs = data?.attention ?? [];
  if (!data || data.status !== 'attention' || jobs.length === 0) return null;

  const run = async (p: Promise<unknown>, ok: string) => {
    try { await p; notify.success(ok); }
    catch (e: any) { notify.error(e?.response?.data?.message ?? tx('Failed')); }
  };
  const onReprint = (j: PrintJobFE) => {
    const reason = window.prompt(tx('Reason for printing a COPY of this kitchen ticket'));
    if (!reason?.trim()) return;
    run(reprint.mutateAsync({ id: j.id, body: { reason: reason.trim() } }), tx('COPY sent to the printer queue'));
  };

  const failed = jobs.filter((j) => j.status === 'failed').length;
  const uncertain = jobs.filter((j) => j.status === 'uncertain').length;
  const waiting = jobs.length - failed - uncertain;

  return (
    <div role="alert" className="border-b border-rose-300 bg-rose-50 text-rose-900 dark:bg-rose-950 dark:text-rose-100">
      <button type="button" className="flex w-full items-center gap-2 px-3 py-2 text-sm font-semibold"
        onClick={() => setOpen((v) => !v)}>
        <AlertTriangle className="h-4 w-4 shrink-0" />
        <span className="flex-1 text-left">
          {tx('Kitchen printing needs attention')}
          {failed > 0 && <> · {tx('{{n}} failed', { n: failed })}</>}
          {uncertain > 0 && <> · {tx('{{n}} may have printed', { n: uncertain })}</>}
          {waiting > 0 && <> · {tx('{{n}} waiting', { n: waiting })}</>}
        </span>
        {open ? <ChevronUp className="h-4 w-4" /> : <ChevronDown className="h-4 w-4" />}
      </button>
      {open && (
        <ul className="divide-y divide-rose-200 px-3 pb-2 text-sm">
          {jobs.map((j) => (
            <li key={j.id} className="flex flex-wrap items-center gap-2 py-1.5">
              <span className="flex-1 min-w-0">
                <span className="font-medium">{label(j)}</span>
                <span className="ml-2 text-xs uppercase">{tx(j.status)}</span>
                {j.lastError && <span className="ml-2 text-xs opacity-80">{j.lastError}</span>}
                {j.status === 'uncertain' && (
                  <span className="ml-2 text-xs opacity-80">{tx('Check the kitchen before printing again')}</span>
                )}
              </span>
              {j.undeliverable && (
                <span className="text-xs opacity-80">{tx('Its printer is unavailable: point the station at another printer, then retry')}</span>
              )}
              {canAct && (j.status === 'failed' || (j.status === 'queued' && j.undeliverable)) && (
                <Button size="sm" variant="outline" onClick={() => run(retry.mutateAsync({ id: j.id }), tx('Sent again'))}>
                  <RotateCcw className="mr-1 h-3.5 w-3.5" /> {tx('Retry')}
                </Button>
              )}
              {canAct && j.status === 'uncertain' && (
                <Button size="sm" variant="outline"
                  onClick={() => run(confirm.mutateAsync({ id: j.id }), tx('Marked as printed'))}>
                  <CheckCircle2 className="mr-1 h-3.5 w-3.5" /> {tx('It printed')}
                </Button>
              )}
              {canReprint && (j.status === 'uncertain' || j.status === 'failed') && (
                <Button size="sm" variant="outline" onClick={() => onReprint(j)}>
                  <Copy className="mr-1 h-3.5 w-3.5" /> {tx('Reprint as COPY')}
                </Button>
              )}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
};

export default PrintHealthBanner;
