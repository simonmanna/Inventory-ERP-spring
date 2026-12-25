/**
 * What the Report Center adds up (docs/spec/accounting.md, "Report Center page"): which rows count, and what an order is worth in
 * the company's currency. Apart from the page, so that it can be tested without one.
 */

/** The most rows one report lists. */
export const MAX_ROWS = 10_000;

/** Every row of a period; `tooMany` says how many there are when that is more than a page can show, and then `rows` is empty. */
export interface AllRows<T> {
  rows: T[];
  tooMany?: number;
}

/**
 * Reads a paged list to its end, so that a total is the sum of the rows listed and never that of one page. When something new
 * comes in while the list is read, a row moves to the next page: it is taken once, and the last one is still read. A list that
 * ends early, or that lost a row in between so that another one may have been passed over, is an error and not a shorter report.
 */
export async function readAll<T extends { id: string }>(
  readPage: (page: number) => Promise<{ data: T[]; total: number }>,
  maxRows = MAX_ROWS,
): Promise<AllRows<T>> {
  const rows = new Map<string, T>();
  let atStart: number | undefined;
  for (let page = 1, more = true; more; page++) {
    const { data, total } = await readPage(page);
    if (total > maxRows) return { rows: [], tooMany: total };
    atStart ??= total;
    const before = rows.size;
    for (const row of data) rows.set(row.id, row);
    more = rows.size < total && rows.size > before;
    if (total < atStart || (!more && rows.size < atStart)) throw new Error('The list changed while it was read');
  }
  return { rows: [...rows.values()] };
}

/** Spent is what was approved or posted, as in the expense reports: no draft, and nothing returned, rejected or voided. */
export const isSpent = (expense: { status: string }) => ['APPROVED', 'POSTED'].includes(expense.status);

/** Bought is every order that is neither a draft nor cancelled, as on the purchase dashboards. */
export const isOrdered = (order: { status: string }) => !['draft', 'cancelled'].includes(order.status);

export interface OrderAmounts {
  currencyCode: string;
  /** Company currency for one unit of the order's own. */
  exchangeRate: string | number | null;
  subtotal: string | number;
  taxAmount: string | number;
  totalAmount: string | number;
}

/**
 * An order in the company's currency, at the rate on the order. An order in another currency is rounded before it is added up:
 * otherwise subtotal and tax would not give the total shown beside them.
 */
export function orderValue(order: OrderAmounts, companyCurrency: string, decimals: number) {
  const rate = order.currencyCode === companyCurrency ? 1 : Number(order.exchangeRate) || 1;
  if (rate === 1) return { subtotal: Number(order.subtotal), tax: Number(order.taxAmount), total: Number(order.totalAmount) };
  const converted = (amount: string | number) => Number((Number(amount) * rate).toFixed(decimals));
  const subtotal = converted(order.subtotal);
  const tax = converted(order.taxAmount);
  return { subtotal, tax, total: subtotal + tax };
}
