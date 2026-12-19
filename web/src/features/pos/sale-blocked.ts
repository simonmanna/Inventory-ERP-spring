/**
 * Products the till may offer as a tile.
 *
 * The till catalogue (`GET /pos/catalog/products`) marks a product the lifecycle policy does not let the point of
 * sale sell (not released yet, obsolete) with `saleBlocked: true`. The server refuses such a product on the order
 * (`LIFECYCLE_BLOCKED`), so a tile, a search hit or a category count for it would only lead to a refused sale.
 *
 * This must run on the rows as the catalogue returns them: the grid maps them to a smaller tile shape that does not
 * carry the flag.
 */
export function withoutSaleBlocked<T extends { saleBlocked?: boolean | null }>(products: readonly T[]): T[] {
  return products.filter((p) => p.saleBlocked !== true);
}
