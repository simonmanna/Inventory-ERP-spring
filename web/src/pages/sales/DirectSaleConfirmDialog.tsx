import { PackageCheck, CalendarClock } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { cn } from '@/lib/utils';
import { money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import type { SalePaymentMode } from '@/features/sales/api';
import { DirectTenderPanel } from './DirectTenderPanel';
import { DeliveryPlanPanel } from './delivery/DeliveryPlanPanel';
import type { DirectOutcome, DraftTender, TenderCheck } from './direct-sale';
import type { HandoverForm } from './handover-draft';

/**
 * Confirm a direct sale (docs/spec/sales-direct.md): what the customer pays and how the goods reach them, in one form.
 * Confirming posts the invoice, records the payments and hands the goods over, or plans their delivery.
 */
export function DirectSaleConfirmDialog({
  open, onOpenChange, customer, total, currency, baseCurrency, calculating, mode, onMode, creditAllowed,
  canTakePayment, modes, tenders, onTenders, check,
  canDeliverLater, deliverLater, onDeliverLater, handover, onHandover, busy, outcome, checking, onConfirm,
}: {
  open: boolean; onOpenChange: (open: boolean) => void;
  customer: string | null; total: number | null; currency?: string; baseCurrency?: string; calculating: boolean;
  mode: 'cash' | 'credit'; /** Absent once the sale is confirmed: cash or credit is then settled. */ onMode?: (m: 'cash' | 'credit') => void;
  /** False for the walk-in customer, who pays cash. */ creditAllowed: boolean;
  canTakePayment: boolean; modes: SalePaymentMode[]; tenders: DraftTender[]; onTenders: (t: DraftTender[]) => void; check: TenderCheck;
  canDeliverLater: boolean; deliverLater: boolean; onDeliverLater: (later: boolean) => void;
  handover: HandoverForm; onHandover: (h: HandoverForm) => void;
  busy: boolean;
  /** What confirming would do now; null while unknown. */ outcome: DirectOutcome | null; checking: boolean;
  onConfirm: () => void;
}) {
  const foreign = !!currency && !!baseCurrency && currency !== baseCurrency;
  const cashBlocked = mode === 'cash' && (foreign || !canTakePayment);
  const needsAddress = deliverLater && (handover.method === 'delivery' || handover.method === 'courier') && !handover.address.trim();
  const problem = total == null ? null
    : mode === 'cash' && foreign ? tx('Payments are taken in {{currency}} only. Sell on credit and record the payment on the invoice.', { currency: baseCurrency })
    : cashBlocked ? tx('A cash sale is paid when it is confirmed, and you may not record payments. Ask a cashier to confirm it.')
    : check.problem ?? (needsAddress ? tx('Enter the delivery address') : null);
  const waits = outcome?.outcome === 'approval' || outcome?.outcome === 'credit_approval';
  const refused = outcome?.outcome === 'refused';
  const choice = (on: boolean) => cn('flex flex-1 items-start gap-3 rounded-lg border p-3 text-left transition-colors', on ? 'border-primary ring-2 ring-primary/30' : 'hover:bg-muted/40');
  const card = (later: boolean, Icon: typeof PackageCheck, title: string, hint: string) => (
    <button type="button" role="radio" aria-checked={deliverLater === later} disabled={busy} onClick={() => onDeliverLater(later)} className={choice(deliverLater === later)}>
      <Icon className={cn('mt-0.5 h-5 w-5 shrink-0', deliverLater === later ? 'text-primary' : 'text-muted-foreground')} aria-hidden />
      <span><span className="block text-sm font-semibold">{title}</span><span className="block text-xs text-muted-foreground">{hint}</span></span>
    </button>
  );
  return (
    <Dialog open={open} onOpenChange={(v) => !busy && onOpenChange(v)}>
      <DialogContent className="flex max-h-[92vh] max-w-3xl flex-col gap-0 p-0" data-testid="direct-sale-confirm">
        <DialogHeader className="border-b px-6 py-4">
          <DialogTitle>{tx('Confirm sale')}</DialogTitle>
          <DialogDescription>{customer ?? tx('Customer')}</DialogDescription>
        </DialogHeader>

        <div className="flex-1 space-y-6 overflow-y-auto px-6 py-5">
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg bg-muted/50 px-4 py-3">
            <div>
              <p className="text-xs text-muted-foreground">{tx('Total to pay')}</p>
              <p className="text-2xl font-bold tabular-nums">{total == null ? (calculating ? tx('calculating…') : '—') : money(total, currency)}</p>
            </div>
            {onMode ? (
              <div className="inline-flex rounded-md border bg-background p-0.5" role="radiogroup" aria-label={tx('Payment')}>
                {(['cash', 'credit'] as const).map((m) => (
                  <button key={m} type="button" role="radio" aria-checked={mode === m} disabled={busy || (m === 'credit' && !creditAllowed)}
                    title={m === 'credit' && !creditAllowed ? tx('The walk-in customer pays cash; select a named customer to sell on credit.') : undefined}
                    onClick={() => onMode(m)}
                    className={cn('rounded px-3 py-1.5 text-sm font-medium disabled:opacity-50', mode === m ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:text-foreground')}>
                    {m === 'cash' ? tx('Paid now') : tx('On credit')}
                  </button>
                ))}
              </div>
            ) : <span className="text-sm font-medium">{mode === 'cash' ? tx('Paid now') : tx('On credit')}</span>}
          </div>

          {(waits || refused) && (
            <div role="status" data-testid="direct-sale-outcome" className={cn('rounded-lg border p-3 text-sm dark:bg-transparent', refused ? 'border-rose-200 bg-rose-50 text-rose-900 dark:text-rose-300' : 'border-amber-200 bg-amber-50 text-amber-900 dark:text-amber-300')}>
              <p className="font-semibold">{refused ? tx('This sale cannot be confirmed') : outcome?.outcome === 'approval' ? tx('This sale needs approval first') : tx('This sale needs a credit approval first')}</p>
              <ul className="ml-4 list-disc">{outcome?.reasons.map((r) => <li key={r}>{r}</li>)}</ul>
              {waits && <p className="mt-1 text-xs">{mode === 'cash'
                ? tx('Keep the goods until it is approved. The payment below is kept with the sale; confirm the sale again after the approval to record it.')
                : check.paid > 0
                  ? tx('Keep the goods until it is approved. The payment below is kept with the sale and recorded when it is approved.')
                  : tx('Keep the goods until it is approved. The sale then completes by itself.')}</p>}
            </div>
          )}

          {canTakePayment && !foreign && (
            <DirectTenderPanel mode={mode} total={total} currency={currency} modes={modes} tenders={tenders} onChange={onTenders} check={check} disabled={busy} />
          )}

          <div className="space-y-3">
            <h2 className="font-semibold">{tx('Delivery')}</h2>
            {canDeliverLater && (
              <div className="flex flex-col gap-3 sm:flex-row" role="radiogroup" aria-label={tx('Delivery')}>
                {card(false, PackageCheck, tx('Customer takes the goods now'), tx('The goods leave stock when you confirm.'))}
                {card(true, CalendarClock, tx('Deliver later'), tx('Invoiced and paid now; the goods leave through a delivery later.'))}
              </div>
            )}
            {deliverLater ? (
              <div className="space-y-4 rounded-lg border p-4">
                <DeliveryPlanPanel value={handover} locked={busy} onChange={onHandover} />
                <label className="block space-y-1 text-sm">
                  <span className="text-muted-foreground">{tx('Delivery notes / instructions')}</span>
                  <Textarea rows={2} maxLength={500} disabled={busy} value={handover.notes} onChange={(e) => onHandover({ ...handover, notes: e.target.value })} />
                </label>
              </div>
            ) : (
              <div className="grid gap-3 sm:grid-cols-2">
                <label className="block space-y-1 text-sm">
                  <span className="text-muted-foreground">{tx('Received by')}</span>
                  <Input disabled={busy} value={handover.receivedBy} placeholder={customer ?? ''} onChange={(e) => onHandover({ ...handover, receivedBy: e.target.value })} />
                </label>
                <label className="block space-y-1 text-sm">
                  <span className="text-muted-foreground">{tx('Notes')}</span>
                  <Input maxLength={500} disabled={busy} value={handover.notes} onChange={(e) => onHandover({ ...handover, notes: e.target.value })} />
                </label>
              </div>
            )}
          </div>
        </div>

        <DialogFooter className="items-center gap-2 border-t px-6 py-4">
          {problem && problem !== check.problem && <p className="mr-auto text-xs text-rose-700" role="alert">{problem}</p>}
          <Button variant="outline" disabled={busy} onClick={() => onOpenChange(false)}>{tx('Back')}</Button>
          <Button disabled={busy || total == null || !!problem || checking || refused} onClick={onConfirm}>{busy ? tx('Working…') : waits ? tx('Send for approval') : tx('Confirm sale')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
