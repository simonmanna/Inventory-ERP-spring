/** ADR-S106: the other currencies of the tills with their rates, a page of its own under POS Settings (owner, 2026-12-31). */
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { useTillCurrencySetup } from '@/features/pos/till-currency-api';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { TillCurrenciesCard } from './TillCurrenciesCard';

export function ExchangeRatesPage() {
  const { data, isLoading, error, refetch, isFetching } = useTillCurrencySetup();
  return (
    <div className="space-y-4">
      <div>
        <h1 className="text-2xl font-semibold">{tx('Exchange Rates')}</h1>
        <p className="text-sm text-muted-foreground">{tx('The currencies your tills take besides your own, and what they are worth.')}</p>
      </div>
      {data ? <TillCurrenciesCard /> : isLoading ? <Skeleton className="h-64 w-full" /> : (
        <div className="space-y-2 rounded-md border p-4 text-sm" role="alert">
          <p>{apiErrorMessage(error, tx('Could not load the exchange rates.'))}</p>
          <Button size="sm" variant="outline" disabled={isFetching} onClick={() => void refetch()}>{tx('Try again')}</Button>
        </div>
      )}
    </div>
  );
}
