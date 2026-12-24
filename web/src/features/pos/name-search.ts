/**
 * Name search at the till (pure, unit-tested). The catalogue answers every product that holds the text anywhere, in
 * alphabetical order: "gin" listed "Bavaria Original" before any gin. Here the products whose name begins with the text
 * come first, then those with a word that begins with it, then the rest.
 */
interface Named {
  name?: string | null;
  sku?: string | null;
  barcode?: string | null;
  code?: string | null;
}

const fold = (s: unknown): string => String(s ?? '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').trim();

/** 0 = the name begins with the text, 1 = a word does, 2 = the text is inside a word, 3 = not in the name. */
export function nameRank(name: string | null | undefined, term: string): number {
  const n = fold(name);
  const t = fold(term);
  if (!t || !n.includes(t)) return 3;
  if (n.startsWith(t)) return 0;
  return n.split(/[^\p{L}\p{N}]+/u).some((w) => w.startsWith(t.split(/\s+/)[0])) ? 1 : 2;
}

/** The same products, best name matches first; products of one rank keep their order. */
export function rankByName<T extends Named>(products: readonly T[], term: string): T[] {
  if (!fold(term)) return [...products];
  return products
    .map((p, i) => ({ p, i, r: nameRank(p.name, term) }))
    .sort((a, b) => a.r - b.r || a.i - b.i)
    .map((x) => x.p);
}

/** Products whose name holds every word typed, best first (the till's own copy of the catalogue). */
export function matchNames<T extends Named>(products: readonly T[], term: string): T[] {
  const words = fold(term).split(/\s+/).filter(Boolean);
  if (!words.length) return [];
  return rankByName(products.filter((p) => { const n = fold(p.name); return words.every((w) => n.includes(w)); }), term);
}

/** True when the text is one product's own code (sku, barcode or product code). */
export function isProductCode(products: readonly Named[], text: string): boolean {
  const t = fold(text);
  return !!t && products.some((p) => fold(p.sku) === t || fold(p.barcode) === t || fold(p.code) === t);
}
