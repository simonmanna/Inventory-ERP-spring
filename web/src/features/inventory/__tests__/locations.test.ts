import { beforeEach, describe, expect, it, vi } from 'vitest';
import { defaultLocation, rememberLocation, type StockLocation } from '../locations';

const place = (id: string, code: string, type: string, isActive = true): StockLocation => ({ id, code, name: code, type, isActive });
/** Sorted by code, as the server answers: the closed store and the quarantine come before the shop. */
const PLACES = [
  place('o', 'MAIN-OLD', 'warehouse', false),
  place('q', 'SALES-QUARANTINE', 'virtual'),
  place('s', 'SHOP', 'warehouse'),
  place('b', 'STORE', 'warehouse'),
  place('t', 'TRANSIT', 'transit'),
];

describe('defaultLocation', () => {
  beforeEach(() => {
    const kept = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => kept.get(k) ?? null,
      setItem: (k: string, v: string) => { kept.set(k, v); },
    });
  });

  it('starts at the first real place, never at a closed one, the quarantine or goods in transit', () => {
    expect(defaultLocation(PLACES)?.code).toBe('SHOP');
    expect(defaultLocation([PLACES[4], PLACES[1], PLACES[3]])?.code).toBe('STORE');
  });

  it('keeps the place the person chose last, also the quarantine', () => {
    rememberLocation('b');
    expect(defaultLocation(PLACES)?.code).toBe('STORE');
    rememberLocation('q');
    expect(defaultLocation(PLACES)?.code).toBe('SALES-QUARANTINE');
  });

  it('forgets a place that is closed or gone, and copes with no list yet', () => {
    rememberLocation('o');
    expect(defaultLocation(PLACES)?.code).toBe('SHOP');
    rememberLocation('deleted');
    expect(defaultLocation(PLACES)?.code).toBe('SHOP');
    expect(defaultLocation(undefined)).toBeUndefined();
  });
});
