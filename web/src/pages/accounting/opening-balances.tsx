import { PERMISSIONS } from '@erp/shared';
import { PageLoading } from '@/components/page-loading';
import { RequirePermission } from '@/components/require-permission';
import { Button } from '@/components/ui/button';
import { useOpeningMigration } from '@/features/opening-balances/api';
import { describeApiError } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { OpeningEntriesPage } from './opening-balance-entries';
import { DirectOpeningBalances } from './opening-balances-direct';

/**
 * Opening Balances. Where the move with a cut-off date is not switched on (ADR-S108) this is the page it always was, for the
 * people who could open it before.
 */
export function OpeningBalancesPage() {
  const { data: migration, isLoading, error, refetch } = useOpeningMigration();
  if (isLoading) return <PageLoading />;
  // Not the older page: with a cut-off date that one takes nothing, and it would look as if nothing had been entered.
  if (error && !migration) {
    return (
      <div role="alert" className="space-y-3 rounded-lg border p-6 text-center text-sm">
        <p>{describeApiError(error, tx('The opening balances could not be read.'))}</p>
        <Button variant="outline" size="sm" onClick={() => void refetch()}>{tx('Try again')}</Button>
      </div>
    );
  }
  // A move that was set up stays readable and can be reversed, even if the feature is switched off again.
  if (migration && (migration.enabled || migration.cutOffDate)) return <OpeningEntriesPage migration={migration} />;
  return (
    <RequirePermission permission={PERMISSIONS.openingBalance.read}>
      <DirectOpeningBalances />
    </RequirePermission>
  );
}
