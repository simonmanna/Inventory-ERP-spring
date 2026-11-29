/**
 * Accounts a customer receipt may name as its tender account, mirroring the server rule in
 * `TenderAccount.ALLOWED_CATEGORIES_BY_METHOD` (backend accounting/application/TenderAccount.java). The server stays the
 * authority; this only keeps the picker from offering accounts it would refuse.
 */
export interface TenderAccountCandidate {
  id: string;
  /** Account category key (`cash`, `petty_cash`, `bank`, `mobile_money`, ...), as `GET /accounts/cash-flow` returns it. */
  accountType: string;
  currencyCode?: string | null;
  currencyState?: 'functional' | 'designated' | 'undesignated';
  /** `drawer` = a register drawer: money moves through register shifts, not through a back-office receipt. */
  restrictions?: string[];
}

/** Methods whose account may be picked. Card always goes to the configured card clearing account. */
export const PICKABLE_TENDER_CATEGORIES: Readonly<Record<string, readonly string[]>> = {
  cash: ['cash', 'petty_cash'],
  bank: ['bank'],
  cheque: ['bank'],
  mobile_money: ['mobile_money'],
};

/** The accounts the picker offers for {@code method}: the method's categories, the base currency, no register drawers. */
export function tenderAccountsFor<T extends TenderAccountCandidate>(method: string, accounts: T[], baseCurrency: string): T[] {
  const categories = PICKABLE_TENDER_CATEGORIES[method];
  if (!categories) return [];
  return accounts.filter((a) =>
    categories.includes(a.accountType)
    && (a.currencyState == null || a.currencyState === 'functional')
    && (!a.currencyCode || a.currencyCode === baseCurrency)
    && !(a.restrictions ?? []).includes('drawer'));
}
