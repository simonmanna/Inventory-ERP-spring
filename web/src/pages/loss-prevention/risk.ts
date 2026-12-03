import type { RiskLevel } from '@/features/loss-prevention/api';

/** Labels of the metrics an investigation priority is made of (AI-1). */
export const METRIC_LABELS: Record<string, string> = {
  voids: 'Voids', removals: 'Lines removed', refunds: 'Refunds', noSales: 'No-sale openings',
  discounts: 'Discounted sales', reprints: 'Reprints',
};

export const LEVEL_LABELS: Record<RiskLevel, string> = {
  high: 'High priority', medium: 'Medium priority', low: 'Low priority', insufficient_data: 'Not enough sales',
};

/** Rate per 100 sales, one decimal; '–' when absent. */
export function per100(rate: string | undefined | null): string {
  if (rate == null) return '–';
  const n = Number(rate);
  return Number.isFinite(n) ? (n * 100).toFixed(1) : '–';
}

/** Precision as a whole percent, or '–' before any case was adjudicated. */
export function percent(p: string | null | undefined): string {
  if (p == null) return '–';
  const n = Number(p);
  return Number.isFinite(n) ? `${Math.round(n * 100)} %` : '–';
}

/** Seconds as "m:ss" (AI-5 service times); "–" when missing. */
export function minutes(seconds: string | null | undefined): string {
  if (seconds == null) return '–';
  const s = Math.round(Number(seconds));
  if (!Number.isFinite(s)) return '–';
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
}
