/**
 * The drawers a till keeps in other currencies (ADR-S106): what the shift screens count. Pure, unit-tested.
 *
 * A shift has one drawer per currency its register holds. Each is counted on its own, in its own currency; the
 * company's own drawer keeps its place on the shift screens.
 */
import { faces, type TillCurrencies } from './till-currency';

/** One drawer to count. `expected` is null when it is hidden (a blind count) or not known. */
export interface CurrencyDrawer {
  currency: string;
  decimals: number;
  expected: number | null;
  /** Notes and coins, largest first; empty when the list is not known. */
  faces: number[];
}

/** What was counted: the total typed per currency, or a count per note. */
export interface DrawerCountState {
  totals: Record<string, string>;
  /** Per currency: face value → number of pieces. Present only for a currency counted note by note. */
  pieces: Record<string, Record<string, string>>;
}

export const EMPTY_DRAWER_COUNTS: DrawerCountState = { totals: {}, pieces: {} };

function numOrNull(v: unknown): number | null {
  if (v === null || v === undefined || v === '') return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

/**
 * The drawers of a shift from its reconciliation (`currencies[]` of `GET /cash-sessions/:id/reconciliation`), with the
 * notes of each currency from the till's own list. `expectedCash` is null for a cashier who closes blind.
 */
export function drawersOfShift(
  currencies: Array<{ currency?: string; decimals?: number; expectedCash?: unknown }> | null | undefined,
  till: TillCurrencies | null | undefined,
): CurrencyDrawer[] {
  return (currencies ?? []).filter((c) => !!c.currency).map((c) => {
    const known = till?.currencies.find((t) => t.currencyCode === c.currency);
    return {
      currency: String(c.currency),
      decimals: Number(c.decimals ?? known?.decimals ?? 2),
      expected: numOrNull(c.expectedCash),
      faces: faces(known),
    };
  });
}

/**
 * The drawers of a register before a shift opens (`currencies[]` of `GET /cash-registers/:id/drawer-balance`): what the
 * ledger says each holds.
 */
export function drawersOfRegister(
  currencies: Array<{ currencyCode?: string; decimals?: number; ledger?: unknown }> | null | undefined,
  till: TillCurrencies | null | undefined,
): CurrencyDrawer[] {
  return (currencies ?? []).filter((c) => !!c.currencyCode).map((c) => {
    const known = till?.currencies.find((t) => t.currencyCode === c.currencyCode);
    return {
      currency: String(c.currencyCode),
      decimals: Number(c.decimals ?? known?.decimals ?? 2),
      expected: numOrNull(c.ledger),
      faces: faces(known),
    };
  });
}

/**
 * The drawers of a till that cannot reach the server: the currencies its register keeps a drawer for, from the last
 * list the till read. What each should hold is not known; the server works it out when the close syncs.
 */
export function drawersOffline(till: TillCurrencies | null | undefined): CurrencyDrawer[] {
  if (!till?.enabled) return [];
  return till.currencies.filter((c) => c.hasDrawer).map((c) => ({
    currency: c.currencyCode, decimals: Number(c.decimals ?? 2), expected: null, faces: faces(c),
  }));
}

/** The total of a note-by-note count, on the currency's own decimals. */
export function piecesTotal(pieces: Record<string, string> | undefined, decimals: number): number {
  let sum = 0;
  for (const [face, count] of Object.entries(pieces ?? {})) sum += Number(face) * (parseInt(count || '0', 10) || 0);
  return Number(sum.toFixed(decimals));
}

/** What was counted for a drawer: the notes when it was counted note by note, else the total typed. Null: nothing yet. */
export function countedOf(drawer: CurrencyDrawer, state: DrawerCountState): number | null {
  const pieces = state.pieces[drawer.currency];
  if (pieces) return piecesTotal(pieces, drawer.decimals);
  const text = (state.totals[drawer.currency] ?? '').trim();
  if (text === '') return null;
  const n = Number(text);
  return Number.isFinite(n) && n >= 0 ? n : null;
}

/** Counted less expected, or null when either is not known. Positive: over; negative: short. */
export function drawerDifference(drawer: CurrencyDrawer, state: DrawerCountState): number | null {
  const counted = countedOf(drawer, state);
  if (counted === null || drawer.expected === null) return null;
  return Number((counted - drawer.expected).toFixed(drawer.decimals));
}

/** A drawer that does not hold what it should: `amount` is without a sign, `kind` says which way it is off. */
export interface CashDifference {
  currency: string;
  amount: number;
  kind: 'shortage' | 'overage';
}

/** Which way a counted difference (counted − expected) is off; null when it is exact or not known. */
export function differenceKind(difference: number | string | null | undefined): CashDifference['kind'] | null {
  const n = Number(difference ?? 0);
  if (!Number.isFinite(n) || Math.abs(n) <= 1e-9) return null;
  return n < 0 ? 'shortage' : 'overage';
}

/** The drawers that are off, in the order given; exact ones and ones that are not known are left out. */
export function cashDifferences(rows: Array<{ currency: string; difference: number | null }>): CashDifference[] {
  return rows.flatMap(({ currency, difference }) => {
    const kind = differenceKind(difference);
    return kind === null ? [] : [{ currency, amount: Math.abs(Number(difference)), kind }];
  });
}

export interface DrawerCountInput {
  currency: string;
  counted: number;
  denomination?: Record<string, number>;
}

/**
 * `closingCurrencies` of a close or handover. A drawer that should hold money, or whose amount is hidden, must be
 * counted (`missing`); one that should be empty counts as zero when nothing was entered. `invalid` lists counts with
 * more decimals than the currency has.
 */
export function closingCounts(drawers: CurrencyDrawer[], state: DrawerCountState): {
  counts: DrawerCountInput[]; missing: string[]; invalid: string[];
} {
  const counts: DrawerCountInput[] = [];
  const missing: string[] = [];
  const invalid: string[] = [];
  for (const d of drawers) {
    const counted = countedOf(d, state);
    if (counted === null) {
      if (d.expected === null || Math.abs(d.expected) > 1e-9 || (state.totals[d.currency] ?? '').trim() !== '') missing.push(d.currency);
      continue;
    }
    if (Number(counted.toFixed(d.decimals)) !== counted) { invalid.push(d.currency); continue; }
    const pieces = state.pieces[d.currency];
    const denomination = pieces
      ? Object.fromEntries(Object.entries(pieces).map(([f, c]) => [f, parseInt(c || '0', 10) || 0] as [string, number]).filter(([, c]) => c > 0))
      : undefined;
    counts.push(denomination && Object.keys(denomination).length > 0 ? { currency: d.currency, counted, denomination } : { currency: d.currency, counted });
  }
  return { counts, missing, invalid };
}

export interface DrawerFloatInput {
  currency: string;
  amount: number;
  denomination?: Record<string, number>;
}

/**
 * `openingCurrencies` of an opening: only the drawers the cashier counted. A drawer left alone opens with what its
 * ledger holds and nothing is posted. `differs` lists the counted drawers that do not match their ledger.
 */
export function openingFloats(drawers: CurrencyDrawer[], state: DrawerCountState): {
  floats: DrawerFloatInput[]; differs: Array<{ currency: string; difference: number }>; invalid: string[];
} {
  const floats: DrawerFloatInput[] = [];
  const differs: Array<{ currency: string; difference: number }> = [];
  const invalid: string[] = [];
  for (const d of drawers) {
    const counted = countedOf(d, state);
    if (counted === null) {
      if ((state.totals[d.currency] ?? '').trim() !== '') invalid.push(d.currency);
      continue;
    }
    if (Number(counted.toFixed(d.decimals)) !== counted) { invalid.push(d.currency); continue; }
    const pieces = state.pieces[d.currency];
    const denomination = pieces
      ? Object.fromEntries(Object.entries(pieces).map(([f, c]) => [f, parseInt(c || '0', 10) || 0] as [string, number]).filter(([, c]) => c > 0))
      : undefined;
    floats.push(denomination && Object.keys(denomination).length > 0 ? { currency: d.currency, amount: counted, denomination } : { currency: d.currency, amount: counted });
    const difference = drawerDifference(d, state);
    if (difference !== null && Math.abs(difference) > 1e-9) differs.push({ currency: d.currency, difference });
  }
  return { floats, differs, invalid };
}

/**
 * What the boxes of an opening show: each drawer starts at what its ledger holds until the cashier types something else.
 * A box that was emptied stays empty, and so does one whose amount is not known.
 */
export function openingState(drawers: CurrencyDrawer[], typed: DrawerCountState): DrawerCountState {
  const totals = { ...typed.totals };
  for (const d of drawers) if (totals[d.currency] === undefined && d.expected !== null) totals[d.currency] = String(d.expected);
  return { totals, pieces: typed.pieces };
}

/** The currencies of an opening that have no amount yet: each drawer of the till is stated, an empty one with 0. */
export function openingMissing(drawers: CurrencyDrawer[], state: DrawerCountState): string[] {
  return drawers.filter((d) => !state.pieces[d.currency] && (state.totals[d.currency] ?? '').trim() === '').map((d) => d.currency);
}

/**
 * ADR-S106: the accounts a cash movement of a drawer may go to or come from. A drawer of another currency moves
 * against a cash or bank account held in that currency, or against an account that holds no money (an expense). The
 * company's own drawer ('') moves against every account that is not held in another currency. Anything else would be
 * an exchange, which the server refuses for a drawer movement.
 */
export function counterpartsOf<T extends { currencyId?: string | null; cash?: boolean }>(
  accounts: T[], drawerCurrency: string, baseCurrency: string,
): T[] {
  const base = baseCurrency.toUpperCase();
  return accounts.filter((a) => {
    const code = (a.currencyId ?? '').toString().toUpperCase();
    const held = code && code !== base ? code : '';
    return held === drawerCurrency.toUpperCase() || (held === '' && a.cash === false);
  });
}
