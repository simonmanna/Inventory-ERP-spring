import { describe, expect, it } from 'vitest';
import { hasSize, sizeOf, sizePayload } from './sizing';

describe('size of a saved line', () => {
  it('keeps a plain quantity plain, so opening the document cannot replace it with a default size', () => {
    const size = sizeOf({ productId: 'p', pieces: null, length: null, width: null, height: null });
    expect(size.plain).toBe(true);
    expect(hasSize(size)).toBe(false);
    expect(sizePayload(size, 'volume')).toEqual({});
  });
  it('reads a sized line as before', () => {
    const size = sizeOf({ productId: 'p', pieces: '2', length: '1.9', width: '0.44', height: null });
    expect(size).toEqual({ pieces: 2, length: 1.9, width: 0.44, height: '' });
    expect(sizePayload(size, 'area')).toEqual({ pieces: 2, length: 1.9, width: 0.44 });
  });
  it('leaves a line without a product alone', () => expect(sizeOf({ pieces: null }).plain).toBeUndefined());
});
