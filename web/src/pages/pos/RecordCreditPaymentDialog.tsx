import { usePaymentAccounts, usePosPaymentMethods, accountsForMethod, offersKind } from '@/features/pos/payment-accounts';
import {
  earlierPaymentWaits, pendingEntityOperationKey, recoverEntitySaleOperation, unansweredEntityOperation,
} from '@/features/pos/offline-queue';
/**
 * Collect against an open credit (house-account) invoice.
 *
 * Posts to the POS billing path (`POST /pos/invoices/:id/payments`), which is
 * the only one that keeps a POS sale consistent: it advances settlementStatus,
 * issues the partial/settlement receipt and closes the order. Partial payments
 * are allowed here because a credit invoice's GL counter is AR, so collecting
 * less than the balance simply leaves the rest sitting in AR.
 *
 * ADR-S106: the cash may be in another currency the open shift's till takes. It
 * pays what it is worth, and what it is worth more than the bill is given back
 * as the cashier picks. Cash closes the bill in the company's rounding steps.
 */
import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { currencyDecimals, dateTime, useOrgCurrency } from '@/lib/format';
import { refreshAfterPayment, useOpenSession, useReceivePayment } from '@/pages/pos/api';
import { usePosSettings, useTillBanking } from '@/features/pos/api';
import { closingAmount, creditCashRule, creditPayment } from '@/features/pos/credit-payment';
import { amountCovering, ccyAmount, changeText, faces, quickTenderAmounts, tillCurrenciesOn } from '@/features/pos/till-currency';
import { useTillCurrencies } from '@/features/pos/till-currency-api';
import { tx } from '@/lib/i18n/tx';
import { paymentErrorMessage } from '@/features/pos/payment-rules';
import { CashCurrencyButtons, cashCurrenciesOf, ChangeOptions, fmt, fmtWhole, TenderRateLines, useChangeChoice } from './TillCurrencyParts';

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
  /** Opened in the back office: what reached a bank or mobile-money account is recorded without an open shift too. */
  backOffice?: boolean;
}

/** What was handed over in a payment that is on its way: "USD 5". */
const handedOver = (payload: { tenders?: Array<{ amount: number; tenderCurrency?: string; tenderAmount?: number }> } | undefined) =>
  (payload?.tenders ?? []).map((t) => (t.tenderCurrency
    ? ccyAmount(Number(t.tenderAmount), t.tenderCurrency, currencyDecimals(t.tenderCurrency)) : fmt(Number(t.amount)))).join(' + ');

/** Every invoice opens a new window: "pay it all, in cash". */
export function RecordCreditPaymentDialog({ target, ...rest }: Props) {
  return target ? <CreditPaymentWindow key={target.invoiceId} target={target} {...rest} /> : null;
}

function CreditPaymentWindow({ target, onClose, onPaid, backOffice }: Props & { target: CreditPaymentTarget }) {
  const currency = useOrgCurrency();
  const qc = useQueryClient();
  const receivePayment = useReceivePayment();
  const { data: openSession } = useOpenSession();
  const { data: posSettings } = usePosSettings();

  const { data: accounts = [] } = usePaymentAccounts();
  const [accountId, setAccountId] = useState('');
  const [recovering, setRecovering] = useState(false);
  const route = `/pos/invoices/${target.invoiceId}/payments`;
  /** The payment of this window that has no answer yet: tried again with the same amounts it is the same payment. */
  const own = useRef<string | null>(null);
  /** A payment made before this window opened that has no answer yet; undefined until that is known. It comes first. */
  const [earlier, setEarlier] = useState<Awaited<ReturnType<typeof unansweredEntityOperation>>>();
  const lookForEarlier = useCallback(() => unansweredEntityOperation(route).catch(() => null).then((found) => { setEarlier(found); return found; }), [route]);
  useEffect(() => { void lookForEarlier(); }, [lookForEarlier]);
  /** The amount as the cashier typed it; null: the box shows what closes the bill. */
  const [typed, setTyped] = useState<string | null>(null);
  const [method, setMethod] = useState<Method>('cash');
  // At the till only what the shop takes there; the office may receive money in other ways all the same.
  const { data: paymentMethods } = usePosPaymentMethods();
  const banking = useTillBanking();
  const ways = METHODS.filter((m) => backOffice || offersKind(m.value, paymentMethods, banking));
  /** The currency of the cash; '' is the company's own. */
  const [cashCcy, setCashCcy] = useState('');
  const [reference, setReference] = useState('');
  const [error, setError] = useState<string | null>(null);
  // A card is charged in the company's currency.
  const offered = accountsForMethod(accounts, method).filter((a) => method !== 'card' || !a.currencyId);

  // ADR-S106: the other currencies the till of the open shift takes; null where it takes none.
  const { data: tillData, refetch: refetchTill } = useTillCurrencies(openSession?.cashRegisterId, openSession?.id, !!openSession?.id);
  const till = tillCurrenciesOn(tillData) ? tillData : null;
  const baseCode = till?.baseCurrency.currencyCode ?? currency;
  const baseDecimals = till?.baseCurrency.decimals ?? currencyDecimals(currency);
  const cashCurrencies = useMemo(() => cashCurrenciesOf(till), [till]);
  /** A mobile-money or bank account is held in one currency: what it receives is in it. */
  const accountCcy = method === 'cash' ? '' : accounts.find((a) => a.id === accountId)?.currencyId ?? '';
  /** The other currency of this payment (undefined: the company's own). */
  const ccy = method === 'cash' ? cashCurrencies.find((c) => c.currencyCode === cashCcy)
    : accountCcy ? till?.currencies.find((c) => c.currencyCode === accountCcy && !!c.buy?.rateId) : undefined;
  const accountRefused = !!accountCcy && accountCcy !== baseCode && !ccy;
  // Switched off while the window is open: back to the company's own, or 12 dollars would be read as 12 shillings.
  const ccyGone = method === 'cash' && !!cashCcy && !ccy;
  useEffect(() => { if (ccyGone) { setCashCcy(''); setTyped(null); } }, [ccyGone]);
  const shiftMissing = !openSession?.id && (method === 'cash' || !backOffice);
  const rule = useMemo(() => creditCashRule(posSettings?.retail?.cashRounding), [posSettings]);

  const residual = target.amountResidual;
  const closing = closingAmount({ open: residual, method, currency: ccy, rule, baseDecimals });
  const amount = typed ?? (closing > 0 ? String(closing) : '');
  const amt = Number(amount);
  const valid = Number.isFinite(amt) && amt > 0;
  const pay = creditPayment({ open: residual, method, entered: valid ? amt : 0, currency: ccy, rule, baseDecimals });
  const isPartial = valid && !pay.closes && !pay.tooMuch;
  const inCcy = ccy?.currencyCode;
  const cashIn = useMemo<Record<string, number>>(() => (inCcy && valid && method === 'cash' ? { [inCcy]: amt } : {}), [inCcy, valid, method, amt]);
  const change = useChangeChoice({
    changeDue: pay.change, till, overCurrency: inCcy, cashIn, cashInAll: cashIn, rule, paidInOther: !!ccy, baseCode, baseDecimals,
  });
  /** The amount as it was handed over, in its own currency. */
  const handed = ccy ? ccyAmount(valid ? amt : 0, ccy.currencyCode, ccy.decimals) : fmt(valid ? amt : 0);
  const quick = ccy && method === 'cash' ? quickTenderAmounts(closing, faces(ccy), ccy.decimals, 6) : [];
  const quickIsExact = !!ccy && quick[0] === amountCovering(residual, ccy.buy!.rate, ccy.decimals, baseDecimals);

  // An amount typed in one currency is none in another: the box then shows what closes the bill again.
  const pickMethod = (next: Method) => {
    if (ccy) setTyped(null);
    setMethod(next); setAccountId(''); setCashCcy(''); setError(null);
  };
  const pickAccount = (id: string) => {
    if ((accounts.find((a) => a.id === id)?.currencyId ?? '') !== accountCcy) setTyped(null);
    setAccountId(id); setError(null);
  };

  /** The window closes: the cashier still has to count the change out. */
  const changeToast = (result: Parameters<typeof changeText>[0]) => (Number(result?.change ?? 0) > 0 || (result?.changeLines ?? []).length > 0
    ? { description: `${tx('Change')}: ${changeText(result, fmt)}`, duration: 15_000 } : undefined);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (shiftMissing) { setError(tx('Select an open register before recording payment.')); return; }
    if (method !== 'cash' && !accountId) { setError(tx('Select the account that received the payment.')); return; }
    if (accountRefused) { setError(tx('This account is held in {{ccy}}, which this till does not take.', { ccy: accountCcy })); return; }
    if (!valid || !(pay.pays > 0)) { setError(tx('Enter an amount greater than zero.')); return; }
    if (ccy && Number(amt.toFixed(ccy.decimals)) !== amt) {
      setError(tx('{{ccy}} amounts take at most {{n}} decimals.', { ccy: ccy.currencyCode, n: ccy.decimals }));
      return;
    }
    if (pay.tooMuch) {
      setError(ccy
        ? tx('{{v1}} is worth more than what is still owed. Enter at most {{v2}}.', { v1: handed, v2: ccyAmount(closing, ccy.currencyCode, ccy.decimals) })
        : tx('This bill is closed with {{v1}}. Enter that, or less for a part of it.', { v1: fmt(closing) }));
      return;
    }
    if (change.error) return; // said where the change is chosen
    setError(null);
    try {
      const result = await receivePayment.mutateAsync({
        invoiceId: target.invoiceId,
        own: own.current,
        tenders: [{
          method, amount: pay.pays, accountId: method === 'cash' ? undefined : accountId, reference: reference.trim() || undefined,
          ...(ccy ? { tenderCurrency: ccy.currencyCode, tenderAmount: amt, rateId: ccy.buy!.rateId } : {}),
        }],
        change: change.out,
        allowPartial: isPartial,
        // Cash goes into whichever drawer is open so the shift reconciles.
        cashSessionId: openSession?.id,
      });
      const settled = result?.settlementStatus ? result.settlementStatus === 'settled' : !isPartial;
      toast.success(
        settled
          ? tx('{{invoiceNumber}} settled in full', { invoiceNumber: target.invoiceNumber })
          : tx('{{v1}} received — {{v2}} still owed on {{invoiceNumber}}', { v1: handed, v2: fmt(pay.left), invoiceNumber: target.invoiceNumber }),
        changeToast(result),
      );
      onPaid?.(settled);
      onClose();
    } catch (err: any) {
      own.current = err?.operationKey ?? null;
      if (!own.current && await lookForEarlier()) return; // made in another window meanwhile
      // The rate moved while the window was open: the amount stays, and counts at the rate that holds now. Or the till no
      // longer takes that currency (`ccyGone`).
      if (err?.response?.data?.code === 'TILL_RATE_CHANGED') change.reset();
      if (ccy) void refetchTill();
      setError(paymentErrorMessage(err, tx('Payment failed')));
    }
  };

  /** Asks for the payment that got no answer. */
  const recover = async () => {
    setRecovering(true); setError(null);
    try {
      const result = await recoverEntitySaleOperation(route);
      refreshAfterPayment(qc);
      toast.success(tx('Original collection confirmed'), changeToast(result));
      onPaid?.(result.settlementStatus === 'settled'); onClose();
    } catch (e: any) {
      if (!pendingEntityOperationKey(route)) { own.current = null; setEarlier(null); } // refused for good: the next one can be taken
      setError(paymentErrorMessage(e, tx('Payment failed')));
    } finally { setRecovering(false); }
  };
  const recoverButton = <Button type="button" disabled={recovering} onClick={recover}>{tx('Recover original collection')}</Button>;

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[440px]">
        <DialogHeader>
          <DialogTitle>{tx('Record payment')}</DialogTitle>
          <DialogDescription>
            {tx('{{name}} owes {{amount}} on {{invoiceNumber}}.', { name: target.partnerName, amount: fmtWhole(residual), invoiceNumber: target.invoiceNumber })}
          </DialogDescription>
        </DialogHeader>

        {earlier ? (
          <div className="space-y-4">
            <div className="rounded-md border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900" data-testid="credit-earlier">
              <p>{earlierPaymentWaits()}</p>
              <p className="mt-1 font-semibold">{handedOver(earlier.payload)} · {dateTime(earlier.createdAt)}</p>
            </div>
            {error ? <p className="text-sm font-medium text-rose-600">{error}</p> : null}
            <DialogFooter>
              <Button type="button" variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
              {recoverButton}
            </DialogFooter>
          </div>
        ) : (
        <form onSubmit={submit} className="space-y-4">
          {earlier === null && pendingEntityOperationKey(route) ? recoverButton : null}
          {method !== 'cash' && <label className="block text-sm">{tx('Receiving account')}<select aria-label={tx('Receiving account')} className="mt-1 block w-full rounded border p-2" value={accountId} onChange={(e) => pickAccount(e.target.value)}><option value="">{tx('Choose account')}</option>{offered.map((a) => <option key={a.id} value={a.id}>{a.name} · {a.code}</option>)}</select></label>}
          {method === 'cash' && cashCurrencies.length > 0 ? (
            <CashCurrencyButtons baseCode={baseCode} currencies={cashCurrencies} picked={cashCcy}
              onPick={(code) => { setTyped(null); setError(null); setCashCcy(code); }} />
          ) : null}

          <div className="space-y-2">
            <Label htmlFor="credit-amount">{tx('Amount received')}{ccy ? ` (${ccy.currencyCode})` : ''}</Label>
            <Input
              id="credit-amount"
              type="number"
              step="any"
              value={amount}
              onChange={(e) => { setTyped(e.target.value); setError(null); }}
              onFocus={(e) => e.target.select()}
              className="text-right font-mono text-lg"
              autoFocus
              required
            />
            {ccy ? (
              <div>
                <TenderRateLines currency={ccy} amount={valid ? amt : 0} value={pay.value} baseCode={baseCode}
                  rateOldAfterHours={posSettings?.multiCurrency?.rateOldAfterHours} cash={method === 'cash'} />
              </div>
            ) : null}
            {quick.length > 0 ? (
              <div className="flex flex-wrap gap-1.5" data-testid="credit-quick-cash">
                {quick.map((a, i) => (
                  <button key={a} type="button" onClick={() => { setTyped(String(a)); setError(null); }}
                    className="rounded-md border border-emerald-300 bg-emerald-50 px-2.5 py-1.5 text-xs font-bold text-emerald-800 hover:bg-emerald-100">
                    {i === 0 && quickIsExact ? tx('Exact') + ' ' : ''}{ccyAmount(a, ccy!.currencyCode, ccy!.decimals)}
                  </button>
                ))}
              </div>
            ) : (
              <button
                type="button"
                className="rounded bg-slate-100 px-2 py-0.5 text-xs font-semibold text-slate-700 hover:bg-slate-200"
                onClick={() => { setTyped(null); setError(null); }}
              >
                {tx('Pay full')} {ccy ? ccyAmount(closing, ccy.currencyCode, ccy.decimals) : fmt(closing)}
              </button>
            )}
            {isPartial && pay.left > 0 ? (
              <p className="text-xs font-medium text-amber-600" data-testid="credit-left">
                {tx('{{amount}} will stay outstanding', { amount: fmtWhole(pay.left) })}
              </p>
            ) : null}
            {pay.closes && pay.rounding !== 0 ? (
              <p className="text-xs text-slate-500" data-testid="credit-rounding">
                {tx('Bill {{v1}} (rounding {{v2}})', { v1: fmtWhole(residual), v2: fmtWhole(pay.rounding) })}
              </p>
            ) : null}
            {pay.change > 0 ? (
              <div>
                <div className="flex justify-between text-sm font-bold text-amber-600" data-testid="change-given">
                  <span>{tx('Change')}</span><span className="font-mono">{fmt(change.given)}</span>
                </div>
                {change.rounding !== 0 ? (
                  <div className="text-end text-[11px] text-slate-500" data-testid="change-rounding">
                    {tx('Due {{v1}} (rounding {{v2}})', { v1: fmtWhole(pay.change), v2: fmtWhole(change.rounding) })}
                  </div>
                ) : null}
                <ChangeOptions choice={change} />
              </div>
            ) : null}
          </div>

          <div className="space-y-2">
            <Label>{tx('Method')}</Label>
            <div className={`grid gap-2 ${['grid-cols-1', 'grid-cols-2', 'grid-cols-3', 'grid-cols-4'][ways.length - 1]}`}>
              {ways.map((m) => (
                <button
                  key={m.value}
                  type="button"
                  onClick={() => pickMethod(m.value)}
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

          {shiftMissing ? (
            <p className="text-xs text-amber-600">{tx('Select an open register before recording payment.')}</p>
          ) : null}

          {error ? <p className="text-sm font-medium text-rose-600">{error}</p> : null}

          <DialogFooter>
            <Button type="button" variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={receivePayment.isPending || recovering || earlier === undefined || !!change.error} className="bg-emerald-600 hover:bg-emerald-700">
              {receivePayment.isPending ? tx('Saving…') : tx('Receive {{v1}}', { v1: handed })}
            </Button>
          </DialogFooter>
        </form>
        )}
      </DialogContent>
    </Dialog>
  );
}
