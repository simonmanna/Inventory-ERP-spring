/**
 * ADR-S106 section 20: the cash book of a till that keeps a drawer in more than one currency. The server says what came
 * in and what went out of each drawer, transaction by transaction; here is what the screens share. Pure, unit-tested.
 *
 * The currencies always stand in the server's order: the other ones first, the company's own last. An amount that is
 * null is hidden from the caller (they close blind), never a zero.
 */
import type { DailyReconciliationRow } from '@/pages/pos/types';

/** One drawer of a shift: opening, what came in, what went out, and what it should hold. */
export interface BookDrawer {
  currency: string;
  decimals: number;
  /** The drawer of the company's own currency. */
  own: boolean;
  accountId?: string | null;
  accountCode?: string | null;
  accountName?: string | null;
  opening: string | null;
  received: string | null;
  changeGiven: string | null;
  refunded: string | null;
  cashIn: string | null;
  cashOut: string | null;
  in: string | null;
  out: string | null;
  expected: string | null;
  counted: string | null;
  difference: string | null;
}

export interface BookAmount { currency: string; in: string | null; out: string | null; balance: string | null }

/** The part of a transaction that is in no drawer: mobile money, a card. */
export interface BookOther { label: string; currency: string; amount: string; out: boolean }

export interface BookTransaction {
  id: string;
  at: string;
  kind: 'sale' | 'refund' | 'supplier_payment' | 'pay_in' | 'pay_out' | 'adjustment' | string;
  invoiceId: string | null;
  number: string | null;
  reason: string | null;
  amounts: BookAmount[];
  other: BookOther[];
}

/** A drawer of a register without looking at a shift (`drawers[]` of `GET /cash-registers/:id/drawer-balance`). */
export interface RegisterDrawer {
  currency: string;
  decimals: number;
  own: boolean;
  accountId?: string | null;
  accountCode?: string | null;
  accountName?: string | null;
  ledger: string | number | null;
}

/** What a transaction moved in one drawer; undefined when it did not touch it. */
export function amountIn(t: BookTransaction, currency: string): BookAmount | undefined {
  return t.amounts.find((a) => a.currency === currency);
}

/** Zero or nothing: a figure that needs no line of its own. A hidden one (null) is not nothing. */
export function isZero(amount: string | number | null | undefined): boolean {
  return amount !== null && amount !== undefined && Number(amount) === 0;
}

/**
 * The decimals figures that stand together are written with: none while all of them are whole, else those of their
 * currency (6.00, 0.80 and 16.20 under one another).
 */
export function centsShown(figures: ReadonlyArray<string | number | null | undefined>, decimals: number): number {
  return figures.some((v) => v !== null && v !== undefined && !Number.isInteger(Number(v))) ? decimals : 0;
}

/** Adds decimals as whole numbers of 10^-decimals, so that a sum of cents stays a sum of cents. */
function sum(amounts: Array<string | number>, decimals: number): number {
  const unit = 10 ** decimals;
  return amounts.reduce<number>((total, a) => total + Math.round(Number(a) * unit), 0) / unit;
}

/** What the shift took that is in no drawer, by its name: "Mobile money USD 20". What went back on it is taken off. */
export function paidOtherwise(transactions: readonly BookTransaction[]): Array<{ label: string; currency: string; amount: number }> {
  const found = new Map<string, { label: string; currency: string; amounts: number[] }>();
  for (const t of transactions) {
    for (const o of t.other) {
      const key = `${o.label}|${o.currency}`;
      const entry = found.get(key) ?? { label: o.label, currency: o.currency, amounts: [] };
      entry.amounts.push(o.out ? -Number(o.amount) : Number(o.amount));
      found.set(key, entry);
    }
  }
  return [...found.values()].map((e) => ({ label: e.label, currency: e.currency, amount: sum(e.amounts, 6) }));
}

export interface CurrencyFigure { currency: string; decimals: number; value: string | number | null }

/**
 * One figure of a shift in each of its currencies, the company's own last; only that one for a shift with one drawer.
 * `others` is `currencies[]` of the shift list or of the day.
 */
export function perCurrency<T extends { currency: string; decimals: number }>(
  others: readonly T[] | null | undefined, pick: (row: T) => string | number | null | undefined,
  own: { currency: string; decimals: number; value: string | number | null | undefined },
): CurrencyFigure[] {
  return [
    ...(others ?? []).map((o) => ({ currency: o.currency, decimals: Number(o.decimals), value: pick(o) ?? null })),
    { currency: own.currency, decimals: own.decimals, value: own.value ?? null },
  ];
}

export interface DayCurrency {
  currency: string;
  decimals: number;
  opening: number;
  /** Null while a till's cash is hidden from the caller. */
  sales: number | null;
  expected: number | null;
}

/**
 * The other currencies of a day, as `dayCash` states the company's own: what the tills began with (the first shift of
 * each till), what they took, and what they should hold at the end of the last shift.
 */
export function dayCurrencies(shifts: readonly DailyReconciliationRow[]): DayCurrency[] {
  interface Found { decimals: number; first: Map<string, string>; last: Map<string, string | null>; sales: Array<string | null> }
  const found = new Map<string, Found>();
  for (const shift of shifts) {
    const till = shift.cashRegisterId ?? shift.cashRegisterName;
    for (const c of shift.currencies ?? []) {
      const entry: Found = found.get(c.currency) ?? { decimals: Number(c.decimals), first: new Map(), last: new Map(), sales: [] };
      if (!entry.first.has(till)) entry.first.set(till, c.openingFloat);
      entry.last.set(till, c.expectedCash);
      entry.sales.push(c.salesTotal);
      found.set(c.currency, entry);
    }
  }
  const known = (values: Array<string | null>, decimals: number) =>
    (values.some((v) => v === null || v === undefined) ? null : sum(values as string[], decimals));
  return [...found.entries()].map(([currency, e]) => ({
    currency,
    decimals: e.decimals,
    opening: sum([...e.first.values()], e.decimals),
    sales: known(e.sales, e.decimals),
    expected: known([...e.last.values()], e.decimals),
  }));
}
