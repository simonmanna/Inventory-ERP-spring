/**
 * Card and mobile-money money that is still with the provider (POS readiness W2b). Pure, unit-tested.
 * Input: the sources of `GET /cash-sessions/tender-settlements/sources`.
 */
export interface UnsettledSource {
  accountName: string;
  balance: string | number | null;
  directToBank?: boolean;
}

export interface UnsettledSummary {
  /** Sum of the positive balances of accounts that are swept to the bank. */
  total: number;
  /** How many accounts hold a positive balance. */
  accounts: number;
  /** Card / wallet methods mapped straight to a bank account: nothing to sweep, so the statement cannot match. */
  directToBank: string[];
}

export function unsettledSummary(sources: UnsettledSource[] | null | undefined): UnsettledSummary {
  const out: UnsettledSummary = { total: 0, accounts: 0, directToBank: [] };
  for (const s of sources ?? []) {
    if (s.directToBank) { out.directToBank.push(s.accountName); continue; }
    const balance = Number(s.balance ?? 0);
    if (Number.isFinite(balance) && balance > 0.005) { out.total += balance; out.accounts += 1; }
  }
  out.total = Math.round(out.total * 100) / 100;
  return out;
}
