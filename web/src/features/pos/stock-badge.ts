/**
 * POS terminals readiness W3: the stock badge on a till tile. Informative only: the sale is still checked by the
 * server's stock rules at checkout.
 */
import { tx } from '@/lib/i18n/tx';

/** At or below this many units a tile shows the amber "low" badge. */
export const LOW_STOCK_AT = 5;

export interface StockBadge { text: string; tone: 'out' | 'low' | 'ok' }

export interface StockLevelsLike {
  products?: Array<{ productId: string; variantId: string | null; available: string | number }>;
  menuItems?: Array<{ menuItemId: string; servings: number }>;
}

/** What each product can still sell: its variants added up (a tile stands for the whole product). */
export function productStockIndex(levels: StockLevelsLike | undefined): Map<string, number> {
  const out = new Map<string, number>();
  for (const row of levels?.products ?? []) {
    const n = Number(row.available);
    if (!Number.isFinite(n)) continue;
    out.set(row.productId, (out.get(row.productId) ?? 0) + n);
  }
  return out;
}

/** Whole servings each inventory-tracked menu item can still make. */
export function menuStockIndex(levels: StockLevelsLike | undefined): Map<string, number> {
  const out = new Map<string, number>();
  for (const row of levels?.menuItems ?? []) {
    if (Number.isFinite(Number(row.servings))) out.set(row.menuItemId, Number(row.servings));
  }
  return out;
}

/** A quantity for a small badge: whole numbers as they are, others with at most two decimals. */
export function badgeQty(n: number): string {
  return Number.isInteger(n) ? String(n) : String(Math.floor(n * 100) / 100);
}

/** The badge of a tile, or null when the item is not stock-tracked (no figure known). */
export function stockBadge(available: number | undefined, lowAt: number = LOW_STOCK_AT): StockBadge | null {
  if (available === undefined || !Number.isFinite(available)) return null;
  if (available <= 0) return { text: tx('Out of stock'), tone: 'out' };
  if (available <= lowAt) return { text: tx('{{n}} left', { n: badgeQty(available) }), tone: 'low' };
  return { text: tx('{{n}} in stock', { n: badgeQty(available) }), tone: 'ok' };
}
