/**
 * Retail till money helpers (R-series contract, docs/spec/pos-retail.md). Pure, unit-tested.
 *
 * The server's quote carries `rounding.cashTotal`; offline the till computes the same cash rounding from
 * `settings.retail.cashRounding` so the drawer takes what the server will invoice. Only what is paid in cash is rounded:
 * a bill paid in part by another method keeps that amount, and the cash that completes it is rounded.
 */

export type CashRoundingMode = 'nearest' | 'down' | 'up';

export interface CashRoundingSetting {
  increment?: number;
  mode?: CashRoundingMode | string;
  appliesTo?: 'cash' | 'all' | string;
}

const EPS = 1e-9;

/** Round `amount` to `increment` (0 = off), never down to nothing. `nearest` rounds half up (2,825 → 2,850 at 50). */
export function cashRound(amount: number, increment: number | undefined, mode: CashRoundingMode | string = 'nearest'): number {
  const inc = Number(increment ?? 0);
  if (!Number.isFinite(amount) || !(inc > 0)) return amount;
  const units = amount / inc;
  let r: number;
  if (mode === 'down') r = Math.floor(units + EPS);
  else if (mode === 'up') r = Math.ceil(units - EPS);
  else r = Math.floor(units + 0.5 + EPS);
  // Keep the result on the increment's decimal grid (0.05 steps never print as 0.15000000000000002).
  const decimals = (String(inc).split('.')[1] ?? '').length;
  return Number((r * inc).toFixed(decimals)) || amount;
}

/** The server's `rounding` block on a quote (absent on an older server). */
export interface QuoteRounding {
  amount?: number;
  increment?: number;
  /** Sent by a server that rounds only the part paid in cash. */
  mode?: string;
  appliesTo?: string;
  /** The bill total (already rounded to whole currency). */
  total?: number;
  cashTotal?: number;
  cashAdjustment?: number;
}

/** What a cash tender must cover: the server's cashTotal, else the offline computation, else the total. */
export function cashTotalFor(total: number, rounding: QuoteRounding | null | undefined,
    setting: CashRoundingSetting | null | undefined, offline: boolean): number {
  if (rounding && rounding.cashTotal != null && Number.isFinite(Number(rounding.cashTotal))) return Number(rounding.cashTotal);
  if (offline && setting && Number(setting.increment ?? 0) > 0) return cashRound(total, setting.increment, setting.mode);
  return total;
}

/** How the part of a bill paid in cash is rounded. */
export interface CashRule {
  increment: number;
  mode: string;
}

/**
 * The rule for the part paid in cash: the server's, or offline the setting's. Undefined without cash rounding, when every
 * total is rounded (`appliesTo: all`, the total is a round one already), and for a server that rounds the whole bill.
 */
export function cashRuleFor(rounding: QuoteRounding | null | undefined, setting: CashRoundingSetting | null | undefined,
    offline: boolean): CashRule | undefined {
  const from = rounding?.cashTotal != null ? (rounding.mode ? rounding : null) : offline ? setting : null;
  const increment = Number(from?.increment ?? 0);
  return increment > 0 && from?.appliesTo !== 'all' ? { increment, mode: from?.mode ?? 'nearest' } : undefined;
}

/**
 * The amount due given the tenders so far. With cash among them the bill is due at what the others pay plus the cash that
 * completes it, rounded; without a rule for that, at its cash total.
 */
export function dueFor(tenders: Array<{ method: string; amount?: number }>, total: number, cashTotal?: number, rule?: CashRule): number {
  if (!tenders.some((t) => t.method === 'cash')) return total;
  if (!rule) return cashTotal ?? total;
  const other = tenders.reduce((s, t) => s + (t.method === 'cash' ? 0 : t.amount || 0), 0);
  const inCash = total - other;
  return inCash > EPS ? other + cashRound(inCash, rule.increment, rule.mode) : total;
}

/** What a payment by `method` still has to cover after `tenders` (0 or less: the bill is covered). */
export function leftFor(method: string, tenders: Array<{ method: string; amount?: number }>, total: number, cashTotal?: number,
    rule?: CashRule): number {
  const paid = tenders.reduce((s, t) => s + (t.amount || 0), 0);
  const inCash = dueFor([...tenders, { method: 'cash' }], total, cashTotal, rule) - paid;
  if (method === 'cash') return inCash;
  // Cash that already completes the bill at its rounded amount leaves nothing for another method.
  return tenders.some((t) => t.method === 'cash') && (!rule || inCash <= 1e-6) ? inCash : total - paid;
}

/**
 * What a return gives back: with the last goods all that is left of the bill, else the value of the goods, rounded when it
 * all goes back in cash (and never up to all that is left).
 */
export function refundTotal(p: { value: number; left: number; everything: boolean; allCash: boolean; rule?: CashRule; decimals: number }): number {
  if (p.everything) return p.left;
  const value = Number(p.value.toFixed(p.decimals));
  const cash = p.allCash && p.rule ? cashRound(value, p.rule.increment, p.rule.mode) : value;
  return cash < p.left ? cash : value;
}

const UGX_NOTES = [1000, 2000, 5000, 10000, 20000, 50000];
const GENERIC_NOTES = [1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000];

/**
 * Quick-cash buttons: the exact amount, then the next round amounts made of one note size above it (e.g. UGX 37,300
 * → 37,300 · 38,000 · 40,000 · 50,000). At most `max` buttons, ascending, no duplicates.
 */
export function quickCashAmounts(due: number, currency?: string, max = 5): number[] {
  if (!(due > 0)) return [];
  const notes = currency === 'UGX' ? UGX_NOTES : GENERIC_NOTES;
  const out = new Set<number>([due]);
  for (const n of notes) {
    const up = Math.ceil(due / n - EPS) * n;
    if (up > due + EPS) out.add(up);
  }
  // Prefer the few closest round amounts; a 1,000-note step above 49,500 is useful, a 1-note step for UGX is not.
  return [...out].sort((a, b) => a - b).slice(0, max);
}
