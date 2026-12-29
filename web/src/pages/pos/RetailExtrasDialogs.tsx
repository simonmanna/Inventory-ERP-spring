// Retail till extras (R-series): sell a gift card, and take a return without a receipt.
import React, { useEffect, useMemo, useState } from 'react';
import { toast } from 'sonner';
import { Copy, Printer, Ticket, Trash2, Undo2, UserPlus } from 'lucide-react';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { api, serverUnreachable } from '@/lib/api';
import { apiErrorMessage, describeApiError } from '@/lib/api-error';
import { localDayOf } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { useTillProducts } from '@/features/pos/api';
import { methodsByKind, offersKind, usePosPaymentMethods } from '@/features/pos/payment-accounts';
import { lookupRowToHit, pickLookupRow } from '@/features/pos/retail-scan';
import {
  addNoReceiptLine, giftCardCodeValid, noReceiptBlocker, noReceiptLinesPayload, noReceiptRefundOptions, noReceiptTotal,
  noReceiptUnitPrice, type GiftCard, type NoReceiptLine,
} from '@/features/pos/retail-extras';
import { printHtml } from '@/lib/print-html';
import { useNoReceiptReturn, useSellGiftCard, type NoReceiptReturnResult } from '@/features/pos/retail-extras-api';
import { CustomerDialog } from './CustomerDialog';
import type { Customer } from './types';

const fmt = (n: number | string) => `${useAuthStore.getState().organization?.currencyCode ?? ''} ${Number(n || 0).toLocaleString()}`;
const actionBtn = 'inline-flex items-center gap-1 rounded-md border border-slate-300 px-3 py-2 text-sm font-medium text-slate-700 hover:bg-slate-50 disabled:opacity-50';
const sel = 'h-9 w-full rounded-md border border-input bg-background px-2 text-sm';

/** Print a small gift-card slip on this computer's printer (no server receipt exists for it). */
async function printGiftCardSlip(card: GiftCard) {
  const esc = (s: string) => s.replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
  const org = useAuthStore.getState().organization?.name ?? '';
  const printed = await printHtml(`<!doctype html><html><head><meta charset="utf-8"><title>${esc(tx('Gift card'))}</title>
<style>*{margin:0;box-sizing:border-box}body{width:72mm;font-family:monospace;text-align:center;padding:3mm 2mm 14mm}h1{font-size:16px}.code{font-size:20px;font-weight:bold;letter-spacing:1px;margin:12px 0;overflow-wrap:anywhere}</style>
</head><body><div>${esc(org)}</div><h1>${esc(tx('Gift card'))}</h1><div class="code">${esc(card.code)}</div>
<div>${esc(tx('Value'))}: ${esc(fmt(card.initialAmount))}</div>
${card.expiresAt ? `<div>${esc(tx('Valid until'))}: ${esc(localDayOf(card.expiresAt))}</div>` : ''}
</body></html>`);
  if (!printed) toast.error(tx('This browser could not print.'));
}

/* ------------------------------------------------------------------ gift card */

export const GiftCardButton: React.FC<{
  sessionId: string;
  partnerId?: string | null;
  /** Controlled mode (the retail till's More dialog): no trigger button is rendered. */
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
}> = ({ sessionId, partnerId, open: openProp, onOpenChange }) => {
  const [openState, setOpenState] = useState(false);
  const controlled = openProp !== undefined;
  const open = controlled ? openProp : openState;
  const setOpen = (o: boolean) => (controlled ? onOpenChange?.(o) : setOpenState(o));
  const [amount, setAmount] = useState('');
  const [code, setCode] = useState('');
  const [method, setMethod] = useState<'cash' | 'card' | 'mobile_money'>('cash');
  const [accountId, setAccountId] = useState('');
  const [expiresAt, setExpiresAt] = useState('');
  const [note, setNote] = useState('');
  const [sold, setSold] = useState<GiftCard | null>(null);
  const [error, setError] = useState<string | null>(null);
  const sell = useSellGiftCard();
  const { data: paymentMethods } = usePosPaymentMethods();
  const accounts = useMemo(() => (method === 'cash' ? [] : methodsByKind(paymentMethods ?? []).get(method) ?? []), [paymentMethods, method]);
  const offline = serverUnreachable();

  useEffect(() => { setAccountId(accounts.length === 1 ? accounts[0].accountId ?? '' : ''); }, [accounts]);

  const close = () => {
    setOpen(false); setAmount(''); setCode(''); setMethod('cash'); setExpiresAt(''); setNote(''); setSold(null); setError(null);
  };

  const submit = async () => {
    const amt = Number(amount);
    if (!(Number.isFinite(amt) && amt > 0)) { setError(tx('Enter the gift card amount')); return; }
    if (code.trim() && !giftCardCodeValid(code)) { setError(tx('A gift card code is 4 to 40 letters, digits or dashes.')); return; }
    if (method !== 'cash' && accounts.length > 1 && !accountId) { setError(tx('Choose which account the payment went to')); return; }
    setError(null);
    try {
      const card = await sell.mutateAsync({
        amount: amt, cashSessionId: sessionId, method,
        ...(code.trim() ? { code: code.trim() } : {}),
        ...(method !== 'cash' && accountId ? { accountId } : {}),
        ...(partnerId ? { partnerId } : {}),
        ...(expiresAt ? { expiresAt } : {}),
        ...(note.trim() ? { note: note.trim() } : {}),
      });
      setSold(card);
      toast.success(tx('Gift card {{code}} sold', { code: card.code }));
    } catch (e) {
      setError(describeApiError(e, tx('Could not sell the gift card')));
    }
  };

  return (
    <>
      {controlled ? null : (
        <button type="button" className={actionBtn} disabled={offline} title={offline ? tx('Gift cards need a connection to the server.') : undefined}
          onClick={() => setOpen(true)} data-testid="gift-card-sell">
          <Ticket className="h-4 w-4" /> {tx('Gift card')}
        </button>
      )}
      <Dialog open={open} onOpenChange={(o) => !o && close()}>
        <DialogContent className="sm:max-w-[440px]">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2"><Ticket className="h-4 w-4 text-pink-600" /> {tx('Sell a gift card')}</DialogTitle>
            <DialogDescription>{tx('The customer pays now; the card is redeemed later as a payment at the till.')}</DialogDescription>
          </DialogHeader>
          {sold ? (
            <div className="space-y-3 text-center" data-testid="gift-card-sold">
              <div className="text-xs uppercase tracking-wide text-slate-500">{tx('Gift card code')}</div>
              <div className="font-mono text-2xl font-bold tracking-widest">{sold.code}</div>
              <div className="text-sm">{tx('Value')}: <span className="font-semibold">{fmt(sold.initialAmount)}</span>
                {sold.expiresAt ? <> · {tx('Valid until')} {localDayOf(sold.expiresAt)}</> : null}</div>
              <div className="flex justify-center gap-2">
                <Button variant="outline" onClick={() => { void navigator.clipboard?.writeText(sold.code).then(() => toast.success(tx('Code copied'))); }}>
                  <Copy className="h-4 w-4 mr-1" /> {tx('Copy')}
                </Button>
                <Button variant="outline" onClick={() => printGiftCardSlip(sold)}>
                  <Printer className="h-4 w-4 mr-1" /> {tx('Print')}
                </Button>
              </div>
            </div>
          ) : (
            <div className="space-y-3">
              <div>
                <Label>{tx('Amount')}</Label>
                <Input type="number" min={0} value={amount} onChange={(e) => setAmount(e.target.value)} autoFocus className="text-right font-mono" />
              </div>
              <div>
                <Label>{tx('Code (optional)')}</Label>
                <Input value={code} onChange={(e) => setCode(e.target.value)} className="font-mono" placeholder={tx('Generated when empty')} />
              </div>
              <div className="grid grid-cols-2 gap-2">
                <div>
                  <Label>{tx('Paid by')}</Label>
                  <select className={sel} value={method} onChange={(e) => setMethod(e.target.value as typeof method)}>
                    <option value="cash">{tx('Cash')}</option>
                    {offersKind('card', paymentMethods) ? <option value="card">{tx('Card')}</option> : null}
                    {offersKind('mobile_money', paymentMethods) ? <option value="mobile_money">{tx('Mobile Money')}</option> : null}
                  </select>
                </div>
                <div>
                  <Label>{tx('Valid until (optional)')}</Label>
                  <Input type="date" value={expiresAt} onChange={(e) => setExpiresAt(e.target.value)} />
                </div>
              </div>
              {accounts.length > 1 ? (
                <div>
                  <Label>{tx('Account')}</Label>
                  <select className={sel} value={accountId} onChange={(e) => setAccountId(e.target.value)}>
                    <option value="">{tx('Choose…')}</option>
                    {accounts.map((a) => <option key={a.id} value={a.accountId ?? ''}>{a.provider ?? a.label}</option>)}
                  </select>
                </div>
              ) : null}
              <div>
                <Label>{tx('Note (optional)')}</Label>
                <Input value={note} onChange={(e) => setNote(e.target.value)} maxLength={500} />
              </div>
              {error ? <p className="text-sm text-rose-600">{error}</p> : null}
            </div>
          )}
          <DialogFooter>
            <Button variant="ghost" onClick={close}>{sold ? tx('Done') : tx('Cancel')}</Button>
            {!sold ? (
              <Button onClick={submit} disabled={sell.isPending}>{sell.isPending ? tx('Processing…') : tx('Sell gift card')}</Button>
            ) : null}
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
};

/* ------------------------------------------------------------------ no-receipt return */

export const NoReceiptReturnButton: React.FC<{
  sessionId: string;
  /** `retail.noReceiptReturns` — 'off' hides the action. */
  policy: string | undefined;
  /** Collects the manager approval (`manual_refund`); null = cancelled. */
  requestApproval: () => Promise<{ managerId: string; pin: string } | null>;
  onDone?: (result: NoReceiptReturnResult) => void;
  /** Controlled mode (the retail till's More dialog): no trigger button is rendered. */
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
}> = ({ sessionId, policy, requestApproval, onDone, open: openProp, onOpenChange }) => {
  const options = noReceiptRefundOptions(policy);
  const [openState, setOpenState] = useState(false);
  const controlled = openProp !== undefined;
  const open = controlled ? openProp : openState;
  const setOpen = (o: boolean) => (controlled ? onOpenChange?.(o) : setOpenState(o));
  const [lines, setLines] = useState<NoReceiptLine[]>([]);
  const [search, setSearch] = useState('');
  const [reason, setReason] = useState('');
  const [refundTo, setRefundTo] = useState<'cash' | 'store_credit'>(options[0] ?? 'store_credit');
  const [customer, setCustomer] = useState<Customer | null>(null);
  const [pickCustomer, setPickCustomer] = useState(false);
  const [disposition, setDisposition] = useState<'restock' | 'no_return'>('restock');
  const [error, setError] = useState<string | null>(null);
  const [looking, setLooking] = useState(false);
  const submitMut = useNoReceiptReturn();
  const { data: catalog = [] } = useTillProducts({});
  const offline = serverUnreachable();

  useEffect(() => { if (!options.includes(refundTo) && options[0]) setRefundTo(options[0]); }, [options, refundTo]);

  const matches = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (q.length < 2) return [];
    return catalog.filter((p: any) => String(p.name ?? '').toLowerCase().includes(q)
      || String(p.sku ?? '').toLowerCase() === q || String(p.barcode ?? '').toLowerCase() === q).slice(0, 8);
  }, [catalog, search]);

  if (options.length === 0) return null;

  const close = () => {
    setOpen(false); setLines([]); setSearch(''); setReason(''); setCustomer(null); setDisposition('restock'); setError(null);
  };

  const addProduct = (p: any) => {
    if (p.hasVariants) { setError(tx('Scan the barcode of the variant being returned.')); return; }
    setLines((ls) => addNoReceiptLine(ls, { productId: p.id, name: p.name, catalogPrice: Number(p.salesPrice ?? p.price ?? 0) }));
    setSearch(''); setError(null);
  };

  /** Enter = a scanned / typed code: the till's lookup identifies product, variant and price. */
  const lookup = async () => {
    const code = search.trim();
    if (!code) return;
    setLooking(true); setError(null);
    try {
      const res = await api.get('/pos/lookup', { params: { sku: code } });
      const row = pickLookupRow(Array.isArray(res.data) ? res.data : [], code);
      const hit = row ? lookupRowToHit(row) : null;
      if (!hit?.productId) { setError(tx('No product matches {{code}}', { code })); return; }
      if (hit.needsVariant) { setError(tx('Scan the barcode of the variant being returned.')); return; }
      setLines((ls) => addNoReceiptLine(ls, {
        productId: hit.productId!, variantId: hit.variantId, name: hit.variantName ? `${hit.name} · ${hit.variantName}` : hit.name,
        catalogPrice: hit.unitPrice, quantity: hit.quantity,
      }));
      setSearch('');
    } catch (e) {
      setError(apiErrorMessage(e, tx('Lookup failed')));
    } finally {
      setLooking(false);
    }
  };

  const blocker = noReceiptBlocker({ lines, reason, refundTo, partnerId: customer?.id, policy });
  const estimate = noReceiptTotal(lines);

  const submit = async () => {
    if (blocker) { setError(blocker); return; }
    const approval = await requestApproval();
    if (!approval) { setError(tx('Manager approval cancelled')); return; }
    setError(null);
    try {
      const res = await submitMut.mutateAsync({
        cashSessionId: sessionId, reason: reason.trim(), lines: noReceiptLinesPayload(lines), refundTo,
        ...(customer?.id ? { partnerId: customer.id } : {}),
        stockDisposition: disposition, overrideById: approval.managerId, overridePin: approval.pin,
      });
      toast.success(refundTo === 'cash'
        ? tx('Return {{n}}: refund {{amount}} in cash', { n: res.number, amount: fmt(res.amount) })
        : tx('Return {{n}}: {{amount}} added to store credit', { n: res.number, amount: fmt(res.amount) }));
      onDone?.(res);
      close();
    } catch (e) {
      setError(describeApiError(e, tx('Could not record the return')));
    }
  };

  return (
    <>
      {controlled ? null : (
        <button type="button" className={actionBtn} disabled={offline}
          title={offline ? tx('Returns without a receipt need a connection to the server.') : undefined}
          onClick={() => setOpen(true)} data-testid="no-receipt-return">
          <Undo2 className="h-4 w-4" /> {tx('Return (no receipt)')}
        </button>
      )}
      <Dialog open={open} onOpenChange={(o) => !o && close()}>
        <DialogContent className="sm:max-w-[620px]">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2"><Undo2 className="h-4 w-4 text-amber-600" /> {tx('Return without a receipt')}</DialogTitle>
            <DialogDescription>
              {tx('Each item is refunded at the lower of its current price and the price you enter. A manager approves every return without a receipt.')}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-3">
            <div className="relative">
              <Label>{tx('Scan or search the product')}</Label>
              <Input value={search} onChange={(e) => setSearch(e.target.value)} autoFocus placeholder={tx('Barcode, SKU or name')}
                onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); void lookup(); } }} disabled={looking} />
              {matches.length > 0 ? (
                <div className="absolute z-10 mt-1 w-full rounded-md border bg-white shadow-lg max-h-56 overflow-y-auto">
                  {matches.map((p: any) => (
                    <button key={p.id} type="button" className="flex w-full justify-between px-3 py-1.5 text-left text-sm hover:bg-slate-50"
                      onClick={() => addProduct(p)}>
                      <span>{p.name}{p.hasVariants ? <span className="ml-1 text-xs text-slate-400">{tx('(scan the variant)')}</span> : null}</span>
                      <span className="font-mono text-xs">{fmt(p.salesPrice ?? p.price ?? 0)}</span>
                    </button>
                  ))}
                </div>
              ) : null}
            </div>

            {lines.length > 0 ? (
              <table className="w-full text-sm" data-testid="no-receipt-lines">
                <thead className="text-xs text-slate-500">
                  <tr><th className="text-left">{tx('Item')}</th><th className="w-20 text-right">{tx('Qty')}</th>
                    <th className="w-28 text-right">{tx('Price')}</th><th className="w-24 text-right">{tx('Refund')}</th><th className="w-6" /></tr>
                </thead>
                <tbody>
                  {lines.map((l) => (
                    <tr key={l.key} className="border-t">
                      <td className="py-1">{l.name}</td>
                      <td className="py-1"><Input type="number" min={0} className="h-8 text-right" value={l.quantity}
                        onChange={(e) => setLines((ls) => ls.map((x) => (x.key === l.key ? { ...x, quantity: Number(e.target.value) } : x)))} /></td>
                      <td className="py-1"><Input type="number" min={0} className="h-8 text-right" placeholder={String(l.catalogPrice)} value={l.unitPrice}
                        onChange={(e) => setLines((ls) => ls.map((x) => (x.key === l.key ? { ...x, unitPrice: e.target.value } : x)))} /></td>
                      <td className="py-1 text-right font-mono">{fmt(noReceiptUnitPrice(l) * (Number(l.quantity) || 0))}</td>
                      <td className="py-1 text-right">
                        <button type="button" aria-label={tx('Remove')} onClick={() => setLines((ls) => ls.filter((x) => x.key !== l.key))}>
                          <Trash2 className="h-4 w-4 text-rose-500" />
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            ) : null}

            <div className="grid gap-3 sm:grid-cols-2">
              <div>
                <Label>{tx('Refund to')}</Label>
                <select className={sel} value={refundTo} onChange={(e) => setRefundTo(e.target.value as 'cash' | 'store_credit')}
                  disabled={options.length === 1}>
                  {options.includes('cash') ? <option value="cash">{tx('Cash from the drawer')}</option> : null}
                  <option value="store_credit">{tx('Store credit')}</option>
                </select>
              </div>
              <div>
                <Label>{tx('Returned goods')}</Label>
                <select className={sel} value={disposition} onChange={(e) => setDisposition(e.target.value as 'restock' | 'no_return')}>
                  <option value="restock">{tx('Back to stock')}</option>
                  <option value="no_return">{tx('Not returned to stock')}</option>
                </select>
              </div>
            </div>
            {refundTo === 'store_credit' ? (
              <div className="flex items-center gap-2 text-sm">
                <span className="text-slate-500">{tx('Customer')}:</span>
                <span className="font-semibold">{customer?.name ?? tx('None')}</span>
                <Button type="button" size="sm" variant="outline" onClick={() => setPickCustomer(true)}>
                  <UserPlus className="h-4 w-4 mr-1" /> {customer ? tx('Change') : tx('Select customer')}
                </Button>
              </div>
            ) : null}
            <div>
              <Label>{tx('Reason')}</Label>
              <Input value={reason} onChange={(e) => setReason(e.target.value)} maxLength={500} placeholder={tx('Why is this returned without a receipt?')} />
            </div>
            <div className="flex justify-between rounded-md bg-slate-50 px-3 py-2 text-sm">
              <span>{tx('Estimated refund')}</span><span className="font-mono font-bold">{fmt(estimate)}</span>
            </div>
            {error ? <p className="text-sm text-rose-600">{error}</p>
              : blocker && lines.length > 0 ? <p className="text-xs text-slate-500">{blocker}</p> : null}
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={close}>{tx('Cancel')}</Button>
            <Button onClick={submit} disabled={submitMut.isPending || offline || !!blocker} title={blocker ?? undefined}
              style={{ background: '#d97706' }}>
              {submitMut.isPending ? tx('Processing…') : tx('Approve and refund')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
      <CustomerDialog open={pickCustomer} onClose={() => setPickCustomer(false)}
        onPick={(c) => { setCustomer(c); setPickCustomer(false); }} />
    </>
  );
};
