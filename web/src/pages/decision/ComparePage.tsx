import { Link, useSearchParams } from 'react-router';
import { ArrowLeft, Loader2 } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { apiMessage } from '@/lib/notify';
import { Panel } from '@/pages/sales/dashboard/widgets';
import { useCompareScenarios, type BusinessResult, type CashFlowResult, type ExpansionResult, type PricingResult } from '@/features/decision/api';
import { amount, changeTone, monthLabel, pct, signed } from './shared';

type BusinessTotals = BusinessResult['totals'];
type PricingTotals = PricingResult['totals'];
type CashTotals = CashFlowResult['summary'];
type ExpansionTotals = ExpansionResult['metrics'];
type WcTotals = { released: string; annualCarryingValue: string; dso: string | null; dio: string | null; dpo: string | null; ccc: string | null };

/** Planning rows: label, kind, value. */
const planningRows: Array<[() => string, string, (t: unknown) => string]> = [
  [() => tx('Cash at the end'), 'cashflow', (t) => amount((t as CashTotals).closingCash)],
  [() => tx('Lowest balance'), 'cashflow', (t) => `${amount((t as CashTotals).minimumBalance)} · ${monthLabel((t as CashTotals).minimumMonth)}`],
  [() => tx('Months below the minimum'), 'cashflow', (t) => String((t as CashTotals).deficitMonths)],
  [() => tx('Cash released'), 'working_capital', (t) => amount((t as WcTotals).released)],
  [() => tx('Cash conversion cycle'), 'working_capital', (t) => ((t as WcTotals).ccc == null ? '—' : `${Number((t as WcTotals).ccc).toFixed(1)} ${tx('days')}`)],
  [() => tx('Net present value'), 'expansion', (t) => amount((t as ExpansionTotals).npv)],
  [() => tx('Payback'), 'expansion', (t) => ((t as ExpansionTotals).paybackMonth == null ? '—' : `${(t as ExpansionTotals).paybackMonth} ${tx('months')}`)],
  [() => tx('Largest cash need'), 'expansion', (t) => amount((t as ExpansionTotals).maxCashNeed)],
];

/** Two to five scenarios side by side (ADR-S107 DC-SCN-13). */
export function ComparePage() {
  const [params] = useSearchParams();
  const ids = (params.get('ids') ?? '').split(',').filter(Boolean).slice(0, 5);
  const { data, isLoading, isError, error } = useCompareScenarios(ids);
  const rows: Array<[string, (t: BusinessTotals) => string | null, (t: BusinessTotals) => string, boolean]> = [
    [tx('Net revenue'), (t) => t.scenario.netRevenue, (t) => t.change.netRevenue, false],
    [tx('Gross profit'), (t) => t.scenario.grossProfit, (t) => t.change.grossProfit, false],
    [tx('Operating expenses'), (t) => t.scenario.operatingExpense, (t) => t.change.operatingExpense, true],
    [tx('Net profit'), (t) => t.scenario.netProfit, (t) => t.change.netProfit, false],
  ];
  const pricingRows: Array<[string, (t: PricingTotals) => string | null, (t: PricingTotals) => string | null]> = [
    [tx('Net sales a month'), (t) => t.scenarioNetSales, (t) => String(Number(t.scenarioNetSales) - Number(t.currentNetSales))],
    [tx('Contribution a month'), (t) => t.scenarioContribution, (t) => t.contributionChange],
  ];
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex items-center gap-3">
        <Link to="/decision/scenarios" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the scenarios')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
        <h1 className="text-xl font-semibold">{tx('Compare scenarios')}</h1>
      </header>
      {ids.length < 2 && <p className="text-sm text-muted-foreground">{tx('Pick two to five scenarios on the list.')}</p>}
      {isLoading && <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" />}
      {isError && <p className="text-sm text-destructive">{apiMessage(error, tx('The comparison could not be loaded.'))}</p>}
      {data && (
        <Panel title={tx('Latest runs')} hint={data.sameBaseline ? tx('All start from the same baseline.') : tx('They start from different baselines: differences also come from the books, not only from the assumptions.')}>
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead><tr className="text-xs text-muted-foreground"><th className="pb-1 text-start font-medium" />
                {data.scenarios.map((s) => <th key={s.scenarioId} className="pb-1 text-end font-medium"><Link className="text-primary hover:underline" to={`/decision/scenarios/${s.scenarioId}`}>{s.name}</Link><div>{`${tx('Version')} ${s.version}`}</div></th>)}
              </tr></thead>
              <tbody>
                {data.scenarios.some((s) => s.kind === 'business') && rows.map(([label, value, delta, lower]) => (
                  <tr key={label} className="border-t border-border/50">
                    <td className="py-1.5">{label}</td>
                    {data.scenarios.map((s) => {
                      if (s.kind !== 'business') return <td key={s.scenarioId} className="py-1.5 text-end text-muted-foreground">—</td>;
                      const t = s.totals as BusinessTotals;
                      return <td key={s.scenarioId} className="py-1.5 text-end tabular-nums">{amount(value(t))}<div className={cn('text-xs', changeTone(delta(t), lower))}>{signed(delta(t))}</div></td>;
                    })}
                  </tr>
                ))}
                {data.scenarios.some((s) => s.kind === 'business') && (
                <tr className="border-t border-border/50">
                  <td className="py-1.5">{tx('Change in net profit')}</td>
                  {data.scenarios.map((s) => <td key={s.scenarioId} className="py-1.5 text-end tabular-nums">{s.kind === 'business' ? pct((s.totals as BusinessTotals).netProfitChangePct) : '—'}</td>)}
                </tr>
                )}
                {data.scenarios.some((s) => s.kind === 'pricing') && pricingRows.map(([label, value, delta]) => (
                  <tr key={label} className="border-t border-border/50">
                    <td className="py-1.5">{label}</td>
                    {data.scenarios.map((s) => {
                      if (s.kind !== 'pricing') return <td key={s.scenarioId} className="py-1.5 text-end text-muted-foreground">—</td>;
                      const t = s.totals as PricingTotals;
                      return <td key={s.scenarioId} className="py-1.5 text-end tabular-nums">{amount(value(t))}<div className={cn('text-xs', changeTone(delta(t)))}>{signed(delta(t))}</div></td>;
                    })}
                  </tr>
                ))}
                {planningRows.filter(([, kind]) => data.scenarios.some((s) => s.kind === kind)).map(([label, kind, value]) => (
                  <tr key={label()} className="border-t border-border/50">
                    <td className="py-1.5">{label()}</td>
                    {data.scenarios.map((s) => <td key={s.scenarioId} className="py-1.5 text-end tabular-nums">{s.kind === kind ? value(s.totals) : <span className="text-muted-foreground">—</span>}</td>)}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="mt-3 text-xs text-muted-foreground">{tx('Business scenarios: totals over each scenario\'s months. Pricing scenarios: an average month.')} {tx('Cash flow, working capital and expansion: as each was run.')}</p>
        </Panel>
      )}
    </div>
  );
}
