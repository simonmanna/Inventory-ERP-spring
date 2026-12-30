// Giving up a sale the server refused: the reason first, then a manager. The server records both before the till deletes it.
import React, { useEffect, useState } from 'react';
import { Trash2 } from 'lucide-react';
import { toast } from 'sonner';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { orgCur } from '@/features/pos/currency';
import type { FailedSale } from '@/features/pos/offline-queue';
import { waitingAmount, waitingLabel } from '@/features/pos/waiting-sale';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { OverrideDialog, type OverrideResult } from './OverrideDialog';

const reasons = () => [tx('Rung up again'), tx('No money was taken'), tx('Money given back'), tx('Test')];

export const GiveUpSaleDialog: React.FC<{
  sale: FailedSale | null;
  onClose: () => void;
  /** Records it and deletes the device's copy. */
  onGiveUp: (sale: FailedSale, by: OverrideResult, reason: string) => Promise<void>;
}> = ({ sale, onClose, onGiveUp }) => {
  const [reason, setReason] = useState('');
  const [asking, setAsking] = useState(false);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  useEffect(() => { setReason(''); setAsking(false); setErr(null); }, [sale]);

  const amount = sale ? waitingAmount(sale) : null;
  const what = sale ? `${waitingLabel(sale)}${amount != null ? ` · ${orgCur()} ${amount.toLocaleString()}` : ''}` : '';
  const giveUp = async (by: OverrideResult) => {
    if (!sale) return;
    setBusy(true);
    setErr(null);
    try {
      await onGiveUp(sale, by, reason.trim());
      toast.warning(tx('Sale given up. The record says who approved it.'));
      onClose();
    } catch (e: any) {
      setErr(e?.response ? apiErrorMessage(e, tx('Failed')) : tx('This needs a connection: the sale stays until giving it up is on record.'));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Dialog open={!!sale} onOpenChange={(o) => { if (!o && !busy) onClose(); }}>
      <DialogContent className="sm:max-w-[440px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2 text-rose-600"><Trash2 className="h-4 w-4" /> {tx('Give up this sale?')}</DialogTitle>
          <DialogDescription>{what}</DialogDescription>
        </DialogHeader>
        <div className="space-y-2">
          <p className="text-sm">{tx('It is not in the books and will not be. If its money is in the drawer, keep the sale and retry it instead.')}</p>
          <p className="text-sm font-medium">{tx('Why is it given up?')}</p>
          <div className="flex flex-wrap gap-1.5">
            {reasons().map((r) => (
              <button key={r} type="button" aria-pressed={reason === r} onClick={() => setReason(r)}
                className={'min-h-[40px] rounded-lg border-2 px-3 text-sm font-semibold ' + (reason === r ? 'border-rose-500 bg-rose-50 text-rose-700' : 'border-slate-200 text-slate-600 hover:border-slate-300')}>
                {r}
              </button>
            ))}
          </div>
          <Input value={reason} maxLength={200} placeholder={tx('Or say it in your own words')} onChange={(e) => setReason(e.target.value)} />
          {err ? <p className="text-sm text-rose-600">{err}</p> : null}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={busy}>{tx('Keep it')}</Button>
          <Button variant="destructive" onClick={() => setAsking(true)} disabled={busy || !reason.trim()}>{tx('Ask a manager')}</Button>
        </DialogFooter>
      </DialogContent>
      <OverrideDialog open={asking} kind="discard_sale" details={[what]} onClose={() => setAsking(false)}
        onVerified={(by) => { setAsking(false); if (by) void giveUp(by); }} />
    </Dialog>
  );
};
