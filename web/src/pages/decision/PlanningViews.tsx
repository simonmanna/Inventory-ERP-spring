import { Plus, Trash2 } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { KpiCard } from '@/components/ops-dashboard/kit';
import { TrendChart } from '@/components/ops-dashboard/charts';
import { Panel } from '@/pages/sales/dashboard/widgets';
import { compactMoney } from '@/pages/sales/dashboard/utils';
import type {
  Aging, CashFlowAssumptions, CashFlowResult, CashItem, ExpansionAssumptions, ExpansionResult, ProjectType,
  WorkingCapitalAssumptions, WorkingCapitalResult,
} from '@/features/decision/api';
import { NativeSelect, Pill, amount, changeTone, monthLabel, num, pct, signed, warningText } from './shared';

// ------------------------------------------------------------------------------------------------ small parts

function Field({ label, value, onChange, disabled, hint, className, type = 'decimal' }: {
  label: string; value: unknown; onChange: (v: string) => void; disabled: boolean; hint?: string; className?: string; type?: 'decimal' | 'int';
}) {
  return (
    <label className={cn('text-xs', className)}>
      <span className="text-muted-foreground">{label}</span>
      <Input className="h-9" inputMode={type === 'int' ? 'numeric' : 'decimal'} disabled={disabled} value={value == null ? '' : String(value)}
        onChange={(e) => onChange(e.target.value)} />
      {hint && <span className="mt-0.5 block text-[11px] text-muted-foreground">{hint}</span>}
    </label>
  );
}

const intOrNull = (v: string) => (v.trim() === '' ? null : Math.trunc(Number(v)));
const textOrNull = (v: string) => (v.trim() === '' ? null : v);

export function planningWarning(code: string): string {
  switch (code) {
    case 'NO_DSO': return tx('No sales in the period: sales are taken as collected in the same month.');
    case 'NO_DPO': return tx('No cost of sales in the period: purchases are taken as paid in the same month.');
    case 'DOUBTFUL_EXCLUDED': return tx('Receivables overdue more than 90 days are left out as doubtful.');
    case 'OVERDUE_PARTLY_EXCLUDED': return tx('Part of the overdue receivables is left out, as you set.');
    case 'NO_REVENUE': return tx('No revenue in the period: receivable days cannot be measured.');
    case 'NO_COST_OF_SALES': return tx('No cost of sales in the period: inventory and payable days cannot be measured.');
    case 'OPEN_ITEMS_NOT_LEDGER': return tx('This baseline has no ledger balances: open documents are used instead.');
    case 'NO_BREAK_EVEN': return tx('The project does not reach a lasting monthly profit within the horizon.');
    case 'NO_PAYBACK': return tx('The investment is not paid back within the horizon.');
    case 'NO_IRR': return tx('No internal rate of return: the cash never changes sign in a way that gives one.');
    default: return warningText(code);
  }
}

function Warnings({ codes }: { codes: string[] }) {
  return <>{codes.map((w) => <p key={w} className="rounded-md bg-amber-50 p-2 text-xs text-amber-900 dark:bg-amber-500/10 dark:text-amber-200">{planningWarning(w)}</p>)}</>;
}

function AgingBars({ title, aging, currency }: { title: string; aging: Aging; currency: string | null }) {
  const parts: Array<[string, unknown]> = [
    [tx('Not due'), aging.notDue], [tx('1–30 days'), aging.days1to30], [tx('31–60 days'), aging.days31to60],
    [tx('61–90 days'), aging.days61to90], [tx('Over 90 days'), aging.over90],
  ];
  const total = parts.reduce((s, [, v]) => s + Math.max(0, num(v)), 0);
  return (
    <div>
      <p className="mb-1 text-xs font-medium">{title}</p>
      <ul className="space-y-1 text-xs">
        {parts.map(([label, v], i) => (
          <li key={label} className="grid grid-cols-[6.5rem_1fr_auto] items-center gap-2">
            <span className="text-muted-foreground">{label}</span>
            <span className="h-2 rounded bg-muted"><span className={cn('block h-2 rounded', i === 0 ? 'bg-emerald-500' : i < 3 ? 'bg-amber-500' : 'bg-rose-500')}
              style={{ width: `${total > 0 ? (Math.max(0, num(v)) / total) * 100 : 0}%` }} /></span>
            <span className="tabular-nums">{amount(v, currency)}</span>
          </li>
        ))}
      </ul>
    </div>
  );
}

const ITEM_TYPES: CashItem['type'][] = ['capex', 'loan_in', 'loan_repayment', 'tax', 'owner', 'asset_sale', 'other'];

function itemTypeLabel(t: CashItem['type']): string {
  switch (t) {
    case 'capex': return tx('Equipment or building');
    case 'loan_in': return tx('Loan received');
    case 'loan_repayment': return tx('Loan repayment');
    case 'tax': return tx('Tax payment');
    case 'owner': return tx('Owner money in or out');
    case 'asset_sale': return tx('Asset sale');
    default: return tx('Other');
  }
}

// ------------------------------------------------------------------------------------------------ cash flow

export function CashFlowEditor({ value, onChange, disabled }: { value: CashFlowAssumptions; onChange: (v: CashFlowAssumptions) => void; disabled: boolean }) {
  const h = value.horizonMonths ?? 12;
  const items = value.items ?? [];
  const drivers = value.business?.drivers ?? [];
  const volume = drivers.find((d) => d.type === 'volume_pct');
  const setVolume = (v: string) => {
    const rest = drivers.filter((d) => d.type !== 'volume_pct');
    onChange({ ...value, business: { ...(value.business ?? {}), drivers: v.trim() === '' ? rest : [...rest, { type: 'volume_pct', value: v, startMonth: 1, rampMonths: 0 }] } });
  };
  const setItem = (i: number, it: CashItem) => onChange({ ...value, items: items.map((x, k) => (k === i ? it : x)) });
  return (
    <div className="space-y-3">
      <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
        <label className="text-xs"><span className="text-muted-foreground">{tx('Months ahead')}</span>
          <NativeSelect className="w-full" label={tx('Months ahead')} value={String(h)} disabled={disabled} onChange={(v) => onChange({ ...value, horizonMonths: Number(v) })}>
            {[3, 6, 12, 18, 24].map((x) => <option key={x} value={x}>{x}</option>)}
          </NativeSelect></label>
        <Field label={tx('Days to collect a sale')} hint={tx('Empty: today\'s receivable days')} value={value.collectionDays} disabled={disabled} onChange={(v) => onChange({ ...value, collectionDays: textOrNull(v) })} />
        <Field label={tx('Days to pay a purchase')} hint={tx('Empty: today\'s payable days')} value={value.paymentDays} disabled={disabled} onChange={(v) => onChange({ ...value, paymentDays: textOrNull(v) })} />
        <Field label={tx('Sales volume change (%)')} value={volume?.value ?? ''} disabled={disabled} onChange={setVolume} />
        <Field label={tx('Minimum cash')} hint={tx('Empty: the company setting')} value={value.minimumCash} disabled={disabled} onChange={(v) => onChange({ ...value, minimumCash: textOrNull(v) })} />
        <Field label={tx('Overdue 1–90 days collected (%)')} value={value.overdueCollectionPct ?? 100} disabled={disabled} onChange={(v) => onChange({ ...value, overdueCollectionPct: textOrNull(v) })} />
        <Field label={tx('Overdue over 90 days collected (%)')} value={value.over90CollectionPct ?? 0} disabled={disabled} onChange={(v) => onChange({ ...value, over90CollectionPct: textOrNull(v) })} />
      </div>
      <fieldset className="rounded-lg border p-2">
        <legend className="px-1 text-xs font-medium">{tx('Customers pay late')}</legend>
        <div className="grid grid-cols-2 gap-2">
          <Field label={tx('Share of collections (%)')} value={value.delay?.sharePct ?? ''} disabled={disabled}
            onChange={(v) => onChange({ ...value, delay: v.trim() === '' ? null : { sharePct: v, days: value.delay?.days ?? 30 } })} />
          <Field label={tx('Days late')} type="int" value={value.delay?.days ?? ''} disabled={disabled || !value.delay}
            onChange={(v) => value.delay && onChange({ ...value, delay: { ...value.delay, days: intOrNull(v) ?? 30 } })} />
        </div>
      </fieldset>
      <div>
        <p className="mb-1 text-xs font-medium">{tx('Money in or out outside the profit and loss')}</p>
        {items.map((it, i) => (
          <div key={i} className="mb-2 grid grid-cols-2 gap-2 rounded-lg border p-2 sm:grid-cols-6">
            <NativeSelect className="col-span-2" label={tx('Kind')} value={it.type} disabled={disabled} onChange={(v) => setItem(i, { ...it, type: v as CashItem['type'] })}>
              {ITEM_TYPES.map((t) => <option key={t} value={t}>{itemTypeLabel(t)}</option>)}
            </NativeSelect>
            <Field className="col-span-2" label={tx('What it is')} value={it.label} disabled={disabled} onChange={(v) => setItem(i, { ...it, label: v })} />
            <Field label={tx('Amount (− for out)')} value={it.amount} disabled={disabled} onChange={(v) => setItem(i, { ...it, amount: v })} />
            <div className="flex items-end justify-end">{!disabled && <Button size="sm" variant="ghost" aria-label={tx('Remove')} onClick={() => onChange({ ...value, items: items.filter((_, k) => k !== i) })}><Trash2 className="h-4 w-4" aria-hidden /></Button>}</div>
            <Field label={tx('Month')} type="int" value={it.month} disabled={disabled} onChange={(v) => setItem(i, { ...it, month: intOrNull(v) ?? 1 })} />
            <Field label={tx('Until month (repeats)')} type="int" value={it.endMonth ?? ''} disabled={disabled} onChange={(v) => setItem(i, { ...it, endMonth: intOrNull(v) })} />
          </div>
        ))}
        {!disabled && items.length < 100 && (
          <Button size="sm" variant="outline" onClick={() => onChange({ ...value, items: [...items, { type: 'capex', label: '', amount: '', month: 1 }] })}>
            <Plus className="me-1 h-4 w-4" aria-hidden />{tx('Add item')}
          </Button>
        )}
        <p className="mt-1 text-[11px] text-muted-foreground">{`${tx('Months')} 1–${h}`}</p>
      </div>
    </div>
  );
}

export function CashFlowResultView({ r }: { r: CashFlowResult }) {
  const cur = r.currency;
  const s = r.summary;
  const chart = r.months.map((m) => ({ label: monthLabel(m.month), closing: num(m.closing), minimum: num(r.minimumCash) }));
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
        <Pill tone="warn">{tx('Simulated')}</Pill>
        <span>{`${monthLabel(r.firstMonth)} · ${r.horizonMonths} ${tx('months')} · ${tx('collect in')} ${num(r.collectionDays)} ${tx('days')} · ${tx('pay in')} ${num(r.paymentDays)} ${tx('days')}`}</span>
      </div>
      <Warnings codes={r.warnings} />
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
        <KpiCard label={tx('Lowest balance')} value={amount(s.minimumBalance, cur)} sub={monthLabel(s.minimumMonth)} />
        <KpiCard label={tx('Months below the minimum')} value={String(s.deficitMonths)}
          sub={s.firstDeficitMonth ? `${tx('from')} ${monthLabel(s.firstDeficitMonth)} · ${s.recoveryMonth ? `${tx('back above in')} ${monthLabel(s.recoveryMonth)}` : tx('not back above within the horizon')}` : `${tx('Minimum')} ${amount(r.minimumCash, cur)}`} />
        <KpiCard label={tx('Cash at the end')} value={amount(s.closingCash, cur)} sub={<span className={changeTone(num(s.closingCash) - num(s.openingCash))}>{`${signed(num(s.closingCash) - num(s.openingCash), cur)} ${tx('vs today')}`}</span>} />
      </div>
      <Panel title={tx('Cash at the end of each month')} hint={tx('The line is the minimum cash. Simulated figures, not a forecast; tax on sales (VAT) is not included.')}>
        <TrendChart kind="line" data={chart} series={[{ key: 'closing', label: tx('Cash') }, { key: 'minimum', label: tx('Minimum') }]} format={(n) => compactMoney(n, cur ?? undefined)} />
      </Panel>
      <Panel title={tx('Month by month')}>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[52rem] text-sm">
            <thead><tr className="text-xs text-muted-foreground">
              <th className="pb-1 text-start font-medium">{tx('Month')}</th><th className="pb-1 text-end font-medium">{tx('Opening')}</th>
              <th className="pb-1 text-end font-medium">{tx('Open receivables')}</th><th className="pb-1 text-end font-medium">{tx('New sales')}</th>
              <th className="pb-1 text-end font-medium">{tx('Other income')}</th><th className="pb-1 text-end font-medium">{tx('Open payables')}</th>
              <th className="pb-1 text-end font-medium">{tx('Purchases')}</th><th className="pb-1 text-end font-medium">{tx('Running costs')}</th>
              <th className="pb-1 text-end font-medium">{tx('Other items')}</th><th className="pb-1 text-end font-medium">{tx('Closing')}</th>
            </tr></thead>
            <tbody>{r.months.map((m) => (
              <tr key={m.month} className={cn('border-t border-border/50', m.belowMinimum && 'bg-rose-50/60 dark:bg-rose-500/5')}>
                <td className="py-1">{monthLabel(m.month)}</td>
                <td className="py-1 text-end tabular-nums">{amount(m.opening, cur)}</td>
                <td className="py-1 text-end tabular-nums">{amount(m.collectionsOpen, cur)}</td>
                <td className="py-1 text-end tabular-nums">{amount(m.collectionsNew, cur)}</td>
                <td className="py-1 text-end tabular-nums">{amount(m.otherIncome, cur)}</td>
                <td className="py-1 text-end tabular-nums">{signed(-num(m.paymentsOpen), cur)}</td>
                <td className="py-1 text-end tabular-nums">{signed(-num(m.purchases), cur)}</td>
                <td className="py-1 text-end tabular-nums">{signed(-num(m.operating), cur)}</td>
                <td className="py-1 text-end tabular-nums">{signed(m.items, cur)}</td>
                <td className={cn('py-1 text-end font-medium tabular-nums', m.belowMinimum && 'text-rose-700 dark:text-rose-400')}>{amount(m.closing, cur)}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
        <p className="mt-2 text-xs text-muted-foreground">{`${tx('Still to come after the horizon')}: ${tx('collections')} ${amount(s.collectionsAfterHorizon, cur)}, ${tx('payments')} ${amount(s.paymentsAfterHorizon, cur)}. ${tx('Doubtful receivables left out')}: ${amount(s.doubtfulReceivables, cur)}. ${tx('Left out as book entries without cash')}: ${tx('costs')} ${amount(s.nonCashCosts, cur)}, ${tx('income')} ${amount(s.nonCashIncome ?? 0, cur)}.`}</p>
      </Panel>
    </div>
  );
}

// ------------------------------------------------------------------------------------------ working capital

export function WorkingCapitalEditor({ value, onChange, disabled, current }: {
  value: WorkingCapitalAssumptions; onChange: (v: WorkingCapitalAssumptions) => void; disabled: boolean;
  current?: { dso: unknown; dio: unknown; dpo: unknown };
}) {
  const now = (v: unknown) => (v == null ? tx('not measurable') : `${tx('today')} ${num(v).toLocaleString(undefined, { maximumFractionDigits: 1 })}`);
  return (
    <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
      <Field label={tx('Collect from customers in (days)')} hint={current ? now(current.dso) : undefined} value={value.targetDso} disabled={disabled} onChange={(v) => onChange({ ...value, targetDso: textOrNull(v) })} />
      <Field label={tx('Hold stock for (days)')} hint={current ? now(current.dio) : undefined} value={value.targetDio} disabled={disabled} onChange={(v) => onChange({ ...value, targetDio: textOrNull(v) })} />
      <Field label={tx('Pay suppliers in (days)')} hint={current ? now(current.dpo) : undefined} value={value.targetDpo} disabled={disabled} onChange={(v) => onChange({ ...value, targetDpo: textOrNull(v) })} />
      <Field label={tx('Months to get there')} type="int" value={value.rampMonths ?? 3} disabled={disabled} onChange={(v) => onChange({ ...value, rampMonths: intOrNull(v) })} />
      <Field label={tx('Months measured')} type="int" value={value.lookbackMonths ?? 12} disabled={disabled} onChange={(v) => onChange({ ...value, lookbackMonths: intOrNull(v) })} />
      <Field label={tx('Months shown')} type="int" value={value.horizonMonths ?? 12} disabled={disabled} onChange={(v) => onChange({ ...value, horizonMonths: intOrNull(v) })} />
    </div>
  );
}

export function leverLabel(l: string): string {
  return l === 'receivables' ? tx('Receivables') : l === 'inventory' ? tx('Inventory') : tx('Payables');
}

export function WorkingCapitalResultView({ r }: { r: WorkingCapitalResult }) {
  const cur = r.currency;
  const q = r.ratios;
  const chart = r.months.map((m) => ({ label: monthLabel(m.month), cumulative: num(m.cumulative) }));
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
        <Pill tone="warn">{tx('Simulated')}</Pill>
        <span>{`${tx('Measured')} ${q.from} – ${q.to} (${q.days} ${tx('days')}), ${tx('as the financial ratios report')}`}</span>
      </div>
      <Warnings codes={r.warnings} />
      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        <KpiCard label={tx('Receivable days (DSO)')} value={q.dso == null ? '—' : num(q.dso).toFixed(1)} sub={amount(q.receivable, cur)} />
        <KpiCard label={tx('Inventory days (DIO)')} value={q.dio == null ? '—' : num(q.dio).toFixed(1)} sub={amount(q.inventory, cur)} />
        <KpiCard label={tx('Payable days (DPO)')} value={q.dpo == null ? '—' : num(q.dpo).toFixed(1)} sub={amount(q.payable, cur)} />
        <KpiCard label={tx('Cash conversion cycle')} value={q.ccc == null ? '—' : `${num(q.ccc).toFixed(1)} ${tx('days')}`} sub={`${tx('Tied up')} ${amount(q.tiedUp, cur)}`} />
      </div>
      <div className="grid grid-cols-1 gap-4 xl:grid-cols-2">
        <Panel title={tx('What the targets release')} hint={`${tx('Value a year at the discount rate')} ${pct(num(r.discountRate) * 100)}: ${amount(r.annualCarryingValue, cur)}`}>
          <table className="w-full text-sm">
            <thead><tr className="text-xs text-muted-foreground"><th className="pb-1 text-start font-medium" /><th className="pb-1 text-end font-medium">{tx('Days')}</th><th className="pb-1 text-end font-medium">{tx('Balance')}</th><th className="pb-1 text-end font-medium">{tx('Cash released')}</th></tr></thead>
            <tbody>{r.levers.map((l) => (
              <tr key={l.lever} className="border-t border-border/50">
                <td className="py-1">{leverLabel(l.lever)}</td>
                <td className="py-1 text-end tabular-nums">{l.currentDays == null ? '—' : num(l.currentDays).toFixed(1)} → {l.targetDays == null ? '—' : num(l.targetDays).toFixed(1)}</td>
                <td className="py-1 text-end tabular-nums">{amount(l.currentBalance, cur)} → {amount(l.targetBalance, cur)}</td>
                <td className={cn('py-1 text-end tabular-nums', changeTone(l.released))}>{signed(l.released, cur)}</td>
              </tr>
            ))}
              <tr className="border-t font-medium"><td className="py-1">{tx('Total')}</td><td /><td /><td className={cn('py-1 text-end tabular-nums', changeTone(r.released))}>{signed(r.released, cur)}</td></tr>
            </tbody>
          </table>
        </Panel>
        <Panel title={tx('Cash released, month by month')}>
          <TrendChart kind="line" data={chart} series={[{ key: 'cumulative', label: tx('Released so far') }]} format={(n) => compactMoney(n, cur ?? undefined)} />
        </Panel>
      </div>
      <Panel title={tx('Who owes and whom we owe')} hint={tx('Open documents by days past due.')}>
        <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
          <AgingBars title={tx('Receivables')} aging={r.receivablesAging} currency={cur} />
          <AgingBars title={tx('Payables')} aging={r.payablesAging} currency={cur} />
        </div>
      </Panel>
    </div>
  );
}

// ------------------------------------------------------------------------------------------------ expansion

export const PROJECT_TYPES: ProjectType[] = ['branch', 'warehouse', 'hire', 'equipment', 'product', 'market', 'other'];

export function projectTypeLabel(t: ProjectType): string {
  switch (t) {
    case 'branch': return tx('New branch');
    case 'warehouse': return tx('New warehouse');
    case 'hire': return tx('New staff');
    case 'equipment': return tx('Equipment');
    case 'product': return tx('New product line');
    case 'market': return tx('New market');
    default: return tx('Other investment');
  }
}

export function ExpansionEditor({ value, onChange, disabled }: { value: ExpansionAssumptions; onChange: (v: ExpansionAssumptions) => void; disabled: boolean }) {
  const set = (k: keyof ExpansionAssumptions, int = false) => (v: string) => onChange({ ...value, [k]: int ? intOrNull(v) : textOrNull(v) });
  return (
    <div className="space-y-3">
      <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
        <label className="text-xs"><span className="text-muted-foreground">{tx('Kind')}</span>
          <NativeSelect className="w-full" label={tx('Kind')} value={value.type} disabled={disabled} onChange={(v) => onChange({ ...value, type: v as ProjectType })}>
            {PROJECT_TYPES.map((t) => <option key={t} value={t}>{projectTypeLabel(t)}</option>)}
          </NativeSelect></label>
        <Field className="col-span-2" label={tx('What it is')} value={value.label} disabled={disabled} onChange={(v) => onChange({ ...value, label: v })} />
        <Field label={tx('Investment')} value={value.investment} disabled={disabled} onChange={set('investment')} />
        <Field label={tx('Paid in month')} type="int" value={value.investmentMonth ?? 1} disabled={disabled} onChange={set('investmentMonth', true)} />
        <Field label={tx('Months appraised')} type="int" value={value.horizonMonths ?? 60} disabled={disabled} onChange={set('horizonMonths', true)} />
      </div>
      <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
        <Field label={tx('Revenue a month at full speed')} value={value.monthlyRevenue} disabled={disabled} onChange={set('monthlyRevenue')} />
        <Field label={tx('Gross margin (%)')} value={value.grossMarginPct} disabled={disabled} onChange={set('grossMarginPct')} />
        <Field label={tx('Fixed costs a month')} value={value.monthlyFixedCost} disabled={disabled} onChange={set('monthlyFixedCost')} />
        <Field label={tx('Opens in month')} type="int" value={value.startMonth ?? 1} disabled={disabled} onChange={set('startMonth', true)} />
        <Field label={tx('Months to full speed')} type="int" value={value.rampMonths ?? 6} disabled={disabled} onChange={set('rampMonths', true)} />
        <Field label={tx('First month (% of full speed)')} value={value.rampStartPct ?? 0} disabled={disabled} onChange={set('rampStartPct')} />
        <Field label={tx('Growth a year after that (%)')} value={value.growthPct} disabled={disabled} onChange={set('growthPct')} />
        <Field label={tx('Money tied up (% of a month\'s revenue)')} hint={tx('Stock and receivables; given back at the end')} value={value.workingCapitalPct} disabled={disabled} onChange={set('workingCapitalPct')} />
        <Field label={tx('Value left at the end')} value={value.residualValue} disabled={disabled} onChange={set('residualValue')} />
        <Field label={tx('Discount rate a year (%)')} hint={tx('Empty: the company setting')} value={value.discountRatePct} disabled={disabled} onChange={set('discountRatePct')} />
      </div>
    </div>
  );
}

export function ExpansionResultView({ r }: { r: ExpansionResult }) {
  const cur = r.currency;
  const x = r.metrics;
  const chart = r.months.map((m) => ({ label: `${tx('M')}${m.index}`, profit: num(m.profit), cumulative: num(m.cumulative) }));
  const monthText = (i: number | null) => (i == null ? tx('not within the horizon') : `${tx('month')} ${i} (${monthLabel(r.months[i - 1]?.month)})`);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
        <Pill tone="warn">{tx('Simulated')}</Pill>
        <span>{`${projectTypeLabel(r.type)} · ${r.label} · ${r.horizonMonths} ${tx('months')} · ${tx('before tax')}`}</span>
      </div>
      <Warnings codes={r.warnings} />
      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        <KpiCard label={tx('Net present value')} value={amount(x.npv, cur)} sub={`${tx('at')} ${pct(x.discountRatePct)} ${tx('a year')}`} />
        <KpiCard label={tx('Payback')} value={x.paybackMonth == null ? '—' : `${x.paybackMonth} ${tx('months')}`} sub={monthText(x.paybackMonth)} />
        <KpiCard label={tx('Break-even')} value={x.breakEvenMonth == null ? '—' : `${tx('month')} ${x.breakEvenMonth}`} sub={`${tx('Profit a month at full speed')} ${amount(x.fullMonthProfit, cur)}`} />
        <KpiCard label={tx('Largest cash need')} value={amount(x.maxCashNeed, cur)} sub={`${tx('Return on investment')} ${pct(x.roiPct)} · ${tx('IRR')} ${pct(x.irrPct)}`} />
      </div>
      <Panel title={tx('Profit a month and cash so far')} hint={tx('Simulated figures from your assumptions.')}>
        <TrendChart kind="line" data={chart} series={[{ key: 'profit', label: tx('Profit a month') }, { key: 'cumulative', label: tx('Cash so far') }]} format={(n) => compactMoney(n, cur ?? undefined)} />
      </Panel>
      <Panel title={tx('Whole period')}>
        <dl className="grid grid-cols-2 gap-2 text-sm sm:grid-cols-4">
          <div><dt className="text-xs text-muted-foreground">{tx('Revenue')}</dt><dd className="tabular-nums">{amount(x.totalRevenue, cur)}</dd></div>
          <div><dt className="text-xs text-muted-foreground">{tx('Profit')}</dt><dd className="tabular-nums">{amount(x.totalProfit, cur)}</dd></div>
          <div><dt className="text-xs text-muted-foreground">{tx('Investment')}</dt><dd className="tabular-nums">{amount(x.investment, cur)}</dd></div>
          <div><dt className="text-xs text-muted-foreground">{tx('Net cash')}</dt><dd className={cn('tabular-nums', changeTone(x.netCash))}>{signed(x.netCash, cur)}</dd></div>
        </dl>
      </Panel>
    </div>
  );
}
