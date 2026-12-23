import { useState } from 'react';
import { Link } from 'react-router';
import { ArrowLeft, Banknote, Building2, Gauge, Loader2 } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { Button } from '@/components/ui/button';
import { KpiCard } from '@/components/ops-dashboard/kit';
import { apiMessage, notify } from '@/lib/notify';
import { Panel } from '@/pages/sales/dashboard/widgets';
import {
  useBaselines, useCreateBaseline, usePosition, useScenarios, type Aging, type ScenarioKind,
} from '@/features/decision/api';
import { NativeSelect, Pill, amount, kindLabel, statusLabel, statusTone, useDecisionRights, baselineNote } from './shared';
import { NewScenarioDialog } from './ScenariosPage';

function agingLine(a: Aging, currency: string | null) {
  const overdue = Number(a.days1to30) + Number(a.days31to60) + Number(a.days61to90) + Number(a.over90);
  return `${tx('Overdue')} ${amount(overdue, currency)} · ${tx('over 90 days')} ${amount(a.over90, currency)}`;
}

/** Financial planning (ADR-S107 DC-2): today's position, then cash flow, working capital and expansion scenarios. */
export function PlanningPage() {
  const rights = useDecisionRights();
  const baselines = useBaselines();
  const freeze = useCreateBaseline();
  const [picked, setPicked] = useState('');
  const baselineId = picked || baselines.data?.[0]?.id || '';
  const position = usePosition(baselineId || undefined);
  const scenarios = useScenarios({});
  const [start, setStart] = useState<ScenarioKind | null>(null);
  const p = position.data;
  const cur = p?.currency ?? null;
  const planning = (scenarios.data ?? []).filter((s) => s.kind === 'cashflow' || s.kind === 'working_capital' || s.kind === 'expansion');
  const days = (v: string | null | undefined) => (v == null ? '—' : `${Number(v).toFixed(1)} ${tx('days')}`);

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Financial planning')}</h1>
            <p className="text-sm text-muted-foreground">{tx('Will the cash last, how much is tied up, and does an investment pay? Nothing here changes the books.')}</p>
          </div>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <NativeSelect label={tx('Baseline')} value={baselineId} onChange={setPicked}>
            {(baselines.data ?? []).map((b) => <option key={b.id} value={b.id}>{`${b.asOf} · ${tx('Grade')} ${b.qualityGrade}${b.note ? ` · ${baselineNote(b.note)}` : ''}`}</option>)}
          </NativeSelect>
          {rights.simulate && (
            <Button variant="outline" disabled={freeze.isPending} onClick={() => freeze.mutateAsync({ note: tx('For planning') })
              .then((b) => setPicked(b.id), (err) => notify.error(apiMessage(err, tx('Could not freeze the baseline'))))}>
              {freeze.isPending && <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" />}{tx('Freeze the books now')}
            </Button>
          )}
        </div>
      </header>

      {!baselineId && !baselines.isLoading && <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">{tx('Freeze the books first: planning starts from a baseline.')}</p>}
      {position.isError && <p className="text-sm text-destructive">{apiMessage(position.error, tx('The position could not be loaded.'))}</p>}
      {p && (
        <>
          <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
            <Pill tone="info">{tx('Actual')}</Pill>
            <span>{`${tx('Books to')} ${p.asOf} · ${tx('ratios measured')} ${p.ratios.from} – ${p.ratios.to}`}</span>
          </div>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <KpiCard label={tx('Cash and bank')} value={amount(p.cash, cur)} sub={`${tx('Minimum')} ${amount(p.minimumCash, cur)}`} />
            <KpiCard label={tx('Receivable days (DSO)')} value={days(p.ratios.dso)} sub={amount(p.ratios.receivable, cur)} />
            <KpiCard label={tx('Inventory days (DIO)')} value={days(p.ratios.dio)} sub={amount(p.ratios.inventory, cur)} />
            <KpiCard label={tx('Payable days (DPO)')} value={days(p.ratios.dpo)} sub={amount(p.ratios.payable, cur)} />
          </div>
          <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
            <Panel title={tx('Money tied up in trading')} hint={tx('Receivables + inventory − payables, from the ledger.')}>
              <p className="text-2xl font-semibold tabular-nums">{amount(p.ratios.tiedUp, cur)}</p>
              <p className="text-sm text-muted-foreground">{`${tx('Cash conversion cycle')}: ${days(p.ratios.ccc)}`}</p>
            </Panel>
            <Panel title={tx('Open documents')}>
              <p className="text-sm">{`${tx('Customers owe')} ${amount(p.receivablesOpen, cur)}`}</p>
              <p className="text-xs text-muted-foreground">{agingLine(p.receivablesAging, cur)}</p>
              <p className="mt-2 text-sm">{`${tx('We owe suppliers')} ${amount(p.payablesOpen, cur)}`}</p>
              <p className="text-xs text-muted-foreground">{agingLine(p.payablesAging, cur)}</p>
            </Panel>
          </div>
        </>
      )}

      {rights.simulate && baselineId && (
        <div className="grid grid-cols-1 gap-3 md:grid-cols-3">
          {([
            ['cashflow', Banknote, tx('Will the cash last?'), tx('Month-by-month bank balance from open invoices, sales, costs, loans and investments; late payers as a shock.')],
            ['working_capital', Gauge, tx('Free up cash'), tx('What collecting faster, holding less stock or paying later releases, month by month.')],
            ['expansion', Building2, tx('Does an investment pay?'), tx('A branch, staff, equipment or product line: payback, break-even, NPV and the cash it needs.')],
          ] as const).map(([kind, Icon, title, text]) => (
            <button key={kind} type="button" onClick={() => setStart(kind)}
              className="rounded-xl border p-4 text-start transition-colors hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
              <Icon className="mb-2 h-5 w-5 text-primary" aria-hidden />
              <p className="font-medium">{title}</p>
              <p className="mt-1 text-xs text-muted-foreground">{text}</p>
            </button>
          ))}
        </div>
      )}

      <Panel title={tx('Planning scenarios')}>
        {planning.length === 0 ? <p className="py-4 text-center text-sm text-muted-foreground">{tx('No scenarios yet.')}</p> : (
          <ul className="divide-y text-sm">
            {planning.map((s) => (
              <li key={s.id} className="flex flex-wrap items-center justify-between gap-2 py-2">
                <Link className="font-medium text-primary hover:underline" to={`/decision/scenarios/${s.id}`}>{s.name}</Link>
                <span className={cn('flex items-center gap-2 text-xs text-muted-foreground')}>
                  {kindLabel(s.kind)} <Pill tone={statusTone(s.status)}>{statusLabel(s.status)}</Pill>
                </span>
              </li>
            ))}
          </ul>
        )}
      </Panel>
      {start && <NewScenarioDialog open onClose={() => setStart(null)} initialKind={start} initialBaseline={baselineId} />}
    </div>
  );
}
