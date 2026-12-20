/**
 * The till's currency (POS readiness W2b). The organisation's own currency code, never a guess: when it is not known
 * (a public page, a store not loaded yet) the code is '' and an amount prints as a plain number.
 */
import { useAuthStore } from '@/stores/auth.store';

/** The organisation's currency code, '' when unknown. */
export const orgCur = (): string => useAuthStore.getState().organization?.currencyCode ?? '';

/** Notes and coins counted at shift close, largest first, per currency. */
const FACES: Record<string, number[]> = {
  UGX: [50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100, 50],
  KES: [1000, 500, 200, 100, 50, 20, 10, 5, 1],
  TZS: [10000, 5000, 2000, 1000, 500, 200, 100, 50],
  RWF: [5000, 2000, 1000, 500, 100, 50, 20, 10, 5],
  SSP: [1000, 500, 100, 50, 25, 20, 10, 5, 1],
  ETB: [200, 100, 50, 10, 5, 1],
  IDR: [100000, 50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100],
  USD: [100, 50, 20, 10, 5, 2, 1, 0.25, 0.1, 0.05, 0.01],
  EUR: [500, 200, 100, 50, 20, 10, 5, 2, 1, 0.5, 0.2, 0.1, 0.05, 0.02, 0.01],
  GBP: [50, 20, 10, 5, 2, 1, 0.5, 0.2, 0.1, 0.05, 0.02, 0.01],
  AED: [1000, 500, 200, 100, 50, 20, 10, 5, 1, 0.5, 0.25],
  SAR: [500, 100, 50, 10, 5, 1, 0.5, 0.25, 0.1, 0.05],
  EGP: [200, 100, 50, 20, 10, 5, 1, 0.5, 0.25],
};

/** Minor units of a currency per the browser's data (2 when it cannot say). */
function minorUnits(code: string): number {
  try {
    return new Intl.NumberFormat('en', { style: 'currency', currency: code }).resolvedOptions().maximumFractionDigits ?? 2;
  } catch {
    return 2;
  }
}

/**
 * The faces to count for `code`. A currency without a list of its own gets the usual 1-2-5 steps: whole units only
 * for a currency without cents, down to 0.01 otherwise. The cashier can always type one total instead.
 */
export function cashDenominations(code?: string | null): number[] {
  const c = String(code ?? '').toUpperCase();
  if (FACES[c]) return FACES[c];
  if (c && minorUnits(c) === 0) return [50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100, 50, 20, 10, 5, 1];
  return [1000, 500, 200, 100, 50, 20, 10, 5, 2, 1, 0.5, 0.25, 0.1, 0.05, 0.01];
}

/** Sum of a note-by-note count, kept on the cent grid (0.1 × 3 never prints as 0.30000000000000004). */
export function denominationTotal(faces: number[], counts: Record<number, string | undefined>): number {
  const sum = faces.reduce((s, face) => s + face * (parseInt(counts[face] || '0', 10) || 0), 0);
  return Math.round(sum * 100) / 100;
}
