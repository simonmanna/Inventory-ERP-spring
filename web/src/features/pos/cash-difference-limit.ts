/** The company's setting: from which difference between counted and expected cash another person approves a close. */
export const CASH_DIFFERENCE_LIMIT_KEY = 'cash.varianceApprovalThreshold';

/** The amount typed, or null when it is not an amount above 0 (the server refuses it too). */
export function cashDifferenceLimit(typed: string): number | null {
  const text = typed.trim();
  if (!/^\d+(\.\d+)?$/.test(text)) return null;
  const amount = Number(text);
  return Number.isFinite(amount) && amount > 0 ? amount : null;
}
