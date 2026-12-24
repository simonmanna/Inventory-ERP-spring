/**
 * Retail till money helpers (R-series contract, docs/spec/pos-retail.md). Pure, unit-tested.
 *
 * The server's quote carries `rounding.cashTotal`; offline the till computes the same cash rounding from
 * `settings.retail.cashRounding` so the drawer takes what the server will invoice. Only what is paid in cash is rounded:
 * a bill paid in part by another method keeps that amount, and the cash that completes it is rounded.
 *
 * Money in another currency (ADR-S106) counts at its value, like mobile money: 5 USD at 3,750 pay 18,750 of a bill, and
 * only the cash of the company's own currency next to them is rounded, coming in and going out.
 */

export type CashRoundingMode = 'nearest' | 'down' | 'up';

export interface CashRoundingSetting {
  increment?: number;
  mode?: CashRoundingMode | string;
  appliesTo?: 'cash' | 'all' | string;
}

const EPS = 1e-9;

/** `amount` in whole steps of `increment` (0 = off), possibly nothing. `nearest` rounds half up (2,825 → 2,850 at 50). */
export function cashSteps(amount: number, increment: number | undefined, mode: CashRoundingMode | string = 'nearest'): number {
  const inc = Number(increment ?? 0);
  if (!Number.isFinite(amount) || !(inc > 0)) return amount;
  const units = amount / inc;
  let r: number;
  if (mode === 'down') r = Math.floor(units + EPS);
  else if (mode === 'up') r = Math.ceil(units - EPS);
  else r = Math.floor(units + 0.5 + EPS);
  // Keep the result on the increment's decimal grid (0.05 steps never print as 0.15000000000000002).
  const decimals = (String(inc).split('.')[1] ?? '').length;
  return Number((r * inc).toFixed(decimals));
}

/** The same, never down to nothing: what a customer owes is never rounded away. */
export function cashRound(amount: number, increment: number | undefined, mode: CashRoundingMode | string = 'nearest'): number {
  return cashSteps(amount, increment, mode) || amount;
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
  /** Every total is rounded, however it is paid: the rule is then only for the cash next to money in another currency. */
  everyTotal?: boolean;
}

/** A payment, as far as the rounding goes. `tenderCurrency`: it was taken in another currency than the company's. */
export interface RoundedTender {
  method: string;
  amount?: number;
  tenderCurrency?: string;
}

const ownCash = (t: RoundedTender) => t.method === 'cash' && !t.tenderCurrency;
const inOther = (t: RoundedTender) => !!t.tenderCurrency;
const sumOf = (tenders: RoundedTender[]) => tenders.reduce((s, t) => s + (t.amount || 0), 0);
/** Sums of a till have at most a few decimals: without the tail a float adds (0.30000000000000004). */
const tidy = (n: number) => Number(n.toFixed(6));

/**
 * The rule for the part paid in cash: the server's, or offline the setting's. Undefined without cash rounding, and for a
 * server that rounds the whole bill.
 */
export function cashRuleFor(rounding: QuoteRounding | null | undefined, setting: CashRoundingSetting | null | undefined,
    offline: boolean): CashRule | undefined {
  const from = rounding?.cashTotal != null ? (rounding.mode ? rounding : null) : offline ? setting : null;
  const increment = Number(from?.increment ?? 0);
  if (!(increment > 0)) return undefined;
  const rule = { increment, mode: from?.mode ?? 'nearest' };
  return from?.appliesTo === 'all' ? { ...rule, everyTotal: true } : rule;
}

/** The bill before the cash in it is rounded: a round one already where every total is. */
function billFor(tenders: RoundedTender[], total: number, cashTotal: number | undefined, rule: CashRule | undefined): number {
  const round = rule ? !!rule.everyTotal && tenders.some((t) => ownCash(t) || inOther(t)) : tenders.some(ownCash);
  return round ? cashTotal ?? total : total;
}

/**
 * The amount due given the tenders so far (PosRounding.target on the server). With cash among them the bill is due at
 * what the others pay plus the cash that completes it, rounded; without a rule for that, at its cash total. With money
 * in another currency and no cash next to it, a rest that no coin can pay is dropped: 32 USD at 3,750 pay 120,040.
 */
export function dueFor(tenders: RoundedTender[], total: number, cashTotal?: number, rule?: CashRule): number {
  const bill = billFor(tenders, total, cashTotal, rule);
  const foreign = tenders.some(inOther);
  const own = tenders.some(ownCash);
  if (!rule || (rule.everyTotal ? !foreign : !own && !foreign)) return bill;
  const other = sumOf(tenders.filter((t) => !ownCash(t)));
  const rest = bill - other;
  if (!(rest > EPS)) return bill;
  if (own) return tidy(other + cashRound(rest, rule.increment, rule.mode));
  return cashSteps(rest, rule.increment, rule.mode) === 0 ? tidy(other) : bill;
}

/**
 * What the `next` payment still has to cover after `tenders` (0 or less: the bill is covered): cash of the company's own
 * currency a round amount, anything else exactly what is left.
 */
export function leftFor(next: string | RoundedTender, tenders: RoundedTender[], total: number, cashTotal?: number,
    rule?: CashRule): number {
  const payment = typeof next === 'string' ? { method: next } : next;
  const paid = sumOf(tenders);
  if (tenders.length > 0) {
    const left = dueFor(tenders, total, cashTotal, rule) - paid;
    // Cash that completes the bill at its rounded amount, or a rest too small for any coin, leaves nothing to pay.
    if (left <= 1e-6) return left;
  }
  const all = [...tenders, { ...payment, amount: 0 }];
  return tidy((ownCash(payment) ? dueFor(all, total, cashTotal, rule) : billFor(all, total, cashTotal, rule)) - paid);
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
