/**
 * A purchase paid with cash of another currency (ADR-S106 section 21): what the amounts typed on the Pay screen come to.
 * Pure, unit-tested. The sums are those of the till ({@link valueAt}), so the screen never shows a figure the server
 * will not accept.
 */

import { valueAt } from '@/features/pos/till-currency';

/** What was typed. Null is not typed, so the screen fills it in; '' is a field that was emptied. */
export interface CashTyped {
  /** What is handed over, in the other currency. */
  handed: string;
  /** The rate agreed on, company currency per 1 unit; null is the rate the shop gives the currency out at. */
  rate: string | null;
  /** The company's own cash the supplier gives back; null is what is left over at the rate. */
  change: string | null;
  /** The supplier takes it as full payment, although it is worth less at the rate. */
  settlesAll: boolean;
}

export const NOTHING_TYPED: CashTyped = { handed: '', rate: null, change: null, settlesAll: false };

/** The rest is in the company's currency. */
export interface CashFigures {
  /** What is handed over, in the other currency. */
  handed: number;
  /** What it settles on the order. */
  settles: number;
  /** What the supplier gives back; null while that field is empty or no amount. */
  change: number | null;
  /** What stays payable. */
  left: number;
  /** The rate the amounts make, company currency per 1 unit. */
  rate: number;
  /** It is worth more than what is payable: the supplier gives the rest back. */
  over: boolean;
  /** It is worth less at the rate; `settles` is then the worth, or all of it when the supplier agrees. */
  under: boolean;
}

/** What `typed` comes to on an order with `payable` left to pay, or null while an amount or the rate is missing. */
export function cashFigures(typed: CashTyped, payable: number, usualRate: number | null, decimals: number,
  baseDecimals: number): CashFigures | null {
  const handed = Number(typed.handed);
  const rate = typed.rate !== null ? Number(typed.rate) : usualRate ?? 0;
  if (!(handed > 0) || !(payable > 0) || !(rate > 0 || typed.settlesAll)) return null;

  const cut = (n: number) => Math.round(n * 10 ** baseDecimals) / 10 ** baseDecimals;
  const worth = rate > 0 ? valueAt(typed.handed, rate, decimals, baseDecimals) : 0;
  const over = worth > payable;
  const under = worth < payable;
  const settles = under && !typed.settlesAll ? worth : payable;
  const given = typed.change === '' ? NaN : Number(typed.change);
  const change = !over ? 0 : typed.change === null ? cut(worth - payable) : given >= 0 ? given : null;
  const atRate = over ? typed.change === null || change === null : !under || !typed.settlesAll;
  return { handed, settles, change, left: cut(payable - settles), rate: atRate ? rate : (settles + (change ?? 0)) / handed,
    over, under };
}

/** A rate for people: 7600, 7692.31, 0.00027027. */
export function rateText(rate: number): string {
  return String(Number(rate >= 1 ? rate.toFixed(2) : rate.toPrecision(5)));
}
