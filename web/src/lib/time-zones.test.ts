import { describe, expect, it } from 'vitest';
import { zoneClock, zoneNames } from './time-zones';

/** The company's time zone is picked from a list, not typed (ADR-S105). */
describe('zoneNames', () => {
  it('offers every zone of the world, UTC included and only once', () => {
    const names = zoneNames();
    expect(names).toEqual(expect.arrayContaining(['UTC', 'Africa/Juba', 'Africa/Kampala', 'America/New_York']));
    expect(names.length).toBeGreaterThan(300);
    expect(new Set(names).size).toBe(names.length);
  });

  it('offers only zones the browser can calculate with', () => {
    for (const zone of zoneNames()) expect(zoneClock(zone, 0).offset).toMatch(/^UTC[+-]\d{2}:\d{2}(:\d{2})?$/);
  });
});

describe('zoneClock', () => {
  it('follows a country that changed its offset', () => {
    expect(zoneClock('Africa/Juba', Date.parse('2021-01-31T12:00:00Z'))).toEqual({ offset: 'UTC+03:00', time: '15:00' });
    expect(zoneClock('Africa/Juba', Date.parse('2026-12-20T12:00:00Z'))).toEqual({ offset: 'UTC+02:00', time: '14:00' });
  });

  it('shows midnight as 00, not 24, and the time of the next day', () => {
    expect(zoneClock('Africa/Kampala', Date.parse('2026-12-20T22:30:00Z'))).toEqual({ offset: 'UTC+03:00', time: '01:30' });
    expect(zoneClock('UTC', Date.parse('2026-12-20T00:00:00Z'))).toEqual({ offset: 'UTC+00:00', time: '00:00' });
  });

  it('refuses a zone that does not exist', () => {
    expect(() => zoneClock('Mars/Olympus', 0)).toThrow(RangeError);
  });
});
