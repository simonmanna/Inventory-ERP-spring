// ADR-S100: pay the shift's tips out to staff from the drawer (POST /pos/tips/payout,
// cash_session:cash_out). Shown at shift close when the `tips` capability is on and
// the shift has tips outstanding.
import React, { useState } from 'react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { idempotentPost } from '@/lib/idempotent-request';
import { tx } from '@/lib/i18n/tx';
import { tipsOutstanding } from '@/features/pos/tips';

interface Props {
  sessionId: string;
  totals?: { tipsCollected?: string; tipsPaidOut?: string } | null;
  fmt: (n: number | string | undefined) => string;
  onPaid: () => void;
}

export const TipsPayoutPanel: React.FC<Props> = ({ sessionId, totals, fmt, onPaid }) => {
  const outstanding = tipsOutstanding(totals ? { collected: totals.tipsCollected, paidOut: totals.tipsPaidOut } : null);
  const [amount, setAmount] = useState('');
  const [busy, setBusy] = useState(false);
  if (!totals?.tipsCollected) return null;
  const value = amount === '' ? outstanding : Number(amount);
  const valid = Number.isFinite(value) && value > 0 && value <= outstanding + 0.000001;

  const payOut = async () => {
    if (!valid) return;
    setBusy(true);
    try {
      await idempotentPost('/pos/tips/payout', { cashSessionId: sessionId, amount: value, reason: 'Tips paid out' });
      toast.success(tx('Tips paid out — {{v}}', { v: fmt(value) }));
      setAmount('');
      onPaid();
    } catch (e: any) {
      toast.error(e?.response?.data?.message || e?.message || tx('Tip pay-out failed'));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="rounded-lg border border-indigo-200 bg-indigo-50 p-3" data-testid="tips-payout">
      <p className="text-[10px] font-bold uppercase tracking-wide text-indigo-700">{tx('Tips')}</p>
      <div className="mt-1.5 space-y-1 text-sm">
        <div className="flex justify-between"><span>{tx('Tips collected')}</span><span className="font-mono">{fmt(totals.tipsCollected)}</span></div>
        <div className="flex justify-between"><span>{tx('Tips paid out')}</span><span className="font-mono">{fmt(totals.tipsPaidOut ?? '0')}</span></div>
        <div className="flex justify-between font-bold"><span>{tx('To pay out')}</span><span className="font-mono">{fmt(outstanding)}</span></div>
      </div>
      {outstanding > 0 ? (
        <div className="mt-2 flex gap-2">
          <Input
            type="number" min={0} inputMode="decimal" className="h-8 text-sm" placeholder={String(outstanding)}
            value={amount} onChange={(e) => setAmount(e.target.value)} aria-label={tx('Tip pay-out amount')}
          />
          <Button size="sm" onClick={payOut} disabled={busy || !valid}>{tx('Pay out tips')}</Button>
        </div>
      ) : null}
    </div>
  );
};
