import type { LedgerFinding } from './api';

/**
 * Accounting Wave D (D3): what the open-findings banner shows. The nightly ledger check's findings that are still
 * open: how many, and when the oldest of them was first seen. Null when nothing is open (the banner stays hidden).
 */
export function openFindingsSummary(
  findings: Pick<LedgerFinding, 'status' | 'firstSeenAt'>[] | undefined,
): { count: number; since: string } | null {
  const open = (findings ?? []).filter((f) => f.status === 'open');
  if (open.length === 0) return null;
  const since = open.reduce((first, f) => (f.firstSeenAt < first ? f.firstSeenAt : first), open[0].firstSeenAt);
  return { count: open.length, since };
}
