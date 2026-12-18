import { Link } from 'react-router';
import { AlertTriangle, Landmark } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { useSettlementSources } from '@/features/money/api';
import { unsettledSummary } from '@/features/money/unsettled';
import { money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

export const SETTLEMENTS_PATH = '/accounts/cash-accounts/settlements';

/**
 * POS readiness W2b: card and mobile-money takings that are not in the bank yet, with the way to settle them, and a
 * warning for a card or wallet method that posts straight to a bank account. Shown at day end; nothing is rendered
 * for a user who may not settle (the sources route needs `cash_session:reconcile`) or when there is nothing to say.
 */
export function UnsettledTenderNotice() {
  const allowed = useAuthStore((s) => s.hasPermission)(PERMISSIONS.cashSession.reconcile);
  const { data } = useSettlementSources(allowed);
  if (!allowed || !data) return null;
  const summary = unsettledSummary(data.sources);
  if (summary.accounts === 0 && summary.directToBank.length === 0) return null;
  const currency = data.currencyCode ?? undefined;
  return (
    <div className="space-y-2" data-testid="unsettled-tender-notice">
      {summary.accounts > 0 ? (
        <div className="flex flex-wrap items-center gap-2 rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-sm text-amber-900">
          <Landmark className="h-4 w-4 shrink-0" aria-hidden />
          <span>
            {tx('Card and mobile money not yet in the bank: {{amount}} on {{n}} account(s).', {
              amount: money(summary.total, currency, 0), n: summary.accounts,
            })}
          </span>
          <Link to={SETTLEMENTS_PATH} className="ml-auto font-semibold underline">{tx('Settle to bank')}</Link>
        </div>
      ) : null}
      {summary.directToBank.length > 0 ? (
        <div className="flex flex-wrap items-center gap-2 rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-sm text-rose-900">
          <AlertTriangle className="h-4 w-4 shrink-0" aria-hidden />
          <span>
            {tx('These card or mobile-money methods post straight to a bank account: {{names}}. The bank pays in net of fees and later, so the bank statement will not match. Point them at a clearing account.', {
              names: summary.directToBank.join(', '),
            })}
          </span>
          <Link to="/settings/payment-methods" className="ml-auto font-semibold underline">{tx('Payment methods')}</Link>
        </div>
      ) : null}
    </div>
  );
}
