import type { ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { api } from '@/lib/api';
import { money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { useCreditExposure, useOrderRevisions, type SalesOrder } from '@/features/sales/api';
import { orderProgress, pct } from './order-progress';
import { PaymentPill } from './sales-ui';
import { useHeaderOptions } from './OrderHeaderFields';

const APPROVAL: Record<string, [string, string]> = {
  not_required: [tx('Not required'), 'text-muted-foreground'],
  required: [tx('Needs approval'), 'text-amber-700'],
  pending: [tx('Pending'), 'text-amber-700'],
  approved: [tx('Approved'), 'text-emerald-700'],
  rejected: [tx('Rejected'), 'text-rose-700'],
};

function Meter({ label, value, ratio, hint, tone = 'bg-primary' }: { label: string; value: ReactNode; ratio?: number | null; hint?: ReactNode; tone?: string }) {
  return (
    <div className="min-w-0 rounded-lg border bg-card p-3">
      <div className="flex items-baseline justify-between gap-2">
        <span className="text-xs font-medium uppercase tracking-wide text-muted-foreground">{label}</span>
        <span className="text-base font-semibold tabular-nums">{value}</span>
      </div>
      {ratio !== undefined && (
        <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-muted" role="progressbar" aria-label={label}
          aria-valuemin={0} aria-valuemax={100} aria-valuenow={ratio == null ? undefined : Math.round(ratio * 100)}>
          <div className={cn('h-full rounded-full', tone)} style={{ width: `${Math.round((ratio ?? 0) * 100)}%` }} />
        </div>
      )}
      {hint && <p className="mt-1.5 text-xs text-muted-foreground">{hint}</p>}
    </div>
  );
}

/**
 * Sales Order Detail: approval, delivery, invoicing and collection, each measured on its own
 * (docs/spec/sales-order-flow.md §Detail). Amounts come from the server outcome; only the ratios are worked out here.
 */
export function OrderProgressStrip({ order: o }: { order: SalesOrder }) {
  const p = orderProgress(o);
  const cur = o.currencyCode;
  const approval = APPROVAL[o.approvalStatus ?? 'not_required'] ?? APPROVAL.not_required;
  const outstanding = Number(o.amountOutstanding ?? 0);
  return (
    <div className="space-y-2">
      <div className="grid gap-2 sm:grid-cols-2 xl:grid-cols-4">
        <Meter label={tx('Approval')} value={<span className={approval[1]}>{approval[0]}</span>}
          hint={o.approvedAt ? `${tx('Approved')} ${new Date(o.approvedAt).toLocaleDateString()}` : o.approvalSubmittedAt ? `${tx('Submitted')} ${new Date(o.approvalSubmittedAt).toLocaleDateString()}` : undefined} />
        <Meter label={tx('Delivery')} value={pct(p.delivery.ratio)} ratio={p.delivery.ratio} tone="bg-sky-600"
          hint={p.delivery.linesTotal ? `${tx('{{done}} of {{total}} lines complete', { done: p.delivery.linesComplete, total: p.delivery.linesTotal })} · ${p.delivery.basis === 'value' ? tx('by value') : tx('by lines')}` : tx('Nothing to deliver')} />
        <Meter label={tx('Invoicing')} value={pct(p.invoicing)} ratio={p.invoicing} tone="bg-indigo-600"
          hint={`${money(p.netInvoiced, cur)} / ${money(Number(o.total), cur)}`} />
        <Meter label={tx('Collection')} value={pct(p.collection)} ratio={p.collection} tone="bg-emerald-600"
          hint={p.collection == null ? tx('Nothing invoiced yet') : `${money(Number(o.amountReceived ?? 0), cur)} / ${money(p.netInvoiced, cur)}`} />
      </div>
      {o.status !== 'draft' && (
        <div className="flex flex-wrap items-center gap-x-6 gap-y-1 text-sm">
          <span><span className="text-muted-foreground">{outstanding < 0 ? tx('Owed to the customer') : tx('Outstanding')}: </span><strong className="tabular-nums">{money(Math.abs(outstanding), cur)}</strong></span>
          {Number(o.advanceHeld ?? 0) !== 0 && <span><span className="text-muted-foreground">{tx('Deposits held')}: </span><span className="tabular-nums">{money(Number(o.advanceHeld), cur)}</span></span>}
          <span className="flex items-center gap-1.5"><span className="text-muted-foreground">{tx('Settlement')}:</span>{o.settlementStatus === 'settled' ? tx('Settled') : tx('Open')}<PaymentPill status={o.paymentStatus} /></span>
        </div>
      )}
    </div>
  );
}

function Row({ label, value, strong, muted }: { label: string; value: ReactNode; strong?: boolean; muted?: boolean }) {
  return (
    <div className={cn('flex items-center justify-between py-0.5', strong && 'font-semibold', muted && 'text-muted-foreground')}>
      <span className={cn(!strong && 'text-muted-foreground')}>{label}</span><span className="tabular-nums">{value}</span>
    </div>
  );
}

/** Original vs current total, breakdown, and the money that followed (order currency, gross, posted documents only). */
export function OrderFinancialSummary({ order: o }: { order: SalesOrder }) {
  const cur = o.currencyCode;
  const revisions = useOrderRevisions(o.id, o.revision > 0);
  // SalesOrderRevision row `revision 0` holds the total before the first applied change
  const first = revisions.data?.reduce<{ revision: number; total: number } | null>((m, r) => (m == null || r.revision < m.revision ? r : m), null);
  const original = first ? Number(first.total) : Number(o.total);
  const p = orderProgress(o);
  const lineDiscounts = Number(o.discountTotal ?? 0);
  const m = (v: unknown) => money(Number(v ?? 0), cur);
  return (
    <div className="rounded-xl border bg-card p-4 text-sm shadow-sm">
      <h2 className="mb-2 font-semibold">{tx('Financial summary')} <span className="text-xs font-normal text-muted-foreground">({cur})</span></h2>
      {o.revision > 0 && <Row label={tx('Original order total')} value={m(original)} muted />}
      <Row label={tx('Untaxed amount')} value={m(o.subtotal)} />
      {lineDiscounts !== 0 && <Row label={tx('Discounts')} value={`−${m(lineDiscounts)}`} />}
      <Row label={tx('Taxes')} value={m(o.taxAmount)} />
      <div className="my-1 border-t pt-1"><Row label={o.revision > 0 ? tx('Current order total') : tx('Order total')} value={m(o.total)} strong /></div>
      {o.status !== 'draft' && (
        <>
          <Row label={tx('Invoiced')} value={m(o.amountInvoiced)} />
          {Number(o.amountCredited ?? 0) !== 0 && <Row label={tx('Credited')} value={`−${m(o.amountCredited)}`} />}
          {Number(o.amountWrittenOff ?? 0) !== 0 && <Row label={tx('Written off')} value={`−${m(o.amountWrittenOff)}`} />}
          <Row label={tx('Received')} value={m(o.amountReceived)} />
          {Number(o.advanceHeld ?? 0) !== 0 && <Row label={tx('Deposits held')} value={m(o.advanceHeld)} />}
          <div className="my-1 border-t pt-1">
            <Row label={Number(o.amountOutstanding ?? 0) < 0 ? tx('Owed to the customer') : tx('Outstanding')} value={m(Math.abs(Number(o.amountOutstanding ?? 0)))} strong />
          </div>
          <Row label={tx('Remaining to invoice')} value={m(p.remainingToInvoice)} />
        </>
      )}
    </div>
  );
}

/**
 * Customer panel under the customer field: the same exposure the confirm credit check uses
 * (`GET /credit/partners/:id/exposure`), with receivables and open-order exposure kept apart. Org currency.
 */
export function CustomerSummary({ partnerId }: { partnerId: string }) {
  const has = useAuthStore((s) => s.hasPermission);
  const { data: e, isError } = useCreditExposure(partnerId);
  const terms = useHeaderOptions().terms;
  const partner = useQuery({
    queryKey: ['sales', 'order-partner', partnerId],
    enabled: !!partnerId && has(PERMISSIONS.partner.read),
    queryFn: async () => (await api.get<{ status?: string | null; isActive?: boolean | null; paymentTermId?: string | null }>(`/partners/${partnerId}`)).data,
    staleTime: 60_000,
  });
  if (!partnerId) return null;
  const inactive = partner.data && (partner.data.status === 'inactive' || partner.data.isActive === false);
  const term = terms.find((t) => t.id === partner.data?.paymentTermId)?.name;
  if (!e) return isError ? null : <div className="h-16 animate-pulse rounded-lg bg-muted" />;
  const limit = e.effectiveLimit ?? e.limit;
  const openOrders = e.components.undelivered + e.components.deliveredUninvoiced;
  const over = e.headroom != null && e.headroom < 0;
  const warn = e.creditHold || over || e.overdue.amount > 0 || inactive || e.riskCategory === 'blocked';
  const cur = e.currencyCode;
  const cell = (label: string, value: ReactNode, cls?: string) => (
    <div className="min-w-0"><dt className="text-[11px] uppercase tracking-wide text-muted-foreground">{label}</dt><dd className={cn('tabular-nums', cls)}>{value}</dd></div>
  );
  return (
    <div className={cn('mt-1 rounded-lg border px-3 py-2 text-sm', warn ? 'border-rose-300 bg-rose-50/60 dark:bg-transparent' : 'bg-muted/30')} data-testid="customer-summary">
      <div className="mb-1 flex flex-wrap items-center gap-2 text-xs">
        <span className={cn('rounded-full px-2 py-0.5 font-medium', inactive ? 'bg-rose-100 text-rose-800' : 'bg-emerald-100 text-emerald-800')}>{inactive ? tx('Inactive') : tx('Active')}</span>
        {e.creditHold && <span className="rounded-full bg-rose-600 px-2 py-0.5 font-medium text-white">{tx('On credit hold')}</span>}
        {e.riskCategory && e.riskCategory !== 'normal' && <span className="rounded-full border px-2 py-0.5">{tx('Risk')}: {e.riskCategory}</span>}
        {term && <span className="text-muted-foreground">{tx('Terms')}: {term}</span>}
        <span className="ml-auto text-muted-foreground">{cur}</span>
      </div>
      <dl className="grid grid-cols-2 gap-x-4 gap-y-1 sm:grid-cols-3">
        {cell(tx('Credit limit'), limit > 0 ? money(limit, cur) : tx('No limit'))}
        {cell(tx('Receivables'), money(e.components.receivables, cur))}
        {cell(tx('Open orders'), money(openOrders, cur))}
        {cell(tx('Total exposure'), money(e.exposure, cur))}
        {cell(tx('Available credit'), e.headroom == null ? '—' : money(e.headroom, cur), over ? 'font-semibold text-rose-700' : 'font-semibold')}
        {cell(tx('Overdue'), e.overdue.amount > 0 ? `${money(e.overdue.amount, cur)}${e.overdue.maxDays > 0 ? ` · ${e.overdue.maxDays} ${tx('days')}` : ''}` : '—', e.overdue.amount > 0 ? 'text-rose-700' : undefined)}
      </dl>
      {over && <p className="mt-1 text-xs text-rose-700">{tx('Over the credit limit: confirming follows the credit policy (hold, approval or block).')}</p>}
    </div>
  );
}
