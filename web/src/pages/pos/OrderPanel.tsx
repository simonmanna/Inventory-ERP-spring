// Order panel — Odoo-style POS control panel.
//
// Layout (top → bottom):
//   • header      — item count + order-type + customer + clear
//   • order lines — tap a line to SELECT it (highlighted); no per-line steppers
//   • totals      — subtotal / discount / total
//   • control row — Customer · Disc · More (dialog: Note, Void Item, Delete,
//     Void Order, Discount %, Merge, Move, Split, Hold, Held, Handover)
//   • numpad      — 1-9 0 . ⌫ + Qty / % / Price mode selectors + ±
//   • primary     — Bill · KOT · Pay
//
// The numpad is the Odoo interaction model: pick a line, choose a mode
// (Qty / % / Price), then type digits — they live-apply to the selected line.
// Removal is NOT done from the numpad, so the PIN-gated Void / Delete controls
// stay the only way to drop a line. Backspacing a quantity away leaves the line
// sitting at 0 — visible, still selected, and blocking Bill / KOT / Pay until it
// is given a real quantity — rather than silently deleting it.
import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  ShoppingCart,
  StickyNote,
  Trash2,
  Tag,
  CreditCard,
  Receipt,
  AlertTriangle,
  Printer,
  Pause,
  ArrowLeftRight,
  Split as SplitIcon,
  Percent,
  Delete as BackspaceIcon,
  MoreHorizontal,
  Merge as MergeIcon,
  Ban,
  User,
  Layers,
  Loader2,
} from "lucide-react";
import { nextCourse, unsentCourses } from "@/features/pos/capabilities";
import { selectItemCount, useCartStore } from "@/features/pos/cart.store";
import type { QuotedCart } from "@/features/pos/priced-cart";
import { usePricedCart } from "@/features/pos/use-priced-cart";
import { badgeQty } from "@/features/pos/stock-badge";
import type { CartLine } from "@/features/pos/types";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@/components/ui/dialog";
import { tx } from '@/lib/i18n/tx';

export type OrderTypeOption = 'dine-in' | 'takeaway' | 'delivery';

interface Props {
  /** The server's quote of this cart: the panel shows the prices it charges. Without one, the cart's own prices. */
  quote?: QuotedCart | null;
  /** ADR-S099: the service charge the server quote carries (net of tax), shown as its own row. */
  serviceCharge?: { label: string; amount: number };
  customerName?: string;
  orderTypeLabel?: string;
  orderType: OrderTypeOption;
  onChangeOrderType: (t: OrderTypeOption) => void;
  tableLabel?: string;
  tableId?: string;
  onInc: (line: CartLine) => void;
  onDec: (line: CartLine) => void;
  onRemove?: (line: CartLine) => void;
  onNote: (line: CartLine) => void;
  onLineDiscount: (line: CartLine) => void;
  onPrintBill: () => void;
  onCharge: () => void;
  onSplit: () => void;
  onAddCustomer: () => void;
  onAddDiscount: () => void;
  onPrintKot: () => void;
  onVoidItem?: (line: CartLine) => void;
  /** Void the WHOLE order on this table — every line goes, the table frees up. */
  onVoidOrder?: () => void;
  onMoveItems?: () => void;
  /** Dine-in: fold one or more other tables' open tabs into this table. */
  onMergeTables?: () => void;
  /** Dine-in: settle (pay) the table's order. */
  onSettleTab?: () => void;
  billAlreadyPrinted?: boolean;
  onPrintAdditionalBill?: () => void;
  /** When true, hide cafe/restaurant-specific buttons (KOT, split, move items, settle tab). */
  hideCafeFeatures?: boolean;
  /** Cashier holds `pos:discount` — gates the numpad % mode + Disc/Discount buttons. Default true. */
  canDiscount?: boolean;
  /** Cashier may override a line's unit price (numpad Price mode). Default true. */
  canOverridePrice?: boolean;
  /** ADR-S098: lines carry a course (chip on the selected line). */
  courses?: boolean;
  /** ADR-S098: send one course (null = everything unsent) to the kitchen. */
  /** `course` null with `uncoursedOnly` = lines without a course only; null alone = everything unsent. */
  onSendCourse?: (course: number | null, uncoursedOnly?: boolean) => void;
  /** Park current cart as a held order (retail; cafe walk-ins when the mode has hold/recall). */
  onHold?: () => void;
  /** Retail: open held-orders recall dialog. */
  onHeldOrders?: () => void;
  /** Retail: shift handover to another cashier. */
  onHandover?: () => void;
  /** Retail: open customer profile dialog (loyalty, store credit). */
  onCustomerProfile?: () => void;
  /** Retail (R-series): the Price key opens a price-override dialog (price + reason) instead of live typing. */
  onPriceOverride?: (line: CartLine) => void;
  /** Retail (R-series): told before the numpad changes a line's quantity (a lowered quantity is recorded as a void). */
  onQuantityEdit?: (line: CartLine) => void;
  /** Retail: till actions (No sale, Gift card, Returns, ...) shown in the More dialog, cart empty or not. */
  moreActions?: MoreAction[];
  /** Retail: a scanned code the server has not answered yet. */
  lookingUp?: string;
  /** Retail: lines that ask for more than there is in stock, with what is left. A note, never a block. */
  shortOf?: Map<string, number>;
  /** Pay was pressed and the till waits for the server's price: the button says so and takes no second press. */
  payPending?: boolean;
}

/** An extra tile the host terminal adds to the More Actions dialog. */
export interface MoreAction {
  key: string;
  icon: React.ComponentType<{ className?: string }>;
  label: string;
  title?: string;
  disabled?: boolean;
  onClick: () => void;
}

// Use the organization currency like every sibling POS component — OrderPanel
// was the lone hard-coded UGX, so an org on another currency showed two symbols
// on one screen.
import { orgCur } from '@/features/pos/currency';
import { currencyDecimals } from '@/lib/format';
/** Cart rows omit the currency symbol (tight space); totals keep it. */
const fmt = (n: number | string, withCurrency = true) =>
  `${withCurrency ? orgCur() + ' ' : ''}${Number(n || 0).toLocaleString(undefined, { maximumFractionDigits: currencyDecimals(orgCur()) })}`;

/** Built when drawn: labels made while the module loads would keep the language of that moment. */
const orderTypes = (): Array<{ key: OrderTypeOption; label: string }> => [
  { key: 'dine-in', label: tx('Dine In') },
  { key: 'takeaway', label: tx('Takeaway') },
  { key: 'delivery', label: tx('Delivery') },
];

type NumMode = 'qty' | 'disc' | 'price';

/** One tile in the More Actions card grid. */
const MoreCard: React.FC<{
  icon: React.ComponentType<{ className?: string }>;
  label: string;
  tone?: 'danger';
  disabled?: boolean;
  title?: string;
  onClick: () => void;
}> = ({ icon: Icon, label, tone, disabled, title, onClick }) => (
  <button
    type="button"
    className={`pos-more-card${tone ? ` ${tone}` : ''}`}
    disabled={disabled}
    title={title ?? label}
    onClick={onClick}
  >
    <Icon className="h-5 w-5" />
    <span>{label}</span>
  </button>
);

export const OrderPanel: React.FC<Props> = ({
  quote,
  serviceCharge,
  customerName,
  orderType,
  onChangeOrderType,
  tableId,
  onRemove,
  onNote,
  onLineDiscount,
  onPrintBill,
  onCharge,
  onSplit,
  onAddCustomer,
  onAddDiscount,
  onPrintKot,
  onVoidItem,
  onVoidOrder,
  onMoveItems,
  onMergeTables,
  onSettleTab,
  billAlreadyPrinted = false,
  onPrintAdditionalBill,
  hideCafeFeatures = false,
  canDiscount = true,
  canOverridePrice = false,
  onHold,
  onHeldOrders,
  onHandover,
  onCustomerProfile,
  moreActions,
  onPriceOverride,
  onQuantityEdit,
  courses = false,
  onSendCourse,
  payPending = false,
  shortOf,
  lookingUp,
}) => {
  const setCourse = useCartStore((s) => s.setCourse);
  const lines = useCartStore((s) => s.lines);
  const transactionDiscountPercent = useCartStore((s) => s.transactionDiscountPercent);
  const transactionDiscountType = useCartStore((s) => s.transactionDiscountType);
  const itemCount = useCartStore(selectItemCount);
  /* Every figure comes from the quote: price lists, quantity prices and the prices of sizes. */
  const priced = usePricedCart(quote, serviceCharge?.amount ?? 0);
  const setQuantity = useCartStore((s) => s.setQuantity);
  const setDiscount = useCartStore((s) => s.setDiscount);
  const setUnitPrice = useCartStore((s) => s.setUnitPrice);
  const empty = lines.length === 0;
  /* A line the cashier has emptied with the numpad. It is still on the order —
   * it just has no quantity yet — so every money/kitchen action is blocked until
   * it is given one or explicitly voided. */
  const zeroQtyLines = lines.filter((l) => !(l.quantity > 0));
  const hasZeroQty = zeroQtyLines.length > 0;
  const blockedReason = hasZeroQty
    ? tx('Set a quantity for {{items}} first', { items: zeroQtyLines.map((l) => l.name).join(', ') })
    : undefined;
  const cannotTransact = empty || hasZeroQty;

  /* ============== Odoo numpad state ============== */
  const [selectedLineId, setSelectedLineId] = useState<string | null>(null);
  const [mode, setMode] = useState<NumMode>('qty');
  const [editing, setEditing] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);
  const bufferRef = useRef<string>('');
  const selectedLine = lines.find((l) => l.lineId === selectedLineId) ?? null;

  /* Auto-select the newest line so the numpad always has a target. */
  useEffect(() => {
    if (lines.length === 0) {
      if (selectedLineId !== null) setSelectedLineId(null);
      return;
    }
    if (!selectedLineId || !lines.some((l) => l.lineId === selectedLineId)) {
      setSelectedLineId(lines[lines.length - 1].lineId);
      setMode('qty');
      bufferRef.current = '';
      setEditing(false);
    }
  }, [lines, selectedLineId]);

  const selectLine = useCallback((id: string) => {
    setSelectedLineId(id);
    setMode('qty');
    bufferRef.current = '';
    setEditing(false);
  }, []);

  /* The line just added (or raised by one more of the same item) is the one the number pad, Disc and Void act on. It
   * used to stay on the line picked before: scan an item, type 6, and another item became six. */
  const lastAdded = useCartStore((s) => s.lastAdded);
  const listRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!lastAdded || !useCartStore.getState().lines.some((l) => l.lineId === lastAdded.lineId)) return;
    selectLine(lastAdded.lineId);
    const row = Array.from(listRef.current?.children ?? []).find((el) => (el as HTMLElement).dataset.line === lastAdded.lineId);
    row?.scrollIntoView({ block: 'nearest' });
  }, [lastAdded, selectLine]);

  const pickMode = useCallback((m: NumMode) => {
    if (m === 'disc' && !canDiscount) return;
    if (m === 'price' && !canOverridePrice) return;
    // F-02: a discount typed straight onto the numpad carried no reason, so the
    // server rejected the sale at the payment screen — the one place a cashier
    // cannot fix it. The % key now opens the dialog that collects the reason
    // (and, above the org's threshold, the manager approval) up front.
    if (m === 'disc') {
      const line = useCartStore.getState().lines.find((l) => l.lineId === selectedLineId);
      if (line) onLineDiscount?.(line);
      return;
    }
    if (m === 'price' && onPriceOverride) {
      const line = useCartStore.getState().lines.find((l) => l.lineId === selectedLineId);
      if (line) onPriceOverride(line);
      return;
    }
    setMode(m);
    bufferRef.current = '';
    setEditing(false);
  }, [canDiscount, canOverridePrice, selectedLineId, onLineDiscount, onPriceOverride]);

  /* A permission that was revoked (or a mode the cashier can't use) must never
   * stay active — fall back to Qty so digits can't apply to a gated field. */
  useEffect(() => {
    if (mode === 'disc' || (mode === 'price' && !canOverridePrice)) {
      setMode('qty');
      bufferRef.current = '';
      setEditing(false);
    }
  }, [mode, canDiscount, canOverridePrice]);

  /** Apply the current buffer to the selected line for the active mode. */
  const applyBuffer = useCallback(() => {
    const line = useCartStore.getState().lines.find((l) => l.lineId === selectedLineId);
    if (!line) return;
    const raw = bufferRef.current;
    const num = raw === '' || raw === '-' || raw === '.' || raw === '-.' ? NaN : parseFloat(raw);
    if (mode === 'qty') {
      // An empty/partial buffer means "the cashier cleared this line's quantity".
      // Park it at 0 (allowZero keeps the row — the numpad never deletes) so the
      // zero is visible and the order cannot be billed until it is resolved.
      const next = Number.isNaN(num) || num < 0 ? 0 : num;
      onQuantityEdit?.(line);
      setQuantity(line.lineId, next, { allowZero: true });
    } else if (mode === 'disc') {
      // Unreachable: pickMode routes 'disc' to the reason dialog (F-02). Kept as
      // a guard so a stale mode can never apply an unreasoned discount.
      return;
    } else {
      if (!canOverridePrice) return; // gated: price override right
      setUnitPrice(line.lineId, Number.isNaN(num) ? 0 : Math.max(0, num));
    }
  }, [mode, selectedLineId, canDiscount, canOverridePrice, setQuantity, setDiscount, setUnitPrice, onQuantityEdit]);

  const pressDigit = useCallback((d: string) => {
    if (!selectedLineId) return;
    if (!editing) { bufferRef.current = d; setEditing(true); }
    else bufferRef.current += d;
    applyBuffer();
  }, [applyBuffer, editing, selectedLineId]);

  const pressDot = useCallback(() => {
    if (!selectedLineId) return;
    if (!editing) { bufferRef.current = '0.'; setEditing(true); }
    else if (!bufferRef.current.includes('.')) bufferRef.current += '.';
    applyBuffer();
  }, [applyBuffer, editing, selectedLineId]);

  const pressBackspace = useCallback(() => {
    if (!selectedLineId) return;
    if (editing && bufferRef.current.length > 0) {
      bufferRef.current = bufferRef.current.slice(0, -1);
    } else {
      // Not mid-edit (or nothing left to delete): backspace still means "clear
      // this value". Entering edit mode with an empty buffer is what makes a
      // single-digit quantity such as 5 fall to 0 on one press instead of
      // stubbornly staying at 5.
      bufferRef.current = '';
      setEditing(true);
    }
    applyBuffer();
  }, [applyBuffer, editing, selectedLineId]);

  const pressSign = useCallback(() => {
    if (!selectedLineId || mode === 'qty') return; // sign is meaningful for %/price only
    if (!editing) return;
    bufferRef.current = bufferRef.current.startsWith('-') ? bufferRef.current.slice(1) : '-' + bufferRef.current;
    applyBuffer();
  }, [applyBuffer, editing, mode, selectedLineId]);

  /** Live value shown under each mode chip so the cashier sees what they're editing. */
  const modeValue = (m: NumMode): string => {
    if (!selectedLine) return '';
    if (m === 'qty') return String(selectedLine.quantity);
    if (m === 'disc') return `${selectedLine.discountPercent || 0}%`;
    return Number(priced.lines[selectedLine.lineId]?.unitPrice ?? selectedLine.unitPrice ?? 0).toLocaleString();
  };

  const noSel = !selectedLine;

  return (
    <div className="pos-order-pro">
      {/* Header */}
      <div className="pos-order-head">
        <div className="flex items-center gap-2 min-w-0">
          <div className="pos-ord-num shrink-0">
            {empty ? tx('No items') : itemCount === 1 ? tx('1 item') : tx('{{n}} items', { n: itemCount })}
          </div>
        </div>
        {customerName ? (
          <div className="pos-ord-customer ml-2 cursor-pointer" onClick={onCustomerProfile} title={tx('View customer profile')}>
            <User className="h-3 w-3" />
            {customerName}
          </div>
        ) : null}
        {lookingUp ? (
          <div className="ml-auto flex min-w-0 items-center gap-1.5 text-xs text-white/90" role="status">
            <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin" />
            <span className="truncate">{tx('Looking up {{code}}…', { code: lookingUp })}</span>
          </div>
        ) : null}
        {/* A shop sells over the counter: only a café or restaurant chooses the order type. */}
        {hideCafeFeatures ? null : <div className="pos-ord-actions">
          <div className="mr-1 pr-1.5 flex items-center">
            <select
              className="text-[13px] font-bold cursor-pointer appearance-none bg-white/15 text-white rounded-md px-2 py-1 pr-5 border border-white/20"
              value={orderType}
              onChange={(e) => onChangeOrderType(e.target.value as OrderTypeOption)}
              title={tx('Order type')}
              style={{ backgroundImage: 'url("data:image/svg+xml,%3csvg xmlns=%27http://www.w3.org/2000/svg%27 viewBox=%270 0 16 16%27%3e%3cpath fill=%27%23fff%27 d=%27M5 6l3 3 3-3%27/%3e%3c/svg%3e")', backgroundRepeat: 'no-repeat', backgroundPosition: 'right 4px center', backgroundSize: '10px' }}
            >
              {orderTypes().map((ot) => (
                <option key={ot.key} value={ot.key} className="text-slate-800">{ot.label}</option>
              ))}
            </select>
          </div>
        </div>}
      </div>

      {/* Lines list — tap to select; numpad edits the selected line. */}
      {empty ? (
        <div className="pos-order-empty">
          <div className="pos-empty-icon">
            <ShoppingCart className="h-7 w-7" />
          </div>
          <p className="font-semibold text-base text-slate-300">
            {tableId ? tx('Empty order') : tx('No items yet')}
          </p>
          <p className="text-xs text-slate-500">
            {tableId ? tx('Pick items — they auto-save to this table') : tx('Pick a product to start the order')}
          </p>
        </div>
      ) : (
        <div className="pos-order-list min-h-0" ref={listRef}>
          {lines.map((it) => {
            const isCombo = Boolean(it.comboId);
            const { unitPrice, amount } = priced.lines[it.lineId];
            const isSel = it.lineId === selectedLineId;
            return (
              <div
                key={it.lineId}
                data-line={it.lineId}
                className={"pos-oline" + (isSel ? " selected" : "")}
                onClick={() => selectLine(it.lineId)}
                role="button"
                tabIndex={0}
                onKeyDown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); selectLine(it.lineId); } }}
              >
                <div className="pos-oline-body">
                  <div className={"pos-oline-name " + (hideCafeFeatures ? "line-clamp-2" : "truncate")} title={it.name}>
                    {it.name}
                    {isCombo ? <span className="pos-oline-combo">{tx('COMBO')}</span> : null}
                    {courses && it.course ? <span className="pos-oline-combo">{tx('C{{n}}', { n: it.course })}</span> : null}
                  </div>
                  <div className="pos-oline-sub">
                    @ {fmt(unitPrice, false)}
                    {it.discountPercent > 0 ? ` · −${it.discountPercent}%` : it.discountType === 'fixed_amount' && (it.discountAmount ?? 0) > 0 ? tx(' · −{{v1}} fixed', { v1: fmt(it.discountAmount!, false) }) : ""}
                  </div>
                  {it.variantName && !(hideCafeFeatures && it.name.includes(it.variantName))
                    ? <div className="pos-oline-meta truncate">{it.variantName}</div> : null}
                  {it.accompanimentNames && it.accompanimentNames.length > 0 && (
                    <div className="pos-oline-meta truncate">+ {it.accompanimentNames.join(", ")}</div>
                  )}
                  {it.modifiers && it.modifiers.length > 0 ? (
                    <div className="pos-oline-meta amber truncate">
                      {it.modifiers.map((m) => (m as any).kitchenPrintName ?? m.name).filter(Boolean).join(" · ")}
                    </div>
                  ) : null}
                  {it.note ? <div className="pos-oline-note truncate">! {it.note}</div> : null}
                  {shortOf?.has(it.lineId) ? (
                    <div className="pos-oline-meta amber truncate" data-testid="line-short-of-stock">
                      {shortOf.get(it.lineId)! > 0 ? tx('Only {{n}} in stock', { n: badgeQty(shortOf.get(it.lineId)!) }) : tx('Out of stock')}
                    </div>
                  ) : null}
                </div>
                <div className={"pos-oline-qty" + (it.quantity > 0 ? "" : " text-rose-500")}>{it.quantity}</div>
                <div className="pos-oline-price">{fmt(amount, false)}</div>
              </div>
            );
          })}
        </div>
      )}

      {/* Totals */}
      <div className="pos-order-totals">
        <div className="pos-totals-row">
          <span>{tx('Subtotal')}</span>
          <span className="pos-amt">{fmt(priced.subtotal)}</span>
        </div>
        {priced.discount > 0 ? (
          <div className="pos-totals-row" data-testid="pos-order-discount">
            <span>{transactionDiscountType !== 'fixed_amount' && transactionDiscountPercent > 0
              ? tx('Discount ({{percent}}%)', { percent: transactionDiscountPercent }) : tx('Discount')}</span>
            <span className="pos-amt text-emerald-600">−{fmt(priced.discount)}</span>
          </div>
        ) : null}
        {serviceCharge && serviceCharge.amount > 0 ? (
          <div className="pos-totals-row" data-testid="pos-service-charge">
            <span>{serviceCharge.label}</span>
            <span className="pos-amt">{fmt(serviceCharge.amount)}</span>
          </div>
        ) : null}
        {priced.tax !== 0 ? (
          <div className="pos-totals-row" data-testid="pos-order-tax">
            <span>{tx('Tax')}</span>
            <span className="pos-amt">{priced.tax < 0 ? '−' : ''}{fmt(Math.abs(priced.tax))}</span>
          </div>
        ) : null}
        <div className="pos-totals-row big">
          <span>{tx('TOTAL')}</span>
          <span className="pos-amt">{fmt(priced.total)}</span>
        </div>
      </div>

      {/* Control rows — act on the selected line / order */}
      <div className="pos-ctl-rows">
        <div className="pos-ctl-row">
          <button type="button" className="pos-ctl-btn" onClick={onAddCustomer} title={tx('Customer')}>
            <User className="h-4 w-4" /><span>{tx('Customer')}</span>
          </button>
          <button type="button" className="pos-ctl-btn" disabled={noSel || !canDiscount} onClick={() => selectedLine && onLineDiscount(selectedLine)} title={canDiscount ? tx('Line discount on selected item') : tx('Requires discount permission')}>
            <Tag className="h-4 w-4" /><span>{tx('Disc')}</span>
          </button>
          {courses && (
            <button type="button" className="pos-ctl-btn" disabled={noSel || Number(selectedLine?.kitchenPrintedQty ?? 0) > 0}
              onClick={() => selectedLine && setCourse(selectedLine.lineId, nextCourse(selectedLine.course))}
              title={tx('Course of the selected item (tap to change)')}>
              <Layers className="h-4 w-4" /><span>{selectedLine?.course ? tx('Course {{n}}', { n: selectedLine.course }) : tx('Course')}</span>
            </button>
          )}
          <Dialog open={moreOpen} onOpenChange={setMoreOpen}>
            <DialogTrigger asChild>
              {/* Merge works on an empty table too (the items arrive from the
                  other table), so it must not be locked behind a non-empty cart. */}
              <button type="button" className="pos-ctl-btn" disabled={noSel && empty && !onMergeTables && !moreActions?.length && !(hideCafeFeatures && (onHeldOrders || onHandover))} title={tx('More actions')}>
                <MoreHorizontal className="h-4 w-4" /><span>{tx('More')}</span>
              </button>
            </DialogTrigger>
            <DialogContent className="max-w-lg">
              <DialogHeader>
                <DialogTitle>{tx('More Actions')}</DialogTitle>
              </DialogHeader>
              <div className="grid grid-cols-2 gap-3 p-1">
                {/* Line actions (require selection) */}
                {!noSel && (
                  <MoreCard icon={StickyNote} label={tx('Note')} onClick={() => { setMoreOpen(false); if (selectedLine) onNote(selectedLine); }} />
                )}
                {!noSel && onVoidItem && (
                  <MoreCard icon={AlertTriangle} label={tx('Void Item')} tone="danger" title={tx('Void the selected item')} onClick={() => { setMoreOpen(false); if (selectedLine) onVoidItem(selectedLine); }} />
                )}
                {!noSel && onRemove && (
                  <MoreCard icon={Trash2} label={tx('Delete')} tone="danger" onClick={() => { setMoreOpen(false); if (selectedLine) onRemove(selectedLine); }} />
                )}
                {/* Merge — the one action that is useful on an EMPTY table, since
                    the items come in from the tables being folded in. */}
                {!hideCafeFeatures && onMergeTables && (
                  <MoreCard icon={MergeIcon} label={tx('Merge Tables')} title={tx('Join other tables onto this one')} onClick={() => { setMoreOpen(false); onMergeTables(); }} />
                )}
                {/* Order-level actions */}
                {!empty && (
                  <>
                    {onVoidOrder && (
                      <MoreCard icon={Ban} label={tx('Void')} tone="danger" title={tx('Void the whole order and free this table')} onClick={() => { setMoreOpen(false); onVoidOrder(); }} />
                    )}
                    <MoreCard icon={Percent} label={tx('Discount %')} disabled={!canDiscount} title={canDiscount ? tx('Order discount') : tx('Requires discount permission')} onClick={() => { setMoreOpen(false); onAddDiscount(); }} />
                    {!hideCafeFeatures && onMoveItems && (
                      <MoreCard icon={ArrowLeftRight} label={tx('Move')} title={tx('Move items to another table')} onClick={() => { setMoreOpen(false); onMoveItems(); }} />
                    )}
                    {!hideCafeFeatures && onSplit && (
                      <MoreCard icon={SplitIcon} label={tx('Split')} title={tx('Split the bill')} onClick={() => { setMoreOpen(false); onSplit(); }} />
                    )}
                    {onHold && (
                      <MoreCard icon={Pause} label={tx('Hold')} title={tx('Park this order')} onClick={() => { setMoreOpen(false); onHold(); }} />
                    )}
                  </>
                )}
                {/* A shop calls a parked sale back, or hands the shift over, before anything is on the counter. */}
                {onHeldOrders && (hideCafeFeatures || !empty) && (
                  <MoreCard icon={Pause} label={tx('Held')} title={tx('Recall a parked order')} onClick={() => { setMoreOpen(false); onHeldOrders(); }} />
                )}
                {hideCafeFeatures && onHandover && (
                  <MoreCard icon={ArrowLeftRight} label={tx('Handover')} title={tx('Hand over shift')} onClick={() => { setMoreOpen(false); onHandover(); }} />
                )}
                {/* Host till actions (retail) — available with an empty cart too. */}
                {moreActions?.map((a) => (
                  <MoreCard key={a.key} icon={a.icon} label={a.label} title={a.title} disabled={a.disabled}
                    onClick={() => { setMoreOpen(false); a.onClick(); }} />
                ))}
              </div>
            </DialogContent>
          </Dialog>
        </div>

        {/* Numpad — Odoo model: pick a line, choose a mode, type digits. */}
        <div className="pos-numpad">
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('1')}>1</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('2')}>2</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('3')}>3</button>
          <button type="button" className={"pos-numkey mode" + (mode === 'qty' ? ' active' : '')} disabled={noSel} onClick={() => pickMode('qty')} title={tx('Edit quantity')}>
            <span className="pos-numkey-lbl">{tx('Qty')}</span>
            <span className="pos-numkey-val">{modeValue('qty')}</span>
          </button>

          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('4')}>4</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('5')}>5</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('6')}>6</button>
          <button type="button" className={"pos-numkey mode" + (mode === 'disc' ? ' active' : '')} disabled={noSel || !canDiscount} onClick={() => pickMode('disc')} title={canDiscount ? tx('Edit discount %') : tx('Requires discount permission')}>
            <span className="pos-numkey-lbl">%</span>
            <span className="pos-numkey-val">{modeValue('disc')}</span>
          </button>

          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('7')}>7</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('8')}>8</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('9')}>9</button>
          <button type="button" className={"pos-numkey mode" + (mode === 'price' ? ' active' : '')} disabled={noSel || !canOverridePrice} onClick={() => pickMode('price')} title={canOverridePrice ? tx('Edit unit price') : tx('Requires price-override permission')}>
            <span className="pos-numkey-lbl">{tx('Price')}</span>
            <span className="pos-numkey-val">{modeValue('price')}</span>
          </button>

          <button type="button" className="pos-numkey op" disabled={noSel || mode === 'qty'} onClick={pressSign} title={tx('Toggle sign')}>±</button>
          <button type="button" className="pos-numkey" disabled={noSel} onClick={() => pressDigit('0')}>0</button>
          <button type="button" className="pos-numkey op" disabled={noSel} onClick={pressDot}>.</button>
          <button type="button" className="pos-numkey back" disabled={noSel} onClick={pressBackspace} title={tx('Backspace')}>
            <BackspaceIcon className="h-5 w-5" />
          </button>
        </div>
      </div>

      {hasZeroQty ? (
        <div className="flex items-center gap-2 px-3 py-2 text-[11px] font-semibold text-rose-700 bg-rose-50 border-t border-rose-200">
          <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
          <span className="truncate">
            {zeroQtyLines.length === 1
              ? tx('1 line has no quantity. Set a quantity or void it to continue.')
              : tx('{{n}} lines have no quantity. Set a quantity or void them to continue.', { n: zeroQtyLines.length })}
          </span>
        </div>
      ) : null}

      {/* ADR-S098 — courses held for the waiter to send (restaurant), one button per unsent course. */}
      {onSendCourse && !empty && unsentCourses(lines).length > 0 ? (
        <div className="flex flex-wrap items-center gap-1.5 px-3 py-2 border-t text-xs">
          <span className="font-semibold text-slate-600">{tx('Kitchen:')}</span>
          {unsentCourses(lines).map((c) => (
            <button key={String(c)} type="button" className="rounded border px-2 py-1 font-semibold hover:bg-slate-100"
              disabled={cannotTransact} onClick={() => onSendCourse(c, c == null)}>
              {c == null ? tx('Send items') : tx('Send course {{n}}', { n: c })}
            </button>
          ))}
          {unsentCourses(lines).length > 1 && (
            <button type="button" className="rounded border px-2 py-1 font-semibold hover:bg-slate-100"
              disabled={cannotTransact} onClick={() => onSendCourse(null)}>{tx('Send all')}</button>
          )}
        </div>
      ) : null}

      {/* Primary actions — print + pay */}
      <div className="pos-order-actions" style={hideCafeFeatures ? { gridTemplateColumns: '1fr' } : undefined}>
        {!hideCafeFeatures && (
          <button type="button" className="pos-action-btn-pro bg-sky-600" onClick={onPrintKot} disabled={cannotTransact} title={blockedReason}>
            <Printer className="pos-action-icon" /> {tx('KOT')}
          </button>
        )}

        {/* A bill before payment is a restaurant's: a shop takes the money and prints the receipt. */}
        {!hideCafeFeatures && (
          <button
            type="button"
            className="pos-action-btn-pro bg-purple"
            onClick={billAlreadyPrinted ? onPrintAdditionalBill : onPrintBill}
            disabled={cannotTransact}
            title={blockedReason ?? (billAlreadyPrinted ? tx('Print additional bill for new items') : tx('Print bill (F8)'))}
          >
            <Receipt className="pos-action-icon" /> {billAlreadyPrinted ? tx('Add Bill') : tx('Bill')}{' '}
            {!billAlreadyPrinted && <span className="pos-kbd">F8</span>}
          </button>
        )}

        {tableId && onSettleTab ? (
          <button type="button" className="pos-action-btn-pro bg-emerald pos-pay" onClick={onSettleTab} disabled={cannotTransact} title={blockedReason ?? tx('Settle (pay) this table\'s order')}>
            <CreditCard className="pos-action-icon" /> {tx('Settle')}
          </button>
        ) : (
          <button type="button" className="pos-action-btn-pro bg-emerald pos-pay" onClick={onCharge} disabled={cannotTransact || payPending} title={blockedReason}>
            <CreditCard className="pos-action-icon" /> {payPending ? tx('Checking the price…') : tx('Pay')} <span className="pos-kbd">F2</span>
          </button>
        )}
      </div>
    </div>
  );
};
