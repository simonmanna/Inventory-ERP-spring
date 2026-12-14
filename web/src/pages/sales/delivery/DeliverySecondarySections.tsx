import type { ReactNode } from 'react';
import { AlertTriangle, Boxes, ClipboardCheck, FileText, FolderOpen, MapPin, Undo2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import { useRecordAttachments } from '@/features/dms/api';
import { useOrderAtp, type SalesOrder } from '@/features/sales/api';
import { openDeliveryNote, type DeliverySummary, type SalesDelivery } from '@/features/sales/delivery-api';
import { date as fmtDate, dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { AvailabilityPanel } from '../AvailabilityPanel';
import { SendAgainPanel } from '../OrderRecoveryPanels';
import type { HandoverForm } from '../handover-draft';
import type { RunDeliveryAction } from './DeliveriesTable';
import { useDeliveryActionDefs, type DeliveryActionKey } from './DeliveryDetailDialog';
import { DeliveryDocuments, ReturnsList, orderReturnView } from './delivery-docs';
import { deliveryUnit, groupDeliveries, isCovered, lineExceptions, showsAvailability } from './delivery-view';
import { DisclosureRow, STAGE_META, StageBadge, n, qty, qtyUnit, scheduleLabel } from './delivery-ui';

/**
 * Everything around the deliveries that is looked up now and then, one expandable row each with a live summary:
 * instructions, tracking, proof of delivery, documents, stock, exceptions and returns. Rows about deliveries show only
 * once there are deliveries.
 */
export function DeliverySecondarySections({ order, summary, deliveries: list, form, onNotes, locked, orderOpen, onAction }: {
  order: SalesOrder; summary: DeliverySummary | undefined; deliveries: SalesDelivery[]; form: HandoverForm | null; onNotes: (v: string) => void;
  locked: boolean; orderOpen: boolean; onAction: RunDeliveryAction;
}) {
  const P = PERMISSIONS.sales;
  const canWrite = useAuthStore((s) => s.hasPermission(P.deliveryWrite));
  const canReadFiles = useAuthStore((s) => s.hasPermission(PERMISSIONS.dms.documentRead));
  const files = useRecordAttachments('sales_order_delivery', order.id, canReadFiles);
  const lines = summary?.lines ?? [];
  const { onRoad, proven, problems } = groupDeliveries(list);
  const notes = list.filter((d) => d.deliveryNoteNumber);
  const returns = summary?.returns ?? [];
  const badLines = lines.filter((l) => lineExceptions(l) > 0);
  const stockMatters = showsAvailability(order.status, lines, n(summary?.stages.scheduled));
  const atp = useOrderAtp(order.id, stockMatters);
  const short = atp.data?.lines.filter((l) => !isCovered(l)).length ?? 0;
  const hasDeliveries = list.length > 0;
  const fileCount = files.data?.length ?? 0;
  const count = (v: number, one: string, many: string) => `${v} ${v === 1 ? one : many}`;

  return (
    <section className="divide-y overflow-hidden rounded-xl border bg-card shadow-sm">
      <DisclosureRow icon={FileText} title={tx('Delivery notes / instructions')} summary={form?.notes.trim() || tx('None')}>
        {form && (
          <div className="space-y-1">
            <Textarea rows={2} maxLength={500} disabled={locked} value={form.notes} aria-label={tx('Delivery notes / instructions')}
              placeholder={tx('e.g. Please deliver during working hours (8 AM – 5 PM).')} onChange={(e) => onNotes(e.target.value)} />
            <p className="text-right text-[11px] text-muted-foreground">{form.notes.length}/500</p>
          </div>
        )}
      </DisclosureRow>

      {hasDeliveries && (
        <DisclosureRow icon={MapPin} title={tx('Tracking & confirmation')} summary={onRoad.length ? `${onRoad.length} ${tx('awaiting proof of delivery')}` : tx('Nothing on the road')}>
          <DeliveryRows list={onRoad} empty={tx('Dispatched deliveries show here until the customer confirms them.')} orderOpen={orderOpen} action="confirm" onAction={onAction}
            facts={(d) => [
              [d.driverName || d.transportCompany, d.vehiclePlate].filter(Boolean).join(' · '), d.trackingNumber && `${tx('Tracking no.')} ${d.trackingNumber}`,
              d.dispatchedAt && `${tx('Dispatched')} ${dateTime(d.dispatchedAt)}`, d.expectedArrivalAt && `${tx('Expected arrival')} ${dateTime(d.expectedArrivalAt)}`,
            ]} />
        </DisclosureRow>
      )}

      {hasDeliveries && (
        <DisclosureRow icon={ClipboardCheck} title={tx('Proof of delivery')} summary={proven.length ? `${proven.length} ${tx('confirmed')}` : tx('None yet')}>
          <DeliveryRows list={proven} empty={tx('Proof of delivery is recorded once the goods arrive.')} orderOpen={orderOpen} onAction={onAction}
            button={(d) => <Button size="sm" variant="outline" className="h-7 text-xs" onClick={() => onAction('view', d, 'pod')}>{tx('View proof')}</Button>}
            facts={(d) => {
              const u = deliveryUnit(d);
              return [
                d.deliveredAt && `${tx('Delivered')} ${dateTime(d.deliveredAt)}`, u && `${tx('Accepted')} ${qtyUnit(d.deliveredQty, u)}`,
                n(d.rejectedQty) > 0 && `${tx('Rejected')} ${qtyUnit(d.rejectedQty, u)}`, n(d.damagedQty) > 0 && `${tx('Damaged')} ${qtyUnit(d.damagedQty, u)}`,
              ];
            }} />
        </DisclosureRow>
      )}

      <DisclosureRow icon={FolderOpen} title={tx('Delivery documents')}
        summary={[notes.length && count(notes.length, tx('delivery note'), tx('delivery notes')), fileCount && count(fileCount, tx('file'), tx('files'))].filter(Boolean).join(' · ') || tx('None')}>
        <DeliveryDocuments bare
          notes={notes.map((d) => ({
            key: d.id, number: d.deliveryNoteNumber!,
            caption: `${d.code} · ${d.dispatchedAt ? fmtDate(d.dispatchedAt) : scheduleLabel(d.plannedDate, d.scheduledTime)} · ${STAGE_META[d.stage]?.label ?? d.stage}`,
            onPrint: () => void openDeliveryNote(d, 'print'), onDownload: () => void openDeliveryNote(d, 'download'),
          }))}
          emptyNote={tx('Each delivery gets a numbered delivery note when it is dispatched.')}
          attachments={{ resType: 'sales_order_delivery', resId: order.id, writePermission: P.deliveryWrite }} />
      </DisclosureRow>

      {stockMatters && !!atp.data?.lines.length && (
        <DisclosureRow icon={Boxes} title={tx('Availability')} data-tour="sales.order.availability" tone={short ? 'amber' : undefined}
          summary={short ? `${count(short, tx('line'), tx('lines'))} ${tx('short')}` : tx('All in stock or reserved')}>
          <AvailabilityPanel order={order} />
        </DisclosureRow>
      )}

      {hasDeliveries && (
        <DisclosureRow icon={AlertTriangle} title={tx('Exceptions')} tone={problems.length || badLines.length ? 'amber' : undefined}
          summary={problems.length ? count(problems.length, tx('delivery'), tx('deliveries')) : badLines.length ? count(badLines.length, tx('line'), tx('lines')) : tx('None')}>
          <div className="space-y-4">
            <DeliveryRows list={problems} empty={tx('No failed, returned or short deliveries.')} orderOpen={orderOpen} action="reschedule" onAction={onAction}
              facts={(d) => [d.returnReason ?? d.cancelReason, scheduleLabel(d.plannedDate, d.scheduledTime)]} />
            {badLines.length > 0 && (
              <ul className="divide-y rounded-lg border text-sm">
                {badLines.map((l) => (
                  <li key={l.lineId} className="flex flex-wrap items-center justify-between gap-x-4 px-3 py-2">
                    <span className="font-medium">{l.productName ?? l.description}</span>
                    <span className="text-xs text-muted-foreground">{tx('Rejected')} {qty(l.rejected)} · {tx('Damaged')} {qty(l.damaged)} · {tx('Shortage')} {qty(l.shortage)} {l.uomCode}</span>
                  </li>
                ))}
              </ul>
            )}
            {order.status !== 'draft' && <SendAgainPanel orderId={order.id} canWrite={canWrite} />}
          </div>
        </DisclosureRow>
      )}

      {(hasDeliveries || returns.length > 0) && (
        <DisclosureRow icon={Undo2} title={tx('Returns')} summary={returns.length ? count(returns.length, tx('customer return'), tx('customer returns')) : tx('None')}>
          {returns.length ? <ReturnsList returns={returns.map(orderReturnView)} empty="" /> : <p className="text-sm text-muted-foreground">{tx('No customer returns on this order.')}</p>}
        </DisclosureRow>
      )}
    </section>
  );
}

/** Compact rows of some deliveries: number, status, a few facts and the one action that belongs to the section. */
function DeliveryRows({ list, empty, facts, action, button, orderOpen, onAction }: {
  list: SalesDelivery[]; empty: string; facts: (d: SalesDelivery) => Array<string | false | 0 | null | undefined>; action?: DeliveryActionKey;
  button?: (d: SalesDelivery) => ReactNode; orderOpen: boolean; onAction: RunDeliveryAction;
}) {
  const defs = useDeliveryActionDefs();
  if (!list.length) return <p className="text-sm text-muted-foreground">{empty}</p>;
  return (
    <ul className="divide-y rounded-lg border text-sm">
      {list.map((d) => {
        const a = action && defs(d, orderOpen).find((x) => x.key === action);
        return (
          <li key={d.id} className="flex flex-wrap items-center gap-x-3 gap-y-1 px-3 py-2">
            <button type="button" className="font-semibold hover:text-primary hover:underline" onClick={() => onAction('view', d)}>{d.code}</button>
            <StageBadge stage={d.stage} />
            <span className="min-w-0 flex-1 text-xs text-muted-foreground">{facts(d).filter(Boolean).join(' · ')}</span>
            {a && <Button size="sm" variant="outline" className="h-7 text-xs" onClick={() => onAction(a.key, d)}><a.icon className="mr-1 h-3.5 w-3.5" />{a.label}</Button>}
            {button?.(d)}
          </li>
        );
      })}
    </ul>
  );
}
