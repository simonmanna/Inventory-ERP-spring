/**
 * A payment on a bill that was sold on credit (ADR-S106 section 18): what the amount the cashier typed pays of the bill,
 * what stays open and what has to be given back. Pure, unit-tested; the server makes the same sums
 * (`PosInvoiceService.collect`).
 *
 * The bill's total cannot change any more, so the cash that closes it is rounded on the payment: 39,285 are closed with
 * 39,300 where cash is rounded to 100. Money in another currency counts at its value; what it is worth more than the
 * bill is given back, and a rest that no coin can pay is dropped. The exact amount always closes a bill.
 */
import { cashRuleFor, dueFor, leftFor, type CashRoundingSetting, type CashRule } from './retail-money';
import { amountWithin, notesCovering, valueAt, type TillCurrency } from './till-currency';

const EPS = 1e-6;
/** Sums of a till have at most a few decimals: without the tail a float adds. */
const tidy = (n: number) => Number(n.toFixed(6));

/** How the cash that closes a posted bill is rounded: in the company's steps, also where every total is rounded. */
export function creditCashRule(setting: CashRoundingSetting | null | undefined): CashRule | undefined {
  const rule = cashRuleFor(undefined, setting, true);
  return rule && { increment: rule.increment, mode: rule.mode };
}

/** What closes the bill in this kind of money: `currency` is the other currency it is in, undefined the company's own. */
export function closingAmount(p: { open: number; method: string; currency?: TillCurrency; rule?: CashRule; baseDecimals: number }): number {
  if (!p.currency) return leftFor(p.method, [], p.open, undefined, p.rule);
  // Notes can be worth more than the bill, a transfer cannot: nothing of it is given back.
  return p.method === 'cash' ? notesCovering(p.open, p.currency, p.baseDecimals)
    : amountWithin(p.open, p.currency.buy!.rate, p.currency.decimals, p.baseDecimals);
}

export interface CreditPayment {
  /** What the payment pays of the bill: the amount of its tender, in the company's currency. */
  pays: number;
  /** What was handed over is worth, in the company's currency. */
  value: number;
  /** The bill is paid with it. */
  closes: boolean;
  /** What stays open on the bill. */
  left: number;
  /** What was handed over too much and is given back (only for cash in another currency), before it is rounded. */
  change: number;
  /** By how much the bill is closed with more (or less) than is open on it. */
  rounding: number;
  /** More than is open, and nothing is given back for it: not a payment. */
  tooMuch: boolean;
}

export function creditPayment(p: {
  open: number; method: string; entered: number; currency?: TillCurrency; rule?: CashRule; baseDecimals: number;
}): CreditPayment {
  const { open, method, entered, currency, rule, baseDecimals } = p;
  if (currency) {
    const value = valueAt(entered, currency.buy!.rate, currency.decimals, baseDecimals);
    const pays = Math.min(value, open);
    const closes = pays > 0 && pays >= dueFor([{ method, amount: pays, tenderCurrency: currency.currencyCode }], open, undefined, rule) - EPS;
    const over = tidy(Math.max(0, value - open));
    return {
      pays, value, closes, left: closes ? 0 : tidy(open - pays), change: method === 'cash' ? over : 0,
      rounding: closes ? tidy(pays - open) : 0, tooMuch: method !== 'cash' && over > 0,
    };
  }
  const closing = leftFor(method, [], open, undefined, rule);
  const closes = Math.abs(entered - closing) <= EPS || Math.abs(entered - open) <= EPS;
  return {
    pays: entered, value: entered, closes, left: closes ? 0 : tidy(Math.max(0, open - entered)), change: 0,
    rounding: closes ? tidy(entered - open) : 0, tooMuch: !closes && entered > open,
  };
}
