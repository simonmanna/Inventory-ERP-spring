import { describe, expect, it } from 'vitest';
import { isBehind } from '../server-mode';

describe('isBehind', () => {
  const now = Date.parse('2027-01-02T10:00:00Z');
  it('is quiet while the copy follows the shop', () => {
    expect(isBehind({ readOnly: true, dataAsOf: '2027-01-02T09:50:00Z' }, now)).toBe(false);
  });
  it('warns when the newest data is old or there is none', () => {
    expect(isBehind({ readOnly: true, dataAsOf: '2027-01-02T09:40:00Z' }, now)).toBe(true);
    expect(isBehind({ readOnly: true, dataAsOf: null }, now)).toBe(true);
  });
});
