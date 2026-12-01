import { Card, CardContent } from '@/components/ui/card';
import { tx } from '@/lib/i18n/tx';
import { useLpCompliance, useLpCorrelationComparison } from '@/features/loss-prevention/api';
import { percent } from './risk';

/**
 * AI-4 (ADR-S102): POS-to-Service compliance, always with its observation coverage; below the minimum coverage the
 * figure is withheld. Shadow mode: the comparison with the engine's findings is shown for review, nothing acts on it.
 */
export function ComplianceCard() {
  const kpi = useLpCompliance({});
  const cmp = useLpCorrelationComparison({});
  const k = kpi.data;
  return (
    <Card>
      <CardContent className="space-y-2 p-4 text-sm">
        <div className="flex flex-wrap items-baseline justify-between gap-2">
          <h3 className="font-semibold">{tx('POS-to-Service compliance')}</h3>
          <span className="text-xs text-muted-foreground">{tx('Last 30 days · shadow mode')}</span>
        </div>
        {kpi.isLoading && <p className="text-muted-foreground">{tx('Loading…')}</p>}
        {k && (
          <>
            <p className="text-2xl font-semibold tabular-nums">
              {k.status === 'ok' ? percent(k.compliance) : tx('Insufficient coverage')}
            </p>
            <p className="text-xs text-muted-foreground">
              {tx('Observation coverage')} {percent(k.coverage)} ({tx('minimum')} {percent(k.minCoverage)}) ·{' '}
              {k.matched} {tx('matched')} · {k.unmatched} {tx('unmatched')} · {k.eligible} {tx('services seen')}
            </p>
          </>
        )}
        {cmp.data && (
          <p className="text-xs text-muted-foreground">
            {tx('Against the camera rules')}: {cmp.data.agree} {tx('agree')} · {cmp.data.onlyCorrelation.length}{' '}
            {tx('only in correlation')} · {cmp.data.onlyEngine.length} {tx('only in findings')}
          </p>
        )}
      </CardContent>
    </Card>
  );
}
