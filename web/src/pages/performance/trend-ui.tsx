import { AlertTriangle, Minus, TrendingDown, TrendingUp, type LucideIcon } from 'lucide-react';
import { StatusPill, type Tone } from '@/components/list';
import type { PeriodType, Trend, TrendPeriod } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { percent, periodLabel } from './perf-format';

/** Parts shared by the two pages about results over time (TRD-4 to TRD-6). */

export type Mark = 'under' | 'improving' | 'declining' | 'steady';

export const MARKS: Record<Mark, { label: string; tone: Tone; icon: LucideIcon; of: (t: Trend) => boolean }> = {
  under: { label: tx('Consistently under target'), tone: 'danger', icon: AlertTriangle, of: (t) => t.consistentlyUnder },
  improving: { label: tx('Improving'), tone: 'success', icon: TrendingUp, of: (t) => t.direction === 'improving' },
  declining: { label: tx('Declining'), tone: 'warning', icon: TrendingDown, of: (t) => t.direction === 'declining' },
  steady: { label: tx('Steady'), tone: 'neutral', icon: Minus, of: (t) => t.direction === 'steady' },
};

export const marksOf = (t: Trend) => (Object.keys(MARKS) as Mark[]).filter((m) => MARKS[m].of(t));

/** Where a row of results is heading, in words. */
export function TrendTags({ trend, className }: { trend: Trend; className?: string }) {
  const marks = marksOf(trend);
  if (!marks.length) return null;
  return (
    <span className={cn('inline-flex flex-wrap gap-1', className)}>
      {marks.map((m) => {
        const { label, tone, icon: Icon } = MARKS[m];
        return <StatusPill key={m} tone={tone} dot={false}><Icon className="h-3 w-3" aria-hidden />{label}</StatusPill>;
      })}
    </span>
  );
}

/** One result of a row. The tint only repeats what the number says: below 100 % or not. */
export function Result({ value, className }: { value: number | null; className?: string }) {
  return (
    <span className={cn('inline-block min-w-14 rounded-md px-1.5 py-1 text-end text-xs font-medium tabular-nums',
      value === null ? 'text-muted-foreground' : value < 100 ? 'bg-rose-500/10 text-rose-800 dark:text-rose-300' : 'bg-emerald-500/10 text-emerald-800 dark:text-emerald-300', className)}>
      {percent(value)}
    </span>
  );
}

/** "+6.0": the mark in front keeps the sign before the number in Arabic too. */
export const points = (v: number | null) =>
  v === null ? '—' : `\u200e${v > 0 ? '+' : ''}${v.toLocaleString(undefined, { minimumFractionDigits: 1, maximumFractionDigits: 1 })}`;

/** The figures behind the mark, in one sentence. */
export function trendText(trend: Trend, results: (number | null)[], periods: TrendPeriod[], type: PeriodType, averaged: number): string | null {
  const at = results.reduce<number>((last, r, i) => (r === null ? last : i), -1);
  if (at < 0) return null;
  const said = { latest: percent(trend.latest), period: periodLabel(type, periods[at].startDate, periods[at].endDate), n: averaged };
  return trend.before === null
    ? tx('{{latest}} in {{period}}. To say where it is heading, the {{n}} periods right before it must be closed too.', said)
    : tx('{{latest}} in {{period}}, {{points}} points against the average of the {{n}} periods before ({{before}}).', {
      ...said, points: points(trend.change), before: percent(trend.before),
    });
}

export const rulesText = (rules: { underPeriods: number; points: number; averaged: number }) =>
  tx('Consistently under target: below 100% in the last {{periods}} closed periods in a row. Improving or declining: at least {{points}} points above or below the average of the {{n}} periods before.', {
    periods: rules.underPeriods, points: rules.points, n: rules.averaged,
  });
