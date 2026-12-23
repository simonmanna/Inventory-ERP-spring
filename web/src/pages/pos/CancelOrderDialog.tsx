import React, { useState } from 'react';
import { toast } from 'sonner';
import { Ban, Lock } from 'lucide-react';
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  DialogFooter,
} from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { usePosSettings, useVoidSale } from '@/features/pos/api';
import { OverrideDialog } from './OverrideDialog';
import { tx } from '@/lib/i18n/tx';
import { money, useOrgCurrency } from '@/lib/format';
import { notifyRefundTips } from '@/features/pos/refund-tip-toasts';
import { keptOnDevice, stillRunning } from '@/features/pos/refusal';
import { ccyAmount } from '@/features/pos/till-currency';
import { useTillCurrencies, type RefundPolicy } from '@/features/pos/till-currency-api';

/** ADR-S106: the cashier's words for the three ways a refund of a sale paid in another currency is paid out. */
const policyLabel = (p: RefundPolicy, base: string): string =>
  p === 'base_original' ? tx('In {{ccy}}', { ccy: base })
    : p === 'tender_original' ? tx('In the currency paid, at the rate of the sale')
      : tx('In the currency paid, at today\'s rate');

interface Props {
  open: boolean;
  invoiceId: string | null;
  invoiceNumber: string | null;
  onClose: () => void;
  onDone: () => void;
  /** The sale has a customer, so it can be refunded to store credit (R-series, `retail.refundToStoreCredit`). */
  hasCustomer?: boolean;
}

export const CancelOrderDialog: React.FC<Props> = ({
  open, invoiceId, invoiceNumber, onClose, onDone, hasCustomer = false,
}) => {
  const { data: posSettings } = usePosSettings();
  const storeCreditOffered = posSettings?.retail?.refundToStoreCredit === true && hasCustomer;
  const [refundTo, setRefundTo] = useState<'original' | 'store_credit'>('original');
  // ADR-S106: offered only when the tills take another currency and the company allows more than one way. It applies
  // to cash that came in another currency; a sale paid in the company's currency is refunded as before.
  const { data: till } = useTillCurrencies(undefined, undefined, open);
  const multi = ((posSettings as any)?.multiCurrency ?? {}) as { refundPolicies?: RefundPolicy[]; defaultRefundPolicy?: RefundPolicy };
  const policies = multi.refundPolicies ?? [];
  const policyOffered = !!till?.enabled && till.currencies.length > 0 && policies.length > 1;
  const [refundPolicy, setRefundPolicy] = useState<RefundPolicy | ''>('');
  const chosenPolicy = (refundPolicy || multi.defaultRefundPolicy || policies[0] || 'base_original') as RefundPolicy;
  const [reason, setReason] = useState('');
  const [stockDisposition, setStockDisposition] = useState<'restock' | 'waste' | 'no_return'>('no_return');
  const voidSale = useVoidSale();
  const currency = useOrgCurrency();
  const [showOverride, setShowOverride] = useState(false);
  const overrideKind: 'discount' | 'void' | 'manual_refund' = 'void';
  // D6: one Idempotency-Key per submit attempt (stable across double-clicks, so
  // a rapid second click replays instead of double-voiding). Regenerated when
  // the body changes — i.e. when we retry with a manager override attached.
  const idemKeyRef = React.useRef<string>(crypto.randomUUID());

  React.useEffect(() => {
    if (!open) { setReason(''); setShowOverride(false); setRefundTo('original'); setRefundPolicy(''); }
    else { idemKeyRef.current = crypto.randomUUID(); }
  }, [open]);

  const doCancel = async (overrideById: string, overridePin?: string) => {
    if (!invoiceId || !reason.trim() || voidSale.isPending) return;
    // Override retry carries a different body → needs its own key.
    try {
      const res = await voidSale.mutateAsync({
        invoiceId,
        reason: reason.trim(),
        overrideById, overridePin, stockDisposition,
        ...(storeCreditOffered ? { refundTo } : {}),
        ...(policyOffered && refundTo !== 'store_credit' ? { refundPolicy: chosenPolicy } : {}),
        _idemKey: idemKeyRef.current,
      });
      toast.success(tx('Refund recorded for {{invoiceNumber}}', { invoiceNumber }));
      // ADR-S106: what to hand back, per currency, when any of it is not the company's currency.
      const payout = ((res as any)?.payoutLines ?? []) as Array<{ currency: string; amount: number | string }>;
      if (payout.length > 0) {
        toast.info(tx('Hand back {{amounts}}', { amounts: payout.map((l) => ccyAmount(l.amount, l.currency, 6)).join(' + ') }), { duration: 15000 });
      }
      notifyRefundTips(res?.tips, (v) => money(v, currency));
      onDone();
      onClose();
    } catch (e: any) {
      // The identical void is already in flight (server-side idempotency
      // lock). Not an error — the first request will complete.
      if (stillRunning(e)) {
        toast.info(tx('This cancellation is already being processed.'));
        return;
      }
      if (keptOnDevice(e)) {
        toast.warning(tx('The server has not answered. The refund is kept on this device and sent again by itself: do not enter it a second time.'), { duration: 15000 });
        onClose();
        return;
      }
      if (e?.response?.data?.safeToRetry) idemKeyRef.current = crypto.randomUUID();
      const msg = e?.response?.data?.message || tx('Failed to cancel order');
      if (/manager override/i.test(msg)) {
        setTimeout(() => setShowOverride(true), 100);
        return;
      }
      toast.error(msg);
    }
  };

  return (
    <>
      <Dialog open={open && !showOverride} onOpenChange={(o) => !o && onClose()}>
        <DialogContent className="sm:max-w-[420px]">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2 text-rose-600">
              <Ban className="w-4 h-4" /> {tx('Refund sale')}
            </DialogTitle>
            <DialogDescription>
              {tx('Refund')} <strong>{invoiceNumber}</strong>{tx('. This requires a manager override.')}
            </DialogDescription>
          </DialogHeader>

          <div className="space-y-3">
            <div className="text-xs text-slate-500">
              {tx('A reason is required. This action is logged for audit.')}
            </div>
            <label className="block text-sm">{tx('Returned goods')}
              <select className="w-full border rounded p-2" value={stockDisposition} onChange={(e) => setStockDisposition(e.target.value as typeof stockDisposition)}>
                <option value="no_return">{tx('No stock returned / record separately')}</option>
                <option value="waste">{tx('Prepared, consumed or wasted')}</option>
                <option value="restock">{tx('Restock saleable retail goods')}</option>
              </select>
            </label>
            {storeCreditOffered ? (
              <label className="block text-sm">{tx('Refund to')}
                <select className="w-full border rounded p-2" value={refundTo} onChange={(e) => setRefundTo(e.target.value as typeof refundTo)}>
                  <option value="original">{tx('Original payment')}</option>
                  <option value="store_credit">{tx('Store credit')}</option>
                </select>
              </label>
            ) : null}
            {policyOffered && refundTo !== 'store_credit' ? (
              <label className="block text-sm" data-testid="refund-policy">{tx('Cash paid in another currency goes back')}
                <select className="w-full border rounded p-2" value={chosenPolicy} onChange={(e) => setRefundPolicy(e.target.value as RefundPolicy)}>
                  {policies.map((p) => <option key={p} value={p}>{policyLabel(p, till?.baseCurrency.currencyCode ?? currency)}</option>)}
                </select>
              </label>
            ) : null}
            <textarea
              autoFocus
              value={reason}
              onChange={(e) => setReason(e.target.value)}
              placeholder={tx('e.g. Customer request, duplicate order…')}
              className="w-full px-3 py-2 border border-slate-200 rounded-md text-sm resize-none h-20"
            />
          </div>

          <DialogFooter>
            <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
            <Button
              variant="destructive"
              disabled={!reason.trim() || voidSale.isPending}
              onClick={() => setShowOverride(true)}
            >
              <Lock className="w-4 h-4 mr-1" /> {tx('Refund sale')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <OverrideDialog
        open={showOverride}
        kind={overrideKind}
        onClose={() => setShowOverride(false)}
        onVerified={(result) => {
          setShowOverride(false);
          if (result) doCancel(result.managerId, result.pin);
        }}
      />
    </>
  );
};

export default CancelOrderDialog;
