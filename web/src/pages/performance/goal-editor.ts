import type { ExistingTarget, FilterKey, Goal, GoalForm, Kpi, PeriodType } from '@/features/performance/api';

/** One goal while it is being written; texts as typed, names beside the ids for the pickers. */
export interface GoalDraft {
  key: string;
  id?: string;
  kpi: Pick<Kpi, 'id' | 'name' | 'unit' | 'unitLabel' | 'method' | 'lowerIsBetter' | 'automatic'>;
  scope: 'people' | 'company';
  filters: Partial<Record<FilterKey, { id: string; name: string }>>;
  expectation: string;
  target: string;
  weight: string;
  /** Nobody types it in: it adds up the goals handed down from it (LIF-10). */
  rollUp: boolean;
  /** The sales target or budget the target was copied from. */
  source: ExistingTarget | null;
}

const PERIODS: PeriodType[] = ['week', 'month', 'quarter', 'year'];

/** A KPI is refused on a period shorter than its own (KPI-11). */
export const fits = (kpi: Pick<Kpi, 'minPeriod'>, period: PeriodType) => PERIODS.indexOf(period) >= PERIODS.indexOf(kpi.minPeriod);

let next = 0;

export function draftOf(kpi: Kpi, level: string): GoalDraft {
  const people = level !== 'company' && kpi.scopes.includes('people');
  return {
    key: `new-${++next}`,
    kpi,
    scope: people ? 'people' : 'company',
    filters: {},
    expectation: '',
    target: kpi.defaultTarget === null ? '' : String(kpi.defaultTarget),
    weight: kpi.defaultWeight === null ? '' : String(kpi.defaultWeight),
    rollUp: false,
    source: null,
  };
}

export const draftFrom = (g: Goal): GoalDraft => ({
  key: g.id,
  id: g.id,
  kpi: { id: g.kpiId, name: g.name, unit: g.unit, unitLabel: g.unitLabel, method: g.method, lowerIsBetter: g.lowerIsBetter, automatic: g.automatic },
  scope: g.scope,
  filters: Object.fromEntries(g.filters.map((f) => [f.key, { id: f.id, name: f.name ?? '' }])),
  expectation: g.expectation ?? '',
  target: g.target === null ? '' : String(g.target),
  weight: g.weight === null ? '' : String(g.weight),
  rollUp: !!g.rollUp,
  source: g.source ? { kind: g.source.kind, id: g.source.id, name: g.source.name, amount: g.source.amount } : null,
});

/** A copied target with its source, and a typed one without: another number has no source any more (LIF-11). */
export const copied = (from: ExistingTarget): Pick<GoalDraft, 'target' | 'source'> => ({ target: String(from.amount), source: from });

export const typedTarget = (g: GoalDraft, target: string): Pick<GoalDraft, 'target' | 'source'> => ({
  target, source: g.source && isNumber(target) && Number(numberText(target)) === g.source.amount ? g.source : null,
});

/** "1 250,5" and "1,250.5" are typed often; only digits, a sign and one decimal point are sent. */
export function numberText(typed: string): string | null {
  const t = typed.replace(/[\s\u00a0']/g, '');
  if (!t) return null;
  const plain = t.includes(',') && !t.includes('.') && /,\d{1,2}$/.test(t) ? t.replace(',', '.') : t.replace(/,/g, '');
  return /^[-+]?\d+(\.\d+)?$/.test(plain) ? plain : typed.trim();
}

export const isNumber = (typed: string) => {
  const t = numberText(typed);
  return t !== null && /^[-+]?\d+(\.\d+)?$/.test(t);
};

export const formOf = (g: GoalDraft): GoalForm => ({
  ...(g.id ? { id: g.id } : {}),
  kpiId: g.kpi.id,
  scope: g.scope,
  filters: Object.fromEntries(Object.entries(g.filters).map(([k, v]) => [k, v.id])),
  expectation: g.expectation.trim() || null,
  target: numberText(g.target),
  weight: numberText(g.weight),
  rollUp: g.rollUp,
  source: g.source && { kind: g.source.kind, id: g.source.id },
});

/** 33.33, 33.33 and 33.34: the last goal takes the remainder (CAL-4). */
export function equalWeights(n: number): string[] {
  const each = Math.floor(10000 / n);
  return Array.from({ length: n }, (_, i) => ((i < n - 1 ? each : 10000 - each * (n - 1)) / 100).toString());
}

/** In hundredths, so 33.33 + 33.33 + 33.34 is exactly 100. */
export function totalWeight(goals: Pick<GoalDraft, 'weight'>[]): number {
  return goals.reduce((sum, g) => sum + (isNumber(g.weight) ? Math.round(Number(numberText(g.weight)) * 100) : 0), 0) / 100;
}

/** What still stops the scorecard from being submitted; the server checks the same and more. */
export function openPoints(goals: GoalDraft[]): { noGoals: boolean; noTarget: string[]; noWeight: string[]; total: number } {
  return {
    noGoals: goals.length === 0,
    noTarget: goals.filter((g) => !isNumber(g.target)).map((g) => g.kpi.name),
    noWeight: goals.filter((g) => !isNumber(g.weight) || Number(numberText(g.weight)) <= 0).map((g) => g.kpi.name),
    total: totalWeight(goals),
  };
}
