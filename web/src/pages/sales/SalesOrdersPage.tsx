import { useNavigate, useSearchParams } from 'react-router';
import { ShoppingCart } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { DataTablePagination, ListPageHeader, SearchInput } from '@/components/list';
import { useAuthStore } from '@/stores/auth.store';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { usePreloadPages } from '@/lib/lazy-page';
import { cn } from '@/lib/utils';
import { useSalesOrders } from '@/features/sales/api';
import { DELIVERY_LABEL, INVOICE_LABEL, OrderStatusPill, PaymentPill } from './sales-ui';

/** Status tabs. */
const TABS: Array<{ key: string; label: string; extra?: Record<string, string> }> = [
  { key: '', label: tx('All') },
  { key: 'draft', label: tx('Drafts') },
  { key: 'approval', label: tx('Awaiting approval'), extra: { approvalStatus: 'pending' } },
  { key: 'confirmed', label: tx('Open') },
  { key: 'to_fulfil', label: tx('To deliver'), extra: { toFulfil: 'true' } },
  { key: 'on_hold', label: tx('On hold'), extra: { onHold: 'true' } },
  { key: 'done', label: tx('Done') },
  { key: 'cancelled', label: tx('Cancelled') },
];

/**
 * The sales registers (ADR-S011): Sales Orders (`saleType=order`), and with `direct` the direct sales (Sales → Direct Sales,
 * V852), registered in one step. Both are sales orders underneath.
 */
export function SalesOrdersPage({ direct = false }: { direct?: boolean }) {
  const base = direct ? '/sales/direct' : '/sales/orders';
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  usePreloadPages(`${base}/new`);
  const has = useAuthStore((s) => s.hasPermission);
  const canWrite = has(PERMISSIONS.sales.orderWrite);
  const canRegister = has(PERMISSIONS.sales.orderConfirm) && has(PERMISSIONS.sales.invoiceCreate);
  const tabs = direct ? TABS.filter((t) => !['confirmed', 'on_hold'].includes(t.key)) : TABS;
  const tab = params.get('tab') ?? '';
  const def = tabs.find((t) => t.key === tab);
  const set = (k: string, v: string) => setParams((p) => { const n = new URLSearchParams(p); if (v) n.set(k, v); else n.delete(k); if (k !== 'page') n.delete('page'); return n; }, { replace: true });
  const statusFilter = def?.extra || !def ? undefined : tab || undefined;
  const { data, isLoading } = useSalesOrders({
    saleType: direct ? 'direct' : 'order', status: statusFilter, ...(def?.extra ?? {}), q: params.get('q') || undefined, from: params.get('from') || undefined,
    to: params.get('to') || undefined, paymentMode: params.get('paymentMode') || undefined,
    page: Number(params.get('page') ?? 1), pageSize: 50,
  });

  return (
    <div className="space-y-4">
      <ListPageHeader icon={ShoppingCart}
        title={direct ? tx('Direct Sales') : tx('Sales Orders')}
        description={direct ? tx('Sales registered in one step: cash or credit, invoiced, paid and handed over at once.') : tx('Confirmed customer commitments: delivery, invoicing and changes are tracked per order.')}
        actions={canWrite && (!direct || canRegister) ? <Button onClick={() => navigate(`${base}/new`)}><AddIcon className="mr-1 h-4 w-4" />{direct ? tx('New sale') : tx('New order')}</Button> : undefined} />
      <div className="flex flex-wrap items-center gap-2">
        <div className="flex flex-wrap rounded-lg border bg-card p-0.5">
          {tabs.map((t) => (
            <button key={t.key} onClick={() => set('tab', t.key)} className={cn('rounded-md px-3 py-1.5 text-sm', (def?.key ?? '') === t.key ? 'bg-primary text-primary-foreground' : 'hover:bg-muted')}>{t.label}</button>
          ))}
        </div>
        <SearchInput value={params.get('q') ?? ''} onChange={(v) => set('q', v)} placeholder={tx('Number, customer, customer PO…')} />
        <input type="date" className="h-9 rounded-md border bg-background px-2 text-sm" value={params.get('from') ?? ''} onChange={(e) => set('from', e.target.value)} />
        <input type="date" className="h-9 rounded-md border bg-background px-2 text-sm" value={params.get('to') ?? ''} onChange={(e) => set('to', e.target.value)} />
        <select aria-label={tx('Cash or credit')} className="h-9 rounded-md border bg-background px-2 text-sm" value={params.get('paymentMode') ?? ''} onChange={(e) => set('paymentMode', e.target.value)}>
          <option value="">{tx('Cash & credit')}</option>
          <option value="cash">{tx('Cash sales')}</option>
          <option value="credit">{tx('Credit sales')}</option>
        </select>
      </div>
      <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
        <table className="w-full min-w-[900px] text-sm">
          <thead className="bg-muted/40 text-left text-xs font-semibold uppercase tracking-wide text-muted-foreground">
            <tr><th className="px-3 py-2">{tx('Number')}</th><th className="px-3 py-2">{tx('Customer')}</th>
              <th className="px-3 py-2">{tx('Sale')}</th><th className="px-3 py-2">{direct ? tx('Date') : tx('Requested')}</th><th className="px-3 py-2">{tx('Status')}</th><th className="px-3 py-2">{tx('Delivery')}</th>
              <th className="px-3 py-2">{tx('Invoicing')}</th><th className="px-3 py-2">{tx('Payment')}</th><th className="px-3 py-2 text-right">{tx('Total')}</th></tr>
          </thead>
          <tbody>
            {isLoading && <tr><td colSpan={9} className="p-3"><Skeleton className="h-32 w-full" /></td></tr>}
            {data?.data.map((o) => (
              <tr key={o.id} className="cursor-pointer border-t hover:bg-muted/30" onClick={() => navigate(`${base}/${o.id}`)}>
                <td className="px-3 py-2 font-medium">{o.number}{o.revision > 0 && <span className="ml-1 text-xs text-muted-foreground">r{o.revision}</span>}</td>
                <td className="px-3 py-2">{o.partnerName}</td>
                <td className="px-3 py-2 text-xs">{o.paymentMode === 'cash' ? tx('Cash') : tx('Credit')}</td>
                <td className="px-3 py-2">{direct ? date(o.createdAt) : o.requestedDate ? date(o.requestedDate) : '—'}</td>
                <td className="px-3 py-2"><OrderStatusPill status={o.stage ?? o.status} approval={o.approvalStatus} onHold={o.onHold} creditPending={o.creditRequestPending} /></td>
                <td className="px-3 py-2 text-xs">{DELIVERY_LABEL[o.deliveryStatus]}</td>
                <td className="px-3 py-2 text-xs">{INVOICE_LABEL[o.invoiceStatus]}</td>
                <td className="px-3 py-2">{o.status !== 'draft' && <PaymentPill status={o.paymentStatus} />}</td>
                <td className="px-3 py-2 text-right tabular-nums">{money(o.total, o.currencyCode)}</td>
              </tr>
            ))}
            {data && data.data.length === 0 && <tr><td colSpan={9} className="p-6 text-center text-muted-foreground">{direct ? tx('No sales yet.') : tx('No sales orders.')}</td></tr>}
          </tbody>
          {data && data.data.length > 0 && (
            <tfoot><tr className="border-t font-semibold"><td colSpan={8} className="px-3 py-2">{data.meta.total} {direct ? tx('sales') : tx('orders')}</td><td className="px-3 py-2 text-right tabular-nums">{(data.totals?.byCurrency?.length ?? 0) > 1
              ? data.totals!.byCurrency!.map((c) => <div key={c.currencyCode ?? '-'}>{money(c.total, c.currencyCode ?? undefined)}</div>)
              : money(data.totals?.total ?? 0, data.totals?.byCurrency?.[0]?.currencyCode ?? undefined)}</td></tr></tfoot>
          )}
        </table>
        {data && data.meta.totalPages > 1 && (
          <DataTablePagination page={data.meta.page} pageSize={data.meta.pageSize} total={data.meta.total} totalPages={data.meta.totalPages} onPageChange={(p) => set('page', String(p))} />
        )}
      </div>
    </div>
  );
}
