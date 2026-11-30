/** IIP E4 — pure helpers for barcode scans on the stock entry forms (kept free of React for unit tests). */

export interface ScanHit { productId: string; variantId?: string | null; quantity?: number | null }

/** The count lines a scan matches: same product, and the same variant when the barcode names one. */
export function countLinesFor<L extends { productId: string; variantId?: string | null }>(lines: L[], hit: ScanHit): L[] {
  return lines.filter((ln) => ln.productId === hit.productId && (!hit.variantId || ln.variantId === hit.variantId));
}

/** The counted quantity after one scan: blank counts as 0; a pack barcode adds its pack quantity. */
export function countedAfterScan(current: string | null | undefined, packQty?: number | null): string {
  const base = current == null || current.trim() === '' ? 0 : Number(current);
  const next = (Number.isFinite(base) ? base : 0) + (packQty && packQty > 0 ? packQty : 1);
  return String(Number(next.toFixed(4)));
}
