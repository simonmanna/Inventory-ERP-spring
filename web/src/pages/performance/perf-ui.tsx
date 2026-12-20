import type { ReactNode } from 'react';
import { Link } from 'react-router';
import { ChevronLeft, ChevronRight, Info, LineChart } from 'lucide-react';
import { StatusPill, type Tone } from '@/components/list';
import { Button } from '@/components/ui/button';
import type { Comparison, Goal, Level, PeriodType, Progress, ScorecardRow, ScorecardStatus } from '@/features/performance/api';
import { usePeriod } from '@/features/performance/api';
import { dateTime, wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { PERF_TRENDS } from './perf-access';
import {
  PERIOD_LABEL, PROGRESS_BAR, PROGRESS_LABEL, PROGRESS_TONE, STATUS_LABEL, STATUS_TONE, buildsUp, figure, percent, periodLabel,
  ratingNow, signed,
} from './perf-format';

/** Building blocks shared by the performance screens. */

export const StatusTag = ({ status }: { status: ScorecardStatus }) => (
  <StatusPill tone={STATUS_TONE[status]}>{STATUS_LABEL[status]}</StatusPill>
);

export const ProgressTag = ({ progress }: { progress: Progress | null }) =>
  progress ? <StatusPill tone={PROGRESS_TONE[progress]}>{PROGRESS_LABEL[progress]}</StatusPill> : null;

/** The result of a goal whose period is over: it was met or missed, whatever its progress was before. */
export const ResultTag = ({ achievement }: { achievement: number | null }) => (achievement === null
  ? <StatusPill tone="neutral">{tx('No data')}</StatusPill>
  : <StatusPill tone={achievement >= 100 ? 'success' : 'danger'}>{achievement >= 100 ? tx('Met') : tx('Missed')}</StatusPill>);

/**
 * Switch between week, month, quarter and year, and step through them. The server knows where a period begins.
 *
 * @param waiting the page does not know yet which period it shows
 */
export function PeriodPicker({ type, date, waiting, onChange }: {
  type: PeriodType;
  date?: string;
  waiting?: boolean;
  onChange: (type: PeriodType, date?: string) => void;
}) {
  const { data } = usePeriod(type, date);
  const period = waiting ? undefined : data;
  return (
    <div className="flex flex-wrap items-center gap-2">
      <div className="inline-flex rounded-lg border bg-card p-0.5 text-xs" role="group" aria-label={tx('Period')}>
        {(Object.keys(PERIOD_LABEL) as PeriodType[]).map((t) => (
          <button key={t} type="button" aria-pressed={t === type} onClick={() => onChange(t, date)}
            className={cn('rounded-md px-2.5 py-1.5 font-medium transition-colors', t === type ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:bg-accent hover:text-foreground')}>
            {PERIOD_LABEL[t]}
          </button>
        ))}
      </div>
      <div className="inline-flex items-center rounded-lg border bg-card">
        <Button variant="ghost" size="icon" className="h-8 w-8" disabled={!period} aria-label={tx('Previous period')}
          onClick={() => period && onChange(type, period.previous)}>
          <ChevronLeft className="h-4 w-4 rtl:rotate-180" />
        </Button>
        <span className="min-w-32 px-1 text-center text-sm font-medium">
          {period ? periodLabel(period.type, period.start, period.end) : '…'}
        </span>
        <Button variant="ghost" size="icon" className="h-8 w-8" disabled={!period} aria-label={tx('Next period')}
          onClick={() => period && onChange(type, period.next)}>
          <ChevronRight className="h-4 w-4 rtl:rotate-180" />
        </Button>
      </div>
    </div>
  );
}

/**
 * Achievement on a track with a mark at 100 %. The track reaches 150 %, so a beaten target is seen; the number beside it
 * is never cut. Achievement already counts "lower is better", so longer is always better.
 */
export function AchievementBar({ achievement, progress, className }: { achievement: number | null; progress: Progress | null; className?: string }) {
  const width = achievement === null ? 0 : Math.min(100, (achievement / 150) * 100);
  return (
    <div className={cn('flex items-center gap-2', className)}>
      <div className="relative h-2 w-full min-w-16 rounded-full bg-muted" aria-hidden>
        <div className={cn('h-full rounded-full transition-[width] duration-700 motion-reduce:transition-none', PROGRESS_BAR[progress ?? 'no_data'])} style={{ width: `${width}%` }} />
        <span className="absolute -inset-y-0.5 w-0.5 rounded bg-foreground/60" style={{ insetInlineStart: `${100 / 1.5}%` }} />
      </div>
      <span className="w-14 shrink-0 text-end text-sm font-semibold tabular-nums">{percent(achievement)}</span>
    </div>
  );
}

/** To the closed scorecards of the same owner side by side. */
export function CompareLink({ level, ownerId, type }: { level: Level; ownerId: string | null; type: PeriodType }) {
  const has = useAuthStore((s) => s.hasPermission);
  if (!PERF_TRENDS.some((p) => has(p))) return null;
  return (
    <Link to={`/performance/trends/${level}/${ownerId ?? 'company'}?period=${type}`} className="inline-flex items-center gap-1 text-sm text-primary hover:underline">
      <LineChart className="h-4 w-4" aria-hidden />{tx('Compare periods')}
    </Link>
  );
}

/** Overall result and rating of a scorecard, with the reason when it is not complete. */
export function OverallResult({ card, large }: { card: Pick<ScorecardRow, 'overall' | 'basis' | 'rating' | 'ratingScore' | 'status'>; large?: boolean }) {
  return (
    <div>
      <div className={cn('font-semibold tabular-nums', large ? 'text-4xl' : 'text-2xl')}>{percent(card.overall)}</div>
      {card.rating && <div className="text-sm text-muted-foreground">{ratingNow(card)}{card.ratingScore ? ` (${card.ratingScore})` : ''}</div>}
      {card.overall !== null && card.basis !== null && card.basis < 100 && (
        <div className="text-xs text-muted-foreground">{tx('Based on {{n}}% of the weight', { n: card.basis })}</div>
      )}
    </div>
  );
}

/** The period is over: a goal was met or missed and is no longer ahead or behind. */
export const isOver = (status: ScorecardStatus) => status === 'review' || status === 'evaluated' || status === 'closed';

/** How many goals run in which state, "2 on track · 1 behind"; afterwards how many were met and missed. */
export function GoalCounts({ card }: { card: ScorecardRow }) {
  const running = ([[card.ahead, 'ahead'], [card.onTrack, 'on_track'], [card.atRisk, 'at_risk'], [card.behind, 'behind'], [card.noData, 'no_data']] as
    [number | undefined, Progress][]).map(([n, p]): Counted => [n, PROGRESS_TONE[p], PROGRESS_LABEL[p]]);
  const finished: Counted[] = [
    [card.met, 'success', tx('Met')], [card.missed, 'danger', tx('Missed')],
    [(card.goals ?? 0) - (card.met ?? 0) - (card.missed ?? 0), 'neutral', tx('No data')],
  ];
  const shown = (isOver(card.status) ? finished : running).filter(([n]) => n);
  if (!shown.length) return <span className="text-muted-foreground">{tx('{{n}} goals', { n: card.goals ?? 0 })}</span>;
  return (
    <span className="flex flex-wrap gap-1">
      {shown.map(([n, tone, label]) => <StatusPill key={label} tone={tone}>{n} {label}</StatusPill>)}
    </span>
  );
}

type Counted = [number | undefined, Tone, string];

/** One label with its value, as a pair that reads the same on a phone. */
export function Fact({ label, children, hint }: { label: string; children: ReactNode; hint?: string }) {
  return (
    <div className="min-w-0">
      <div className="text-xs text-muted-foreground" title={hint}>{label}</div>
      <div className="break-words text-sm font-medium tabular-nums">{children}</div>
    </div>
  );
}

/** Three earlier figures with the change to now (TRD-1 to TRD-3). */
export function EarlierFigures({ goal, comparison, periods }: {
  goal: Goal;
  comparison: Comparison | null | undefined;
  periods: { previous: string; lastYear: string; average: string };
}) {
  if (!comparison) return null;
  const shown: [string, string, Comparison[keyof Comparison]][] = [
    [tx('Period before'), periods.previous, comparison.previous],
    [tx('A year ago'), periods.lastYear, comparison.lastYear],
    [tx('Average of 3'), periods.average, comparison.average],
  ];
  return (
    <div className="grid grid-cols-3 gap-3 rounded-lg bg-muted/40 p-2.5">
      {shown.map(([label, hint, e]) => {
        const better = e?.change ? (e.change > 0) !== goal.lowerIsBetter : null;
        return (
          <Fact key={label} label={label} hint={hint}>
            {e ? figure(e.actual, goal) : '–'}
            {e && e.change !== null && (
              <span className={cn('ms-1 whitespace-nowrap text-xs font-normal', better === null ? 'text-muted-foreground' : better ? 'text-emerald-700 dark:text-emerald-400' : 'text-rose-700 dark:text-rose-400')}>
                {e.change > 0 ? '+' : ''}{percent(e.change)}
              </span>
            )}
            {e?.origin === 'calculated' && <span className="block text-[11px] font-normal text-muted-foreground">{tx('calculated now')}</span>}
          </Fact>
        );
      })}
    </div>
  );
}

/** Target, actual and how far off; while the period runs also what is expected by now. */
export function GoalFacts({ goal, over }: { goal: Goal; over: boolean }) {
  return (
    <div className="grid grid-cols-2 gap-x-4 gap-y-2 sm:grid-cols-4">
      <Fact label={tx('Target')}>{figure(goal.target, goal)}</Fact>
      <Fact label={tx('Actual')}>{goal.progress === 'no_data' ? tx('No data') : figure(goal.actual, goal)}</Fact>
      {over || !buildsUp(goal) || goal.expected === null
        ? <Fact label={tx('Variance')}><Variance value={goal.variance} good={goal.favourable} goal={goal} /></Fact>
        : (
          <Fact label={tx('Against what is expected by now')} hint={tx('Expected by now: {{v}}', { v: figure(goal.expected, goal) })}>
            <Variance value={goal.expectedVariance} good={goal.expectedFavourable} goal={goal} />
          </Fact>
        )}
      <Fact label={tx('Weight')}>{goal.weight === null ? '—' : `${goal.weight}%`}</Fact>
    </div>
  );
}

function Variance({ value, good, goal }: { value: number | null; good: boolean | null; goal: Goal }) {
  return (
    <span className={good === null || !value ? undefined : good ? 'text-emerald-700 dark:text-emerald-400' : 'text-rose-700 dark:text-rose-400'}>
      {signed(value, goal)}
    </span>
  );
}

/** Until which day the figures run and when they were calculated. */
export function FiguresNote({ card, failed }: { card: Pick<ScorecardRow, 'figuresTo' | 'figuresAt'>; failed?: number }) {
  if (!card.figuresAt) {
    return <p className="text-xs text-muted-foreground">{tx('The figures are calculated once the targets are approved and the period has begun.')}</p>;
  }
  return (
    <p className="text-xs text-muted-foreground">
      {tx('Figures until {{day}}, calculated on {{at}}.', { day: wallDate(card.figuresTo), at: dateTime(card.figuresAt) })}
      {!!failed && <span className="ms-1 font-medium text-amber-700 dark:text-amber-400">{tx('{{n}} could not be updated and show the last known figure.', { n: failed })}</span>}
    </p>
  );
}

export function Note({ children, tone = 'info' }: { children: ReactNode; tone?: 'info' | 'warning' }) {
  return (
    <div className={cn('flex gap-2 rounded-lg border p-3 text-sm', tone === 'warning'
      ? 'border-amber-300 bg-amber-50 text-amber-900 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-200' : 'bg-muted/40 text-muted-foreground')}>
      <Info className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />
      <div className="min-w-0">{children}</div>
    </div>
  );
}
