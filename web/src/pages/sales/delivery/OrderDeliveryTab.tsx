import { useEffect, useState, type ReactNode } from 'react';
import { PERMISSIONS } from '@erp/shared';
import { ChevronDown, Save, Settings2 } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { date as fmtDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import type { SalesOrder } from '@/features/sales/api';
import { openDeliveryNote, useDeliveryAction, useDeliveryPlan, useDeliverySummary, useOrderDeliveries, type SalesDelivery } from '@/features/sales/delivery-api';
import type { HandoverForm } from '../handover-draft';
import { DeliveriesTable, type RunDeliveryAction } from './DeliveriesTable';
import { DeliveryActionDialogs, type HostAction } from './DeliveryActionsHost';
import { useStockLocations } from './DeliveryEditorDialog';
import { DeliveryOverviewBar } from './DeliveryOverviewBar';
import { DeliveryPlanPanel } from './DeliveryPlanPanel';
import { DeliverySecondarySections } from './DeliverySecondarySections';
import { LineFulfilmentTable } from './LineFulfilmentTable';
import { planBody, planDirty, planForm, planOnScreen, planPlace } from './delivery-view';
import { METHOD_META, PLAN_TO_METHOD, n } from './delivery-ui';

/**
 * Deliveries tab of a saved sales order: one overview bar, the order-level plan, the deliveries with their next step,
 * fulfilment per line, and the rest (notes, tracking, proof, documents, stock, exceptions, returns) on demand.
 */
export function OrderDeliveryTab({ order, actions }: { order: SalesOrder; actions?: ReactNode }) {
  const has = useAuthStore((s) => s.hasPermission);
  const P = PERMISSIONS.sales;
  const summary = useDeliverySummary(order.id);
  const deliveries = useOrderDeliveries(order.id);
  const plan = useDeliveryPlan(order.id);
  const [form, setForm] = useState<HandoverForm | null>(null);
  useEffect(() => { if (plan.data) setForm(planForm(plan.data)); }, [plan.data]);
  const dirty = planDirty(form, plan.data);
  const planLocked = !has(P.orderWrite) || plan.data?.stage === 'closed';
  const savePlan = useDeliveryAction(() => api.patch(`/sales/orders/${order.id}/handover`, planBody(form!)), tx('Delivery details saved'));

  const orderOpen = order.status === 'confirmed' && !order.onHold;
  const [action, setAction] = useState<HostAction | null>(null);
  const run: RunDeliveryAction = async (key, d, tab) => {
    if (key === 'note' || key === 'print') { void openDeliveryNote(d, key === 'note' ? 'download' : 'print'); return; }
    if (['edit', 'reschedule', 'confirm'].includes(key) && !d.lines) {
      try { d = (await api.get<SalesDelivery>(`/sales/deliveries/${d.id}`)).data; } catch (e) { toast.error(apiErrorMessage(e, tx('Could not load the delivery'))); return; }
    }
    setAction({ key, delivery: d, tab });
  };

  const s = summary.data;
  const lines = s?.lines ?? [];
  const list = deliveries.data ?? [];
  const canAdd = orderOpen && has(P.deliveryWrite) && lines.some((l) => n(l.toSchedule) > 0);

  return (
    <div data-tour="sales.order.deliveries" className="space-y-3">
      {summary.isError ? <ErrorBox text={apiErrorMessage(summary.error, tx('Could not load the delivery overview'))} onRetry={() => summary.refetch()} />
        : <DeliveryOverviewBar order={order} summary={s} canAdd={canAdd} onAdd={() => setAction({ key: 'add' })} actions={actions} />}

      {deliveries.isError ? <ErrorBox text={apiErrorMessage(deliveries.error, tx('Could not load the deliveries'))} onRetry={() => deliveries.refetch()} />
        : deliveries.data && !list.length && (
          <p data-tour="sales.order.delivery-list" className="px-1 text-sm text-muted-foreground">
            {tx('No deliveries yet')}. {order.onHold ? tx('The order is on hold; deliveries resume once it is released.')
              : order.status === 'draft' ? tx('Confirm the sales order to schedule deliveries.')
                : canAdd ? tx('Check the plan, then add the first delivery.') : tx('Deliveries appear here once they are scheduled.')}
          </p>
        )}
      {order.onHold && list.length > 0 && <p className="px-1 text-sm text-amber-700 dark:text-amber-400">{tx('The order is on hold; deliveries resume once it is released.')}</p>}

      {plan.isError ? <ErrorBox text={apiErrorMessage(plan.error, tx('Could not load the delivery details'))} onRetry={() => plan.refetch()} />
        : !form || deliveries.isLoading ? <Skeleton className="h-11 w-full rounded-xl" />
          : <PlanSection form={form} onChange={setForm} locked={planLocked} startOpen={!list.length} dirty={dirty} isDefault={plan.data?.saved === false} locationName={plan.data?.locationName ?? null} />}

      {deliveries.isLoading && <Skeleton className="h-24 w-full rounded-xl" />}
      {list.length > 0 && (
        <DeliveriesTable rows={list} orderOpen={orderOpen} orderedTotal={s?.totals.length === 1 ? n(s.totals[0].ordered) : null} deadline={s?.deadline ?? null} onAction={run} />
      )}

      {s && lines.length > 0 && <LineFulfilmentTable lines={lines} deadline={s.deadline} />}

      <DeliverySecondarySections order={order} summary={s} deliveries={list} form={form} onNotes={(notes) => form && setForm({ ...form, notes })}
        locked={planLocked} orderOpen={orderOpen} onAction={run} />

      {!planLocked && form && dirty && (
        <div className="sticky bottom-0 z-10 -mx-5 flex flex-wrap items-center justify-end gap-2 border-t bg-card/95 px-5 py-2.5 backdrop-blur">
          <span className="mr-auto text-xs text-amber-600">{tx('Unsaved delivery details')}</span>
          <Button size="sm" variant="outline" disabled={savePlan.isPending} onClick={() => plan.data && setForm(planForm(plan.data))}>{tx('Cancel')}</Button>
          <Button size="sm" disabled={savePlan.isPending} onClick={() => savePlan.mutate(undefined)}><Save className="mr-1.5 h-4 w-4" />{savePlan.isPending ? tx('Saving…') : tx('Save delivery details')}</Button>
        </div>
      )}

      <DeliveryActionDialogs order={order} lines={lines} plan={planOnScreen(plan.data, form)} action={action} onAction={run} onClose={() => setAction(null)} />
    </div>
  );
}

/** The plan: open while there is nothing scheduled yet, afterwards one line with Edit. */
function PlanSection({ form, onChange, locked, startOpen, dirty, isDefault, locationName }: {
  form: HandoverForm; onChange: (f: HandoverForm) => void; locked: boolean; startOpen: boolean; dirty: boolean; isDefault: boolean; locationName: string | null;
}) {
  const [choice, setChoice] = useState<boolean | null>(null);
  const open = choice ?? (startOpen || dirty);
  const locations = useStockLocations();
  const place = planPlace(form, (id) => locations.data?.data.find((l) => l.id === id)?.name ?? (id === form.locationId ? locationName : null));
  const meta = METHOD_META[PLAN_TO_METHOD[form.method]];
  const summary = [meta.label, place, form.scheduledDate && fmtDate(form.scheduledDate), form.deadline && `${tx('Deadline')} ${fmtDate(form.deadline)}`,
    form.deliveryScope === 'full' ? tx('one full shipment') : tx('several deliveries allowed')].filter(Boolean).join(' · ');
  return (
    <section className="rounded-xl border bg-card shadow-sm">
      <div className={cn('flex items-center gap-2 px-4 py-2', open && 'border-b')}>
        <Settings2 className="h-4 w-4 shrink-0 text-primary" />
        <h3 className="shrink-0 text-sm font-semibold">{tx('Delivery plan')}</h3>
        <span className="min-w-0 flex-1 truncate text-sm text-muted-foreground" title={open ? undefined : summary}>{open ? isDefault && tx('Defaults from the order') : summary}</span>
        <Button size="sm" variant="ghost" className="h-7 text-xs" aria-expanded={open} onClick={() => setChoice(!open)}>
          {open ? tx('Hide') : locked ? tx('View') : tx('Edit')}<ChevronDown className={cn('ml-1 h-3.5 w-3.5 transition-transform', open && 'rotate-180')} />
        </Button>
      </div>
      {open && <div className="p-4"><DeliveryPlanPanel value={form} onChange={onChange} locked={locked} fallbackLocationName={locationName} trackedPerDelivery /></div>}
    </section>
  );
}

function ErrorBox({ text, onRetry }: { text: string; onRetry: () => void }) {
  return (
    <div className="flex items-center justify-between gap-3 rounded-xl border border-rose-200 bg-rose-50 px-4 py-3 text-sm text-rose-800 dark:border-rose-900 dark:bg-rose-950/30 dark:text-rose-200">
      <span>{text}</span><Button size="sm" variant="outline" onClick={onRetry}>{tx('Retry')}</Button>
    </div>
  );
}
