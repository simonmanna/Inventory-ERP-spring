/**
 * Where the browser keeps the balances. The list stores the rows of its page, the detail page one row: they need different
 * keys, or a list with a single customer finds the one row where it expects a list. The first parts stay the same, so
 * refreshing `['sales']` or `['supplier-balances']` reaches both.
 */
export const customerBalancesKey = (ids: string) => ['sales', 'customer-balances', 'list', ids];
export const customerBalanceKey = (id: string | undefined) => ['sales', 'customer-balances', 'one', id];
export const supplierBalancesKey = (ids: string) => ['supplier-balances', 'list', ids];
export const supplierBalanceKey = (id: string | undefined) => ['supplier-balances', 'one', id];
