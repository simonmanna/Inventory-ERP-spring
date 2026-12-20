import type { Scorecard } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { periodLabel } from './perf-format';

/** Names of the periods behind the three earlier figures. */
export interface PerfPeriods {
  previous: string;
  lastYear: string;
  average: string;
}

export function comparedPeriods(s: Pick<Scorecard, 'periodType' | 'comparedWith'>): PerfPeriods {
  const name = (p: { start: string; end: string }) => periodLabel(s.periodType, p.start, p.end);
  const { previous, lastYear, averageFrom } = s.comparedWith;
  return { previous: name(previous), lastYear: name(lastYear), average: tx('{{first}} to {{last}}', { first: name(averageFrom), last: name(previous) }) };
}
