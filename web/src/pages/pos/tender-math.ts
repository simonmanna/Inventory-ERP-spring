/**
 * Pure tender arithmetic used by PaymentDialog (extracted in POS remediation W6 so it is unit-tested).
 *
 * A tender LEG is clamped to what is still owed, so legs always sum to the bill (the backend guard); only cash may be
 * handed over in excess, and that excess is the change. Store credit is also capped by the customer's balance.
 */
export function tenderLeg(input: {
  entered: number;
  remaining: number;
  method: string;
  availableCredit?: number;
}): { amount: number; raw: number } | null {
  const { entered, remaining, method } = input;
  if (!Number.isFinite(entered) || entered <= 0 || remaining <= 0) return null;
  let amount = Math.min(entered, remaining);
  // Store credit is capped by the customer's balance, a gift card by the card's balance.
  if (method === 'store_credit' || method === 'gift_card') amount = Math.min(amount, Math.max(0, input.availableCredit ?? 0));
  if (amount <= 0) return null;
  return { amount, raw: method === 'cash' ? entered : amount };
}

/** Change due: each leg's raw handed-over amount minus the amount applied to the bill. */
export function changeDue(legs: { amount: number }[], raw: (number | undefined)[]): number {
  return legs.reduce((s, t, i) => s + Math.max(0, (raw[i] ?? t.amount) - t.amount), 0);
}
