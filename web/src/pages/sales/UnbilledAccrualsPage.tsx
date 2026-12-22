import { useState } from 'react';
import { Link } from 'react-router';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { AlertTriangle, CalendarClock, Undo2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ListPageHeader } from '@/components/list';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';
import { apiErrorMessage } from '@/lib/api-error';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { Field } from '@/pages/crm/crm-ui';
import { useAuthStore } from '@/stores/auth.store';
import { companyClock } from '@/lib/dates';

interface AccrualLine {
  orderId: string; number: string; partnerName: string | null; orderLineId: string;
  description: string | null; productName?: string | null; qtyDispatched: number; qtyReturned: number; qtyWrittenOff: number;
  qtyInvoiced: number; quantity: number; currencyCode: string | null; exchangeRate: number; amount: number;
}
interface Problem { orderId: string; number: string; message: string }
interface Preview {
  periodEnd: string; reverseOn: string; currencyCode: string; amount: number; lineCount: number;
  lines: AccrualLine[]; problems: Problem[]; existing: { id: string; number: string; amount: number } | null;
}
interface Accrual {
  id: string; number: string; periodEnd: string; reverseOn: string; status: 'posted' | 'cancelled'; currencyCode: string | null;
  amount: number; lineCount: number; entryNumber: string | null; reversalEntryNumber: string | null; notes: string | null;
  createdAt: string; createdByName: string | null; cancelledAt: string | null; cancelReason: string | null;
}

const th = 'px-3 py-2';

/** The last day of the previous month (the usual period end), as YYYY-MM-DD. */
function lastMonthEnd(): string {
  const now = companyClock();
  const d = new Date(now.getFullYear(), now.getMonth(), 0);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

/**
 * ADR-S094 C7b (AD-3): revenue of goods delivered but not invoiced at a period end. The preview shows each sale line as
 * of the end of that day; posting accrues it on that day (Dr unbilled receivable / Cr revenue, no VAT) and reverses
 * it the next day. Cancelling an accrual reverses both entries.
 */
export function UnbilledAccrualsPage() {
  const qc = useQueryClient();
  const canPost = useAuthStore((s) => s.hasPermission(PERMISSIONS.journalEntry.post));
  const canReverse = useAuthStore((s) => s.hasPermission(PERMISSIONS.journalEntry.reverse));
  const [periodEnd, setPeriodEnd] = useState(lastMonthEnd());
  const [confirming, setConfirming] = useState(false);
  const [cancelling, setCancelling] = useState<Accrual | null>(null);
  const listKey = ['sales', 'unbilled-accruals'];
  const previewKey = ['sales', 'unbilled-accruals', 'preview', periodEnd];
  const list = useQuery({ queryKey: listKey, queryFn: async () => (await api.get<Accrual[]>('/sales/unbilled-accruals')).data });
  const preview = useQuery({
    queryKey: previewKey,
    queryFn: async () => (await api.get<Preview>('/sales/unbilled-accruals/preview', { params: { periodEnd } })).data,
    enabled: /^\d{4}-\d{2}-\d{2}$/.test(periodEnd),
    retry: false,
  });
  const refresh = () => qc.invalidateQueries({ queryKey: listKey });
  const p = preview.data;
  const ccy = p?.currencyCode;
  const blocked = !p || p.lines.length === 0 || !!p.existing || p.problems.length > 0;
  return (
    <div className="space-y-4">
      <ListPageHeader icon={CalendarClock} title={tx('Unbilled Revenue Accruals')}
        description={tx('Revenue of goods delivered but not invoiced at a period end: accrued on that day and reversed the next day.')} />

      <div className="rounded-xl border bg-card p-4 shadow-sm">
        <div className="flex flex-wrap items-end gap-3">
          <Field label={tx('Period end')}>
            <Input type="date" value={periodEnd} onChange={(e) => setPeriodEnd(e.target.value)} className="w-44" />
          </Field>
          {p && (
            <div className="text-sm">
              <div className="text-muted-foreground">{tx('To accrue')}</div>
              <div className="text-lg font-semibold tabular-nums">{money(p.amount, ccy)}</div>
            </div>
          )}
          {p && <div className="text-sm text-muted-foreground">{tx('{{v1}} sale lines · reversed on {{v2}}', { v1: p.lineCount, v2: date(p.reverseOn) })}</div>}
          <div className="ml-auto">
            {canPost && <Button disabled={blocked} onClick={() => setConfirming(true)}>{tx('Post accrual')}</Button>}
          </div>
        </div>
        {preview.isError && <p className="mt-3 text-sm text-destructive">{apiErrorMessage(preview.error, tx('Could not compute the accrual'))}</p>}
        {p?.existing && (
          <p className="mt-3 text-sm text-muted-foreground">{tx('Already accrued for this day: {{v1}} ({{v2}}). Cancel it to post again.', { v1: p.existing.number, v2: money(p.existing.amount, ccy) })}</p>
        )}
        {!!p?.problems.length && (
          <div className="mt-3 rounded-md border border-destructive/40 bg-destructive/5 p-3 text-sm">
            <div className="mb-1 flex items-center gap-1 font-medium text-destructive"><AlertTriangle className="h-4 w-4" />{tx('These sale lines cannot be valued; fix them before posting:')}</div>
            <ul className="list-disc pl-5">{p.problems.map((x) => <li key={x.orderId + x.message}><Link className="underline" to={`/sales/orders/${x.orderId}`}>{x.number}</Link>: {x.message}</li>)}</ul>
          </div>
        )}
        <div className="mt-4 overflow-x-auto">
          <table className="w-full min-w-[900px] text-sm">
            <thead className="bg-muted/40 text-left text-xs font-semibold uppercase text-muted-foreground">
              <tr>
                <th className={th}>{tx('Sale')}</th><th className={th}>{tx('Customer')}</th><th className={th}>{tx('Item')}</th>
                <th className={`${th} text-right`}>{tx('Dispatched')}</th><th className={`${th} text-right`}>{tx('Returned')}</th>
                <th className={`${th} text-right`}>{tx('Written off')}</th><th className={`${th} text-right`}>{tx('Invoiced')}</th>
                <th className={`${th} text-right`}>{tx('Not invoiced')}</th><th className={`${th} text-right`}>{tx('Amount')}</th>
              </tr>
            </thead>
            <tbody>
              {(p?.lines ?? []).map((l) => (
                <tr key={l.orderLineId} className="border-t">
                  <td className={`${th} font-medium`}><Link className="underline-offset-2 hover:underline" to={`/sales/orders/${l.orderId}`}>{l.number}</Link></td>
                  <td className={th}>{l.partnerName}</td>
                  <td className={th}>{l.description ?? l.productName}</td>
                  <td className={`${th} text-right tabular-nums`}>{l.qtyDispatched}</td>
                  <td className={`${th} text-right tabular-nums`}>{l.qtyReturned}</td>
                  <td className={`${th} text-right tabular-nums`}>{l.qtyWrittenOff}</td>
                  <td className={`${th} text-right tabular-nums`}>{l.qtyInvoiced}</td>
                  <td className={`${th} text-right font-medium tabular-nums`}>{l.quantity}</td>
                  <td className={`${th} text-right tabular-nums`}>{money(l.amount, ccy)}</td>
                </tr>
              ))}
              {p && !p.lines.length && <tr><td colSpan={9} className="p-6 text-center text-muted-foreground">{tx('Nothing was delivered without an invoice by this day.')}</td></tr>}
            </tbody>
          </table>
        </div>
      </div>

      <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
        <table className="w-full min-w-[860px] text-sm">
          <thead className="bg-muted/40 text-left text-xs font-semibold uppercase text-muted-foreground">
            <tr>
              <th className={th}>{tx('Number')}</th><th className={th}>{tx('Period end')}</th><th className={th}>{tx('Reversed on')}</th>
              <th className={`${th} text-right`}>{tx('Amount')}</th><th className={`${th} text-right`}>{tx('Lines')}</th>
              <th className={th}>{tx('Journal entries')}</th><th className={th}>{tx('Status')}</th><th />
            </tr>
          </thead>
          <tbody>
            {(list.data ?? []).map((a) => (
              <tr key={a.id} className="border-t">
                <td className={`${th} font-medium`}>{a.number}</td>
                <td className={th}>{date(a.periodEnd)}</td>
                <td className={th}>{date(a.reverseOn)}</td>
                <td className={`${th} text-right tabular-nums`}>{money(a.amount, a.currencyCode ?? undefined)}</td>
                <td className={`${th} text-right tabular-nums`}>{a.lineCount}</td>
                <td className={`${th} text-xs text-muted-foreground`}>{[a.entryNumber, a.reversalEntryNumber].filter(Boolean).join(' · ')}</td>
                <td className={th}>
                  <span className={a.status === 'posted' ? 'rounded bg-emerald-100 px-2 py-0.5 text-xs text-emerald-800 dark:bg-emerald-900/40 dark:text-emerald-200' : 'rounded bg-muted px-2 py-0.5 text-xs text-muted-foreground'}>
                    {a.status === 'posted' ? tx('Posted') : tx('Cancelled')}
                  </span>
                  {a.cancelReason && <div className="text-xs text-muted-foreground">{a.cancelReason}</div>}
                </td>
                <td className={`${th} text-right`}>
                  {canReverse && a.status === 'posted' && <Button size="sm" variant="outline" onClick={() => setCancelling(a)}><Undo2 className="mr-1 h-3 w-3" />{tx('Cancel')}</Button>}
                </td>
              </tr>
            ))}
            {list.data && !list.data.length && <tr><td colSpan={8} className="p-6 text-center text-muted-foreground">{tx('No accruals yet.')}</td></tr>}
          </tbody>
        </table>
      </div>

      {confirming && p && (
        <PostDialog preview={p} onClose={() => setConfirming(false)} onDone={() => { refresh(); qc.invalidateQueries({ queryKey: previewKey }); }} />
      )}
      {cancelling && (
        <CancelDialog accrual={cancelling} onClose={() => setCancelling(null)} onDone={() => { refresh(); qc.invalidateQueries({ queryKey: ['sales', 'unbilled-accruals', 'preview'] }); }} />
      )}
    </div>
  );
}

function PostDialog({ preview, onClose, onDone }: { preview: Preview; onClose: () => void; onDone: () => void }) {
  const [notes, setNotes] = useState('');
  const [busy, setBusy] = useState(false);
  const submit = () => {
    setBusy(true);
    idempotentPost('/sales/unbilled-accruals', { periodEnd: preview.periodEnd, ...(notes.trim() ? { notes: notes.trim() } : {}) })
      .then(() => { toast.success(tx('Accrual posted')); onDone(); onClose(); })
      .catch((e) => toast.error(apiErrorMessage(e, tx('Could not post the accrual'))))
      .finally(() => setBusy(false));
  };
  return (
    <Dialog open onOpenChange={(v) => !v && !busy && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader><DialogTitle>{tx('Post accrual')}</DialogTitle></DialogHeader>
        <p className="text-sm text-muted-foreground">
          {tx('Accrue {{v1}} of revenue on {{v2}} and reverse it on {{v3}}?', { v1: money(preview.amount, preview.currencyCode), v2: date(preview.periodEnd), v3: date(preview.reverseOn) })}
        </p>
        <Field label={tx('Notes (optional)')}><Input value={notes} maxLength={500} onChange={(e) => setNotes(e.target.value)} /></Field>
        <DialogFooter><Button variant="outline" onClick={onClose} disabled={busy}>{tx('Cancel')}</Button><Button disabled={busy} onClick={submit}>{tx('Post accrual')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function CancelDialog({ accrual, onClose, onDone }: { accrual: Accrual; onClose: () => void; onDone: () => void }) {
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const submit = () => {
    setBusy(true);
    idempotentPost(`/sales/unbilled-accruals/${accrual.id}/cancel`, { reason: reason.trim() })
      .then(() => { toast.success(tx('Accrual cancelled')); onDone(); onClose(); })
      .catch((e) => toast.error(apiErrorMessage(e, tx('Action failed'))))
      .finally(() => setBusy(false));
  };
  return (
    <Dialog open onOpenChange={(v) => !v && !busy && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader><DialogTitle>{tx('Cancel')} {accrual.number}</DialogTitle></DialogHeader>
        <p className="text-sm text-muted-foreground">{tx('Both journal entries of this accrual are reversed.')}</p>
        <Field label={tx('Reason')}><Input value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} /></Field>
        <DialogFooter><Button variant="outline" onClick={onClose} disabled={busy}>{tx('Close')}</Button><Button disabled={busy || !reason.trim()} onClick={submit}>{tx('Cancel accrual')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
