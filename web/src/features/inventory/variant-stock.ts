import { api } from '@/lib/api';
import type { StockItemWithLocation } from './api';

/**
 * One row of `GET /inventory/items/:productId/variant-stock` (owner request 2026-12-08): a product's on-hand per
 * variant at a location (or every readable one). `variantId` null is the stock held without a variant (received before
 * the product got variants); an archived variant is listed only while it holds stock.
 */
export interface VariantStockRow {
  variantId: string | null;
  name: string | null;
  sku: string | null;
  isActive: boolean;
  quantity: number;
}

/** Query options of a product's per-variant on-hand at a location (shared by pickers and forms through the cache). */
export const variantStockQuery = (productId: string, locationId: string) => ({
  queryKey: ['inventory-variant-stock', productId, locationId] as const,
  queryFn: async () => (await api.get<VariantStockRow[]>(`/inventory/items/${productId}/variant-stock`, {
    params: locationId ? { locationId } : undefined,
  })).data,
  staleTime: 0,
});

/**
 * The on-hand of one variant (`null` = the stock held without a variant) from loaded rows; undefined while the rows
 * are not loaded. A variant missing from loaded rows holds nothing (archived variants without stock are not listed).
 */
export function variantQty(rows: VariantStockRow[] | undefined, variantId: string | null): number | undefined {
  if (!rows) return undefined;
  return rows.find((r) => r.variantId === variantId)?.quantity ?? 0;
}

/** The stock of one location, with its variants when the product has them. */
export interface LocationStock {
  location: StockItemWithLocation['location'];
  quantity: number;
  /** One entry per quant: by variant name, the stock without a variant last. Empty for a product without variants. */
  variants: { id: string | null; name: string | null; sku: string | null; isActive: boolean; quantity: number }[];
}

/**
 * The item detail's stock rows (one per quant: product, variant and location) grouped per location, in the order the
 * locations first appear. A product with variants lists each quant under its location instead of repeating the location.
 */
export function stockByLocation(items: StockItemWithLocation[], hasVariants: boolean): LocationStock[] {
  const byLoc = new Map<string, LocationStock>();
  for (const i of items) {
    const key = i.location?.id ?? '';
    let entry = byLoc.get(key);
    if (!entry) {
      entry = { location: i.location, quantity: 0, variants: [] };
      byLoc.set(key, entry);
    }
    const q = Number(i.quantity);
    entry.quantity += q;
    if (hasVariants || i.variant) {
      entry.variants.push({
        id: i.variant?.id ?? null,
        name: i.variant?.name ?? null,
        sku: i.variant?.sku ?? null,
        isActive: i.variant ? i.variant.isActive : true,
        quantity: q,
      });
    }
  }
  for (const e of byLoc.values()) {
    e.variants.sort((a, b) => (a.name === null ? 1 : b.name === null ? -1 : a.name.localeCompare(b.name)));
  }
  return [...byLoc.values()];
}
