/** Paged-list helpers (pure, unit-tested). */

/** Page size for the full-catalog read (the products list accepts up to 1000). */
export const CATALOG_PAGE_SIZE = 500;

/**
 * Read every page of a paged list: pages of `pageSize` until a short page (or the served `totalPages`). `maxPages`
 * bounds a misbehaving server. Pure apart from `fetchPage`, unit-tested.
 */
export async function fetchAllPages<T>(
  fetchPage: (page: number, pageSize: number) => Promise<{ data?: T[]; meta?: { totalPages?: number } }>,
  pageSize = CATALOG_PAGE_SIZE,
  maxPages = 200,
): Promise<T[]> {
  const out: T[] = [];
  for (let page = 1; page <= maxPages; page += 1) {
    const res = await fetchPage(page, pageSize);
    const rows = res.data ?? [];
    out.push(...rows);
    const totalPages = Number(res.meta?.totalPages ?? 0);
    if (rows.length < pageSize || (totalPages > 0 && page >= totalPages)) break;
  }
  return out;
}
