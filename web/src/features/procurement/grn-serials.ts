/**
 * IIP E7: serial numbers typed or scanned on a goods-receipt line — one per unit, separated by new lines, commas or
 * semicolons. Blank entries are dropped and surrounding spaces trimmed; the server rejects repeats and checks the count
 * against the quantity received when the product's serial policy is "required".
 */
export function parseSerials(text: string | undefined | null): string[] {
  if (!text) return [];
  return text
    .split(/[\n,;]+/)
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
}

/** The first serial number listed more than once, or null. */
export function repeatedSerial(serials: string[]): string | null {
  const seen = new Set<string>();
  for (const s of serials) {
    if (seen.has(s)) return s;
    seen.add(s);
  }
  return null;
}
