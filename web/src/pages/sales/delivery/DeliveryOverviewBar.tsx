import type { ReactNode } from 'react';
import { AddIcon } from '@/components/ui/add-icon';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { tx } from '@/lib/i18n/tx';
import type { SalesOrder } from '@/features/sales/api';
import type { DeliverySummary } from '@/features/sales/delivery-api';
import { OrderStageStepper, Progress, n, qty, qtyUnit } from './delivery-ui';

/** Status, what was ordered, how much arrived, what is outstanding and how many deliveries, in one bar. */
export function DeliveryOverviewBar({ order, summary: s, canAdd, onAdd, actions }: {
  order: SalesOrder; summary: DeliverySummary | undefined; canAdd: boolean; onAdd: () => void; actions?: ReactNode;
}) {
  if (!s) return <Skeleton className="h-[86px] w-full rounded-xl" />;
  // Quantities only add up within one unit; with mixed units the figures count lines.
  const single = s.totals.length === 1 ? s.totals[0] : null;
  const lineCount = `${s.lines.length} ${s.lines.length === 1 ? tx('line') : tx('lines')}`;
  const openLines = s.lines.filter((l) => n(l.outstanding) > 0).length;
  // Sales Order settings (V833): the order's Delivery % (by lines or by value) — the same figure as the Overview
  const dp = order.deliveryProgress;
  const percent = dp ? (dp.ratio == null ? 0 : Math.round(dp.ratio * 10000) / 100) : n(s.percentDelivered);
  const cancelled = n(s.stages.cancelled);
  return (
    <section className="rounded-xl border bg-card px-4 py-3 shadow-sm">
      <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
        <OrderStageStepper stage={s.stage} />
        <div className="flex flex-wrap items-center gap-2">
          {actions}
          {canAdd && <Button size="sm" onClick={onAdd}><AddIcon className="mr-1 h-4 w-4" />{tx('Add delivery')}</Button>}
        </div>
      </div>
      <dl className="mt-2.5 flex flex-wrap items-center gap-x-6 gap-y-2 border-t pt-2.5 text-sm">
        <Fact label={tx('Ordered')} hint={single ? lineCount : undefined}>{single ? qtyUnit(single.ordered, single.uomCode) : lineCount}</Fact>
        <div className="flex w-full min-w-0 items-center gap-2 lg:w-auto lg:flex-1">
          <dt className="text-muted-foreground">{tx('Delivered')}</dt>
          <dd className="flex min-w-0 flex-1 items-center gap-2">
            <span className="font-semibold tabular-nums">{qty(percent)}%</span>
            <Progress value={percent} className="max-w-56" />
            <span className="whitespace-nowrap text-xs text-muted-foreground">{dp?.basis === 'lines' ? tx('by lines') : tx('by value')}</span>
          </dd>
        </div>
        <Fact label={tx('Outstanding')} amber={openLines > 0} hint={single && n(single.toSchedule) > 0 ? `${qty(single.toSchedule)} ${tx('to schedule')}` : undefined}>
          {single ? qtyUnit(single.outstanding, single.uomCode) : `${openLines} ${openLines === 1 ? tx('line') : tx('lines')}`}</Fact>
        <Fact label={tx('Deliveries')} hint={cancelled ? `${cancelled} ${tx('cancelled')}` : undefined}>{s.trips}</Fact>
      </dl>
    </section>
  );
}

function Fact({ label, hint, amber, children }: { label: string; hint?: string; amber?: boolean; children: ReactNode }) {
  return (
    <div className="flex items-baseline gap-1.5 whitespace-nowrap">
      <dt className="text-muted-foreground">{label}</dt>
      <dd><span className={amber ? 'font-semibold tabular-nums text-amber-700 dark:text-amber-400' : 'font-semibold tabular-nums'}>{children}</span>
        {hint && <span className="ml-1.5 text-xs text-muted-foreground">{hint}</span>}</dd>
    </div>
  );
}
