import { orgCur } from '@/features/pos/currency';
// Odoo-style Orders panel: every OPEN order across all types, resumable in the
// terminal. Rows show time / ref / customer / type + table badges / amount /
// status, with search, type filters, pagination and a delete (cancel) action.
import React, { useEffect, useMemo, useState } from 'react';
import { Search, Trash2, Plus, ChevronLeft, ChevronRight, ClipboardList, X, Loader2, User } from 'lucide-react';
import { toast } from 'sonner';
import { useOrdersList, useCancelOrder, type OpenOrderRow } from './api';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { apiErrorMessage } from '@/lib/api-error';
import { removalRefused } from '@/features/pos/retail-sale';
import { OverrideDialog, type OverrideResult } from './OverrideDialog';
import { currencyDecimals } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { companyClock, localDay } from '@/lib/dates';

const fmt = (n: number | string) =>
  `${orgCur()} ${Number(n || 0).toLocaleString(undefined, { maximumFractionDigits: currencyDecimals(orgCur()) })}`;
const PAGE_SIZE = 8;

type TypeFilter = 'all' | 'dine_in' | 'takeaway' | 'delivery';

const TYPE_LABEL: Record<string, string> = { dine_in: tx('Dine In'), takeaway: tx('Takeaway'), delivery: tx('Delivery') };
const TYPE_STYLE: Record<string, string> = {
  dine_in: 'bg-sky-100 text-sky-700',
  takeaway: 'bg-amber-100 text-amber-700',
  delivery: 'bg-violet-100 text-violet-700',
};

/**
 * Odoo maps a billed-but-unpaid order to "Payment"; everything else is "Ongoing".
 * (`served` is the legacy alias of `completed` — accepted while old Android
 * clients are still in the field.)
 */
const statusPill = (status: string) =>
  status === 'completed' || status === 'served'
    ? { label: tx('Payment'), cls: 'bg-indigo-500 text-white' }
    : { label: tx('Ongoing'), cls: 'bg-sky-500 text-white' };

const fmtWhen = (iso: string) => {
  const d = companyClock(new Date(iso));
  const time = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  const sameDay = localDay(d) === localDay();
  return { day: sameDay ? tx('Today') : d.toLocaleDateString([], { day: '2-digit', month: 'short', year: 'numeric' }), time };
};

interface Props {
  open: boolean;
  activeOrderId?: string;
  onOpenOrder: (id: string) => void;
  onNewOrder: () => void;
  /** The order on the screen was deleted: its items leave the cart. */
  onDeletedActive: () => void;
  onClose: () => void;
  /** A shop's till: parked sales, without tables, guests and order types. */
  retail?: boolean;
  /** The shift of this till: a sale that was parked at another one says so, and is not opened to be refused at payment. */
  sessionId?: string;
}

/** Why an order is given up: one tap, or in the cashier's own words. */
const cancelReasons = () => [tx('Customer left'), tx('Rung up twice'), tx('Wrong items'), tx('Test')];

/** Giving up an order: a window of its own with a reason, which stays on record with the name of whoever did it. */
const DeleteOrderDialog: React.FC<{ row: OpenOrderRow | null; retail?: boolean; onClose: () => void; onDeleted: (row: OpenOrderRow) => void }> = ({ row, retail, onClose, onDeleted }) => {
  const [reason, setReason] = useState('');
  const [err, setErr] = useState<string | null>(null);
  const cancel = useCancelOrder();
  useEffect(() => { if (row) { setReason(''); setErr(null); } }, [row]);
  const [asking, setAsking] = useState(false);
  const submit = async (by?: OverrideResult) => {
    if (!row || !reason.trim() || cancel.isPending) return;
    setErr(null);
    try {
      await cancel.mutateAsync({ orderId: row.id, reason: reason.trim(), overrideById: by?.managerId, overridePin: by?.pin });
      onDeleted(row);
    } catch (e) {
      if (!by && removalRefused(e)) { setAsking(true); return; }
      setErr(apiErrorMessage(e, tx('Could not delete order')));
    }
  };
  return (
    <Dialog open={!!row} onOpenChange={(o) => { if (!o && !cancel.isPending) onClose(); }}>
      <DialogContent className="sm:max-w-[440px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2 text-rose-600"><Trash2 className="h-4 w-4" /> {retail ? tx('Delete this parked sale?') : tx('Delete this order?')}</DialogTitle>
          <DialogDescription>
            {row ? [row.orderNumber, row.customerName, fmt(row.totalAmount)].filter(Boolean).join(' · ') : ''}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-2">
          <p className="text-sm font-medium text-slate-700">{tx('Why is it given up?')}</p>
          <div className="flex flex-wrap gap-1.5">
            {cancelReasons().map((r) => (
              <button key={r} type="button" aria-pressed={reason === r} onClick={() => setReason(r)}
                className={'min-h-[40px] rounded-lg border-2 px-3 text-sm font-semibold ' + (reason === r ? 'border-rose-500 bg-rose-50 text-rose-700' : 'border-slate-200 text-slate-600 hover:border-slate-300')}>
                {r}
              </button>
            ))}
          </div>
          <Input value={reason} maxLength={200} placeholder={tx('Or say it in your own words')} onChange={(e) => setReason(e.target.value)}
            onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); void submit(); } }} />
          {err ? <p className="text-sm text-rose-600">{err}</p> : null}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={cancel.isPending}>{tx('Keep it')}</Button>
          <Button variant="destructive" onClick={() => void submit()} disabled={!reason.trim() || cancel.isPending}>
            {cancel.isPending ? tx('Deleting…') : tx('Delete')}
          </Button>
        </DialogFooter>
      </DialogContent>
      <OverrideDialog open={asking} kind="void" details={row ? [`${row.orderNumber} · ${fmt(row.totalAmount)}`] : undefined}
        onClose={() => setAsking(false)}
        onVerified={(by) => { setAsking(false); if (by) void submit(by); }} />
    </Dialog>
  );
};

export const OrdersListPanel: React.FC<Props> = ({ open, activeOrderId, onOpenOrder, onNewOrder, onDeletedActive, onClose, retail = false, sessionId }) => {
  const [filter, setFilter] = useState<TypeFilter>('all');
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);

  const { data, isLoading, refetch } = useOrdersList(
    { orderType: filter === 'all' ? undefined : filter, search: search.trim() || undefined },
    open,
  );
  // The till keeps this list for its counter, up to ten seconds old: a sale parked a moment ago stood here with the
  // amount of its first item. Opened, it is asked for again.
  useEffect(() => { if (open) void refetch(); }, [open, refetch]);
  const [toDelete, setToDelete] = useState<OpenOrderRow | null>(null);

  const rows = data?.rows ?? [];
  const pageCount = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));
  const safePage = Math.min(page, pageCount - 1);
  const pageRows = useMemo(
    () => rows.slice(safePage * PAGE_SIZE, safePage * PAGE_SIZE + PAGE_SIZE),
    [rows, safePage],
  );

  const onDelete = (e: React.MouseEvent, row: OpenOrderRow) => {
    e.stopPropagation();
    setToDelete(row);
  };

  /** The other till a sale is parked at; null for one that can be paid here. */
  const otherTill = (row: OpenOrderRow) =>
    sessionId && row.cashSessionId && row.cashSessionId !== sessionId ? row.registerName || tx('another till') : null;
  const onPick = (row: OpenOrderRow) => {
    const till = otherTill(row);
    if (!till) { onOpenOrder(row.id); return; }
    toast.info(tx('{{orderNumber}} is parked at {{till}}. Open it there: a sale is paid at the till it was parked at.', { orderNumber: row.orderNumber, till }));
  };

  if (!open) return null;

  const FILTERS: Array<{ key: TypeFilter; label: string }> = [
    { key: 'all', label: tx('Active') },
    { key: 'dine_in', label: tx('Dine In') },
    { key: 'takeaway', label: tx('Takeaway') },
    { key: 'delivery', label: tx('Delivery') },
  ];

  return (
    <div className="flex flex-col h-full min-h-0 bg-white">
      {/* Header */}
      <div className="flex items-center gap-3 px-4 py-3 border-b border-slate-200">
        <div className="flex items-center gap-2 whitespace-nowrap text-slate-800 font-bold text-base sm:text-lg">
          <ClipboardList className="h-5 w-5 text-teal-600" /> {retail ? tx('Parked sales') : tx('Orders')}
          <span className="inline-flex items-center justify-center min-w-[28px] h-7 px-2 rounded-full bg-teal-500 text-white text-sm font-bold">
            {rows.length}
          </span>
        </div>
        <div className="flex-1" />
        <button
          type="button"
          onClick={onNewOrder}
          className="inline-flex items-center gap-1.5 whitespace-nowrap h-9 px-3 rounded-lg bg-emerald-600 text-white text-sm font-semibold hover:bg-emerald-700"
        >
          <Plus className="h-4 w-4" /> {retail ? tx('New sale') : tx('New Order')}
        </button>
        <button type="button" onClick={onClose} className="pos-icon-btn" title={tx('Back to selling')}>
          <X className="h-4 w-4" />
        </button>
      </div>

      {/* Toolbar: search + type filters */}
      <div className="flex flex-wrap items-center gap-2 px-4 py-2.5 border-b border-slate-200">
        <div className="relative flex-1 min-w-[220px]">
          <Search className="absolute left-2.5 top-1/2 -translate-y-1/2 h-4 w-4 text-slate-400" />
          <input
            value={search}
            onChange={(e) => { setSearch(e.target.value); setPage(0); }}
            placeholder={tx('Search order number…')}
            className="w-full h-9 pl-8 pr-3 rounded-lg border border-slate-300 text-sm focus:outline-none focus:border-teal-500"
          />
        </div>
        {retail ? null : <div className="flex items-center gap-1.5">
          {FILTERS.map((f) => (
            <button
              key={f.key}
              type="button"
              onClick={() => { setFilter(f.key); setPage(0); }}
              className={
                'h-9 px-3 rounded-lg text-sm font-semibold border transition-colors ' +
                (filter === f.key
                  ? 'bg-slate-800 text-white border-slate-800'
                  : 'bg-white text-slate-600 border-slate-300 hover:border-slate-400')
              }
            >
              {f.label}
            </button>
          ))}
        </div>}
        <div className="flex items-center gap-1 text-xs text-slate-500">
          <span className="tabular-nums">
            {rows.length === 0 ? '0' : `${safePage * PAGE_SIZE + 1}-${Math.min(rows.length, (safePage + 1) * PAGE_SIZE)}`} / {rows.length}
          </span>
          <button type="button" disabled={safePage <= 0} onClick={() => setPage((p) => Math.max(0, p - 1))}
            className="pos-icon-btn disabled:opacity-40"><ChevronLeft className="h-4 w-4" /></button>
          <button type="button" disabled={safePage >= pageCount - 1} onClick={() => setPage((p) => Math.min(pageCount - 1, p + 1))}
            className="pos-icon-btn disabled:opacity-40"><ChevronRight className="h-4 w-4" /></button>
        </div>
      </div>

      {/* Rows */}
      <div className="flex-1 min-h-0 overflow-y-auto">
        {isLoading ? (
          <div className="flex items-center justify-center gap-2 text-slate-500 py-16">
            <Loader2 className="h-5 w-5 animate-spin" /> {tx('Loading orders…')}
          </div>
        ) : rows.length === 0 ? (
          <div className="text-center py-16 text-slate-500">
            <ClipboardList className="h-10 w-10 mx-auto mb-2 opacity-40" />
            <p className="font-semibold">{retail ? tx('No parked sales') : tx('No open orders')}</p>
            <p className="text-xs mt-1">{retail
              ? tx('Park a sale with More → Hold when a customer steps aside. It waits here until you call it back.')
              : tx('Start ringing items or tap “New Order”. Open orders appear here to resume.')}</p>
          </div>
        ) : (
          pageRows.map((row) => {
            const when = fmtWhen(row.openedAt);
            const pill = statusPill(row.status);
            const isActive = row.id === activeOrderId;
            return (
              <button
                key={row.id}
                type="button"
                onClick={() => onPick(row)}
                className={
                  'w-full flex items-center gap-2 sm:gap-4 px-4 py-3 border-b border-slate-100 text-start hover:bg-teal-50/60 transition-colors ' +
                  (isActive ? 'bg-teal-50' : 'bg-white')
                }
              >
                <div className="w-20 sm:w-24 shrink-0">
                  <div className="text-sm font-bold text-slate-800">{when.day}</div>
                  <div className="text-xs text-slate-500 tabular-nums">{when.time}</div>
                </div>
                <div className="w-40 shrink-0 max-sm:hidden">
                  <div className="text-sm font-mono font-semibold text-slate-700">{row.orderNumber}</div>
                  {row.guestCount && !retail ? <div className="text-xs text-slate-400">{row.guestCount} {tx('guest')}{row.guestCount > 1 ? 's' : ''}</div> : null}
                </div>
                <div className="flex-1 min-w-0">
                  {row.customerName ? <div className="text-sm font-semibold text-slate-800 truncate">{row.customerName}</div> : null}
                  {row.waiterName ? (
                    <div className="flex items-center gap-1 text-[11px] font-semibold text-indigo-600 truncate">
                      <User className="h-3 w-3 shrink-0" /> {row.waiterName}
                    </div>
                  ) : null}
                  <div className="font-mono text-[11px] text-slate-500 sm:hidden">{row.orderNumber}</div>
                  <div className="flex items-center gap-1.5 mt-0.5">
                    {row.orderType && !retail ? (
                      <span className={'text-[11px] font-bold px-2 py-0.5 rounded ' + (TYPE_STYLE[row.orderType] ?? 'bg-slate-100 text-slate-600')}>
                        {TYPE_LABEL[row.orderType] ?? row.orderType}
                      </span>
                    ) : null}
                    {row.tableName ? (
                      <span className="text-[11px] font-bold px-2 py-0.5 rounded bg-rose-100 text-rose-700">{row.tableName}</span>
                    ) : null}
                    {row.pricelistName ? (
                      <span className="text-[11px] font-bold px-2 py-0.5 rounded bg-teal-100 text-teal-800">{row.pricelistName}</span>
                    ) : null}
                    {otherTill(row) ? (
                      <span className="text-[11px] font-bold px-2 py-0.5 rounded bg-amber-100 text-amber-800">{tx('Parked at {{till}}', { till: otherTill(row)! })}</span>
                    ) : null}
                  </div>
                </div>
                <div className="w-28 shrink-0 text-end font-mono font-bold text-slate-800">{fmt(row.totalAmount)}</div>
                {retail ? null : <div className="w-24 shrink-0 flex justify-center">
                  <span className={'text-[11px] font-bold px-2.5 py-1 rounded ' + pill.cls}>{pill.label}</span>
                </div>}
                <span
                  role="button"
                  tabIndex={-1}
                  onClick={(e) => onDelete(e, row)}
                  className="pos-icon-btn text-slate-400 hover:text-rose-600"
                  title={tx('Delete order')}
                >
                  <Trash2 className="h-4 w-4" />
                </span>
              </button>
            );
          })
        )}
      </div>
      <DeleteOrderDialog row={toDelete} retail={retail} onClose={() => setToDelete(null)}
        onDeleted={(row) => {
          setToDelete(null);
          toast.success(tx('Order {{orderNumber}} deleted', { orderNumber: row.orderNumber }));
          if (row.id === activeOrderId) onDeletedActive();
        }} />
    </div>
  );
};
