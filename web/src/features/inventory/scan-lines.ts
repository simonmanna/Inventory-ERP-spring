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
  return String(Number(next.toFixed(6)));
}

export interface QtyLine { productId: string; variantId?: string | null; quantity: number }

/**
 * A scan on a document form: adds the barcode's quantity (a pack's units, else 1) to the line that already holds the
 * product and variant, else fills the first empty line, else adds a line.
 */
export function scanInto<L extends QtyLine>(lines: L[], hit: ScanHit, blank: () => L, patch: Partial<L> = {}): L[] {
  const add = hit.quantity && hit.quantity > 0 ? hit.quantity : 1;
  const variantId = hit.variantId ?? null;
  const same = lines.findIndex((l) => l.productId === hit.productId && (l.variantId ?? null) === variantId);
  if (same >= 0) {
    return lines.map((l, i) => (i === same ? { ...l, quantity: Number(((Number(l.quantity) || 0) + add).toFixed(6)) } : l));
  }
  const filled = (l: L): L => ({ ...l, ...patch, productId: hit.productId, variantId, quantity: add });
  const open = lines.findIndex((l) => !l.productId);
  return open >= 0 ? lines.map((l, i) => (i === open ? filled(l) : l)) : [...lines, filled(blank())];
}
