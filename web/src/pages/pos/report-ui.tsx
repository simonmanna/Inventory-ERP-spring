/** The shared look of the POS reports: figures, charts and what stands there while a report loads. */
import React, { Suspense } from 'react';
import type { LucideIcon } from 'lucide-react';
import { Skeleton } from '@/components/ui/skeleton';
import type { ReportSeries } from '@/features/sales/report-center-api';
import { cn } from '@/lib/utils';
import { converted, convertedTo, moneyText, reportCur } from './report-currency';

const LazyChart = React.lazy(() => import('@/pages/sales/reports/ReportChart').then((m) => ({ default: m.ReportChart })));

/** Money of the company for display, in the currency of the report and with the decimals that has. */
export const fmt = (n: number | string | null | undefined) => moneyText(converted(n), reportCur(), convertedTo()?.decimals);

/** Money for CSV, in the currency of the report: a plain 2-dp number, no currency prefix, no thousands separators. */
export const num = (n: number | string | null | undefined) => converted(n).toFixed(2);

/** A quantity for CSV. */
export const qtyNum = (n: number | string | null | undefined) => Number(n || 0).toFixed(2);

export type Tone = 'neutral' | 'info' | 'success' | 'warning' | 'danger' | 'accent';

const TONES: Record<Tone, string> = {
  neutral: 'bg-slate-100 text-slate-600 dark:bg-slate-500/15 dark:text-slate-300',
  info: 'bg-sky-100 text-sky-700 dark:bg-sky-500/15 dark:text-sky-300',
  success: 'bg-emerald-100 text-emerald-700 dark:bg-emerald-500/15 dark:text-emerald-300',
  warning: 'bg-amber-100 text-amber-700 dark:bg-amber-500/15 dark:text-amber-300',
  danger: 'bg-rose-100 text-rose-700 dark:bg-rose-500/15 dark:text-rose-300',
  accent: 'bg-violet-100 text-violet-700 dark:bg-violet-500/15 dark:text-violet-300',
};

/** A figure of the report; `accent` marks the one the report is about. */
export const ReportCard: React.FC<{
  title: string; value: string; sub?: React.ReactNode; accent?: boolean; icon?: LucideIcon; tone?: Tone; negative?: boolean;
}> = ({ title, value, sub, accent, icon: Icon, tone, negative }) => (
  <div className={cn('pos-report-kpi', accent && 'accent')}>
    <div className="flex items-center justify-between gap-2">
      <h3>{title}</h3>
      {Icon ? (
        <span className={cn('no-print flex h-5 w-5 shrink-0 items-center justify-center rounded-md', TONES[tone ?? (accent ? 'info' : 'neutral')])}>
          <Icon className="h-3 w-3" aria-hidden="true" />
        </span>
      ) : null}
    </div>
    <div className={cn('big', negative && 'text-rose-600 dark:text-rose-400')}>{value}</div>
    {sub ? <div className="text-xs leading-snug text-muted-foreground">{sub}</div> : null}
  </div>
);

/** A chart of money over the rows of the report. The table below holds the same figures, so on paper only that is printed. */
export const ReportChartCard: React.FC<{
  title: string; note?: string; rows: Array<Record<string, unknown>>; series: ReportSeries[]; kind?: 'bar' | 'hbar' | 'combo';
  height?: number; className?: string;
}> = ({ title, note, rows, series, kind = 'bar', height = 260, className }) => (
  <section className={cn('pos-report-card no-print min-w-0', className)} aria-label={title}>
    <h3>{title}</h3>
    {note ? <p className="mb-2 text-sm text-muted-foreground">{note}</p> : null}
    <Suspense fallback={<Skeleton style={{ height }} />}>
      <LazyChart spec={{ kind, x: 'label', series, stacked: false }} height={height}
        rows={convertedTo() ? rows.map((r) => ({ ...r, ...Object.fromEntries(series.map((s) => [s.key, converted(r[s.key] as number)])) })) : rows}
        columns={series.map((s) => ({ key: s.key, label: s.label, type: 'money' as const }))} />
    </Suspense>
  </section>
);

export const ReportSkeleton: React.FC<{ label: string }> = ({ label }) => (
  <div className="space-y-4" role="status">
    <span className="sr-only">{label}</span>
    <div className="pos-report-grid">
      {[0, 1, 2, 3].map((i) => <Skeleton key={i} className="h-20 rounded-xl" />)}
    </div>
    <Skeleton className="h-72 rounded-xl" />
  </div>
);
