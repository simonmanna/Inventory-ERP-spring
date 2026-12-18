import { usePaymentAccounts, accountsForMethod } from '@/features/pos/payment-accounts';
import { pendingEntityOperationKey, recoverEntitySaleOperation } from '@/features/pos/offline-queue';
/**
 * Collect against an open credit (house-account) invoice.
 *
 * Posts to the POS billing path (`POST /pos/invoices/:id/payments`), which is
 * the only one that keeps a POS sale consistent: it advances settlementStatus,
 * issues the partial/settlement receipt and closes the order. Partial payments
 * are allowed here because a credit invoice's GL counter is AR, so collecting
 * less than the balance simply leaves the rest sitting in AR.
 */
import { useEffect, useState, type FormEvent } from 'react';
import { toast } from 'sonner';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { money, useOrgCurrency } from '@/lib/format';
import { useOpenSession, useReceivePayment } from '@/pages/pos/api';
import { tx } from '@/lib/i18n/tx';
import { paymentErrorMessage } from '@/features/pos/payment-rules';

const METHODS = [
  { value: 'cash', label: tx('Cash') },
  { value: 'mobile_money', label: tx('Mobile Money') },
  { value: 'card', label: tx('Card') },
  { value: 'bank', label: tx('Bank') },
] as const;

type Method = (typeof METHODS)[number]['value'];

export interface CreditPaymentTarget {
  invoiceId: string;
  invoiceNumber: string;
  partnerName: string;
  amountResidual: number;
}

interface Props {
  target: CreditPaymentTarget | null;
  onClose: () => void;
  onPaid?: (settled: boolean) => void;
}

export function RecordCreditPaymentDialog({ target, onClose, onPaid }: Props) {
  const currency = useOrgCurrency();
  const receivePayment = useReceivePayment();
  const { data: openSession } = useOpenSession();

  const { data: accounts = [] } = usePaymentAccounts();
  const [accountId, setAccountId] = useState('');
  const [recovering, setRecovering] = useState(false);
  const [amount, setAmount] = useState('');
  const [method, setMethod] = useState<Method>('cash');
  const [reference, setReference] = useState('');
  const [error, setError] = useState<string | null>(null);

  // Reset to "pay it all, in cash" every time a new invoice is opened.
  useEffect(() => {
    if (!target) return;
    setAmount(String(target.amountResidual));
    setMethod('cash');
    setReference(''); setAccountId('');
    setError(null);
  }, [target]);

  if (!target) return null;

  const residual = target.amountResidual;
  const amt = Number(amount);
  const remainder = Number.isFinite(amt) ? residual - amt : residual;
  const isPartial = Number.isFinite(amt) && amt > 0 && amt < residual - 0.01;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (!Number.isFinite(amt) || amt <= 0) { setError(tx('Enter an amount greater than zero.')); return; }
    if (amt > residual + 0.01) { setError(`Amount exceeds the ${money(residual, currency)} still due.`); return; }
    if (!openSession?.id) { setError(tx('Select an open register before recording payment.')); return; }
    if (method !== 'cash' && !accountId) { setError(tx('Select the account that received the payment.')); return; }
    setError(null);
    try {
      await receivePayment.mutateAsync({
        invoiceId: target.invoiceId,
        tenders: [{ method, amount: amt, accountId: method === 'cash' ? undefined : accountId, reference: reference.trim() || undefined }],
        allowPartial: isPartial,
        // Cash goes into whichever drawer is open so the shift reconciles.
        cashSessionId: openSession.id,
      });
      toast.success(
        isPartial
          ? tx('{{v1}} received — {{v2}} still owed on {{invoiceNumber}}', { v1: money(amt, currency), v2: money(remainder, currency), invoiceNumber: target.invoiceNumber })
          : tx('{{invoiceNumber}} settled in full', { invoiceNumber: target.invoiceNumber }),
      );
      onPaid?.(!isPartial);
      onClose();
    } catch (err: any) {
      setError(paymentErrorMessage(err, tx('Payment failed')));
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[440px]">
        <DialogHeader>
          <DialogTitle>{tx('Record payment')}</DialogTitle>
          <DialogDescription>
            {target.partnerName} {tx('owes')} {money(residual, currency)} {tx('on')} {target.invoiceNumber}.
          </DialogDescription>
        </DialogHeader>

        <form onSubmit={submit} className="space-y-4">
          {pendingEntityOperationKey(`/pos/invoices/${target.invoiceId}/payments`) && <Button type="button" disabled={recovering} onClick={async () => {
            setRecovering(true);
            try { const result = await recoverEntitySaleOperation(`/pos/invoices/${target.invoiceId}/payments`); toast.success(tx('Original collection confirmed')); onPaid?.(result.settlementStatus === 'settled'); onClose(); }
            catch (e: any) { setError(e?.response?.data?.message || e.message); }
            finally { setRecovering(false); }
          }}>{tx('Recover original collection')}</Button>}
          {method !== 'cash' && <label className="block text-sm">{tx('Receiving account')}<select aria-label={tx('Receiving account')} className="mt-1 block w-full rounded border p-2" value={accountId} onChange={(e) => setAccountId(e.target.value)}><option value="">{tx('Choose account')}</option>{accountsForMethod(accounts, method).map((a) => <option key={a.id} value={a.id}>{a.name} · {a.code}</option>)}</select></label>}

          <div className="space-y-2">
            <Label htmlFor="credit-amount">{tx('Amount received')}</Label>
            <Input
              id="credit-amount"
              type="number"
              step="any"
              value={amount}
              onChange={(e) => setAmount(e.target.value)}
              className="text-right font-mono text-lg"
              autoFocus
              required
            />
            <div className="flex items-center gap-2 text-xs">
              <button
                type="button"
                className="rounded bg-slate-100 px-2 py-0.5 font-semibold text-slate-700 hover:bg-slate-200"
                onClick={() => setAmount(String(residual))}
              >
                {tx('Pay full')} {money(residual, currency)}
              </button>
              {isPartial ? (
                <span className="font-medium text-amber-600">
                  {money(remainder, currency)} {tx('will stay outstanding')}
                </span>
              ) : null}
            </div>
          </div>

          <div className="space-y-2">
            <Label>{tx('Method')}</Label>
            <div className="grid grid-cols-4 gap-2">
              {METHODS.map((m) => (
                <button
                  key={m.value}
                  type="button"
                  onClick={() => { setMethod(m.value); setAccountId(''); }}
                  className={`rounded-md border-2 px-2 py-2 text-xs font-semibold transition-colors ${
                    method === m.value
                      ? 'border-emerald-500 bg-emerald-50 text-emerald-700'
                      : 'border-slate-200 text-slate-600 hover:border-slate-300'
                  }`}
                >
                  {m.label}
                </button>
              ))}
            </div>
          </div>

          {method !== 'cash' ? (
            <div className="space-y-2">
              <Label htmlFor="credit-reference">{tx('Reference (optional)')}</Label>
              <Input
                id="credit-reference"
                value={reference}
                onChange={(e) => setReference(e.target.value)}
                placeholder={tx('e.g. MTN-12345')}
                className="font-mono"
              />
            </div>
          ) : null}

          {method === 'cash' && !openSession?.id ? (
            <p className="text-xs text-amber-600">
              {tx('No shift is open — the payment will post to the ledger but will not show on a Z-report.')}
            </p>
          ) : null}

          {error ? <p className="text-sm font-medium text-rose-600">{error}</p> : null}

          <DialogFooter>
            <Button type="button" variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={receivePayment.isPending} className="bg-emerald-600 hover:bg-emerald-700">
              {receivePayment.isPending ? tx('Saving…') : tx('Receive {{v1}}', { v1: money(Number.isFinite(amt) ? amt : 0, currency) })}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
