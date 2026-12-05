import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useOrderPayments, type SalesOrder } from '@/features/sales/api';
import { approvalStep, type TimelineRow } from './order-approval-steps';

const TYPE: Record<string, string> = {
  sales_invoice: tx('Invoice'), credit_note: tx('Credit note'), proforma_invoice: tx('Proforma'),
};
const th = 'py-2 pr-3 text-left text-xs font-semibold uppercase tracking-wide text-muted-foreground';
const td = 'py-2 pr-3';

function Empty({ children }: { children: ReactNode }) {
  return <p className="rounded-lg border border-dashed p-4 text-sm text-muted-foreground">{children}</p>;
}

/** Detail → Invoices: every document of the order with what was paid and what is left (document currency). */
export function OrderInvoicesTab({ order: o, actions }: { order: SalesOrder; actions?: ReactNode }) {
  const docs = o.relations?.invoices ?? [];
  const cur = o.currencyCode;
  const sum = (k: 'total' | 'paid' | 'residual') => docs.filter((d) => d.status === 'posted' || d.status === 'paid')
    .reduce((s, d) => s + Number(d[k] ?? 0) * (d.type === 'credit_note' ? -1 : 1), 0);
  return (
    <div className="space-y-4">
      {docs.length === 0 ? <Empty>{tx('No invoices yet.')}</Empty> : (
        <div className="overflow-x-auto">
          <table className="w-full min-w-[720px] text-sm">
            <thead className="border-b"><tr>
              <th className={th}>{tx('Number')}</th><th className={th}>{tx('Type')}</th><th className={th}>{tx('Date')}</th><th className={th}>{tx('Due')}</th>
              <th className={th}>{tx('Status')}</th><th className={cn(th, 'text-right')}>{tx('Total')}</th><th className={cn(th, 'text-right')}>{tx('Paid')}</th><th className={cn(th, 'text-right')}>{tx('Balance')}</th>
            </tr></thead>
            <tbody>
              {docs.map((d) => (
                <tr key={d.id} className="border-b last:border-0">
                  <td className={td}><Link className="font-medium text-primary hover:underline" to={`/invoices/${d.id}`}>{d.number || tx('Draft')}</Link></td>
                  <td className={td}>{TYPE[d.type ?? ''] ?? d.type ?? '—'}</td>
                  <td className={td}>{d.issueDate ? date(d.issueDate) : '—'}</td>
                  <td className={td}>{d.dueDate ? date(d.dueDate) : '—'}</td>
                  <td className={td}><span className="rounded-full border px-2 py-0.5 text-xs">{d.status}</span></td>
                  <td className={cn(td, 'text-right tabular-nums')}>{money(Number(d.total ?? 0), cur)}</td>
                  <td className={cn(td, 'text-right tabular-nums')}>{money(Number(d.paid ?? 0), cur)}</td>
                  <td className={cn(td, 'text-right tabular-nums', Number(d.residual ?? 0) > 0 && 'font-medium')}>{money(Number(d.residual ?? 0), cur)}</td>
                </tr>
              ))}
            </tbody>
            <tfoot className="border-t font-medium"><tr>
              <td className={td} colSpan={5}>{tx('Posted documents (credit notes deducted)')}</td>
              <td className={cn(td, 'text-right tabular-nums')}>{money(sum('total'), cur)}</td>
              <td className={cn(td, 'text-right tabular-nums')}>{money(sum('paid'), cur)}</td>
              <td className={cn(td, 'text-right tabular-nums')}>{money(sum('residual'), cur)}</td>
            </tr></tfoot>
          </table>
        </div>
      )}
      {actions}
    </div>
  );
}

/** Detail → Payments: receipts allocated to the order's documents, and the order's deposits. */
export function OrderPaymentsTab({ order: o }: { order: SalesOrder }) {
  const { data, isLoading, isError } = useOrderPayments(o.id);
  if (isLoading) return <div className="h-24 animate-pulse rounded-lg bg-muted" />;
  if (isError || !data) return <Empty>{tx('Payments could not be loaded.')}</Empty>;
  const cur = o.currencyCode;
  return (
    <div className="space-y-5">
      <section>
        <h3 className="mb-2 text-sm font-semibold">{tx('Receipts')}</h3>
        {data.receipts.length === 0 ? <Empty>{tx('No receipts allocated to this order yet.')}</Empty> : (
          <div className="overflow-x-auto">
            <table className="w-full min-w-[640px] text-sm">
              <thead className="border-b"><tr>
                <th className={th}>{tx('Receipt')}</th><th className={th}>{tx('Date')}</th><th className={th}>{tx('Method')}</th><th className={th}>{tx('Reference')}</th>
                <th className={th}>{tx('Applied to')}</th><th className={cn(th, 'text-right')}>{tx('Amount')}</th>
              </tr></thead>
              <tbody>
                {data.receipts.map((r) => (
                  <tr key={`${r.id}-${r.documentId}`} className="border-b last:border-0">
                    <td className={td}><Link className="font-medium text-primary hover:underline" to={`/payments/${r.id}`}>{r.number}</Link></td>
                    <td className={td}>{date(r.date)}</td>
                    <td className={td}>{r.method}</td>
                    <td className={td}>{r.reference ?? '—'}</td>
                    <td className={td}><Link className="hover:underline" to={`/invoices/${r.documentId}`}>{r.documentNumber}</Link></td>
                    <td className={cn(td, 'text-right tabular-nums')}>{money(Number(r.amount) - Number(r.refunded ?? 0), cur)}{Number(r.refunded) > 0 && <span className="block text-xs text-muted-foreground">{tx('refunded')} {money(Number(r.refunded), cur)}</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
      <section>
        <h3 className="mb-2 text-sm font-semibold">{tx('Deposits')}</h3>
        {data.deposits.length === 0 ? <Empty>{tx('No deposits on this order.')}</Empty> : (
          <div className="overflow-x-auto">
            <table className="w-full min-w-[640px] text-sm">
              <thead className="border-b"><tr>
                <th className={th}>{tx('Deposit')}</th><th className={th}>{tx('Date')}</th><th className={th}>{tx('Status')}</th>
                <th className={cn(th, 'text-right')}>{tx('Amount')}</th><th className={cn(th, 'text-right')}>{tx('Applied')}</th><th className={cn(th, 'text-right')}>{tx('Refunded')}</th><th className={cn(th, 'text-right')}>{tx('Held')}</th>
              </tr></thead>
              <tbody>
                {data.deposits.map((d) => (
                  <tr key={d.id} className="border-b last:border-0">
                    <td className={td}>{d.number}</td><td className={td}>{date(d.date)}</td><td className={td}>{d.status}</td>
                    <td className={cn(td, 'text-right tabular-nums')}>{money(Number(d.amount), cur)}</td>
                    <td className={cn(td, 'text-right tabular-nums')}>{money(Number(d.applied), cur)}</td>
                    <td className={cn(td, 'text-right tabular-nums')}>{money(Number(d.refunded), cur)}</td>
                    <td className={cn(td, 'text-right font-medium tabular-nums')}>{money(Number(d.held), cur)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </div>
  );
}

/** Detail → Approvals: why approval is needed, and every decision with who and when. */
export function OrderApprovalsTab({ order: o }: { order: SalesOrder }) {
  const { data } = useQuery({
    queryKey: ['sales', 'order-timeline', o.id],
    queryFn: async () => (await api.get<TimelineRow[]>(`/sales/orders/${o.id}/timeline`)).data,
  });
  const steps = (data ?? []).map((r) => ({ r, s: approvalStep(r) })).filter((x) => x.s != null).reverse();
  return (
    <div className="space-y-4 text-sm">
      <div className="rounded-lg border p-3">
        <p><span className="text-muted-foreground">{tx('Approval status')}: </span><strong>{o.approvalStatus ?? 'not_required'}</strong></p>
        {o.approvalReasons?.length > 0 && (
          <><p className="mt-2 text-muted-foreground">{tx('Reasons')}</p><ul className="ml-4 list-disc">{o.approvalReasons.map((r) => <li key={r}>{r}</li>)}</ul></>
        )}
        {o.approvalJustification && <p className="mt-2"><span className="text-muted-foreground">{tx('Justification')}: </span>{o.approvalJustification}</p>}
      </div>
      {steps.length === 0 ? <Empty>{tx('No approval steps recorded for this order.')}</Empty> : (
        <ol className="space-y-2">
          {steps.map(({ r, s }, i) => (
            <li key={i} className="flex flex-wrap items-baseline gap-x-3 border-b pb-2 last:border-0">
              <span className="w-40 shrink-0 text-xs tabular-nums text-muted-foreground">{new Date(r.at).toLocaleString()}</span>
              <span className={cn('font-medium', s!.tone)}>{s!.label}</span>
              {r.actorName && <span className="text-muted-foreground">· {r.actorName}</span>}
              {s!.note && <span className="basis-full pl-[11.75rem] text-xs text-muted-foreground">{s!.note}</span>}
            </li>
          ))}
        </ol>
      )}
    </div>
  );
}
