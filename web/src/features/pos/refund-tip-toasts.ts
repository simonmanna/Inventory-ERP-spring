import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import { refundTipSummary, type RefundTips } from './refund-tips';

/** Tells the cashier what a full refund did with the bill's tip (accounting Wave D, D5). */
export function notifyRefundTips(tips: RefundTips | null | undefined, format: (value: number) => string): void {
  const s = refundTipSummary(tips);
  if (!s) return;
  if (s.cash > 0) {
    toast.info(tx('Tip given back in cash: {{amount}}. Hand it back from the drawer.', { amount: format(s.cash) }));
  }
  if (s.other > 0) {
    toast.info(tx('Tip reversed: {{amount}}. Return it by the payment method it was given with.', { amount: format(s.other) }));
  }
  if (s.kept > 0) {
    toast.warning(tx('A tip of {{amount}} was not reversed: {{reason}}', { amount: format(s.kept), reason: s.keptReason ?? '' }));
  }
}
