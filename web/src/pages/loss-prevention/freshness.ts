import type { Freshness, FreshnessState, SourceStatus } from '@/features/loss-prevention/api';

/**
 * The header pill of the overview (AI-0, ADR-S102). It reports what the data is, not only whether the last request
 * worked: a replayed demo or a silent till must never read as "Live".
 */
export type PillState = FreshnessState | 'offline' | 'unknown';

export function pillState(freshness: Freshness | undefined, requestFailed: boolean): PillState {
  if (requestFailed) return 'offline';
  return freshness?.state ?? 'unknown';
}

/** Short source names for the chips: the ERP's own POS, the edge agents, and anything else by its own name. */
export function sourceLabel(source: string, kind: 'pos' | 'edge' | 'external'): string {
  if (kind === 'pos') return 'POS records';
  if (kind === 'edge') return 'Edge cameras';
  return source;
}

const STATUS_ORDER: Record<SourceStatus, number> = { live: 0, recent: 1, stale: 2, replay: 3 };

/** Live sources first, replays last; within a status the most recent event first. */
export function sortSources<T extends { status: SourceStatus; lastOccurredAt: string | null }>(sources: T[]): T[] {
  return [...sources].sort((a, b) => STATUS_ORDER[a.status] - STATUS_ORDER[b.status]
    || (b.lastOccurredAt ?? '').localeCompare(a.lastOccurredAt ?? ''));
}

/** "5 min ago", "3 h ago", "11 days ago"; null for never. */
export function age(iso: string | null, now: number): string | null {
  if (!iso) return null;
  const m = Math.max(0, Math.round((now - new Date(iso).getTime()) / 60_000));
  if (m < 1) return 'just now';
  if (m < 60) return `${m} min ago`;
  const h = Math.round(m / 60);
  if (h < 48) return `${h} h ago`;
  return `${Math.round(h / 24)} days ago`;
}
