/** POS terminals readiness W3: small rules of the till's safe drop and bank deposit dialogs. */
import { tx } from '@/lib/i18n/tx';

/** Why a typed amount cannot be sent, or null when it can. */
export function cashAmountProblem(raw: string): string | null {
  const n = Number(raw);
  if (raw.trim() === '' || !Number.isFinite(n) || n <= 0) return tx('Enter an amount above zero');
  return null;
}

/** The movement reason of a safe drop: the server requires one; the cashier's note is appended. */
export function dropReason(note: string): string {
  const trimmed = note.trim();
  return trimmed ? `Safe drop: ${trimmed}` : 'Safe drop';
}
