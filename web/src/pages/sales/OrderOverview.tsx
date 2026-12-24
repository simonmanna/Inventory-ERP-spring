import type { ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { api } from '@/lib/api';
import { OldDebtsNote } from '@/components/accounting/old-balances';
import { money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { useCreditExposure, useOrderRevisions, type SalesOrder } from '@/features/sales/api';
import { orderProgress } from './order-progress';
import { PaymentPill } from './sales-ui';
import { useHeaderOptions } from './OrderHeaderFields';

/**
 * Sales Order Detail: outstanding balance, deposits and settlement (docs/spec/sales-order-flow.md §Detail).
 * The approval / delivery / invoicing / collection cards were removed on owner request (2026-12-08).
 */
export function OrderProgressStrip({ order: o }: { order: SalesOrder }) {
  const cur = o.currencyCode;
  const outstanding = Number(o.amountOutstanding ?? 0);
  if (o.status === 'draft') return null;
  return (
    <div className="flex flex-wrap items-center gap-x-6 gap-y-1 text-sm">
      <span><span className="text-muted-foreground">{outstanding < 0 ? tx('Owed to the customer') : tx('Outstanding')}: </span><strong className="tabular-nums">{money(Math.abs(outstanding), cur)}</strong></span>
      {Number(o.advanceHeld ?? 0) !== 0 && <span><span className="text-muted-foreground">{tx('Deposits held')}: </span><span className="tabular-nums">{money(Number(o.advanceHeld), cur)}</span></span>}
      <span className="flex items-center gap-1.5"><span className="text-muted-foreground">{tx('Settlement')}:</span>{o.settlementStatus === 'settled' ? tx('Settled') : tx('Open')}<PaymentPill status={o.paymentStatus} /></span>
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
 * Customer panel: the same exposure the confirm credit check uses (`GET /credit/partners/:id/exposure`), with
 * receivables and open-order exposure kept apart. Org currency. `compact` is the line under the customer field of the
 * form (owner 2026-12-24: short in height, credit limit and overdue first; open orders do not fit on one line, and the
 * terms are in the Payment terms field below). The warnings show in both.
 */
export function CustomerSummary({ partnerId, compact }: { partnerId: string; compact?: boolean }) {
  const has = useAuthStore((s) => s.hasPermission);
  const canSeeCredit = has(PERMISSIONS.credit.read);
  const { data: e, isError } = useCreditExposure(canSeeCredit ? partnerId : undefined);
  const terms = useHeaderOptions().terms;
  const partner = useQuery({
    queryKey: ['sales', 'order-partner', partnerId],
    enabled: !!partnerId && has(PERMISSIONS.partner.read),
    queryFn: async () => (await api.get<{ status?: string | null; isActive?: boolean | null; paymentTermId?: string | null }>(`/partners/${partnerId}`)).data,
    staleTime: 60_000,
  });
  if (!partnerId || !canSeeCredit) return null;
  const inactive = partner.data && (partner.data.status === 'inactive' || partner.data.isActive === false);
  const term = terms.find((t) => t.id === partner.data?.paymentTermId)?.name;
  if (!e) return isError ? null : <div className={cn('animate-pulse rounded-lg bg-muted', compact ? 'h-[30px]' : 'h-16')} />;
  const limit = e.effectiveLimit ?? e.limit;
  const openOrders = e.components.undelivered + e.components.deliveredUninvoiced;
  const over = e.headroom != null && e.headroom < 0;
  const warn = e.creditHold || over || e.overdue.amount > 0 || inactive || e.riskCategory === 'blocked';
  const cur = e.currencyCode;
  const limitText = limit > 0 ? money(limit, cur) : tx('No limit');
  const overdueText = e.overdue.amount > 0 ? `${money(e.overdue.amount, cur)}${e.overdue.maxDays > 0 ? ` · ${e.overdue.maxDays} ${tx('days')}` : ''}` : '—';
  const badges = (
    <>
      <span className={cn('rounded-full px-2 py-0.5 font-medium', inactive ? 'bg-rose-100 text-rose-800' : 'bg-emerald-100 text-emerald-800')}>{inactive ? tx('Inactive') : tx('Active')}</span>
      {e.creditHold && <span className="rounded-full bg-rose-600 px-2 py-0.5 font-medium text-white">{tx('On credit hold')}</span>}
      {e.riskCategory && e.riskCategory !== 'normal' && <span className="rounded-full border px-2 py-0.5">{tx('Risk')}: {e.riskCategory}</span>}
    </>
  );
  const overNote = over && <p className="mt-1 text-xs text-rose-700">{tx('Over the credit limit: confirming follows the credit policy (hold, approval or block).')}</p>;
  const oldDebtsNote = <OldDebtsNote amount={e.oldDebts?.amount} format={(v) => money(v, cur)} className="mt-1" />;
  const tone = warn ? 'border-rose-300 bg-rose-50/60 dark:bg-transparent' : 'bg-muted/30';
  if (compact) {
    const item = (label: string, value: ReactNode, cls?: string) => (
      <span className="whitespace-nowrap"><span className="text-muted-foreground">{label}: </span><span className={cn('tabular-nums', cls)}>{value}</span></span>
    );
    return (
      <div className={cn('rounded-lg border px-2 py-1 text-xs', tone)} data-testid="customer-summary">
        <div className="flex flex-wrap items-center gap-x-3 gap-y-0.5">
          {badges}
          {item(tx('Credit limit'), limitText, 'font-semibold')}
          {item(tx('Overdue'), overdueText, cn('font-semibold', e.overdue.amount > 0 && 'text-rose-700'))}
          {item(tx('Receivables'), money(e.components.receivables, cur))}
        </div>
        {overNote}
        {oldDebtsNote}
      </div>
    );
  }
  const cell = (label: string, value: ReactNode, cls?: string) => (
    <div className="min-w-0"><dt className="text-[11px] uppercase tracking-wide text-muted-foreground">{label}</dt><dd className={cn('tabular-nums', cls)}>{value}</dd></div>
  );
  return (
    <div className={cn('mt-1 rounded-lg border px-3 py-2 text-sm', tone)} data-testid="customer-summary">
      <div className="mb-1 flex flex-wrap items-center gap-2 text-xs">
        {badges}
        {term && <span className="text-muted-foreground">{tx('Terms')}: {term}</span>}
        <span className="ml-auto text-muted-foreground">{cur}</span>
      </div>
      <dl className="grid grid-cols-2 gap-x-4 gap-y-1 sm:grid-cols-3">
        {cell(tx('Credit limit'), limitText)}
        {cell(tx('Receivables'), money(e.components.receivables, cur))}
        {cell(tx('Open orders'), money(openOrders, cur))}
        {cell(tx('Total exposure'), money(e.exposure, cur))}
        {cell(tx('Available credit'), e.headroom == null ? '—' : money(e.headroom, cur), over ? 'font-semibold text-rose-700' : 'font-semibold')}
        {cell(tx('Overdue'), overdueText, e.overdue.amount > 0 ? 'text-rose-700' : undefined)}
      </dl>
      {overNote}
      {oldDebtsNote}
    </div>
  );
}
