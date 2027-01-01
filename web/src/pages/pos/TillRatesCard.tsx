/**
 * ADR-S106: the rates the tills use now, for whoever sets them. On the Currency page, where another person approves them:
 * Exchange Rates in the POS has the same windows, but opens only with the right to change every setting, and the rate of the day is a
 * manager's task. Shows nothing in a company whose tills take no other currency.
 */
import { useState } from 'react';
import { AlertTriangle, History, Plus } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { usePosSettings } from '@/features/pos/api';
import { rateIsOld } from '@/features/pos/till-currency';
import { useOfferedTillRates, type TillCurrencySetupRow } from '@/features/pos/till-currency-api';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { NewRateDialog, RateHistoryDialog, RateInForce } from './TillRateDialogs';

export function TillRatesCard() {
  const { setup, offered } = useOfferedTillRates();
  const { data: settings } = usePosSettings();
  const canEnter = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.update));
  const [rateFor, setRateFor] = useState<TillCurrencySetupRow | null>(null);
  const [historyFor, setHistoryFor] = useState<string | null>(null);

  if (!setup || offered.length === 0) return null;
  const base = setup.baseCurrency.currencyCode;
  const limitPct = Number(setup.largeChangePct ?? 10);

  return (
    <Card data-testid="till-rates">
      <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
        <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Till rates')}</CardTitle>
      </CardHeader>
      <CardContent className="p-0">
        <ul className="divide-y">
          {offered.map((c) => {
            const since = c.buy?.inForceSince;
            const old = rateIsOld(since, settings?.multiCurrency?.rateOldAfterHours);
            return (
              <li key={c.currencyCode} className="flex flex-wrap items-center justify-between gap-3 px-5 py-3">
                <div className="min-w-0 space-y-0.5">
                  <RateInForce currency={c} base={base} />
                  {since ? (
                    <p className={`flex items-center gap-1 text-xs ${old ? 'font-semibold text-amber-700' : 'text-muted-foreground'}`}>
                      {old ? <AlertTriangle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> : null}
                      {tx('Rate since {{when}}', { when: dateTime(since) })}
                    </p>
                  ) : null}
                </div>
                <div className="flex flex-wrap gap-2">
                  <Button size="sm" variant="ghost" onClick={() => setHistoryFor(c.currencyCode)}>
                    <History className="me-1 h-3.5 w-3.5" />{tx('Rate history')}
                  </Button>
                  {canEnter ? (
                    <Button size="sm" onClick={() => setRateFor(c)}><Plus className="me-1 h-3.5 w-3.5" />{tx('New rate')}</Button>
                  ) : null}
                </div>
              </li>
            );
          })}
        </ul>
      </CardContent>

      {rateFor ? (
        <NewRateDialog currency={rateFor} base={base} needsApproval={setup.requireRateApproval} limitPct={limitPct} onClose={() => setRateFor(null)} />
      ) : null}
      {historyFor ? <RateHistoryDialog code={historyFor} base={base} limitPct={limitPct} onClose={() => setHistoryFor(null)} /> : null}
    </Card>
  );
}
