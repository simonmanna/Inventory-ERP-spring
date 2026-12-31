import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { useDecideRate, usePendingRates } from '@/features/accounting/api';
import { pendingEntries } from '@/features/accounting/pending-rates';
import { perBaseUnit, quotedRate, rateChangePct, rateChangeText, rateText, shownRate } from '@/features/pos/till-currency';
import { useAuthStore } from '@/stores/auth.store';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

/** From this change on the percentage is shown as something to look at twice (the tills' own limit is a setting). */
const NOTABLE_PCT = 10;

/**
 * Rates waiting for a second person: what is entered, what it replaces and by how much, why and by whom. A rate of the
 * tills has one row for both its sides, which are decided together. The person who entered a rate cannot decide on it.
 */
export function PendingRatesCard() {
  const { data } = usePendingRates();
  const decide = useDecideRate();
  const canApprove = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.approve));
  const me = useAuthStore((s) => s.user?.id);
  const entries = pendingEntries(data ?? []);
  if (entries.length === 0) return null;

  return (
    <Card data-testid="pending-rates">
      <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
        <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">
          {tx('Rates waiting for approval')}
        </CardTitle>
      </CardHeader>
      <CardContent className="p-0">
        <ul className="divide-y">
          {entries.map(({ rate, sell }) => {
            const till = rate.rateType === 'till_buy' || rate.rateType === 'till_sell';
            // A till rate is written as on the tills; a rate of the books as it was entered.
            const perBase = till && perBaseUnit(rate.rate);
            const quote = quotedRate(rate.rate, rate.fromCode ?? '', rate.toCode ?? '', perBase);
            const show = (r?: number | string | null) => shownRate(r, perBase);
            const changes = [...new Set([
              rateChangeText(show(rate.previousRate), show(rate.rate)), rateChangeText(show(sell?.previousRate), show(sell?.rate)),
            ])]
              .filter(Boolean).join(' / ');
            const notable = [rateChangePct(rate.previousRate, rate.rate), rateChangePct(sell?.previousRate, sell?.rate)]
              .some((p) => Math.abs(p ?? 0) > NOTABLE_PCT);
            return (
              <li key={rate.id} className="flex flex-wrap items-center justify-between gap-3 px-5 py-3">
                <div className="min-w-0 space-y-0.5">
                  <div className="text-sm">
                    <span className="font-mono font-semibold" dir="ltr">
                      {quote.one ? `1 ${quote.one} = ` : ''}{quote.rate} {quote.other}
                    </span>
                    {sell ? <span className="text-muted-foreground"> · {tx('change at')} <span className="font-mono font-semibold text-foreground" dir="ltr">{rateText(show(sell.rate))}</span></span> : null}
                    <span className="ms-2 rounded-full bg-muted px-2 py-0.5 text-[11px] text-muted-foreground">{till ? tx('Till rate') : tx(rate.rateType ?? '')}</span>
                  </div>
                  {rate.previousRate != null ? (
                    <div className="text-xs text-muted-foreground" dir="ltr">
                      {tx('Before:')} {rateText(show(rate.previousRate))}{sell?.previousRate != null ? ` / ${rateText(show(sell.previousRate))}` : ''}
                      {changes ? <span className={notable ? 'font-semibold text-amber-700' : undefined}> ({changes})</span> : null}
                    </div>
                  ) : null}
                  <div className="text-xs text-muted-foreground">
                    {tx('From')} {dateTime(rate.asOf)}{rate.createdByName ? <> · {tx('Entered by')} {rate.createdByName}</> : null}
                    {rate.reason ? <> · {rate.reason}</> : null}
                  </div>
                </div>
                {!canApprove ? null : me && rate.createdBy === me ? (
                  <p className="text-xs text-amber-700">{tx('You entered this rate. Another person must approve it.')}</p>
                ) : (
                  <div className="flex gap-2">
                    <Button size="sm" variant="outline" disabled={decide.isPending}
                      onClick={() => decide.mutate({ id: rate.id, approve: false })}>{tx('Reject')}</Button>
                    <Button size="sm" disabled={decide.isPending}
                      onClick={() => decide.mutate({ id: rate.id, approve: true })}>{tx('Approve')}</Button>
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      </CardContent>
    </Card>
  );
}
