import type { CurrencyRate } from './api';

/** One decision to take: a rate, or both sides of a rate of the tills. */
export interface PendingEntry {
  /** The rate to decide on; of a till rate the side for taking payment. */
  rate: CurrencyRate;
  /** The till's rate for giving change, decided with it. */
  sell?: CurrencyRate;
}

/** The rows of `GET /currencies/rates?status=pending` as decisions: a till's two rates of one moment are one of them. */
export function pendingEntries(rows: CurrencyRate[]): PendingEntry[] {
  const key = (r: CurrencyRate) => `${r.fromCode ?? ''}|${r.toCode ?? ''}|${r.asOf}`;
  // An older server does not name the pair of a rate: its two sides could then belong to different currencies.
  const sells = new Map(rows.filter((r) => r.rateType === 'till_sell' && r.fromCode).map((r) => [key(r), r]));
  const joined = new Set<CurrencyRate>();
  for (const r of rows) {
    const sell = r.rateType === 'till_buy' ? sells.get(key(r)) : undefined;
    if (sell) joined.add(sell);
  }
  return rows.filter((r) => !joined.has(r))
    .map((r) => ({ rate: r, sell: r.rateType === 'till_buy' ? sells.get(key(r)) : undefined }));
}

/** The decisions that are up to this person: who entered a rate cannot approve it. */
export function entriesToDecide(rows: CurrencyRate[], me: string | undefined): PendingEntry[] {
  return pendingEntries(rows).filter((e) => !me || e.rate.createdBy !== me);
}
