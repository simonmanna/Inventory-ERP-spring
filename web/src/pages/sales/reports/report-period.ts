import { tx } from '@/lib/i18n/tx';
import type { ReportParams } from '@/features/sales/report-center-api';
import { addDays, companyClock, localDay } from '@/lib/dates';

// ------------------------------------------------------------------ periods

export const PERIODS: Array<[string, string]> = [
  ['today', tx('Today')], ['this_week', tx('This week')], ['this_month', tx('This month')], ['last_month', tx('Last month')],
  ['this_quarter', tx('This quarter')], ['last_quarter', tx('Last quarter')], ['this_year', tx('This year')],
  ['last_year', tx('Last year')], ['last_12_months', tx('Last 12 months')], ['custom', tx('Custom range')],
];

/** The report pages' choices: {@link PERIODS} and the short ones people ask for every day. */
export const REPORT_PERIODS: Array<[string, string]> = [
  ['today', tx('Today')], ['yesterday', tx('Yesterday')], ['this_week', tx('This week')], ['last_week', tx('Last week')],
  ['last_7_days', tx('Last 7 days')], ['this_month', tx('This month')], ['last_month', tx('Last month')],
  ['last_30_days', tx('Last 30 days')], ['this_quarter', tx('This quarter')], ['last_quarter', tx('Last quarter')],
  ['this_year', tx('This year')], ['last_year', tx('Last year')], ['last_12_months', tx('Last 12 months')],
  ['custom', tx('Custom range')],
];

export const DEFAULT_PERIOD = 'this_year';

export function periodRange(p: string): [string, string] | null {
  const t = companyClock();
  const y = t.getFullYear();
  const m = t.getMonth();
  const q = Math.floor(m / 3) * 3;
  const today = localDay(t);
  const monday = addDays(today, -((t.getDay() + 6) % 7));
  switch (p) {
    case 'today': return [today, today];
    case 'yesterday': return [addDays(today, -1), addDays(today, -1)];
    case 'this_week': return [monday, today];
    case 'last_week': return [addDays(monday, -7), addDays(monday, -1)];
    case 'last_7_days': return [addDays(today, -6), today];
    case 'last_30_days': return [addDays(today, -29), today];
    case 'this_month': return [localDay(new Date(y, m, 1)), today];
    case 'last_month': return [localDay(new Date(y, m - 1, 1)), localDay(new Date(y, m, 0))];
    case 'this_quarter': return [localDay(new Date(y, q, 1)), today];
    case 'last_quarter': return [localDay(new Date(y, q - 3, 1)), localDay(new Date(y, q, 0))];
    case 'this_year': return [localDay(new Date(y, 0, 1)), today];
    case 'last_year': return [localDay(new Date(y - 1, 0, 1)), localDay(new Date(y - 1, 11, 31))];
    case 'last_12_months': return [localDay(new Date(y, m - 11, 1)), today];
    default: return null;
  }
}

/** A calendar day a report can start or end on; half-typed years ("0002-01-01") are not one. */
export function isDay(v: string | undefined): v is string {
  if (!v || !/^\d{4}-\d{2}-\d{2}$/.test(v) || v < '2000-01-01' || v > '2100-12-31') return false;
  const d = new Date(`${v}T00:00:00Z`);
  return !Number.isNaN(d.getTime()) && d.toISOString().startsWith(v);
}

/** The preset of an address: dates without a preset are a custom range, an unknown preset is the page's `usual` one. */
export function periodOf(state: ReportParams, usual = DEFAULT_PERIOD): string {
  if (state.period && (state.period === 'custom' || periodRange(state.period))) return state.period;
  return !state.period && (state.from || state.to) ? 'custom' : usual;
}

/** The days an address asks for. A custom range that is incomplete or reversed falls back to the usual period. */
export function rangeOf(state: ReportParams, usual = DEFAULT_PERIOD): [string, string] {
  const p = periodOf(state, usual);
  if (p !== 'custom') return periodRange(p) as [string, string];
  return isDay(state.from) && isDay(state.to) && state.from <= state.to ? [state.from, state.to] : periodRange(usual) as [string, string];
}

const PAGE_ONLY = ['r', 'period', 'view', 'from', 'to'];

/** Request parameters from the page's URL state (period preset resolved to dates; UI-only keys dropped). */
export function requestParams(state: ReportParams): ReportParams {
  const out: ReportParams = {};
  for (const [k, v] of Object.entries(state)) {
    if (v && !PAGE_ONLY.includes(k)) out[k] = v;
  }
  [out.from, out.to] = rangeOf(state);
  return out;
}
