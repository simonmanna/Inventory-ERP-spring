import type { DailyReconciliationRow } from '../types';

/**
 * What the tills began a day with and what they should hold at its end: the first and the last shift of each till.
 * Adding up every shift counted the same notes again each time a till was handed over. `expected` is null while a till's
 * cash is hidden from the caller (blind close). The shifts come in the order they were opened.
 */
export function dayCash(shifts: readonly DailyReconciliationRow[]): { tills: number; opening: number; expected: number | null } {
  const first = new Map<string, DailyReconciliationRow>();
  const last = new Map<string, DailyReconciliationRow>();
  for (const shift of shifts) {
    const till = shift.cashRegisterId ?? shift.cashRegisterName;
    if (!first.has(till)) first.set(till, shift);
    last.set(till, shift);
  }
  const sum = (values: (string | null)[]) => values.reduce((cents, v) => cents + Math.round(Number(v ?? 0) * 100), 0) / 100;
  const ends = [...last.values()].map((s) => s.expectedCash as string | null);
  return {
    tills: first.size,
    opening: sum([...first.values()].map((s) => s.openingFloat)),
    expected: ends.some((v) => v == null) ? null : sum(ends),
  };
}
