import { Link } from 'react-router';
import { Coins } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { tx } from '@/lib/i18n/tx';
import { usePendingRates } from './api';
import { entriesToDecide } from './pending-rates';

/**
 * App-header hint for whoever may approve an exchange rate: how many wait for them, and the way there. Until somebody
 * approves it the tills keep the old rate, and the notice of the server is shown on no page. Hidden while none waits.
 */
export function PendingRatesHeaderButton() {
  const allowed = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.read) && s.hasPermission(PERMISSIONS.currency.approve));
  const me = useAuthStore((s) => s.user?.id);
  const { data } = usePendingRates({ enabled: allowed, refetchInterval: 60_000 });
  const count = allowed ? entriesToDecide(data ?? [], me).length : 0;
  if (count === 0) return null;
  const label = tx('Rates to approve: {{count}}', { count });
  return (
    <Link
      to="/currency"
      data-testid="rates-to-approve"
      aria-label={label}
      title={label}
      className="inline-flex h-9 items-center gap-1.5 rounded-full border border-amber-300 bg-amber-50 px-2.5 text-xs font-semibold text-amber-900 transition-colors hover:bg-amber-100"
    >
      <Coins className="h-4 w-4" aria-hidden="true" />
      <span className="sm:hidden">{count}</span>
      <span className="hidden sm:inline">{label}</span>
    </Link>
  );
}
