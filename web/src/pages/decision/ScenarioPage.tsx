import { useEffect, useMemo, useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { ArrowLeft, Archive, CheckCircle2, Copy, Landmark, Loader2, Play, Plus, Save, ShieldCheck, Trash2, XCircle } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';
import { cn } from '@/lib/utils';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { apiMessage, notify } from '@/lib/notify';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { KpiCard } from '@/components/ops-dashboard/kit';
import { TrendChart } from '@/components/ops-dashboard/charts';
import { Panel } from '@/pages/sales/dashboard/widgets';
import { compactMoney } from '@/pages/sales/dashboard/utils';
import {
  fetchElasticity, useBaselineAccounts, useCopyScenario, usePreviewScenario, usePricingProducts, useScenario,
  useAdoptBudget, useScenarioAction, useUpdateScenario, useVerifyRun,
  type AnyResult, type BudgetAdoption, type BusinessAssumptions, type BusinessResult, type CashFlowAssumptions,
  type Driver, type DriverType, type ExpansionAssumptions, type PricingAssumptions, type PricingItem,
  type PricingResult, type RunVerification, type WorkingCapitalAssumptions,
} from '@/features/decision/api';
import {
  CashFlowEditor, CashFlowResultView, ExpansionEditor, ExpansionResultView, WorkingCapitalEditor,
  WorkingCapitalResultView,
} from './PlanningViews';
import {
  DRIVER_TYPES, NativeSelect, Pill, amount, changeTone, driverLabel, elasticityReason, flagText, kindLabel, monthLabel,
  num, pct, signed, statusLabel, statusTone, useDecisionRights, warningText,
} from './shared';

const HORIZONS = [3, 6, 12, 24, 36, 60];

/** Drops empty optional fields so the server sees only what the user set. */
function clean<T extends object>(o: T): T {
  return Object.fromEntries(Object.entries(o).filter(([, v]) => v !== '' && v != null)) as T;
}

function DriverRow({ d, horizon, accounts, disabled, onChange, onRemove }: {
  d: Driver; horizon: number; accounts: Array<{ id: string; code: string; name: string }>; disabled: boolean;
  onChange: (d: Driver) => void; onRemove: () => void;
}) {
  const accountType = d.type === 'account_pct' || d.type === 'account_amount';
  const labelled = d.type === 'new_fixed_cost' || d.type === 'new_income';
  return (
    <div className="grid grid-cols-2 gap-2 rounded-lg border p-2 sm:grid-cols-6">
      <NativeSelect className="col-span-2" label={tx('Driver')} value={d.type} disabled={disabled}
        onChange={(v) => onChange({ type: v as DriverType, value: d.value, startMonth: d.startMonth, rampMonths: d.rampMonths })}>
        {DRIVER_TYPES.map((t) => <option key={t} value={t}>{driverLabel(t)}</option>)}
      </NativeSelect>
      <label className="text-xs"><span className="text-muted-foreground">{tx('Value')}</span>
        <Input className="h-9" inputMode="decimal" value={String(d.value ?? '')} disabled={disabled} onChange={(e) => onChange({ ...d, value: e.target.value })} /></label>
      <label className="text-xs"><span className="text-muted-foreground">{tx('From month')}</span>
        <Input className="h-9" type="number" min={1} max={horizon} value={d.startMonth ?? 1} disabled={disabled} onChange={(e) => onChange({ ...d, startMonth: Number(e.target.value) || 1 })} /></label>
      <label className="text-xs"><span className="text-muted-foreground">{tx('Months to reach it')}</span>
        <Input className="h-9" type="number" min={0} max={horizon} value={d.rampMonths ?? 0} disabled={disabled} onChange={(e) => onChange({ ...d, rampMonths: Number(e.target.value) || 0 })} /></label>
      <div className="flex items-end justify-end">
        {!disabled && <Button size="sm" variant="ghost" aria-label={tx('Remove driver')} onClick={onRemove}><Trash2 className="h-4 w-4" aria-hidden /></Button>}
      </div>
      {accountType && (
        <NativeSelect className="col-span-2 sm:col-span-4" label={tx('Account')} value={d.accountId ?? ''} disabled={disabled} onChange={(v) => onChange({ ...d, accountId: v })}>
          <option value="">{tx('Choose an account')}</option>
          {accounts.map((a) => <option key={a.id} value={a.id}>{`${a.code} · ${a.name}`}</option>)}
        </NativeSelect>
      )}
      {labelled && (
        <label className="col-span-2 text-xs sm:col-span-4"><span className="text-muted-foreground">{tx('What it is')}</span>
          <Input className="h-9" maxLength={120} value={d.label ?? ''} disabled={disabled} onChange={(e) => onChange({ ...d, label: e.target.value })} /></label>
      )}
      {d.type === 'price_pct' && (
        <label className="col-span-2 text-xs"><span className="text-muted-foreground">{tx('Elasticity (optional)')}</span>
          <Input className="h-9" inputMode="decimal" placeholder={tx('e.g. -1.2')} value={String(d.elasticity ?? '')} disabled={disabled} onChange={(e) => onChange({ ...d, elasticity: e.target.value })} /></label>
      )}
    </div>
  );
}

function BusinessEditor({ value, onChange, disabled, baselineId }: { value: BusinessAssumptions; onChange: (v: BusinessAssumptions) => void; disabled: boolean; baselineId: string }) {
  const drivers = value.drivers ?? [];
  const needsAccounts = drivers.some((d) => d.type === 'account_pct' || d.type === 'account_amount');
  const accounts = useBaselineAccounts(baselineId, needsAccounts);
  const horizon = value.horizonMonths ?? 12;
  const set = (i: number, d: Driver) => onChange({ ...value, drivers: drivers.map((x, k) => (k === i ? d : x)) });
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap gap-3 text-sm">
        <label><span className="block text-xs text-muted-foreground">{tx('Months ahead')}</span>
          <NativeSelect label={tx('Months ahead')} value={String(horizon)} disabled={disabled} onChange={(v) => onChange({ ...value, horizonMonths: Number(v) })}>
            {HORIZONS.map((h) => <option key={h} value={h}>{h}</option>)}
          </NativeSelect></label>
        <label><span className="block text-xs text-muted-foreground">{tx('Start from')}</span>
          <NativeSelect label={tx('Start from')} value={value.profile ?? 'average'} disabled={disabled} onChange={(v) => onChange({ ...value, profile: v as 'average' | 'last_year' })}>
            <option value="average">{tx('Average of recent months')}</option>
            <option value="last_year">{tx('Same month last year (seasonal)')}</option>
          </NativeSelect></label>
        <label><span className="block text-xs text-muted-foreground">{tx('Months averaged')}</span>
          <Input className="h-9 w-20" type="number" min={1} max={24} value={value.baseMonths ?? 12} disabled={disabled} onChange={(e) => onChange({ ...value, baseMonths: Number(e.target.value) || 12 })} /></label>
      </div>
      {drivers.map((d, i) => (
        <DriverRow key={i} d={d} horizon={horizon} accounts={accounts.data ?? []} disabled={disabled} onChange={(x) => set(i, x)} onRemove={() => onChange({ ...value, drivers: drivers.filter((_, k) => k !== i) })} />
      ))}
      {drivers.length === 0 && <p className="text-sm text-muted-foreground">{tx('No drivers: the projection repeats the base months.')}</p>}
      {!disabled && drivers.length < 50 && (
        <Button size="sm" variant="outline" onClick={() => onChange({ ...value, drivers: [...drivers, { type: 'volume_pct', value: 5, startMonth: 1, rampMonths: 0 }] })}>
          <Plus className="me-1 h-4 w-4" aria-hidden />{tx('Add driver')}
        </Button>
      )}
    </div>
  );
}

function PricingEditor({ value, onChange, disabled, baselineId, known }: { value: PricingAssumptions; onChange: (v: PricingAssumptions) => void; disabled: boolean; baselineId: string; known: Record<string, string> }) {
  const [search, setSearch] = useState('');
  const debounced = useDebouncedValue(search, 300);
  const products = usePricingProducts(disabled ? undefined : baselineId, debounced, value.lookbackMonths ?? 12);
  const items = value.items ?? [];
  const names = useRef<Record<string, string>>({});
  Object.assign(names.current, known);
  (products.data ?? []).forEach((p) => { names.current[p.productId] = `${p.code} · ${p.name}`; });
  const set = (i: number, it: PricingItem) => onChange({ ...value, items: items.map((x, k) => (k === i ? it : x)) });
  const estimate = async (i: number) => {
    try {
      const v = await fetchElasticity(baselineId, items[i].productId);
      if (v.estimate.accepted && v.estimate.elasticity != null) {
        set(i, { ...items[i], elasticity: v.estimate.elasticity, elasticitySource: 'estimated' });
        notify.success(`${tx('Estimate accepted')}: ${v.estimate.elasticity} (R² ${v.estimate.r2}, ${v.estimate.observations} ${tx('months')})`);
      } else {
        notify.warning(elasticityReason(v.estimate.reason));
      }
    } catch (err) {
      notify.error(apiMessage(err, tx('Could not estimate')));
    }
  };
  const field = (i: number, key: keyof PricingItem, label: string) => (
    <label className="text-xs"><span className="text-muted-foreground">{label}</span>
      <Input className="h-9" inputMode="decimal" disabled={disabled} value={String(items[i][key] ?? '')}
        onChange={(e) => set(i, { ...items[i], [key]: e.target.value, ...(key === 'elasticity' ? { elasticitySource: 'entered' as const } : {}) })} /></label>
  );
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-end gap-3 text-sm">
        <label><span className="block text-xs text-muted-foreground">{tx('Months of sales')}</span>
          <NativeSelect label={tx('Months of sales')} value={String(value.lookbackMonths ?? 12)} disabled={disabled} onChange={(v) => onChange({ ...value, lookbackMonths: Number(v) })}>
            {[3, 6, 12, 24].map((m) => <option key={m} value={m}>{m}</option>)}
          </NativeSelect></label>
        <label><span className="block text-xs text-muted-foreground">{tx('Fees (% of sales)')}</span>
          <Input className="h-9 w-24" inputMode="decimal" placeholder={tx('default')} disabled={disabled} value={String(value.feePct ?? '')} onChange={(e) => onChange({ ...value, feePct: e.target.value })} /></label>
        <label><span className="block text-xs text-muted-foreground">{tx('Target margin (%)')}</span>
          <Input className="h-9 w-24" inputMode="decimal" disabled={disabled} value={String(value.targetMarginPct ?? '')} onChange={(e) => onChange({ ...value, targetMarginPct: e.target.value })} /></label>
        <label className="flex items-center gap-2 pb-2"><input type="checkbox" disabled={disabled} checked={value.returnsRestocked ?? true} onChange={(e) => onChange({ ...value, returnsRestocked: e.target.checked })} />
          <span>{tx('Returned goods go back into stock')}</span></label>
      </div>
      {items.map((it, i) => (
        <div key={it.productId} className="rounded-lg border p-2">
          <div className="mb-2 flex items-center justify-between gap-2 text-sm font-medium">
            <span className="truncate">{names.current[it.productId] ?? it.productId}</span>
            {!disabled && items.length > 1 && <Button size="sm" variant="ghost" aria-label={tx('Remove product')} onClick={() => onChange({ ...value, items: items.filter((_, k) => k !== i) })}><Trash2 className="h-4 w-4" aria-hidden /></Button>}
          </div>
          <div className="grid grid-cols-2 gap-2 sm:grid-cols-4 lg:grid-cols-5">
            {field(i, 'newPrice', tx('New price'))}
            {field(i, 'discountPct', tx('Discount (%)'))}
            {field(i, 'returnRatePct', tx('Returns (%)'))}
            {field(i, 'unitCostPct', tx('Unit cost change (%)'))}
            {field(i, 'competitorPrice', tx('Competitor price'))}
            {field(i, 'elasticity', tx('Elasticity'))}
            {field(i, 'targetMarginPct', tx('Target margin (%)'))}
            {!disabled && <div className="flex items-end"><Button size="sm" variant="outline" onClick={() => estimate(i)}>{tx('Estimate from sales')}</Button></div>}
          </div>
          {it.elasticity != null && it.elasticity !== '' && <p className="mt-1 text-xs text-muted-foreground">{it.elasticitySource === 'estimated' ? tx('Elasticity estimated from this product\'s own sales') : tx('Elasticity entered by you')}</p>}
        </div>
      ))}
      {!disabled && items.length < 100 && (
        <div>
          <Input placeholder={tx('Add a product: search…')} value={search} onChange={(e) => setSearch(e.target.value)} />
          {debounced && (
            <ul className="mt-1 max-h-40 overflow-y-auto rounded-md border text-sm">
              {(products.data ?? []).filter((p) => !items.some((it) => it.productId === p.productId)).map((p) => (
                <li key={p.productId}><button type="button" className="w-full px-2 py-1 text-start hover:bg-muted" onClick={() => { onChange({ ...value, items: [...items, { productId: p.productId }] }); setSearch(''); }}>{p.code} · {p.name}</button></li>
              ))}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}

function BusinessResultView({ r }: { r: BusinessResult }) {
  const cur = r.currency;
  const chart = r.months.map((m) => ({ label: monthLabel(m.month), baseline: num(m.baseline.netProfit), scenario: num(m.scenario.netProfit) }));
  const rows: Array<[string, keyof BusinessResult['totals']['baseline'], boolean]> = [
    [tx('Revenue'), 'revenue', false], [tx('Discounts and returns'), 'contraRevenue', false], [tx('Net revenue'), 'netRevenue', false],
    [tx('Cost of sales'), 'cogs', true], [tx('Gross profit'), 'grossProfit', false], [tx('Operating expenses'), 'operatingExpense', true],
    [tx('Other income'), 'otherIncome', false], [tx('Other expenses'), 'otherExpense', true], [tx('Net profit'), 'netProfit', false],
  ];
  const changed = r.accounts.filter((a) => num(a.change) !== 0).sort((a, b) => Math.abs(num(b.change)) - Math.abs(num(a.change))).slice(0, 12);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
        <Pill tone="warn">{tx('Simulated')}</Pill>
        <span>{`${monthLabel(r.firstMonth)} · ${r.horizonMonths} ${tx('months')} · ${tx('base')}: ${r.baseMonths.map(monthLabel).join(', ')}`}</span>
      </div>
      {r.warnings.map((w) => <p key={w} className="rounded-md bg-amber-50 p-2 text-xs text-amber-900 dark:bg-amber-500/10 dark:text-amber-200">{warningText(w)}</p>)}
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <KpiCard label={tx('Net profit, whole period')} value={amount(r.totals.scenario.netProfit, cur)}
          sub={<span className={changeTone(r.totals.change.netProfit)}>{`${signed(r.totals.change.netProfit, cur)} ${r.totals.netProfitChangePct != null ? `(${pct(r.totals.netProfitChangePct)})` : ''} ${tx('vs no change')}`}</span>} />
        <KpiCard label={tx('Net revenue, whole period')} value={amount(r.totals.scenario.netRevenue, cur)}
          sub={<span className={changeTone(r.totals.change.netRevenue)}>{signed(r.totals.change.netRevenue, cur)}</span>} />
        <KpiCard label={tx('Break-even revenue a month')} value={amount(r.breakEven.scenarioNetRevenue, cur)}
          sub={`${tx('Margin of safety')} ${pct(r.breakEven.scenarioMarginOfSafetyPct)} (${tx('now')} ${pct(r.breakEven.baselineMarginOfSafetyPct)})`} />
      </div>
      <Panel title={tx('Net profit by month')} hint={tx('No change against the scenario. Simulated figures, not a forecast.')}>
        <TrendChart kind="line" data={chart} series={[{ key: 'baseline', label: tx('No change') }, { key: 'scenario', label: tx('Scenario') }]} format={(n) => compactMoney(n, cur ?? undefined)} />
      </Panel>
      <div className="grid grid-cols-1 gap-4 xl:grid-cols-2">
        <Panel title={tx('Whole period')}>
          <table className="w-full text-sm">
            <thead><tr className="text-xs text-muted-foreground"><th className="pb-1 text-start font-medium" /><th className="pb-1 text-end font-medium">{tx('No change')}</th><th className="pb-1 text-end font-medium">{tx('Scenario')}</th><th className="pb-1 text-end font-medium">{tx('Change')}</th></tr></thead>
            <tbody>{rows.map(([label, key, lower]) => (
              <tr key={key} className={cn('border-t border-border/50', (key === 'netProfit' || key === 'grossProfit') && 'font-medium')}>
                <td className="py-1">{label}</td><td className="py-1 text-end tabular-nums">{amount(r.totals.baseline[key], cur)}</td>
                <td className="py-1 text-end tabular-nums">{amount(r.totals.scenario[key], cur)}</td>
                <td className={cn('py-1 text-end tabular-nums', changeTone(r.totals.change[key], lower))}>{signed(r.totals.change[key], cur)}</td>
              </tr>
            ))}</tbody>
          </table>
        </Panel>
        <Panel title={tx('Where the change comes from')} hint={tx('Accounts that moved most, and new lines.')}>
          <ul className="space-y-1 text-sm">
            {changed.map((a) => (
              <li key={a.accountId} className="flex justify-between gap-2"><span className="truncate"><span className="text-xs text-muted-foreground">{a.code}</span> {a.name}</span>
                <span className="shrink-0 tabular-nums">{signed(a.change, cur)}</span></li>
            ))}
            {r.extraLines.map((e) => (
              <li key={e.type + e.label} className="flex justify-between gap-2"><span className="truncate">{e.type === 'deductions_pts' ? tx('Additional discounts and returns') : e.label}</span>
                <span className="shrink-0 tabular-nums">{signed(e.total, cur)}</span></li>
            ))}
            {changed.length === 0 && r.extraLines.length === 0 && <li className="text-muted-foreground">{tx('No changes to show.')}</li>}
          </ul>
        </Panel>
      </div>
    </div>
  );
}

function PricingResultView({ r }: { r: PricingResult }) {
  const cur = r.currency;
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
        <Pill tone="warn">{tx('Simulated')}</Pill>
        <span>{`${tx('Sales')} ${r.from} – ${r.to} · ${tx('figures per month on average')}`}</span>
      </div>
      {r.warnings.map((w) => <p key={w} className="rounded-md bg-amber-50 p-2 text-xs text-amber-900 dark:bg-amber-500/10 dark:text-amber-200">{warningText(w)}</p>)}
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <KpiCard label={tx('Contribution a month')} value={amount(r.totals.scenarioContribution, cur)}
          sub={<span className={changeTone(r.totals.contributionChange)}>{`${signed(r.totals.contributionChange, cur)} ${tx('vs today')}`}</span>} />
        <KpiCard label={tx('Net sales a month')} value={amount(r.totals.scenarioNetSales, cur)} sub={`${tx('today')} ${amount(r.totals.currentNetSales, cur)}`} />
        <KpiCard label={tx('Contribution margin')} value={pct(r.totals.scenarioMarginPct)} sub={`${tx('today')} ${pct(r.totals.currentMarginPct)}`} />
      </div>
      <Panel title={tx('Products')} hint={tx('Contribution = net sales − fees − cost of the goods kept. Tax is shown apart; it is not revenue.')}>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[56rem] text-sm">
            <thead><tr className="text-xs text-muted-foreground">
              <th className="pb-1 text-start font-medium">{tx('Product')}</th><th className="pb-1 text-end font-medium">{tx('Price')}</th>
              <th className="pb-1 text-end font-medium">{tx('Units a month')}</th><th className="pb-1 text-end font-medium">{tx('Contribution')}</th>
              <th className="pb-1 text-end font-medium">{tx('Margin')}</th><th className="pb-1 text-end font-medium">{tx('Minimum price')}</th>
              <th className="pb-1 text-end font-medium">{tx('Price for target')}</th><th className="pb-1 text-end font-medium">{tx('Max. discount for target')}</th>
              <th className="pb-1 text-end font-medium">{tx('Best discount')}</th>
            </tr></thead>
            <tbody>{r.items.map((i) => (
              <tr key={i.productId} className="border-t border-border/50 align-top">
                <td className="py-1.5"><div className="font-medium">{i.name}</div><div className="text-xs text-muted-foreground">{i.code}</div>
                  <div className="mt-1 flex flex-wrap gap-1">{i.flags.map((f) => <Pill key={f} tone={f === 'BELOW_MINIMUM_PRICE' || f === 'TARGET_NOT_REACHABLE' ? 'bad' : f === 'VOLUME_HELD' || f === 'NO_SALES' ? 'muted' : 'warn'}>{flagText(f)}</Pill>)}</div></td>
                <td className="py-1.5 text-end tabular-nums">{amount(i.current.listPrice, cur, 2)} → {amount(i.scenario.listPrice, cur, 2)}<div className="text-xs text-muted-foreground">{`${tx('with tax')} ${amount(i.scenario.priceWithTax, cur, 2)}`}</div></td>
                <td className="py-1.5 text-end tabular-nums">{num(i.current.unitsSold).toLocaleString()} → {num(i.scenario.unitsSold).toLocaleString()}</td>
                <td className="py-1.5 text-end tabular-nums">{amount(i.current.contribution, cur)} → {amount(i.scenario.contribution, cur)}<div className={cn('text-xs', changeTone(i.contributionChange))}>{signed(i.contributionChange, cur)}</div></td>
                <td className="py-1.5 text-end tabular-nums">{pct(i.current.marginPct)} → {pct(i.scenario.marginPct)}</td>
                <td className="py-1.5 text-end tabular-nums">{amount(i.thresholds.minimumPrice, cur, 2)}</td>
                <td className="py-1.5 text-end tabular-nums">{amount(i.thresholds.priceForTarget, cur, 2)}</td>
                <td className="py-1.5 text-end tabular-nums">{pct(i.thresholds.maxDiscountPctForTarget, 2)}</td>
                <td className="py-1.5 text-end tabular-nums">{i.thresholds.bestDiscountPct == null ? <span className="text-xs text-muted-foreground">{tx('needs elasticity')}</span> : pct(i.thresholds.bestDiscountPct, 1)}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      </Panel>
    </div>
  );
}

/** The result view of a run's engine. */
function ResultView({ r }: { r: AnyResult }) {
  switch (r.engine) {
    case 'pricing': return <PricingResultView r={r} />;
    case 'cashflow': return <CashFlowResultView r={r} />;
    case 'working-capital': return <WorkingCapitalResultView r={r} />;
    case 'expansion': return <ExpansionResultView r={r} />;
    default: return <BusinessResultView r={r as BusinessResult} />;
  }
}

function VerifyLine({ v }: { v: RunVerification }) {
  const ok = v.resultIntact && v.baselineIntact && v.reproduced;
  return (
    <p className={cn('flex items-center gap-1.5 text-xs', ok ? 'text-emerald-700 dark:text-emerald-400' : 'text-rose-700 dark:text-rose-400')}>
      {ok ? <CheckCircle2 className="h-3.5 w-3.5" aria-hidden /> : <XCircle className="h-3.5 w-3.5" aria-hidden />}
      {ok ? tx('Verified: running it again gives exactly the same result.') : !v.resultIntact ? tx('The stored result does not match its fingerprint.') : !v.baselineIntact ? tx('The baseline does not match its fingerprint.') : tx('Running it again gives a different result.')}
    </p>
  );
}

/** One scenario (ADR-S107 DC-1): edit with a live preview, save versions, run, verify, finalize. */
export function ScenarioPage() {
  const { id = '' } = useParams();
  const navigate = useNavigate();
  const rights = useDecisionRights();
  const { data, isLoading, isError } = useScenario(id);
  const update = useUpdateScenario(id);
  const run = useScenarioAction(id, 'run');
  const finalize = useScenarioAction(id, 'finalize');
  const archive = useScenarioAction(id, 'archive');
  const copy = useCopyScenario(id);
  const verify = useVerifyRun();
  const preview = usePreviewScenario(id);
  const [business, setBusiness] = useState<BusinessAssumptions | null>(null);
  const [pricing, setPricing] = useState<PricingAssumptions | null>(null);
  const [cashflow, setCashflow] = useState<CashFlowAssumptions | null>(null);
  const [workingCapital, setWorkingCapital] = useState<WorkingCapitalAssumptions | null>(null);
  const [expansion, setExpansion] = useState<ExpansionAssumptions | null>(null);
  const [adopted, setAdopted] = useState<BudgetAdoption | null>(null);
  const adopt = useAdoptBudget(id);
  const [dirty, setDirty] = useState(false);
  const [checked, setChecked] = useState<RunVerification | null>(null);

  useEffect(() => {
    if (data && !dirty) {
      setBusiness(data.assumptions.business);
      setPricing(data.assumptions.pricing);
      setCashflow(data.assumptions.cashflow);
      setWorkingCapital(data.assumptions.workingCapital);
      setExpansion(data.assumptions.expansion);
    }
  }, [data, dirty]);

  const payload = useMemo(() => {
    if (business) return { business: { ...business, drivers: (business.drivers ?? []).map((d) => clean(d)) } };
    if (pricing) return { pricing: { ...clean(pricing), items: pricing.items.map((i) => clean(i)) } };
    if (cashflow) {
      return { cashflow: { ...clean(cashflow), business: cashflow.business ? { ...cashflow.business, drivers: (cashflow.business.drivers ?? []).map((d) => clean(d)) } : undefined, items: (cashflow.items ?? []).map((i) => clean(i)) } };
    }
    if (workingCapital) return { workingCapital: clean(workingCapital) };
    if (expansion) return { expansion: clean(expansion) };
    return null;
  }, [business, pricing, cashflow, workingCapital, expansion]);
  const debounced = useDebouncedValue(payload, 600);
  const editable = !!data && data.scenario.status === 'draft' && rights.simulate;
  const previewMutate = preview.mutate;

  useEffect(() => {
    if (dirty && editable && debounced) previewMutate(debounced);
  }, [debounced, dirty, editable, previewMutate]);

  if (isLoading) return <div className="flex items-center gap-2 p-6 text-sm text-muted-foreground"><Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" />{tx('Loading…')}</div>;
  if (isError || !data) return <div className="p-6 text-sm text-destructive">{tx('The scenario could not be loaded.')}</div>;
  const s = data.scenario;
  const shown = dirty ? (preview.data ?? null) : (data.lastRun?.result ?? null);
  const known: Record<string, string> = {};
  for (const r of [data.lastRun?.result, preview.data]) {
    if (r && 'items' in r) r.items.forEach((i) => { known[i.productId] = `${i.code} · ${i.name}`; });
  }
  const onError = (fallback: string) => (err: unknown) => notify.error(apiMessage(err, fallback));
  const change = (fn: () => void) => { fn(); setDirty(true); setChecked(null); };

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-start justify-between gap-3">
        <div className="flex items-start gap-3">
          <Link to="/decision/scenarios" className="mt-1 rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the scenarios')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{s.name}</h1>
            <div className="mt-1 flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
              <Pill tone={statusTone(s.status)}>{statusLabel(s.status)}</Pill>
              <span>{kindLabel(s.kind)}</span>
              <span>{`${tx('Version')} ${s.currentVersion}`}</span>
              <span>{`${tx('Baseline')} ${s.baselineAsOf}`}</span>
            </div>
          </div>
        </div>
        <div className="flex flex-wrap gap-2">
          {editable && (
            <Button variant="outline" disabled={!dirty || update.isPending} onClick={() => update.mutateAsync({ ...(payload ?? {}) })
              .then(() => { setDirty(false); notify.success(tx('Saved as a new version')); }, onError(tx('Could not save')))}><Save className="me-1 h-4 w-4" aria-hidden />{tx('Save version')}</Button>
          )}
          {rights.simulate && s.status !== 'archived' && (
            <Button disabled={dirty || run.isPending} title={dirty ? tx('Save the changes first') : undefined} onClick={() => run.mutateAsync()
              .then(() => { setChecked(null); notify.success(tx('Run saved')); }, onError(tx('Could not run')))}>{run.isPending ? <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" /> : <Play className="me-1 h-4 w-4" aria-hidden />}{tx('Run and save')}</Button>
          )}
          {rights.approve && s.status === 'draft' && (
            <Button variant="outline" disabled={dirty || finalize.isPending} onClick={() => finalize.mutateAsync().then(() => notify.success(tx('Scenario is final')), onError(tx('Could not finalize')))}>
              <ShieldCheck className="me-1 h-4 w-4" aria-hidden />{tx('Finalize')}
            </Button>
          )}
          {rights.approve && rights.budget && s.kind === 'business' && s.status === 'final' && (
            <Button variant="outline" disabled={adopt.isPending} onClick={() => adopt.mutateAsync(undefined)
              .then((b) => { setAdopted(b); notify.success(tx('Draft budget created')); }, onError(tx('Could not create the budget')))}>
              <Landmark className="me-1 h-4 w-4" aria-hidden />{tx('Adopt as draft budget')}
            </Button>
          )}
          {rights.simulate && (
            <Button variant="outline" disabled={copy.isPending} onClick={() => copy.mutateAsync(undefined).then((d) => navigate(`/decision/scenarios/${d.scenario.id}`), onError(tx('Could not copy')))}>
              <Copy className="me-1 h-4 w-4" aria-hidden />{tx('Copy')}
            </Button>
          )}
          {rights.simulate && s.status !== 'archived' && (
            <Button variant="ghost" disabled={archive.isPending} onClick={() => archive.mutate(undefined, { onError: onError(tx('Could not archive')) })}>
              <Archive className="me-1 h-4 w-4" aria-hidden />{tx('Archive')}
            </Button>
          )}
        </div>
      </header>
      {adopted && (
        <div className="rounded-xl border border-emerald-300 bg-emerald-50 p-3 text-sm dark:border-emerald-500/30 dark:bg-emerald-500/10">
          <p className="font-medium">{`${tx('Draft budget')} "${adopted.name}" · ${adopted.lines} ${tx('lines')} · ${monthLabel(adopted.from)} – ${monthLabel(adopted.to)}`}</p>
          <p className="text-xs text-muted-foreground">{tx('It stays a draft until accounting approves it in Budgets.')}</p>
          {adopted.skipped.length > 0 && <p className="mt-1 text-xs">{`${tx('Left out')}: ${adopted.skipped.map((k) => `${k.code} ${k.name} (${k.reason})`).join('; ')}`}</p>}
          {adopted.notBudgeted.length > 0 && <p className="mt-1 text-xs">{`${tx('No account, so not in the budget')}: ${adopted.notBudgeted.join(', ')}`}</p>}
          <Link className="mt-1 inline-block text-xs text-primary hover:underline" to={`/budgets/${adopted.budgetId}`}>{tx('Open the budget')}</Link>
        </div>
      )}
      <div className="grid grid-cols-1 gap-5 2xl:grid-cols-[minmax(0,34rem)_minmax(0,1fr)]">
        <Panel title={tx('Assumptions')} hint={editable ? tx('Changes show at once on the right; save them as a new version.') : tx('Read-only: only a draft can be changed. Copy it to try something else.')}>
          {business && <BusinessEditor value={business} disabled={!editable} baselineId={s.baselineId} onChange={(v) => change(() => setBusiness(v))} />}
          {pricing && <PricingEditor value={pricing} disabled={!editable} baselineId={s.baselineId} known={known} onChange={(v) => change(() => setPricing(v))} />}
          {cashflow && <CashFlowEditor value={cashflow} disabled={!editable} onChange={(v) => change(() => setCashflow(v))} />}
          {workingCapital && <WorkingCapitalEditor value={workingCapital} disabled={!editable} current={shown && 'levers' in shown ? shown.ratios : undefined} onChange={(v) => change(() => setWorkingCapital(v))} />}
          {expansion && <ExpansionEditor value={expansion} disabled={!editable} onChange={(v) => change(() => setExpansion(v))} />}
        </Panel>
        <div className="space-y-3">
          {dirty && preview.isError && <p className="rounded-md bg-rose-50 p-2 text-sm text-rose-800 dark:bg-rose-500/10 dark:text-rose-300">{apiMessage(preview.error, tx('These assumptions cannot be calculated.'))}</p>}
          {dirty && preview.isPending && <p className="flex items-center gap-2 text-xs text-muted-foreground"><Loader2 className="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />{tx('Calculating…')}</p>}
          {!dirty && data.lastRun && (
            <div className="flex flex-wrap items-center gap-3 text-xs text-muted-foreground">
              <span>{`${tx('Last run')} ${data.lastRun.createdAt ? dateTime(data.lastRun.createdAt) : ''} · ${data.lastRun.engineVersion}`}</span>
              <Button size="sm" variant="outline" disabled={verify.isPending} onClick={() => verify.mutate(data.lastRun!.id!, { onSuccess: setChecked, onError: onError(tx('Could not verify')) })}>{tx('Verify')}</Button>
              {checked && <VerifyLine v={checked} />}
            </div>
          )}
          {!shown && !preview.isPending && <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">{tx('Not run yet. Change an assumption to see a preview, or run and save it.')}</p>}
          {shown && <ResultView r={shown} />}
        </div>
      </div>
    </div>
  );
}
