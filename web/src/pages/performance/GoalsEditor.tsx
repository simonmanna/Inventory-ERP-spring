import { useState } from 'react';
import { ArrowDown, ArrowUp, Link2, Plus, Scale, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { Textarea } from '@/components/ui/textarea';
import {
  useExistingTargets, useFilterOptions, useKpis, type FilterKey, type Goal, type Kpi, type Level, type PeriodType, type Scorecard,
} from '@/features/performance/api';
import { Field, selectClass } from '@/pages/hr/hr-ui';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { copied, draftOf, equalWeights, fits, openPoints, typedTarget, type GoalDraft } from './goal-editor';
import { FILTER_LABEL, METHOD_LABEL, PERIOD_LABEL, SOURCE_LABEL, UNIT_LABEL, areaLabel, figure, periodLabel } from './perf-format';
import { comparedPeriods, type PerfPeriods } from './perf-periods';
import { EarlierFigures, Note } from './perf-ui';

/** Why a KPI cannot be chosen here, or null. */
function refusal(kpi: Kpi, period: PeriodType): string | null {
  if (kpi.closed) return kpi.closed;
  if (!kpi.allowed) return tx('You may not open the report behind this figure');
  if (!fits(kpi, period)) return tx('Needs at least one period of: {{period}}', { period: PERIOD_LABEL[kpi.minPeriod] });
  return null;
}

/** The goals of one scorecard: choose a KPI, what it measures, the target and the weight. */
export function GoalsEditor({ level, ownerId, periodType, date, goals, onChange, saved }: {
  level: Level;
  /** Missing until somebody is chosen. */
  ownerId?: string;
  periodType: PeriodType;
  /** Any day of the period. */
  date: string;
  goals: GoalDraft[];
  onChange: (goals: GoalDraft[]) => void;
  /** The stored scorecard: earlier figures are known for its goals. */
  saved?: Scorecard;
}) {
  const library = useKpis({ isActive: true, pageSize: 200 });
  const kpis = library.data?.data ?? [];
  const put = (key: string, patch: Partial<GoalDraft>) => onChange(goals.map((g) => (g.key === key ? { ...g, ...patch } : g)));
  const move = (from: number, to: number) => {
    const out = [...goals];
    out.splice(to, 0, ...out.splice(from, 1));
    onChange(out);
  };
  const points = openPoints(goals);
  return (
    <section className="space-y-3" aria-label={tx('Goals')}>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-base font-semibold">{tx('Goals')}</h2>
        <div className="flex flex-wrap items-center gap-2">
          <span className={cn('text-sm tabular-nums', goals.length && points.total !== 100 ? 'text-amber-700 dark:text-amber-400' : 'text-muted-foreground')}>
            {tx('Weights: {{n}} of 100', { n: points.total.toLocaleString() })}
          </span>
          <Button type="button" size="sm" variant="outline" disabled={!goals.length}
            onClick={() => { const w = equalWeights(goals.length); onChange(goals.map((g, i) => ({ ...g, weight: w[i] }))); }}>
            <Scale className="me-1.5 h-4 w-4" />{tx('Equal weights')}
          </Button>
        </div>
      </div>
      <ol className="space-y-3">
        {goals.map((g, i) => (
          <li key={g.key}>
            <GoalCard goal={g} kpi={kpis.find((k) => k.id === g.kpi.id)} level={level} ownerId={ownerId} periodType={periodType} date={date}
              first={i === 0} last={i === goals.length - 1}
              onPut={(patch) => put(g.key, patch)} onUp={() => move(i, i - 1)} onDown={() => move(i, i + 1)}
              onRemove={() => onChange(goals.filter((x) => x.key !== g.key))}
              stored={saved?.goals.find((x) => x.id === g.id)} periods={saved && comparedPeriods(saved)} />
          </li>
        ))}
      </ol>
      <div className="flex items-center gap-2 rounded-xl border border-dashed p-3">
        <Plus className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden />
        <SearchableSelect value="" placeholder={tx('Add a goal: choose a KPI')} searchPlaceholder={tx('Search KPIs…')} loading={library.isLoading} wrap
          options={kpis.map((k) => {
            const why = refusal(k, periodType);
            return {
              value: k.id, label: tx(k.name), disabled: !!why, keywords: `${k.code} ${k.name} ${areaLabel(k.area)}`,
              hint: why ?? `${areaLabel(k.area)} · ${METHOD_LABEL[k.method]} · ${k.automatic ? tx('automatic') : tx('typed in')}`,
            };
          })}
          onValueChange={(id) => { const k = kpis.find((x) => x.id === id); if (k) onChange([...goals, draftOf(k, level)]); }} />
      </div>
      {library.isError && <p role="alert" className="text-sm text-destructive">{tx('The KPIs could not be loaded.')}</p>}
    </section>
  );
}

function GoalCard({ goal, kpi, level, ownerId, periodType, date, first, last, stored, periods, onPut, onUp, onDown, onRemove }: {
  goal: GoalDraft;
  kpi: Kpi | undefined;
  level: Level;
  ownerId: string | undefined;
  periodType: PeriodType;
  date: string;
  first: boolean;
  last: boolean;
  stored: Goal | undefined;
  periods: PerfPeriods | undefined;
  onPut: (patch: Partial<GoalDraft>) => void;
  onUp: () => void;
  onDown: () => void;
  onRemove: () => void;
}) {
  const [more, setMore] = useState(!!goal.expectation);
  const id = `goal-${goal.key}`;
  const filters = kpi?.filters ?? (Object.keys(goal.filters) as FilterKey[]);
  const unit = goal.kpi.unit === 'other' ? goal.kpi.unitLabel || UNIT_LABEL.other : UNIT_LABEL[goal.kpi.unit];
  const choice = level !== 'company' && (kpi?.scopes.length ?? 0) > 1;
  return (
    <div className="space-y-3 rounded-xl border bg-card p-4 shadow-sm">
      <div className="flex items-start justify-between gap-2">
        <div className="min-w-0">
          <div className="font-medium">{tx(goal.kpi.name)}</div>
          <div className="text-xs text-muted-foreground">
            {[METHOD_LABEL[goal.kpi.method], unit, goal.kpi.lowerIsBetter ? tx('lower is better') : tx('higher is better')].join(' · ')}
          </div>
        </div>
        <div className="flex shrink-0">
          <Button type="button" variant="ghost" size="icon" className="h-8 w-8" disabled={first} aria-label={tx('Move up')} onClick={onUp}><ArrowUp className="h-4 w-4" /></Button>
          <Button type="button" variant="ghost" size="icon" className="h-8 w-8" disabled={last} aria-label={tx('Move down')} onClick={onDown}><ArrowDown className="h-4 w-4" /></Button>
          <Button type="button" variant="ghost" size="icon" className="h-8 w-8 text-destructive" aria-label={tx('Remove goal')} onClick={onRemove}><Trash2 className="h-4 w-4" /></Button>
        </div>
      </div>
      <div className="grid items-start gap-3 sm:grid-cols-2 lg:grid-cols-4">
        <Field label={`${tx('Target')} (${unit})`} htmlFor={`${id}-target`}>
          <Input id={`${id}-target`} inputMode="decimal" value={goal.target} onChange={(e) => onPut(typedTarget(goal, e.target.value))} />
        </Field>
        <Field label={tx('Weight in %')} htmlFor={`${id}-weight`}>
          <Input id={`${id}-weight`} inputMode="decimal" value={goal.weight} onChange={(e) => onPut({ weight: e.target.value })} />
        </Field>
        <Field label={tx('Measures')} htmlFor={`${id}-scope`}>
          {choice ? (
            <select id={`${id}-scope`} className={selectClass} value={goal.scope} onChange={(e) => onPut({ scope: e.target.value as GoalDraft['scope'] })}>
              <option value="people">{level === 'employee' ? tx('This person’s own results') : tx('Results of the own people')}</option>
              <option value="company">{tx('Whole company')}</option>
            </select>
          ) : (
            <span id={`${id}-scope`} className="flex h-9 items-center text-sm">
              {goal.scope === 'company' ? tx('Whole company') : level === 'employee' ? tx('This person’s own results') : tx('Results of the own people')}
            </span>
          )}
        </Field>
        {filters.map((f) => (
          <FilterField key={f} filter={f} required={!!kpi?.requiredFilters.includes(f)} value={goal.filters[f]}
            onPick={(v) => {
              const { [f]: _, ...rest } = goal.filters;
              onPut({ filters: v ? { ...rest, [f]: v } : rest });
            }} />
        ))}
      </div>
      {goal.kpi.automatic && (level === 'company' || ownerId) && (
        <CopiedTarget goal={goal} stored={stored} level={level} ownerId={ownerId} periodType={periodType} date={date} onPut={onPut} />
      )}
      {!goal.kpi.automatic && level !== 'employee' && (
        <label className="flex items-start gap-2 text-sm">
          <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={goal.rollUp} onChange={(e) => onPut({ rollUp: e.target.checked })} />
          <span>{tx('Add up the figures of the goals handed down from this one')}
            <span className="block text-xs text-muted-foreground">{tx('Nobody types figures in here then.')}</span>
          </span>
        </label>
      )}
      {stored?.handedDownFrom && (
        <p className="text-xs text-muted-foreground">{tx('Handed down from {{name}}', { name: stored.handedDownFrom.owner })}</p>
      )}
      {goal.kpi.unit === 'number' && goal.kpi.method === 'sum' && filters.includes('productCategoryId') && !goal.filters.productCategoryId && (
        <Note>{tx('Units are counted in each product’s base unit. Choose a product category if pieces, kilograms and litres would be added together.')}</Note>
      )}
      {stored && periods && <EarlierFigures goal={stored} comparison={stored.comparison} periods={periods} />}
      {more ? (
        <div className="grid gap-1.5">
          <Label htmlFor={`${id}-expectation`}>{tx('Expected outcome')}</Label>
          <Textarea id={`${id}-expectation`} rows={2} maxLength={2000} value={goal.expectation} onChange={(e) => onPut({ expectation: e.target.value })} />
        </div>
      ) : (
        <button type="button" className="text-sm text-primary hover:underline" onClick={() => setMore(true)}>{tx('Describe the expected outcome')}</button>
      )}
    </div>
  );
}

/** Targets the company already has: one click copies the number, and a later change of it is shown (LIF-11). */
function CopiedTarget({ goal, stored, level, ownerId, periodType, date, onPut }: {
  goal: GoalDraft; stored: Goal | undefined; level: Level; ownerId: string | undefined; periodType: PeriodType; date: string;
  onPut: (patch: Partial<GoalDraft>) => void;
}) {
  const found = useExistingTargets({
    level, ownerId: level === 'company' ? undefined : ownerId, periodType, date, kpiId: goal.kpi.id, scope: goal.scope,
    filters: Object.fromEntries(Object.entries(goal.filters).map(([k, v]) => [k, v.id])),
  }, true);
  const source = goal.source;
  const changed = source && stored?.source?.kind === source.kind && stored.source.id === source.id ? stored.source : null;
  const offers = (found.data ?? []).filter((o) => !(source && o.kind === source.kind && o.id === source.id && o.amount === source.amount));
  if (!source && !offers.length) return null;
  return (
    <div className="space-y-1.5 text-sm">
      {source && (
        <p className="flex items-center gap-1.5 text-xs text-muted-foreground">
          <Link2 className="h-3.5 w-3.5 shrink-0" aria-hidden />{tx('Copied from: {{source}}', { source: sourceName(source) })}
        </p>
      )}
      {changed?.gone && <Note tone="warning">{tx('It does not exist any more.')}</Note>}
      {changed && changed.now !== null && <Note tone="warning">{tx('It says {{amount}} now. The target here stays as it was copied.', { amount: figure(changed.now, goal.kpi) })}</Note>}
      {offers.map((o) => (
        <Button key={`${o.kind}-${o.id}`} type="button" size="sm" variant="outline" className="h-auto min-h-8 whitespace-normal text-start" onClick={() => onPut(copied(o))}>
          <Link2 className="me-1.5 h-4 w-4 shrink-0" aria-hidden />{tx('Use {{source}}: {{amount}}', { source: sourceName(o), amount: figure(o.amount, goal.kpi) })}
        </Button>
      ))}
    </div>
  );
}

const sourceName = (s: { kind: keyof typeof SOURCE_LABEL; name: string | null }) => [SOURCE_LABEL[s.kind], s.name].filter(Boolean).join(' ');

function FilterField({ filter, required, value, onPick }: {
  filter: FilterKey;
  required: boolean;
  value: { id: string; name: string } | undefined;
  onPick: (v: { id: string; name: string } | null) => void;
}) {
  const [search, setSearch] = useState('');
  const [open, setOpen] = useState(false);
  const found = useFilterOptions(filter, search.trim(), open);
  const rows = found.data ?? [];
  return (
    <Field label={required ? `${FILTER_LABEL[filter]} *` : FILTER_LABEL[filter]}>
      <SearchableSelect value={value?.id ?? ''} selectedLabel={value?.name} onQueryChange={setSearch} onOpenChange={setOpen} loading={found.isFetching}
        options={rows.map((o) => ({ value: o.id, label: o.name, code: o.code ?? undefined }))}
        placeholder={required ? tx('Choose…') : tx('All')} searchPlaceholder={tx('Search…')} clearLabel={required ? undefined : tx('All')}
        onValueChange={(id) => { const o = rows.find((x) => x.id === id); onPick(o ? { id: o.id, name: o.name } : null); }} />
    </Field>
  );
}

/** What is missing for a submission, in plain words. */
export function OpenPoints({ goals }: { goals: GoalDraft[] }) {
  const p = openPoints(goals);
  const lines = [
    p.noGoals && tx('Add at least one goal.'),
    p.noTarget.length > 0 && tx('Without a target: {{names}}', { names: p.noTarget.map((n) => tx(n)).join(', ') }),
    p.noWeight.length > 0 && tx('Without a weight: {{names}}', { names: p.noWeight.map((n) => tx(n)).join(', ') }),
    !p.noGoals && p.total !== 100 && tx('The weights total {{n}}, they must total 100.', { n: p.total.toLocaleString() }),
  ].filter(Boolean) as string[];
  if (!lines.length) return null;
  return (
    <Note tone="warning">
      <p className="font-medium">{tx('Before you can submit:')}</p>
      <ul className="list-disc ps-4">{lines.map((l) => <li key={l}>{l}</li>)}</ul>
    </Note>
  );
}

export const readyToSubmit = (goals: GoalDraft[]) => {
  const p = openPoints(goals);
  return !p.noGoals && !p.noTarget.length && !p.noWeight.length && p.total === 100;
};

export const periodOf = (s: Pick<Scorecard, 'periodType' | 'startDate' | 'endDate'>) => periodLabel(s.periodType, s.startDate, s.endDate);
