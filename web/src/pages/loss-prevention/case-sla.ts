import type { LpCase } from '@/features/loss-prevention/api';

export type SlaState = 'none' | 'acknowledged' | 'due' | 'due_soon' | 'overdue' | 'closed';

/** Where a case stands against its acknowledgement SLA (AI-2). `due_soon` = less than an hour left. */
export function slaState(c: Pick<LpCase, 'state' | 'acknowledgedAt' | 'dueAt'>, now = Date.now()): SlaState {
  if (c.state === 'closed') return 'closed';
  if (c.acknowledgedAt) return 'acknowledged';
  if (!c.dueAt) return 'none';
  const left = new Date(c.dueAt).getTime() - now;
  if (left < 0) return 'overdue';
  return left < 3_600_000 ? 'due_soon' : 'due';
}

/** Hours and minutes, e.g. "3 h 05 min"; "<1 min" below a minute. */
export function duration(ms: number): string {
  const m = Math.floor(Math.abs(ms) / 60_000);
  if (m < 1) return '<1 min';
  const h = Math.floor(m / 60);
  return h > 0 ? `${h} h ${String(m % 60).padStart(2, '0')} min` : `${m} min`;
}

/** The query string a case deep link carries: `?tab=cases&case=<id>`. */
export function caseLink(id: string): string {
  return `/ai-operations?tab=cases&case=${encodeURIComponent(id)}`;
}
