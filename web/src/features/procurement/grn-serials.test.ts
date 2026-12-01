import { describe, expect, it } from 'vitest';
import { parseSerials, repeatedSerial } from './grn-serials';

describe('grn serials', () => {
  it('splits on new lines, commas and semicolons and drops blanks', () => {
    expect(parseSerials(' SN1\nSN2, SN3;;\n\n SN4 ')).toEqual(['SN1', 'SN2', 'SN3', 'SN4']);
    expect(parseSerials('')).toEqual([]);
    expect(parseSerials(undefined)).toEqual([]);
  });

  it('finds the first repeat', () => {
    expect(repeatedSerial(['A', 'B', 'A'])).toBe('A');
    expect(repeatedSerial(['A', 'B'])).toBeNull();
  });
});
