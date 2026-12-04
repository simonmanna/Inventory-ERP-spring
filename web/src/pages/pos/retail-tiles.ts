// Retail POS tiles: soft, deterministic tints and monograms for products/categories without a photo.

const TINTS: Array<{ bg: string; fg: string }> = [
  { bg: 'linear-gradient(145deg, #eef4ff 0%, #dce8ff 100%)', fg: '#1d4ed8' },
  { bg: 'linear-gradient(145deg, #ecfdf5 0%, #d1fae5 100%)', fg: '#047857' },
  { bg: 'linear-gradient(145deg, #fff7ed 0%, #ffedd5 100%)', fg: '#c2410c' },
  { bg: 'linear-gradient(145deg, #f5f3ff 0%, #e9e3ff 100%)', fg: '#6d28d9' },
  { bg: 'linear-gradient(145deg, #fdf2f8 0%, #fce4f1 100%)', fg: '#be185d' },
  { bg: 'linear-gradient(145deg, #ecfeff 0%, #cffafe 100%)', fg: '#0e7490' },
  { bg: 'linear-gradient(145deg, #fefce8 0%, #fef3c7 100%)', fg: '#a16207' },
  { bg: 'linear-gradient(145deg, #f1f5f9 0%, #e2e8f0 100%)', fg: '#334155' },
];

/** Stable tint for an id/name, so a product keeps its colour between visits. */
export function softTint(seed: string): { bg: string; fg: string } {
  let h = 0;
  for (let i = 0; i < seed.length; i++) h = (h * 31 + seed.charCodeAt(i)) | 0;
  return TINTS[Math.abs(h) % TINTS.length];
}

/** Up to two initials from the first words that start with a letter or digit. */
export function monogram(name: string): string {
  const words = name.split(/[\s\-–—/,.()&]+/).filter((w) => /^[\p{L}\p{N}]/u.test(w));
  const letters = words.slice(0, 2).map((w) => [...w][0]).join('');
  return (letters || [...name.trim()][0] || '?').toUpperCase();
}
