// POS fiscal (EFRIS) queue: open and failed operations, with retry / resolve (pos:override).
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { toast } from 'sonner';
import { RefreshCw, ShieldCheck } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { ListPageHeader } from '@/components/list';
import { describeApiError } from '@/lib/api-error';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { fiscalCanResolve } from '@/features/pos/retail-extras';
import { useFiscalQueue, useRetryFiscal } from '@/features/pos/retail-extras-api';
import { FiscalResolveDialog, FiscalStatusBadge } from './FiscalStatusPanel';

const th = 'px-3 py-2';

export function FiscalQueuePage() {
  const [status, setStatus] = useState<'open' | 'failed' | 'all'>('open');
  const { data: rows = [], isLoading, refetch, isFetching } = useFiscalQueue(status);
  const canOverride = useAuthStore((s) => s.hasPermission(PERMISSIONS.pos.override));
  const retry = useRetryFiscal();
  const [resolveTarget, setResolveTarget] = useState<{ invoiceId: string; fiscalId: string; label?: string } | null>(null);

  const onRetry = async (invoiceId: string) => {
    try {
      await retry.mutateAsync(invoiceId);
      toast.success(tx('Fiscal submission queued again'));
    } catch (e) {
      toast.error(describeApiError(e, tx('Could not retry the fiscal submission')));
    }
  };

  return (
    <div className="space-y-4">
      <ListPageHeader icon={ShieldCheck} title={tx('Fiscal queue')}
        description={tx('POS invoices and credit notes waiting for, or refused by, the tax authority (EFRIS).')} />
      <div className="flex flex-wrap items-center gap-2">
        {(['open', 'failed', 'all'] as const).map((s) => (
          <Button key={s} size="sm" variant={status === s ? 'default' : 'outline'} onClick={() => setStatus(s)}>
            {s === 'open' ? tx('Open') : s === 'failed' ? tx('Failed') : tx('All')}
          </Button>
        ))}
        <Button size="sm" variant="ghost" onClick={() => refetch()} disabled={isFetching}>
          <RefreshCw className="h-4 w-4 mr-1" /> {tx('Refresh')}
        </Button>
      </div>
      <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
        <table className="w-full min-w-[760px] text-sm">
          <thead className="bg-muted/40 text-left text-xs font-semibold uppercase text-muted-foreground">
            <tr>
              <th className={th}>{tx('Invoice')}</th><th className={th}>{tx('Operation')}</th><th className={th}>{tx('Status')}</th>
              <th className={`${th} text-right`}>{tx('Attempts')}</th><th className={th}>{tx('Last error')}</th>
              <th className={th}>{tx('FDN')}</th><th className={th}>{tx('Queued')}</th><th className={th} />
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.id} className="border-t align-top">
                <td className={th}><Link className="text-primary hover:underline" to={`/pos/receipts/${r.invoiceId}`}>{r.invoiceNumber ?? r.invoiceId.slice(0, 8)}</Link></td>
                <td className={th}>{r.operation === 'credit_note' ? tx('Credit note') : tx('Invoice')}</td>
                <td className={th}><FiscalStatusBadge status={r.status} /></td>
                <td className={`${th} text-right tabular-nums`}>{r.attempts}</td>
                <td className={`${th} max-w-[260px] break-words text-xs text-rose-700`}>{r.lastError ?? '—'}</td>
                <td className={`${th} font-mono text-xs`}>{r.fiscalNumber ?? '—'}</td>
                <td className={th}>{date(r.createdAt)}</td>
                <td className={`${th} whitespace-nowrap`}>
                  {canOverride && r.status !== 'succeeded' ? (
                    <Button size="sm" variant="outline" className="h-7 mr-1" disabled={retry.isPending} onClick={() => onRetry(r.invoiceId)}>
                      {tx('Retry')}
                    </Button>
                  ) : null}
                  {canOverride && fiscalCanResolve(r) ? (
                    <Button size="sm" variant="outline" className="h-7"
                      onClick={() => setResolveTarget({ invoiceId: r.invoiceId, fiscalId: r.id, label: r.invoiceNumber ?? undefined })}>
                      {tx('Resolve')}
                    </Button>
                  ) : null}
                </td>
              </tr>
            ))}
            {!isLoading && rows.length === 0 ? (
              <tr><td colSpan={8} className="p-6 text-center text-muted-foreground">{tx('Nothing waiting for the tax authority.')}</td></tr>
            ) : null}
          </tbody>
        </table>
      </div>
      <FiscalResolveDialog target={resolveTarget} onClose={() => setResolveTarget(null)} />
    </div>
  );
}
