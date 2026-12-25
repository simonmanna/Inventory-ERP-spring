import { useMemo, useState } from 'react';
import { Eye, FileText, MoreVertical, Search, Truck } from 'lucide-react';
import { ColumnPicker, useColumns, type ColumnDef } from '@/components/column-picker';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuSeparator, DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { Input } from '@/components/ui/input';
import { date as fmtDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import type { DeliveryStage, SalesDelivery } from '@/features/sales/delivery-api';
import { useDeliveryActionDefs, type DeliveryActionKey, type DeliveryDetailTab } from './DeliveryDetailDialog';
import { deliveryUnit, isLate, nextAction } from './delivery-view';
import { METHOD_META, STAGE_META, Section, StageBadge, n, qty, qtyUnit, scheduleLabel } from './delivery-ui';
import { localDay } from '@/lib/dates';

export type RunDeliveryAction = (key: DeliveryActionKey, d: SalesDelivery, tab?: DeliveryDetailTab) => void;

type StageFilter = 'all' | 'active' | DeliveryStage;
type DeliveryCol = 'note' | 'scheduled' | 'deadline' | 'method' | 'warehouse' | 'driver' | 'planned' | 'dispatched' | 'delivered'
  | 'returned' | 'deliveredAt' | 'scope';

const DELIVERY_COLS: ColumnDef<DeliveryCol>[] = [
  { key: 'note', label: tx('Delivery note'), defaultVisible: false },
  { key: 'scheduled', label: tx('Date scheduled') },
  { key: 'deadline', label: tx('Deadline'), defaultVisible: false },
  { key: 'method', label: tx('Method') },
  { key: 'warehouse', label: tx('Warehouse'), defaultVisible: false },
  { key: 'driver', label: tx('Driver / vehicle') },
  { key: 'planned', label: tx('Planned') },
  { key: 'dispatched', label: tx('Dispatched') },
  { key: 'delivered', label: tx('Delivered') },
  { key: 'returned', label: tx('Returned / rejected'), defaultVisible: false },
  { key: 'deliveredAt', label: tx('Delivered on'), defaultVisible: false },
  { key: 'scope', label: tx('Scope'), defaultVisible: false },
];

/** Search and status filter appear once the list is long enough to need them. */
const FILTER_FROM = 6;
const OPEN_STAGES: DeliveryStage[] = ['scheduled', 'dispatched', 'in_transit'];

/** The deliveries of the order, each with its next step: the working area of the tab. Stacked below xl: the sidebar leaves too little width for the table. */
export function DeliveriesTable({ rows, orderOpen, orderedTotal, deadline, onAction }: {
  rows: SalesDelivery[]; orderOpen: boolean; orderedTotal: number | null; deadline: string | null; onAction: RunDeliveryAction;
}) {
  const cols = useColumns<DeliveryCol>('order-deliveries', DELIVERY_COLS);
  const on = cols.shown;
  const [filter, setFilter] = useState<StageFilter>('all');
  const [search, setSearch] = useState('');
  const filterable = rows.length >= FILTER_FROM;
  const ordered = useMemo(() => [...rows].sort((a, b) => (a.createdAt < b.createdAt ? -1 : 1)), [rows]);
  const shown = !filterable ? ordered : ordered.filter((d) => {
    if (filter === 'active' && !OPEN_STAGES.includes(d.stage)) return false;
    if (filter !== 'all' && filter !== 'active' && d.stage !== filter) return false;
    const q = search.trim().toLowerCase();
    return !q || [d.code, d.driverName, d.vehiclePlate, d.deliveryNoteNumber, d.trackingNumber, d.transportCompany].some((v) => v?.toLowerCase().includes(q));
  });
  const today = localDay();
  const lateFor = (d: SalesDelivery) => [...OPEN_STAGES, 'failed'].includes(d.stage) && isLate(deadline, 1, today);
  const th = 'px-3 py-2';
  const right = cn(th, 'whitespace-nowrap text-right tabular-nums');

  return (
    <div data-tour="sales.order.delivery-list">
      <Section icon={Truck} title={<>{tx('Deliveries')} <span className="font-normal text-muted-foreground">({rows.filter((d) => d.stage !== 'cancelled').length})</span></>}
        bodyClassName="p-0" headerClassName="py-2" actions={
          <>
            {filterable && <>
              <div className="relative">
                <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground" />
                <Input className="h-8 w-44 pl-8 text-xs" placeholder={tx('Search deliveries')} value={search} onChange={(e) => setSearch(e.target.value)} aria-label={tx('Search deliveries')} />
              </div>
              <select className="h-8 rounded-md border bg-background px-2 text-xs" value={filter} onChange={(e) => setFilter(e.target.value as StageFilter)} aria-label={tx('Filter by status')}>
                <option value="all">{tx('All statuses')}</option><option value="active">{tx('Open (not yet delivered)')}</option>
                {(Object.keys(STAGE_META) as DeliveryStage[]).map((k) => <option key={k} value={k}>{STAGE_META[k].label}</option>)}
              </select>
            </>}
            <ColumnPicker columns={cols} className="hidden h-8 w-8 xl:inline-flex" />
          </>
        }>
        {!shown.length ? <p className="px-4 py-5 text-center text-sm text-muted-foreground">{tx('No deliveries match the filter.')}</p> : <>
          <ul className="divide-y xl:hidden">{shown.map((d) => <DeliveryCard key={d.id} d={d} orderOpen={orderOpen} onAction={onAction} />)}</ul>
          <div className="hidden overflow-x-auto xl:block">
            <table className="w-full text-sm">
              <thead className="bg-muted/40 text-left text-[11px] font-semibold uppercase tracking-wide text-muted-foreground">
                <tr>
                  <th className={th}>{tx('Delivery no.')}</th>
                  {on('note') && <th className={th}>{tx('Delivery note')}</th>}
                  {on('scheduled') && <th className={th}>{tx('Scheduled')}</th>}
                  {on('deadline') && <th className={th}>{tx('Deadline')}</th>}
                  {on('method') && <th className={th}>{tx('Method')}</th>}
                  {on('warehouse') && <th className={th}>{tx('Warehouse')}</th>}
                  {on('driver') && <th className={cn(th, 'whitespace-nowrap')}>{tx('Driver / vehicle')}</th>}
                  {on('planned') && <th className={right}>{tx('Planned')}</th>}
                  {on('dispatched') && <th className={right}>{tx('Dispatched')}</th>}
                  {on('delivered') && <th className={right}>{tx('Delivered')}</th>}
                  {on('returned') && <th className={right}>{tx('Returned')}</th>}
                  {on('deliveredAt') && <th className={th}>{tx('Delivered on')}</th>}
                  {on('scope') && <th className={th}>{tx('Scope')}</th>}
                  <th className={th}>{tx('Status')}</th><th className={right}>{tx('Actions')}</th>
                </tr>
              </thead>
              <tbody>
                {shown.map((d) => {
                  const M = d.deliveryMethod ? METHOD_META[d.deliveryMethod] : null;
                  const unit = deliveryUnit(d);
                  const muted = d.stage === 'cancelled';
                  const share = orderedTotal && !muted ? Math.round((n(d.plannedQty) / orderedTotal) * 100) : null;
                  return (
                    <tr key={d.id} className={cn('border-t transition-colors hover:bg-muted/30', muted && 'text-muted-foreground')}>
                      <td className={th}><DeliveryName d={d} withNote={!on('note')} onAction={onAction} /></td>
                      {on('note') && <td className={th}>{d.deliveryNoteNumber ? <NoteLink d={d} onAction={onAction} /> : <span className="text-[11px] text-muted-foreground">{tx('At dispatch')}</span>}</td>}
                      {on('scheduled') && <td className={cn(th, 'whitespace-nowrap')}>{scheduleLabel(d.plannedDate, d.scheduledTime)}</td>}
                      {on('deadline') && <td className={cn(th, 'whitespace-nowrap', lateFor(d) && 'font-medium text-rose-600')}>{deadline ? fmtDate(deadline) : '—'}</td>}
                      {on('method') && <td className={th}>{M ? <span className="flex items-center gap-1.5 whitespace-nowrap"><M.icon className="h-4 w-4 shrink-0 text-muted-foreground" />{M.label}</span> : '—'}</td>}
                      {on('warehouse') && <td className={th}>{d.locationName ?? '—'}{d.destinationLocationName && <span className="block text-[11px] text-muted-foreground">→ {d.destinationLocationName}</span>}</td>}
                      {on('driver') && <td className={th}>{d.driverName || d.transportCompany || '—'}<span className="block text-[11px] text-muted-foreground">{[d.vehiclePlate, d.trackingNumber].filter(Boolean).join(' · ')}</span></td>}
                      {on('planned') && <td className={right}><Planned d={d} /></td>}
                      {on('dispatched') && <td className={right}>{d.dispatchedAt ? (unit ? qtyUnit(d.dispatchedQty, unit) : '✓') : '—'}</td>}
                      {on('delivered') && <td className={right}><Delivered d={d} /></td>}
                      {on('returned') && <td className={cn(right, d.stage === 'returned' && 'font-medium text-orange-600')}>
                        {d.stage === 'returned' ? (unit ? qtyUnit(d.dispatchedQty, unit) : tx('All')) : n(d.rejectedQty) > 0 ? (unit ? qtyUnit(d.rejectedQty, unit) : '✓') : '—'}</td>}
                      {on('deliveredAt') && <td className={cn(th, 'whitespace-nowrap')}>{d.deliveredAt ? fmtDate(d.deliveredAt) : '—'}</td>}
                      {on('scope') && <td className={cn(th, 'whitespace-nowrap text-xs')}>{share === null ? '—' : `${share >= 100 ? tx('Full') : tx('Partial')} (${share}%)`}</td>}
                      <td className={th}><StageBadge stage={d.stage} /></td>
                      <td className={right}><RowActions d={d} orderOpen={orderOpen} onAction={onAction} /></td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </>}
      </Section>
    </div>
  );
}

function NoteLink({ d, onAction }: { d: SalesDelivery; onAction: RunDeliveryAction }) {
  return (
    <button type="button" className="inline-flex items-center gap-1 whitespace-nowrap text-xs text-primary hover:underline" title={tx('Print delivery note')} onClick={() => onAction('print', d)}>
      <FileText className="h-3 w-3" />{d.deliveryNoteNumber}</button>
  );
}

function DeliveryName({ d, withNote, onAction }: { d: SalesDelivery; withNote: boolean; onAction: RunDeliveryAction }) {
  return (
    <>
      <button type="button" className="whitespace-nowrap font-semibold hover:text-primary hover:underline" onClick={() => onAction('view', d)}>{d.code}</button>
      <div className="flex flex-wrap gap-x-1.5 gap-y-0.5 text-[11px] text-muted-foreground">
        {withNote && d.deliveryNoteNumber && <NoteLink d={d} onAction={onAction} />}
        {d.rescheduledFromId && <span className="rounded bg-muted px-1">{tx('Rescheduled')}</span>}
        {d.approvalRequired && !d.approvedAt && <span className="rounded bg-amber-100 px-1 text-amber-800 dark:bg-amber-950 dark:text-amber-300">{tx('Needs approval')}</span>}
      </div>
    </>
  );
}

function Planned({ d }: { d: SalesDelivery }) {
  const unit = deliveryUnit(d);
  return <>{unit ? qtyUnit(d.plannedQty, unit) : `${d.lineCount} ${d.lineCount === 1 ? tx('product') : tx('products')}`}</>;
}

function Delivered({ d }: { d: SalesDelivery }) {
  const unit = deliveryUnit(d);
  return (
    <>
      {d.deliveredAt ? (unit ? qtyUnit(d.deliveredQty, unit) : '✓') : '—'}
      {(n(d.rejectedQty) > 0 || n(d.damagedQty) > 0) && (
        <span className="block text-[11px] text-amber-600">{n(d.rejectedQty) > 0 && `${qty(d.rejectedQty)} ${tx('rej.')}`} {n(d.damagedQty) > 0 && `${qty(d.damagedQty)} ${tx('dmg.')}`}</span>
      )}
    </>
  );
}

/** What the delivery waits for as a button (or View), and everything the user may do in the ⋮ menu. */
function RowActions({ d, orderOpen, onAction }: { d: SalesDelivery; orderOpen: boolean; onAction: RunDeliveryAction }) {
  const acts = useDeliveryActionDefs()(d, orderOpen).filter((a) => a.key !== 'note' && a.key !== 'print');
  const next = nextAction(acts);
  return (
    <div className="flex items-center justify-end gap-1">
      {next ? (
        <Button size="sm" className="h-7 px-2.5 text-xs" onClick={() => onAction(next.key, d)}><next.icon className="mr-1 h-3.5 w-3.5" />{next.key === 'dispatch' ? tx('Dispatch') : next.label}</Button>
      ) : (
        <Button size="sm" variant="outline" className="h-7 px-2.5 text-xs" onClick={() => onAction('view', d)}><Eye className="mr-1 h-3.5 w-3.5" />{tx('View')}</Button>
      )}
      <DropdownMenu>
        <DropdownMenuTrigger asChild><Button size="icon" variant="ghost" className="h-7 w-7" aria-label={tx('More actions')}><MoreVertical className="h-4 w-4" /></Button></DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-56">
          <DropdownMenuItem onClick={() => onAction('view', d)}><Eye className="mr-2 h-4 w-4" />{tx('View details')}</DropdownMenuItem>
          {acts.map((a) => (
            <DropdownMenuItem key={a.key} className={cn(a.danger && 'text-rose-600 focus:text-rose-700')} onClick={() => onAction(a.key, d)}>
              <a.icon className="mr-2 h-4 w-4" />{a.label}</DropdownMenuItem>
          ))}
          {d.deliveryNoteNumber && <>
            <DropdownMenuSeparator />
            <DropdownMenuItem onClick={() => onAction('note', d)}><FileText className="mr-2 h-4 w-4" />{tx('Delivery note (PDF)')}</DropdownMenuItem>
            <DropdownMenuItem onClick={() => onAction('print', d)}><FileText className="mr-2 h-4 w-4" />{tx('Print delivery note')}</DropdownMenuItem>
          </>}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}

function DeliveryCard({ d, orderOpen, onAction }: { d: SalesDelivery; orderOpen: boolean; onAction: RunDeliveryAction }) {
  const M = d.deliveryMethod ? METHOD_META[d.deliveryMethod] : null;
  return (
    <li className="space-y-1.5 px-4 py-3 text-sm">
      <div className="flex items-start justify-between gap-2"><div><DeliveryName d={d} withNote onAction={onAction} /></div><StageBadge stage={d.stage} /></div>
      <p className="text-xs text-muted-foreground">{[scheduleLabel(d.plannedDate, d.scheduledTime), M?.label, d.driverName || d.transportCompany, d.vehiclePlate, d.trackingNumber].filter(Boolean).join(' · ')}</p>
      <div className="flex items-end justify-between gap-2">
        <p className="text-xs"><span className="text-muted-foreground">{tx('Planned')}</span> <Planned d={d} />
          {d.deliveredAt && <><span className="ml-2 text-muted-foreground">{tx('Delivered')}</span> <Delivered d={d} /></>}</p>
        <RowActions d={d} orderOpen={orderOpen} onAction={onAction} />
      </div>
    </li>
  );
}
