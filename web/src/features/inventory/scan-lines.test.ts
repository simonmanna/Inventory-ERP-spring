import { describe, expect, it } from 'vitest';
import { countLinesFor, countedAfterScan } from './scan-lines';

describe('scan helpers (IIP E4)', () => {
  const lines = [
    { id: 'a', productId: 'p1', variantId: null },
    { id: 'b', productId: 'p2', variantId: 'v1' },
    { id: 'c', productId: 'p2', variantId: 'v2' },
  ];

  it('matches by product, and by variant when the barcode names one', () => {
    expect(countLinesFor(lines, { productId: 'p1' }).map((l) => l.id)).toEqual(['a']);
    expect(countLinesFor(lines, { productId: 'p2' }).map((l) => l.id)).toEqual(['b', 'c']);
    expect(countLinesFor(lines, { productId: 'p2', variantId: 'v2' }).map((l) => l.id)).toEqual(['c']);
    expect(countLinesFor(lines, { productId: 'nope' })).toEqual([]);
  });

  it('adds one per scan, or the pack quantity', () => {
    expect(countedAfterScan('')).toBe('1');
    expect(countedAfterScan(null)).toBe('1');
    expect(countedAfterScan('2.5')).toBe('3.5');
    expect(countedAfterScan('4', 12)).toBe('16');
    expect(countedAfterScan('x', 0)).toBe('1');
  });
});
