import { Fragment, useState, type ReactNode } from 'react';
import { ChevronRight, PackageCheck } from 'lucide-react';
import { ColumnPicker, useColumns, type ColumnDef } from '@/components/column-picker';
import { date as fmtDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import type { SummaryLine } from '@/features/sales/delivery-api';
import { PickedCell } from './HandoverDeliveryView';
import { isLate, lineExceptions } from './delivery-view';
import { Detail, LineBar, Section, n, qty, qtyUnit } from './delivery-ui';
import { localDay } from '@/lib/dates';

type OrderLineCol = 'product' | 'scheduledDate' | 'deadline' | 'ordered' | 'scheduled' | 'picked' | 'dispatched' | 'delivered' | 'invoiced'
  | 'returned' | 'exceptions' | 'outstanding' | 'toSchedule' | 'progress';

const ORDER_LINE_COLS: ColumnDef<OrderLineCol>[] = [
  { key: 'product', label: tx('Product'), locked: true },
  { key: 'scheduledDate', label: tx('Date scheduled'), defaultVisible: false },
  { key: 'deadline', label: tx('Deadline'), defaultVisible: false },
  { key: 'ordered', label: tx('Ordered'), locked: true },
  { key: 'scheduled', label: tx('Scheduled qty') },
  { key: 'picked', label: tx('Picked'), defaultVisible: false },
  { key: 'dispatched', label: tx('Dispatched') },
  { key: 'delivered', label: tx('Delivered') },
  { key: 'invoiced', label: tx('Invoiced'), defaultVisible: false },
  { key: 'returned', label: tx('Returned'), defaultVisible: false },
  { key: 'exceptions', label: tx('Exceptions'), defaultVisible: false },
  { key: 'outstanding', label: tx('Outstanding') },
  { key: 'toSchedule', label: tx('To schedule'), defaultVisible: false },
  { key: 'progress', label: tx('Progress'), defaultVisible: false },
];

/** Fulfilment per order line: the quantities that matter daily, the rest when a row is opened (or as a column). */
export function LineFulfilmentTable({ lines, deadline }: { lines: SummaryLine[]; deadline: string | null }) {
  const cols = useColumns<OrderLineCol>('order-delivery-lines', ORDER_LINE_COLS);
  const on = cols.shown;
  const [open, setOpen] = useState<Record<string, boolean>>({});
  const today = localDay();
  const th = 'px-3 py-2';
  const right = cn(th, 'whitespace-nowrap text-right tabular-nums');
  const toggle = (id: string) => setOpen((x) => ({ ...x, [id]: !x[id] }));
  return (
    <div data-tour="sales.order.line-fulfilment">
      <Section icon={PackageCheck} title={tx('Fulfilment by order line')} bodyClassName="p-0" headerClassName="py-2" actions={<ColumnPicker columns={cols} className="hidden h-7 w-7 lg:inline-flex" />}>
        <ul className="divide-y lg:hidden">
          {lines.map((l) => {
            const late = isLate(deadline, n(l.outstanding), today);
            return (
              <li key={l.lineId} className="space-y-1.5 px-3 py-2.5 text-sm">
                <LineName l={l} late={late} expanded={!!open[l.lineId]} onToggle={() => toggle(l.lineId)} />
                <dl className="grid grid-cols-3 gap-x-2 gap-y-1.5 pl-6 sm:grid-cols-5">
                  <Detail label={tx('Ordered')}>{qtyUnit(l.ordered, l.uomCode)}</Detail>
                  <Detail label={tx('Scheduled')}>{qtyUnit(l.scheduled, l.uomCode)}</Detail>
                  <Detail label={tx('Dispatched')}>{qtyUnit(l.dispatched, l.uomCode)}</Detail>
                  <Detail label={tx('Delivered')}>{qtyUnit(l.delivered, l.uomCode)}</Detail>
                  <Detail label={tx('Outstanding')}><Flag v={n(l.outstanding)}>{qtyUnit(l.outstanding, l.uomCode)}</Flag></Detail>
                </dl>
                {open[l.lineId] && <div className="border-t pl-6 pt-2"><LineDetails l={l} deadline={deadline} late={late} /></div>}
              </li>
            );
          })}
        </ul>
        <div className="hidden overflow-x-auto lg:block">
          <table className="w-full text-sm">
            <thead className="bg-muted/40 text-left text-[11px] font-semibold uppercase tracking-wide text-muted-foreground">
              <tr>
                <th className={th}>{tx('Product')}</th>
                {on('scheduledDate') && <th className={th}>{tx('Date scheduled')}</th>}
                {on('deadline') && <th className={th}>{tx('Deadline')}</th>}
                <th className={right}>{tx('Ordered')}</th>
                {on('scheduled') && <th className={right}>{tx('Scheduled')}</th>}
                {on('picked') && <th className={right}>{tx('Picked')}</th>}
                {on('dispatched') && <th className={right}>{tx('Dispatched')}</th>}
                {on('delivered') && <th className={right}>{tx('Delivered')}</th>}
                {on('invoiced') && <th className={right}>{tx('Invoiced')}</th>}
                {on('returned') && <th className={right}>{tx('Returned')}</th>}
                {on('exceptions') && <th className={right}>{tx('Exceptions')}</th>}
                {on('outstanding') && <th className={right}>{tx('Outstanding')}</th>}
                {on('toSchedule') && <th className={right}>{tx('To schedule')}</th>}
                {on('progress') && <th className={cn(th, 'w-40')}>{tx('Progress')}</th>}
              </tr>
            </thead>
            <tbody>
              {lines.map((l) => {
                const u = (v: number | string | null | undefined) => qtyUnit(v, l.uomCode);
                const exceptions = lineExceptions(l);
                const returned = n(l.customerReturned) + n(l.returned);
                const late = isLate(deadline, n(l.outstanding), today);
                const expanded = !!open[l.lineId];
                return (
                  <Fragment key={l.lineId}>
                    <tr className="border-t">
                      <td className={th}>
                        <LineName l={l} late={late} expanded={expanded} onToggle={() => toggle(l.lineId)} />
                      </td>
                      {on('scheduledDate') && <td className={cn(th, 'whitespace-nowrap')}>{whenLabel(l)}</td>}
                      {on('deadline') && <td className={cn(th, 'whitespace-nowrap', late && 'font-medium text-rose-600')}>{deadline ? fmtDate(deadline) : '—'}</td>}
                      <td className={right}>{u(l.ordered)}</td>
                      {on('scheduled') && <td className={right}>{u(l.scheduled)}</td>}
                      {on('picked') && <td className={right}><PickedCell picked={n(l.picked)} ordered={n(l.ordered)} /></td>}
                      {on('dispatched') && <td className={right}>{u(l.dispatched)}</td>}
                      {on('delivered') && <td className={cn(right, n(l.delivered) > 0 && 'font-medium text-emerald-700 dark:text-emerald-400')}>{u(l.delivered)}</td>}
                      {on('invoiced') && <td className={right}>{u(l.invoiced)}</td>}
                      {on('returned') && <td className={cn(right, returned > 0 && 'font-medium text-orange-600')}>{returned > 0 ? u(returned) : '—'}</td>}
                      {on('exceptions') && <td className={cn(right, exceptions > 0 && 'text-amber-600')}>{exceptions > 0 ? u(exceptions) : '—'}</td>}
                      {on('outstanding') && <td className={cn(right, 'font-medium', n(l.outstanding) > 0 && 'text-amber-700 dark:text-amber-400')}>{u(l.outstanding)}</td>}
                      {on('toSchedule') && <td className={right}>{u(l.toSchedule)}</td>}
                      {on('progress') && <td className={th}><LineBar {...barOf(l)} /></td>}
                    </tr>
                    {expanded && <tr className="bg-muted/20"><td colSpan={cols.count} className="px-4 pb-3 pl-9 pt-1"><LineDetails l={l} deadline={deadline} late={late} /></td></tr>}
                  </Fragment>
                );
              })}
            </tbody>
          </table>
        </div>
      </Section>
    </div>
  );
}

const Flag = ({ v, children }: { v: number; children: ReactNode }) => <span className={cn(v > 0 && 'font-medium text-amber-700 dark:text-amber-400')}>{children}</span>;

const whenLabel = (l: SummaryLine) => (l.scheduledDate ? fmtDate(l.scheduledDate) : l.lastDeliveredAt ? `${tx('Delivered')} ${fmtDate(l.lastDeliveredAt)}` : '—');
const barOf = (l: SummaryLine) => ({ ordered: n(l.ordered), delivered: n(l.delivered), dispatched: n(l.dispatched), scheduled: n(l.scheduled) });

/** Product with its warnings (late, exceptions, returns); opens the line's details. */
function LineName({ l, late, expanded, onToggle }: { l: SummaryLine; late: boolean; expanded: boolean; onToggle: () => void }) {
  const exceptions = lineExceptions(l);
  const returned = n(l.customerReturned) + n(l.returned);
  return (
    <button type="button" aria-expanded={expanded} onClick={onToggle} className="flex items-start gap-1.5 text-left">
      <ChevronRight className={cn('mt-0.5 h-4 w-4 shrink-0 text-muted-foreground transition-transform', expanded && 'rotate-90')} />
      <span>
        <span className="font-medium">{l.productName ?? l.description}</span>
        {l.productName && l.description && l.description !== l.productName && <span className="block text-xs text-muted-foreground">{l.description}</span>}
        {(late || exceptions > 0 || returned > 0) && (
          <span className="flex flex-wrap gap-x-2 text-[11px] font-medium">
            {late && <span className="text-rose-600">{tx('Past the deadline')}</span>}
            {exceptions > 0 && <span className="text-amber-700 dark:text-amber-400">{qty(exceptions)} {tx('rejected, damaged or short')}</span>}
            {returned > 0 && <span className="text-orange-600">{qty(returned)} {tx('returned')}</span>}
          </span>
        )}
      </span>
    </button>
  );
}

/** Everything else the server knows about the line. */
function LineDetails({ l, deadline, late }: { l: SummaryLine; deadline: string | null; late: boolean }) {
  const u = (v: number | string | null | undefined) => qtyUnit(v, l.uomCode);
  return (
    <dl className="grid grid-cols-2 gap-x-6 gap-y-2 sm:grid-cols-4 xl:grid-cols-6">
      <Detail label={tx('Date scheduled')}>{whenLabel(l)}</Detail>
      <Detail label={tx('Deadline')}><span className={cn(late && 'font-medium text-rose-600')}>{deadline ? fmtDate(deadline) : '—'}</span></Detail>
      <Detail label={tx('To schedule')}>{u(l.toSchedule)}</Detail>
      <Detail label={tx('Picked')}><PickedCell picked={n(l.picked)} ordered={n(l.ordered)} /></Detail>
      <Detail label={tx('Invoiced')}>{u(l.invoiced)}</Detail>
      <Detail label={tx('Rejected')}><Flag v={n(l.rejected)}>{u(l.rejected)}</Flag></Detail>
      <Detail label={tx('Damaged')}><Flag v={n(l.damaged)}>{u(l.damaged)}</Flag></Detail>
      <Detail label={tx('Shortage')}><Flag v={n(l.shortage)}>{u(l.shortage)}</Flag></Detail>
      <Detail label={tx('Returned loads')}><Flag v={n(l.returned)}>{u(l.returned)}</Flag></Detail>
      <Detail label={tx('Customer returns')}><Flag v={n(l.customerReturned)}>{u(l.customerReturned)}</Flag></Detail>
      <Detail label={`${tx('Progress')} · ${qty(l.percentDelivered)}%`} className="col-span-2 [&>dd]:mt-2"><LineBar {...barOf(l)} /></Detail>
    </dl>
  );
}
