/**
 * Till currencies (ADR-S106): what a till may take and give in currencies other than the company's, and the sums the
 * payment screen shares with the server. Pure, unit-tested.
 *
 * A rate is company-currency units per 1 unit of the other currency. Cash taken is worth `round(amount × buy rate)`,
 * cash given back `round(amount × sell rate)`, both rounded half up at the company currency's decimals: the sums the
 * server makes (TillTenderService), so the till never shows a figure the server will not accept. The sums are made on
 * whole numbers (minor units and a rate scaled by 10^8), never on fractions of a float.
 *
 * Change in the company's own currency is given in the steps its cash is rounded to (`rule`), and the difference is on the
 * books: 10,375 due is 10,400 where cash is rounded to 100, and 40 is nothing. Other currencies are never rounded.
 *
 * `suggestChange` is written to be ported as it is to the other tills (Android).
 */

import { cashSteps, type CashRule } from './retail-money';

export interface TillRate {
  rateId: string;
  rate: number | string;
  inForceSince?: string;
}

export interface TillCurrency {
  currencyCode: string;
  name?: string;
  symbol?: string;
  decimals: number;
  /** Active notes and coins, as the server lists them. */
  denominations: Array<number | string>;
  rateMode?: 'single' | 'buy_sell' | string;
  allowChange?: boolean;
  buy?: TillRate | null;
  sell?: TillRate | null;
  /** The register has a drawer account for this currency (absent when no register was named). */
  hasDrawer?: boolean;
  /** What the shift's drawer of this currency should hold (absent for a blind count or without a shift). */
  drawerHolds?: number | string;
}

/** `GET /pos/till-currencies`. */
export interface TillCurrencies {
  enabled: boolean;
  baseCurrency: TillCurrency;
  currencies: TillCurrency[];
  blind?: boolean;
}

/** One part of the change. `value` is in the company's currency. */
export interface ChangeLeg {
  currency: string;
  amount: number;
  rateId?: string;
  value: number;
}

export interface ChangeSuggestion {
  /** The other currency the suggestion gives, or the company's currency code for "all in our currency". */
  key: string;
  legs: ChangeLeg[];
}

const RATE_SCALE = 8;

function pow10(n: number): bigint {
  return BigInt(10) ** BigInt(n);
}

/** A decimal as a whole number of 10^-decimals units, rounded half up; read from its text, not from a float. */
function scaled(value: number | string | null | undefined, decimals: number): bigint {
  if (value === null || value === undefined || value === '') return BigInt(0);
  let text = typeof value === 'number' ? (Number.isFinite(value) ? value.toFixed(Math.min(decimals + 3, 20)) : '0')
    : value.trim();
  const negative = text.startsWith('-');
  if (negative) text = text.slice(1);
  if (!/^\d*\.?\d*$/.test(text) || text === '' || text === '.') return BigInt(0);
  const [whole, fraction = ''] = text.split('.');
  const kept = fraction.slice(0, decimals).padEnd(decimals, '0');
  let n = BigInt((whole || '0') + kept);
  if (fraction.length > decimals && fraction.charCodeAt(decimals) >= 53) n += BigInt(1);
  return negative ? -n : n;
}

function unscaled(n: bigint, decimals: number): number {
  return Number(n) / 10 ** decimals;
}

/** Whether the till takes other currencies at all (the switch is on and at least one currency has a rate). */
export function tillCurrenciesOn(till: TillCurrencies | null | undefined): till is TillCurrencies {
  return !!till && till.enabled === true && till.currencies.length > 0;
}

/** Whether the till still takes `code` by this method: cash needs a drawer for it, anything else a rate. */
export function takesCurrency(till: TillCurrencies | null | undefined, method: string, code: string): boolean {
  return tillCurrenciesOn(till)
    && till.currencies.some((c) => c.currencyCode === code && !!c.buy?.rateId && (method !== 'cash' || c.hasDrawer !== false));
}

export function findTillCurrency(till: TillCurrencies | null | undefined, code: string | null | undefined): TillCurrency | undefined {
  if (!till || !code) return undefined;
  const c = code.toUpperCase();
  if (till.baseCurrency.currencyCode.toUpperCase() === c) return till.baseCurrency;
  return till.currencies.find((x) => x.currencyCode.toUpperCase() === c);
}

/** The value, in the company's currency, of `amount` of another currency at `rate`: half up at `baseDecimals`. */
export function valueAt(amount: number | string, rate: number | string, currencyDecimals: number, baseDecimals: number): number {
  const product = scaled(amount, currencyDecimals) * scaled(rate, RATE_SCALE);
  const drop = currencyDecimals + RATE_SCALE - baseDecimals;
  if (drop <= 0) return unscaled(product * pow10(-drop), baseDecimals);
  const unit = pow10(drop);
  const rounded = (product + unit / BigInt(2)) / unit;
  return unscaled(rounded, baseDecimals);
}

/** The smallest amount of a currency worth at least `value` at `rate` (what the customer owes in that currency). */
export function amountCovering(value: number, rate: number | string, currencyDecimals: number, baseDecimals: number): number {
  const r = Number(rate);
  if (!(value > 0) || !(r > 0)) return 0;
  const step = 1 / 10 ** currencyDecimals;
  const grid = (n: number) => Number(n.toFixed(currencyDecimals));
  let amount = grid(Math.ceil(value / r / step - 1e-9) * step);
  // the division is a float: walk to the exact answer with the exact sum
  while (amount - step > 0 && valueAt(grid(amount - step), rate, currencyDecimals, baseDecimals) >= value) amount = grid(amount - step);
  while (valueAt(amount, rate, currencyDecimals, baseDecimals) < value) amount = grid(amount + step);
  return amount;
}

/** The largest amount of a currency worth no more than `value` at `rate` (an exact payment that cannot give change). */
export function amountWithin(value: number, rate: number | string, currencyDecimals: number, baseDecimals: number): number {
  const r = Number(rate);
  if (!(value > 0) || !(r > 0)) return 0;
  const step = 1 / 10 ** currencyDecimals;
  const grid = (n: number) => Number(n.toFixed(currencyDecimals));
  let amount = grid(Math.floor(value / r / step + 1e-9) * step);
  while (amount > 0 && valueAt(amount, rate, currencyDecimals, baseDecimals) > value) amount = grid(amount - step);
  while (valueAt(grid(amount + step), rate, currencyDecimals, baseDecimals) <= value) amount = grid(amount + step);
  return Math.max(0, amount);
}

/** Face values as numbers, largest first, without duplicates or nonsense. */
export function faces(currency: Pick<TillCurrency, 'denominations'> | null | undefined): number[] {
  const out = new Set<number>();
  for (const f of currency?.denominations ?? []) {
    const n = Number(f);
    if (Number.isFinite(n) && n > 0) out.add(n);
  }
  return [...out].sort((a, b) => b - a);
}

/**
 * What a customer hands over for `value`: the lowest amount worth at least that which one kind of note or coin makes up.
 * 2.98 dollars are paid with 3 where the smallest note is 1: nobody can hand over 2.98, and a drawer that was told so
 * cannot be counted right. Without a list of notes it is the exact amount.
 */
export function notesCovering(value: number, currency: TillCurrency, baseDecimals: number): number {
  const exact = amountCovering(value, currency.buy!.rate, currency.decimals, baseDecimals);
  const notes = faces(currency);
  if (!(exact > 0) || notes.length === 0) return exact;
  return Math.min(...notes.map((face) => Number((Math.ceil(exact / face - 1e-9) * face).toFixed(currency.decimals))));
}

/**
 * The largest amount not above `limit` that can be handed over with these notes and coins (as many of each as needed,
 * largest first). Without a list the amount is cut to the currency's decimals.
 */
export function largestPayable(limit: number, faceValues: number[], decimals: number): number {
  if (!(limit > 0)) return 0;
  let left = scaled(limit.toFixed(Math.min(decimals + 3, 20)), decimals + 3) / pow10(3);
  if (faceValues.length === 0) return unscaled(left, decimals);
  let total = BigInt(0);
  for (const face of [...faceValues].sort((a, b) => b - a)) {
    const unit = scaled(face, decimals);
    if (unit <= BigInt(0)) continue;
    const count = left / unit;
    total += count * unit;
    left -= count * unit;
  }
  return unscaled(total, decimals);
}

/**
 * The smallest note or coin of a currency when `amount` cannot be handed over with its notes and coins; null when it
 * can, or when they are not known. 0.80 dollars where the smallest note is 1 is what the bill came to, not what anybody
 * held: a drawer that was told so cannot be counted right.
 */
export function smallestWhenNotPayable(amount: number, currency: Pick<TillCurrency, 'denominations' | 'decimals'>): number | null {
  const notes = faces(currency);
  if (!(amount > 0) || notes.length === 0 || largestPayable(amount, notes, currency.decimals) === amount) return null;
  return notes[notes.length - 1];
}

/**
 * Quick amounts for cash in a currency: what is owed, then the next amounts one note size makes above it (USD 22.23 →
 * 22.23 · 23 · 25 · 30 · 40). A face worth less than a hundredth of what is owed is left out (nobody rounds UGX
 * 37,300 up with a 50 coin). At most `max`, ascending, no duplicates.
 */
export function quickTenderAmounts(due: number, faceValues: number[], decimals: number, max = 5): number[] {
  if (!(due > 0)) return [];
  const out = new Set<number>([Number(due.toFixed(decimals))]);
  for (const face of [...faceValues].sort((a, b) => a - b)) {
    if (face < due / 100) continue;
    const up = Number((Math.ceil(due / face - 1e-9) * face).toFixed(decimals));
    if (up > due + 1e-9) out.add(up);
  }
  return [...out].sort((a, b) => a - b).slice(0, max);
}

function num(v: number | string | null | undefined): number {
  const n = Number(v);
  return Number.isFinite(n) ? n : 0;
}

/** May change be given in this currency from this till? */
export function canGiveChangeIn(currency: TillCurrency): boolean {
  return currency.allowChange !== false && currency.hasDrawer !== false && !!currency.sell?.rateId;
}

/** The change left for the company's own currency, as its cash is given: in whole steps, so possibly nothing. */
function ownChange(rest: number, rule: CashRule | undefined, decimals: number): number {
  return rule && rest > 0 ? Number(cashSteps(rest, rule.increment, rule.mode).toFixed(decimals)) : rest;
}

/**
 * The ways to give `changeDue` (company currency) back, for the cashier to pick from or edit:
 *
 * 1. all of it in the company's currency (the first, preselected);
 * 2. the currency of the cash that was too much: the largest amount its notes make that is worth no more than the
 *    change and that the drawer holds, the rest in the company's currency;
 * 3. the same for every other currency change may be given in.
 *
 * `cashIn` is the cash of each currency this sale puts in the drawer: it can be given back. A blind count hides what
 * the drawers hold, so nothing is left out for a short drawer; the server names the currency that is short.
 *
 * With a `rule` the part in the company's currency is given in its steps. A sale paid and changed in that currency only
 * (`paidInOther` false, the first way) is rounded on its bill: its change is what was handed over too much.
 */
export function suggestChange(input: {
  changeDue: number;
  till: TillCurrencies | null | undefined;
  overCurrency?: string | null;
  cashIn?: Record<string, number>;
  rule?: CashRule;
  paidInOther?: boolean;
}): ChangeSuggestion[] {
  const { changeDue, till, rule } = input;
  if (!till || !(changeDue > 0)) return [];
  const base = till.baseCurrency;
  const own = input.paidInOther ? ownChange(changeDue, rule, base.decimals) : changeDue;
  const out: ChangeSuggestion[] = [
    { key: base.currencyCode, legs: own > 0 ? [{ currency: base.currencyCode, amount: own, value: own }] : [] },
  ];
  if (!tillCurrenciesOn(till)) return out;
  const over = (input.overCurrency ?? '').toUpperCase();
  const ordered = [...till.currencies].sort((a, b) =>
    Number(b.currencyCode.toUpperCase() === over) - Number(a.currencyCode.toUpperCase() === over));
  for (const c of ordered) {
    if (!canGiveChangeIn(c)) continue;
    const rate = c.sell!.rate;
    let limit = amountWithin(changeDue, rate, c.decimals, base.decimals);
    if (!till.blind && c.drawerHolds !== undefined && c.drawerHolds !== null) {
      limit = Math.min(limit, Math.max(0, num(c.drawerHolds)) + num(input.cashIn?.[c.currencyCode]));
    }
    const amount = largestPayable(limit, faces(c), c.decimals);
    if (!(amount > 0)) continue;
    const value = valueAt(amount, rate, c.decimals, base.decimals);
    const rest = Number((changeDue - value).toFixed(base.decimals));
    if (rest < 0) continue;
    const legs: ChangeLeg[] = [{ currency: c.currencyCode, amount, rateId: c.sell!.rateId, value }];
    const inOwn = ownChange(rest, rule, base.decimals);
    if (inOwn > 0) legs.push({ currency: base.currencyCode, amount: inOwn, value: inOwn });
    out.push({ key: c.currencyCode, legs });
  }
  return out;
}

/**
 * The currency a way of giving change needs more of than its drawer can give, or null. A drawer can give what the
 * shift holds plus the cash of that currency this sale puts in (`cashIn`, the company's own under its code). A blind
 * count hides what the drawers hold, and so does a till without a shift: nothing is known then, and the server decides.
 */
export function changeShortIn(
  legs: ChangeLeg[],
  till: TillCurrencies | null | undefined,
  cashIn: Record<string, number> = {},
): string | null {
  if (!till || till.blind) return null;
  const all = [till.baseCurrency, ...till.currencies];
  const need: Record<string, number> = {};
  for (const leg of legs) need[leg.currency] = (need[leg.currency] ?? 0) + leg.amount;
  for (const [code, amount] of Object.entries(need)) {
    const c = all.find((x) => x.currencyCode === code);
    if (!c || c.drawerHolds === undefined || c.drawerHolds === null) continue;
    if (amount > Math.max(0, num(c.drawerHolds)) + num(cashIn[code]) + 1e-9) return code;
  }
  return null;
}

/**
 * The change as the cashier typed it: an amount per other currency, the rest in the company's currency (rounded as in
 * `suggestChange`). `error` says why it cannot be given (worth more than the change, more than the drawer holds, too
 * many decimals).
 */
export function changeFromAmounts(input: {
  changeDue: number;
  till: TillCurrencies;
  amounts: Record<string, string | number | undefined>;
  cashIn?: Record<string, number>;
  rule?: CashRule;
  paidInOther?: boolean;
}): { legs: ChangeLeg[]; error: null | { code: 'over' | 'short' | 'decimals'; currency: string } } {
  const { changeDue, till } = input;
  const base = till.baseCurrency;
  const legs: ChangeLeg[] = [];
  let given = 0;
  for (const c of till.currencies) {
    const text = input.amounts[c.currencyCode];
    const amount = num(text);
    if (!(amount > 0)) continue;
    if (Number(amount.toFixed(c.decimals)) !== amount) return { legs: [], error: { code: 'decimals', currency: c.currencyCode } };
    if (!till.blind && c.drawerHolds !== undefined && c.drawerHolds !== null
        && amount > Math.max(0, num(c.drawerHolds)) + num(input.cashIn?.[c.currencyCode]) + 1e-9) {
      return { legs: [], error: { code: 'short', currency: c.currencyCode } };
    }
    const value = valueAt(amount, c.sell?.rate ?? 0, c.decimals, base.decimals);
    legs.push({ currency: c.currencyCode, amount, rateId: c.sell?.rateId, value });
    given += value;
  }
  const rest = Number((changeDue - given).toFixed(base.decimals));
  if (rest < 0) return { legs: [], error: { code: 'over', currency: base.currencyCode } };
  const inOwn = input.paidInOther || legs.length > 0 ? ownChange(rest, input.rule, base.decimals) : rest;
  if (inOwn > 0) legs.push({ currency: base.currencyCode, amount: inOwn, value: inOwn });
  return { legs, error: null };
}

/** What the change is worth as it is given, in the company's currency. */
export function changeGiven(legs: ChangeLeg[], decimals: number): number {
  return Number(legs.reduce((s, l) => s + l.value, 0).toFixed(decimals));
}

/**
 * `change[]` of the settle request; undefined when nothing needs saying: all of it is in the company's currency, and so
 * is the payment. With a payment in another currency (`paidInOther`) the server is told what the cashier was: that is
 * what left the drawer, also when the sale reaches the server later.
 */
export function changePayload(legs: ChangeLeg[], baseCode: string, paidInOther = false): Array<{ currency: string; amount: number; rateId?: string }> | undefined {
  if (legs.length === 0 || (!paidInOther && !legs.some((l) => l.currency.toUpperCase() !== baseCode.toUpperCase()))) return undefined;
  return legs.map((l) => (l.rateId ? { currency: l.currency, amount: l.amount, rateId: l.rateId } : { currency: l.currency, amount: l.amount }));
}

/**
 * An amount with its currency code and no more decimals than the currency has ("USD 22.50", "UGX 20,000"): cents are
 * written in full, a whole amount without them unless `least` asks for some (a column in which others have cents).
 */
export function ccyAmount(amount: number | string, code: string, decimals = 2, least = 0): string {
  const n = Number(amount);
  const most = Math.max(0, Math.min(6, decimals));
  const cents = Number.isFinite(n) && !Number.isInteger(Number(n.toFixed(most)));
  const text = Number.isFinite(n)
    ? n.toLocaleString(undefined, { minimumFractionDigits: Math.min(most, Math.max(least, cents ? 2 : 0)), maximumFractionDigits: most })
    : '0';
  return code ? `${code} ${text}` : text;
}

/**
 * The change of a settle answer in the cashier's words: each part when one was in another currency
 * ("USD 76 + SSP 400"), else the one amount.
 */
export function changeText(
  res: { change?: number | string | null; changeLines?: Array<{ currency: string; amount: number | string }> | null } | null | undefined,
  fmtBase: (n: number) => string,
): string {
  const lines = res?.changeLines ?? [];
  if (lines.length > 0) return lines.map((l) => ccyAmount(l.amount, l.currency, 6)).join(' + ');
  return fmtBase(Number(res?.change ?? 0));
}

/** Whether a rate has been in force for longer than the company thinks a rate lasts (0 hours: it never gets old). */
export function rateIsOld(inForceSince: string | null | undefined, afterHours: number | undefined, now: Date = new Date()): boolean {
  const hours = afterHours ?? 24;
  const since = inForceSince ? new Date(inForceSince).getTime() : NaN;
  return hours > 0 && Number.isFinite(since) && now.getTime() - since > hours * 3_600_000;
}

/** From one rate to another in percent, with one decimal; null when there is nothing to compare. */
export function rateChangePct(before: number | string | null | undefined, now: number | string | null | undefined): number | null {
  const a = Number(before);
  const b = Number(now);
  if (!(a > 0) || !(b > 0)) return null;
  // The + 0 turns the -0 of a very small fall into 0.
  return Math.round(((b - a) / a) * 1000) / 10 + 0;
}

/** The same as text: "+2.7%", "-1%"; empty when nothing changed or there is nothing to compare. */
export function rateChangeText(before: number | string | null | undefined, now: number | string | null | undefined): string {
  const pct = rateChangePct(before, now);
  return pct ? `${pct > 0 ? '+' : ''}${pct.toLocaleString(undefined, { maximumFractionDigits: 1 })}%` : '';
}

/** Why a rate was refused: it is far from the one in force (or, the first time, its two sides are far apart). */
export interface LargeRateChange {
  side: 'buy' | 'sell';
  rate: number | string;
  comparedWith: 'inForce' | 'buyRate';
  other: number | string;
  changePct: number | string;
}

/** The changes a refused rate has to be confirmed for; empty for any other failure. */
export function largeRateChanges(e: unknown): LargeRateChange[] {
  const res = (e as { response?: { status?: number; data?: { code?: string; changes?: LargeRateChange[] } } })?.response;
  return res?.status === 409 && res.data?.code === 'TILL_RATE_LARGE_CHANGE' ? res.data.changes ?? [] : [];
}

/** A rate without trailing zeros ("4,500", "1.2"). */
export function rateText(rate: number | string | null | undefined): string {
  const n = Number(rate);
  return Number.isFinite(n) ? n.toLocaleString(undefined, { maximumFractionDigits: RATE_SCALE }) : '';
}

/**
 * Which way round a rate is written. Stored it is always company-currency units per 1 unit of the other currency; people
 * read it per 1 unit of the stronger one: "1 USD = 3,750 UGX" where the books are in UGX, "1 USD = 7,600 SSP" and not
 * "1 SSP = 0.00013158 USD" where they are in USD. The reports do the same (`rateLine`).
 */
export function perBaseUnit(rate: number | string | null | undefined): boolean {
  const n = Number(rate);
  return n > 0 && n < 1;
}

/** The rate to store for `perOne` units of the other currency per 1 unit of the company's, at the 8 decimals it is kept with. */
export function storedFromPerBase(perOne: number | string): number {
  const n = Number(perOne);
  return n > 0 ? unscaled(scaled(1 / n, RATE_SCALE), RATE_SCALE) : 0;
}

/**
 * A stored rate as units of the other currency per 1 unit of the company's: the shortest number that is stored as this
 * very rate. So 7,600, stored as 0.00013158, is 7,600 again and not 7,599.9392.
 */
export function perBaseFromStored(rate: number | string): number {
  const n = Number(rate);
  if (!(n > 0)) return 0;
  const kept = scaled(n, RATE_SCALE);
  for (let digits = 1; digits <= 15; digits++) {
    const short = Number((1 / n).toPrecision(digits));
    if (scaled(1 / short, RATE_SCALE) === kept) return short;
  }
  return 1 / n;
}

/** A stored rate as it is written: turned round when `perBase`. */
export function shownRate(rate: number | string | null | undefined, perBase = perBaseUnit(rate)): number | string | null {
  if (rate === null || rate === undefined || rate === '') return null;
  return perBase ? perBaseFromStored(rate) : rate;
}

/** The two sides of "1 `one` = `rate` `other`" for a stored rate of `code`. */
export function quotedRate(rate: number | string, code: string, base: string, perBase = perBaseUnit(rate)): { one: string; other: string; rate: string } {
  return { one: perBase ? base : code, other: perBase ? code : base, rate: rateText(shownRate(rate, perBase)) };
}
