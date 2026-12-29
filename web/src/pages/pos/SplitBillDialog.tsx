import { orgCur } from '@/features/pos/currency';
/**
 * SplitBillDialog — divide a table's open tab into multiple independently-payable
 * bills. Left pane = the order's items with the quantity still unassigned; right
 * pane = the bills. Pick a bill (it highlights), then add item quantities to it.
 * Each bill pays on its own (its own method + receipt); the table closes only
 * once every item is paid. Splitting never touches the kitchen.
 *
 * Backed by /pos/tabs/:tableId/split + /pos/split-bills/:billId/* (see api.ts).
 */
import React, { useEffect, useMemo, useState } from 'react';
import { toast } from 'sonner';
import { Plus, X, Trash2, Printer, Wallet, Check } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { PaymentDialog } from './PaymentDialog';
import type { TipInput } from '@/features/pos/tips';
import { ReceiptPreviewDialog } from './ReceiptPreviewDialog';
import {
  useSplitState, useAddSplitBills, useAssignSplitItems, useUnassignSplitItems,
  useMergeSplitBills, useDeleteSplitBill, useSettleSplitBill, useCancelSplit, useSplitEqually,
  type SplitBill,
} from './api';
import type { PaymentTender } from '@/features/pos/types';
import type { ChangeLegInput } from './types';
import { changeText } from '@/features/pos/till-currency';
import { cashRuleFor, cashTotalFor } from '@/features/pos/retail-money';
import { approvalAsked, lowPrice, lowPriceTitle, namedIn, type ApprovalKind, type LowPrice } from '@/features/pos/sale-approval';
import { apiErrorMessage } from '@/lib/api-error';
import { OverrideDialog, type OverrideResult } from './OverrideDialog';
import { tx } from '@/lib/i18n/tx';

const fmt = (n: number | string) => `${orgCur()} ${Number(n || 0).toLocaleString()}`;

interface Props {
  open: boolean;
  tableId: string | null;
  tableLabel?: string;
  cashSessionId?: string;
  /** ADR-S106: the till's register, for the other currencies it takes. */
  cashRegisterId?: string;
  onClose: () => void;
  /** Fired when the table fully closes (all bills paid) so the parent can reset. */
  onTableClosed?: () => void;
  /** ADR-S100: offer a tip on each bill's payment. */
  tipsEnabled?: boolean;
}

export const SplitBillDialog: React.FC<Props> = ({ open, tableId, tableLabel, cashSessionId, cashRegisterId, onClose, onTableClosed, tipsEnabled = false }) => {
  const { data: state, isLoading, isFetching, refetch } = useSplitState(tableId ?? undefined, open);
  const addBills = useAddSplitBills();
  const assignItems = useAssignSplitItems();
  const unassignItems = useUnassignSplitItems();
  const mergeBills = useMergeSplitBills();
  const deleteBill = useDeleteSplitBill();
  const settleBill = useSettleSplitBill();
  const cancelSplit = useCancelSplit();
  const splitEqually = useSplitEqually();

  const [activeBillId, setActiveBillId] = useState<string | null>(null);
  /** ADR-S098: equal split into N bills (was fixed at 2). */
  const [equalWays, setEqualWays] = useState(2);
  const [qtyByLine, setQtyByLine] = useState<Record<string, number>>({});
  const [payingBill, setPayingBill] = useState<SplitBill | null>(null);
  const [receipt, setReceipt] = useState<{ invoiceId: string; invoiceNumber?: string; receiptHtml?: string } | null>(null);
  /** The approval the server asked for while a bill was being paid (a line below cost, a discount over the limit). */
  const [approval, setApproval] = useState<{ kinds: ApprovalKind[]; named: string; low?: LowPrice; answer: (r: OverrideResult | null) => void } | null>(null);

  const bills = state?.bills ?? [];
  const lines = state?.lines ?? [];
  const summary = state?.summary;
  const openBills = useMemo(() => bills.filter((b) => b.status === 'open'), [bills]);

  // The terminal shares this query (it watches splitActive) and may have cached the tab before the
  // latest items were saved, so always reload the split state when the dialog opens.
  useEffect(() => {
    if (open && tableId) refetch();
  }, [open, tableId, refetch]);

  // Keep an active (open) bill selected as the assignment target.
  useEffect(() => {
    if (!open) { setActiveBillId(null); return; }
    if (activeBillId && openBills.some((b) => b.id === activeBillId)) return;
    setActiveBillId(openBills[0]?.id ?? null);
  }, [open, openBills, activeBillId]);

  // Paying the last bill closes the table, and with it this window; the receipt of that bill stays open.
  const receiptWindow = receipt ? (
    <ReceiptPreviewDialog
      open
      invoiceId={receipt.invoiceId}
      invoiceNumber={receipt.invoiceNumber}
      receiptHtml={receipt.receiptHtml}
      onClose={() => setReceipt(null)}
    />
  ) : null;
  if (!tableId) return receiptWindow;

  /** What the bill being paid comes to in cash, and how the part of it paid in cash is rounded. */
  const cashTotal = payingBill ? cashTotalFor(payingBill.totalAmount, payingBill.rounding, null, false) : undefined;
  const cashRule = cashRuleFor(payingBill?.rounding, null, false);

  const busy = addBills.isPending || assignItems.isPending || unassignItems.isPending
    || mergeBills.isPending || deleteBill.isPending || cancelSplit.isPending || splitEqually.isPending;

  const stepFor = (lineId: string, max: number) => {
    const v = qtyByLine[lineId];
    return Math.max(0.001, Math.min(max, v ?? max));
  };
  const setStep = (lineId: string, v: number) => setQtyByLine((p) => ({ ...p, [lineId]: v }));

  const onAddBill = async () => {
    try {
      const res = await addBills.mutateAsync({ tableId });
      const created = res.bills.filter((b) => b.status === 'open');
      setActiveBillId(created[created.length - 1]?.id ?? activeBillId);
    } catch (e: any) { toast.error(e?.response?.data?.message || tx('Could not add a bill')); }
  };

  const onSplitEqually = async () => {
    try {
      const res = await splitEqually.mutateAsync({ tableId, count: equalWays });
      setActiveBillId(res.bills.find((bill) => bill.status === 'open')?.id ?? null);
      toast.success(tx('Order split equally into {{n}} bills', { n: equalWays }));
    } catch (e: any) { toast.error(e?.response?.data?.message || tx('Could not split equally')); }
  };

  const onAssign = async (lineId: string, qty: number) => {
    if (!activeBillId) { toast.error(tx('Pick a bill first')); return; }
    try {
      await assignItems.mutateAsync({ billId: activeBillId, tableId, items: [{ sourceItemId: lineId, quantity: qty }] });
      setQtyByLine((p) => ({ ...p, [lineId]: 0 }));
    } catch (e: any) { toast.error(e?.response?.data?.message || tx('Assign failed')); }
  };

  const onReturn = async (billId: string, sourceItemId: string, quantity: number) => {
    try {
      await unassignItems.mutateAsync({ billId, tableId, items: [{ sourceItemId, quantity }] });
    } catch (e: any) { toast.error(e?.response?.data?.message || tx('Return failed')); }
  };

  const onMerge = async (billId: string, targetBillId: string) => {
    try { await mergeBills.mutateAsync({ billId, targetBillId }); }
    catch (e: any) { toast.error(e?.response?.data?.message || tx('Merge failed')); }
  };

  const onDelete = async (billId: string) => {
    try { await deleteBill.mutateAsync({ billId }); }
    catch (e: any) { toast.error(e?.response?.data?.message || tx('Delete failed')); }
  };

  const onCancelSplit = async () => {
    try {
      await cancelSplit.mutateAsync({ tableId });
      toast.success(tx('Split cancelled'));
      onClose();
    } catch (e: any) { toast.error(e?.response?.data?.message || tx('Could not cancel the split')); }
  };

  const onPaySettle = async (input: { tenders: PaymentTender[]; amountTendered?: number; change?: ChangeLegInput[]; tip?: TipInput }) => {
    if (!payingBill) return;
    const pay = (given: OverrideResult | null, asked: ApprovalKind[]) => settleBill.mutateAsync({
      billId: payingBill.id, tableId, tenders: input.tenders, cashSessionId, amountTendered: input.amountTendered, change: input.change, expectedTotal: payingBill.totalAmount,
      tip: input.tip, overrideById: given?.managerId, overridePin: given?.pin, belowCostReason: given?.reason, _approvedKind: asked[0],
    });
    // A refusal that wants a manager booked nothing: ask, and pay again. One answer covers everything asked so far.
    const settle = async (given: OverrideResult | null, asked: ApprovalKind[], lowBefore?: LowPrice): ReturnType<typeof pay> => {
      try { return await pay(given, asked); } catch (e) {
        const msg = apiErrorMessage(e, ''), kind = approvalAsked(msg);
        if (!kind || asked.includes(kind)) throw e;
        const kinds: ApprovalKind[] = kind === 'below_cost' ? [kind, ...asked] : [...asked, kind];
        const low = kind === 'below_cost' ? lowPrice(null, msg) : lowBefore;
        const answer = await new Promise<OverrideResult | null>((resolve) => setApproval({ kinds, named: kind === 'below_cost' ? namedIn(msg) : '', low, answer: resolve }));
        setApproval(null);
        if (!answer) throw e;
        return settle(answer, kinds, low);
      }
    };
    const res = await settle(null, []);
    toast.success(tx('{{label}} paid — change {{v2}}', { label: payingBill.label, v2: changeText(res, fmt) }));
    setPayingBill(null);
    if (res.invoiceId) setTimeout(() => setReceipt({ invoiceId: res.invoiceId, invoiceNumber: res.invoiceNumber, receiptHtml: res.receiptHtml }), 100);
    if (res.tableClosed) {
      toast.success(tx('All bills paid — table closed'));
      onTableClosed?.();
    }
  };

  return (
    <>
      <Dialog open={open && !payingBill && !receipt} onOpenChange={(o) => !o && onClose()}>
        <DialogContent className="sm:max-w-[1000px] p-0 overflow-hidden">
          <DialogHeader className="bg-gradient-to-r from-indigo-600 to-indigo-800 text-white p-4">
            <DialogTitle className="text-white text-base font-bold flex items-center gap-2">
              {tx('Split Bill')} {tableLabel ? `· ${tableLabel}` : ''}
            </DialogTitle>
            <DialogDescription className="text-indigo-100 text-xs">
              {tx('Assign items to bills. Each bill pays on its own — the table closes when every bill is settled. Kitchen orders are unchanged.')}
            </DialogDescription>
          </DialogHeader>

          {/* Running balance bar */}
          {summary ? (
            <div className="grid grid-cols-4 divide-x divide-slate-200 border-b bg-slate-50 text-center text-xs">
              <div className="py-2"><div className="text-slate-400">{tx('Table total')}</div><div className="font-bold text-slate-800">{fmt(summary.tableTotal)}</div></div>
              <div className="py-2"><div className="text-slate-400">{tx('Unassigned')}</div><div className="font-bold text-amber-600">{fmt(summary.unassignedTotal)}</div></div>
              <div className="py-2"><div className="text-slate-400">{tx('Paid')}</div><div className="font-bold text-emerald-600">{fmt(summary.paidTotal)}</div></div>
              <div className="py-2"><div className="text-slate-400">{tx('Outstanding')}</div><div className="font-bold text-rose-600">{fmt(summary.outstandingTotal)}</div></div>
            </div>
          ) : null}

          <div className="grid grid-cols-1 md:grid-cols-2 min-h-[420px] max-h-[60vh]">
            {/* Left — current order */}
            <div className="border-r border-slate-200 p-3 overflow-y-auto">
              <div className="text-xs font-bold uppercase tracking-wider text-slate-500 mb-2">{tx('Current Order')}</div>
              {isLoading || (isFetching && lines.length === 0) ? (
                <div className="text-center text-slate-400 py-8 text-sm">{tx('Loading…')}</div>
              ) : lines.length === 0 ? (
                <div className="text-center text-slate-400 py-8 text-sm">{tx('No open tab on this table.')}</div>
              ) : (
                <div className="space-y-1.5">
                  {lines.map((l) => {
                    const remaining = l.unassignedQty;
                    const step = stepFor(l.id, remaining);
                    return (
                      <div key={l.id} className="rounded-lg border border-slate-200 bg-white px-3 py-2">
                        <div className="flex items-start justify-between gap-2">
                          <div className="min-w-0">
                            <div className="text-sm font-semibold text-slate-800 truncate">{l.description}</div>
                            <div className="text-[11px] text-slate-400">
                              {fmt(l.unitPrice)} {tx('· qty')} {l.quantity}
                              {l.assignedQty > 0 && <span className="text-indigo-500"> {tx('· assigned')} {l.assignedQty}</span>}
                            </div>
                            {l.modifiers.length > 0 && <div className="text-[10px] text-slate-400 truncate">+ {l.modifiers.join(', ')}</div>}
                          </div>
                          <span className={'text-[10px] font-bold px-1.5 py-0.5 rounded ' + (remaining > 0 ? 'bg-amber-100 text-amber-700' : 'bg-emerald-100 text-emerald-700')}>
                            {remaining > 0 ? `${remaining} left` : 'assigned'}
                          </span>
                        </div>
                        {remaining > 0 && (
                          <div className="flex items-center gap-2 mt-2">
                            <label className="sr-only" htmlFor={`split-qty-${l.id}`}>{tx('Quantity of')} {l.description} {tx('to assign')}</label>
                            <input id={`split-qty-${l.id}`} type="number" min="0.001" max={remaining} step="0.001" value={step}
                              onChange={(event) => setStep(l.id, Math.min(remaining, Math.max(0.001, Number(event.target.value))))}
                              className="h-11 w-24 rounded-md border border-slate-300 px-2 text-center text-sm font-bold" />
                            <Button size="sm" className="h-7 text-xs flex-1" disabled={!activeBillId || busy} onClick={() => onAssign(l.id, step)}>
                              {tx('Add to')} {bills.find((b) => b.id === activeBillId)?.label ?? 'bill'}
                            </Button>
                          </div>
                        )}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>

            {/* Right — bills */}
            <div className="p-3 overflow-y-auto bg-slate-50">
              <div className="flex items-center justify-between mb-2">
                <div className="text-xs font-bold uppercase tracking-wider text-slate-500">{tx('Bills')}</div>
                <div className="flex gap-2">
                  {bills.length === 0 && (
                    <select aria-label={tx('Number of equal bills')} className="min-h-11 rounded border bg-background px-2 text-xs"
                      value={equalWays} onChange={(e) => setEqualWays(Number(e.target.value))}>
                      {Array.from({ length: 11 }, (_, i) => i + 2).map((n) => <option key={n} value={n}>{tx('{{n}} ways', { n })}</option>)}
                    </select>
                  )}
                  {bills.length === 0 && <Button size="sm" variant="secondary" className="min-h-11 text-xs" disabled={lines.length === 0 || busy} onClick={onSplitEqually}>{tx('Split equally')}</Button>}
                  <Button size="sm" variant="outline" className="min-h-11 text-xs" disabled={lines.length === 0 || busy} onClick={onAddBill}>
                    <Plus className="h-3.5 w-3.5 mr-1" aria-hidden="true" /> {tx('Add Bill')}
                  </Button>
                </div>
              </div>
              {bills.length === 0 ? (
                <div className="text-center text-slate-400 py-8 text-sm">{tx('Add a bill, then assign items to it.')}</div>
              ) : (
                <div className="space-y-2">
                  {bills.map((b) => {
                    const isActive = b.id === activeBillId;
                    const isOpen = b.status === 'open';
                    const mergeTargets = openBills.filter((o) => o.id !== b.id);
                    return (
                      <div
                        key={b.id}
                        onClick={() => isOpen && setActiveBillId(b.id)}
                        className={'rounded-lg border-2 bg-white p-3 transition-all ' + (isActive ? 'border-indigo-500 shadow-sm' : 'border-slate-200') + (isOpen ? ' cursor-pointer' : '')}
                      >
                        <div className="flex items-center justify-between mb-1.5">
                          <div className="flex items-center gap-2">
                            <span className="text-sm font-bold text-slate-800">{b.label}</span>
                            {b.status === 'settled'
                              ? <span className="text-[10px] font-bold px-1.5 py-0.5 rounded bg-emerald-100 text-emerald-700">{tx('PAID')}</span>
                              : isActive ? <span className="text-[10px] font-bold px-1.5 py-0.5 rounded bg-indigo-100 text-indigo-700">{tx('SELECTED')}</span> : null}
                          </div>
                          <span className="text-sm font-bold text-slate-800">{fmt(b.totalAmount)}</span>
                        </div>
                        {b.items.length === 0 ? (
                          <div className="text-[11px] text-slate-400 italic py-1">{tx('(empty)')}</div>
                        ) : (
                          <div className="space-y-1">
                            {b.items.map((it) => (
                              <div key={it.sourceItemId} className="flex items-center justify-between text-xs">
                                <span className="text-slate-600 truncate">{it.quantity}× {it.description}</span>
                                <div className="flex items-center gap-2">
                                  <span className="font-mono text-slate-500">{fmt(it.lineTotal)}</span>
                                  {isOpen && (
                                    <button type="button" title={tx('Return to order')} className="text-rose-400 hover:text-rose-600" onClick={(e) => { e.stopPropagation(); onReturn(b.id, it.sourceItemId, it.quantity); }}>
                                      <X className="h-3.5 w-3.5" />
                                    </button>
                                  )}
                                </div>
                              </div>
                            ))}
                          </div>
                        )}

                        {isOpen ? (
                          <div className="flex items-center gap-1.5 mt-2 pt-2 border-t border-slate-100" onClick={(e) => e.stopPropagation()}>
                            <Button size="sm" className="h-7 text-xs flex-1" style={{ background: '#16a34a' }} disabled={b.items.length === 0 || busy || settleBill.isPending} onClick={() => setTimeout(() => setPayingBill(b), 100)}>
                              <Wallet className="h-3.5 w-3.5 mr-1" /> {tx('Pay')} {fmt(b.totalAmount)}
                            </Button>
                            {mergeTargets.length > 0 && (
                              <select
                                className="h-7 text-xs border border-slate-200 rounded-md px-1 text-slate-600 bg-white max-w-[110px]"
                                value=""
                                onChange={(e) => { if (e.target.value) onMerge(b.id, e.target.value); }}
                                title={tx('Merge this bill into another')}
                              >
                                <option value="">{tx('Merge…')}</option>
                                {mergeTargets.map((t) => <option key={t.id} value={t.id}>→ {t.label}</option>)}
                              </select>
                            )}
                            <button type="button" title={tx('Delete bill')} className="h-7 px-2 text-rose-500 hover:bg-rose-50 rounded-md" disabled={busy} onClick={() => onDelete(b.id)}>
                              <Trash2 className="h-3.5 w-3.5" />
                            </button>
                          </div>
                        ) : b.invoiceId ? (
                          <div className="mt-2 pt-2 border-t border-slate-100" onClick={(e) => e.stopPropagation()}>
                            <Button size="sm" variant="outline" className="h-7 text-xs w-full" onClick={() => setReceipt({ invoiceId: b.invoiceId!, invoiceNumber: undefined })}>
                              <Printer className="h-3.5 w-3.5 mr-1" /> {tx('Receipt')}
                            </Button>
                          </div>
                        ) : null}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          </div>

          {/* Footer */}
          <div className="border-t border-slate-200 p-3 bg-white flex items-center justify-between gap-2">
            <Button variant="ghost" className="text-rose-600" disabled={busy || bills.some((b) => b.status === 'settled')} onClick={onCancelSplit}>
              {tx('Cancel Split')}
            </Button>
            <div className="text-[11px] text-slate-500">
              {summary?.fullyAssigned ? <span className="text-emerald-600 font-semibold flex items-center gap-1"><Check className="h-3.5 w-3.5" /> {tx('Every item assigned')}</span> : tx('Assign every item to a bill, then pay each bill.')}
            </div>
            <Button variant="outline" onClick={onClose}>{tx('Done')}</Button>
          </div>
        </DialogContent>
      </Dialog>

      {/* Per-bill payment */}
      {payingBill ? (
        <PaymentDialog
          open
          total={payingBill.totalAmount}
          onRequestOverride={async () => null}
          onClose={() => setPayingBill(null)}
          onSettle={onPaySettle}
          cashTotal={cashTotal !== payingBill.totalAmount ? cashTotal : undefined}
          cashRule={cashRule}
          tipsEnabled={tipsEnabled}
          cashRegisterId={cashRegisterId}
          cashSessionId={cashSessionId}
        />
      ) : null}

      <OverrideDialog
        open={!!approval}
        kind={approval?.kinds[0] ?? 'discount'}
        alsoKinds={approval?.kinds.slice(1)}
        title={approval?.kinds[0] === 'below_cost' ? lowPriceTitle(approval.low ?? 'cost') : undefined}
        low={approval?.low}
        details={approval?.named ? [approval.named] : undefined}
        onClose={() => approval?.answer(null)}
        onVerified={(result) => approval?.answer(result)}
      />

      {receiptWindow}
    </>
  );
};

export default SplitBillDialog;
