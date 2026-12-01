import { api } from '@/lib/api';

/** One row of /inventory/product-stock-levels — the same source the Stock Levels page renders. */
export interface StockLevel {
  id: string;
  code: string;
  name: string;
  uom: string | null;
  totalQuantity: number;
  /** Null without inventory_valuation:read (IPR S-2). */
  averageCost: number | null;
  batchTracking?: boolean;
}

/** Loads every page of stock levels for a location (the endpoint caps pageSize at 200). */
export async function fetchAllStockLevels(locationId: string): Promise<StockLevel[]> {
  const out: StockLevel[] = [];
  for (let page = 1; ; page++) {
    const params = new URLSearchParams({ page: String(page), pageSize: '200', locationId });
    const res = await api.get<{ data: StockLevel[]; meta: { totalPages: number } }>(
      `/inventory/product-stock-levels?${params.toString()}`,
    );
    out.push(...(res.data.data ?? []));
    if (page >= (res.data.meta?.totalPages ?? 1)) break;
  }
  return out;
}

/** Filters of the Stock Levels screen. */
export interface StockLevelsFilter {
  search: string;
  locationId: string;
  view: 'all' | 'low' | 'out';
  page: number;
  pageSize: number;
}

/**
 * Query string of the Stock Levels screen (IIP D1 / D6): always paged, stock-tracked goods only (`stockOnly`), and the
 * blank / "all" filters left out.
 */
export function stockLevelsQuery(f: StockLevelsFilter): string {
  const params = new URLSearchParams({ stockOnly: 'true', page: String(f.page), pageSize: String(f.pageSize) });
  if (f.search) params.set('search', f.search);
  if (f.locationId && f.locationId !== 'all') params.set('locationId', f.locationId);
  if (f.view === 'low') params.set('lowStock', 'true');
  if (f.view === 'out') params.set('outOfStock', 'true');
  return params.toString();
}

export const fmtQty = (n: number) =>
  Number(n.toFixed(4)).toLocaleString(undefined, { maximumFractionDigits: 4 });

export const apiErrorMessage = (e: any, fallback: string): string => {
  const m = e?.response?.data?.message;
  return Array.isArray(m) ? m.join(', ') : (m ?? fallback);
};
