/**
 * Accounting Wave D (D5, owner decision S3): a bill refunded in full gives its tip back. The refund answer lists the
 * tips it reversed and the ones it had to leave (shift closed, already paid to staff, drawer short). The cashier
 * must know both: a reversed cash tip leaves the drawer with the refund, and a reversed card or mobile tip still
 * has to be returned to the customer by that payment method (the refund pay-out covers the bill, not the tip).
 */
export interface RefundTips {
  reversed: Array<{ tipId: string; amount: number | string; method: string }>;
  notReversed: Array<{ tipId: string; amount: number | string; method: string; reason: string }>;
}

export interface RefundTipSummary {
  /** Reversed cash tips: the cashier hands this back from the drawer. */
  cash: number;
  /** Reversed card, mobile-money or bank tips: to be returned by the same payment method. */
  other: number;
  /** Tips that stay owed to staff. */
  kept: number;
  /** Why the first of them stayed. */
  keptReason: string | null;
}

/** Totals of the tips in a refund answer; null when the bill had no tip. */
export function refundTipSummary(tips: RefundTips | null | undefined): RefundTipSummary | null {
  const reversed = tips?.reversed ?? [];
  const kept = tips?.notReversed ?? [];
  if (reversed.length === 0 && kept.length === 0) return null;
  const sum = (rows: Array<{ amount: number | string }>) => rows.reduce((t, r) => t + (Number(r.amount) || 0), 0);
  return {
    cash: sum(reversed.filter((r) => r.method === 'cash')),
    other: sum(reversed.filter((r) => r.method !== 'cash')),
    kept: sum(kept),
    keptReason: kept[0]?.reason ?? null,
  };
}
