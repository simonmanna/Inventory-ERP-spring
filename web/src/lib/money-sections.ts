/** Paths of the Cash and Banks area. The overview sits on the root; one account's page is `/accounts/cash-accounts/:id`. */
export const MONEY_ROOT = '/accounts/cash-accounts';
export const MONEY_SECTIONS = {
  overview: MONEY_ROOT,
  accounts: `${MONEY_ROOT}/accounts`,
  activity: `${MONEY_ROOT}/activity`,
  settlements: `${MONEY_ROOT}/settlements`,
} as const;

/** The section a path belongs to, or null outside Cash and Banks. A single account's page belongs to Accounts. */
export function moneySectionOf(pathname: string): string | null {
  const path = pathname.replace(/\/+$/, '');
  if (path === MONEY_ROOT) return MONEY_ROOT;
  if (!path.startsWith(`${MONEY_ROOT}/`)) return null;
  return Object.values(MONEY_SECTIONS).find((s) => s === path) ?? MONEY_SECTIONS.accounts;
}
