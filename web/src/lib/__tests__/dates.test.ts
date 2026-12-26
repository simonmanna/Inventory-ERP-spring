import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import {
  companyClock, companyInstant, companyZone, dayFromToday, firstOfMonth, firstOfYear, lastOfMonth, localDay, localDayOf,
  tillDay,
} from '../dates';
import { date, dateAs, dateTime, timeOfDay } from '../format';

/** The company's zone decides the day, whatever zone the device is set to (ADR-S105). */
const DEVICES: [string, number][] = [['UTC', 12], ['Africa/Juba', 14], ['Africa/Kampala', 15], ['America/New_York', 8], ['Asia/Kolkata', 17]];
const device = process.env.TZ;

const company = (timezone: string) =>
  useAuthStore.setState({ organization: { id: 'o', code: 'DEMO', name: 'Demo', currencyCode: 'USD', timezone } });

beforeEach(() => { vi.useFakeTimers(); });
afterEach(() => {
  vi.useRealTimers();
  useAuthStore.setState({ organization: null });
  if (device === undefined) delete process.env.TZ; else process.env.TZ = device;
});

describe.each(DEVICES)('on a device set to %s', (tz, noonUtc) => {
  beforeEach(() => {
    process.env.TZ = tz;
    expect(new Date('2026-06-01T12:00:00Z').getHours()).toBe(noonUtc); // the device's zone really changed
  });

  // [company zone, instant, today, first of month, first of year]
  it.each([
    ['Africa/Juba', '2026-12-31T21:59:59.999Z', '2026-12-31', '2026-12-01', '2026-01-01'],
    ['Africa/Juba', '2026-12-31T22:00:00Z', '2027-01-01', '2027-01-01', '2027-01-01'],
    ['Africa/Kampala', '2026-12-31T20:59:59.999Z', '2026-12-31', '2026-12-01', '2026-01-01'],
    ['Africa/Kampala', '2026-12-31T21:00:00Z', '2027-01-01', '2027-01-01', '2027-01-01'],
    ['UTC', '2026-12-31T23:59:59.999Z', '2026-12-31', '2026-12-01', '2026-01-01'],
    ['America/New_York', '2027-01-01T04:59:59Z', '2026-12-31', '2026-12-01', '2026-01-01'],
  ])('%s at %s: today is %s', (zone, at, today, month, year) => {
    company(zone);
    vi.setSystemTime(new Date(at));
    expect(localDay()).toBe(today);
    expect(firstOfMonth()).toBe(month);
    expect(firstOfYear()).toBe(year);
  });

  // The till's day starts at 06:00: an evening's sales stay together, also over New Year.
  it.each([
    ['Africa/Kampala', '2026-12-31T20:59:59Z', '2026-12-31'], // 23:59
    ['Africa/Kampala', '2026-12-31T22:30:00Z', '2026-12-31'], // 01:30 at night
    ['Africa/Kampala', '2027-01-01T02:59:59Z', '2026-12-31'], // 05:59
    ['Africa/Kampala', '2027-01-01T03:00:00Z', '2027-01-01'], // 06:00
    ['America/New_York', '2027-01-01T10:59:59Z', '2026-12-31'],
    ['America/New_York', '2027-01-01T11:00:00Z', '2027-01-01'],
  ])('%s at %s: the till is in the day %s', (zone, at, day) => {
    company(zone);
    expect(tillDay(new Date(at))).toBe(day);
    vi.setSystemTime(new Date(at));
    expect(tillDay()).toBe(day);
  });

  it('counts days from the company\'s today and ends the month on its last day', () => {
    company('Africa/Juba');
    vi.setSystemTime(new Date('2028-02-28T22:30:00Z')); // 29 February, 00:30 in Juba
    expect(dayFromToday(-1)).toBe('2028-02-28');
    expect(dayFromToday(1)).toBe('2028-03-01');
    expect(lastOfMonth()).toBe('2028-02-29');
  });

  it('reads the day of a stored time, and keeps a date typed without a time', () => {
    company('Africa/Juba');
    expect(localDayOf('2026-11-30T21:59:59Z')).toBe('2026-11-30');
    expect(localDayOf('2026-11-30T22:00:00Z')).toBe('2026-12-01');
    expect(localDayOf('2026-11-30T00:00:00.000Z')).toBe('2026-11-30');
    expect(localDayOf('2026-11-30')).toBe('2026-11-30');
    company('America/New_York');
    expect(localDayOf('2026-11-30T00:00:00.000Z')).toBe('2026-11-30');
    expect(localDayOf(null)).toBe('');
  });

  it('keeps the end of a typed period on its last day', () => {
    company('Africa/Juba');
    expect(localDayOf('2026-12-31T23:59:59.999Z')).toBe('2026-12-31'); // a fiscal year's end, an as-of date
    expect(localDayOf('2026-12-31T23:59:59Z')).toBe('2027-01-01'); // a sale at 01:59:59
  });

  it('prints stored times on the company clock', () => {
    company('Africa/Juba');
    const sale = '2026-11-30T22:05:00Z'; // 1 December, 00:05 in Juba
    expect(date(sale, 'en-GB')).toBe('01/12/2026');
    expect(dateTime(sale, 'en-GB')).toBe('01/12/2026, 00:05:00');
    expect(dateAs(sale, { day: 'numeric', month: 'short' }, 'en-GB')).toBe('1 Dec');
    expect(dateAs(sale, { day: 'numeric', hour: '2-digit', minute: '2-digit' }, 'en-GB')).toMatch(/^1,? (at )?00:05$/);
    expect(timeOfDay(sale)).toBe('00:05');
    expect(date(Date.parse(sale), 'en-GB')).toBe('01/12/2026');
    // a typed day keeps its date, at its start and at its end
    expect(date('2026-11-30T00:00:00.000Z', 'en-GB')).toBe('30/11/2026');
    expect(dateAs('2026-11-30T23:59:59.999Z', { day: 'numeric', month: 'short' }, 'en-GB')).toBe('30 Nov');
    expect([date(null), dateTime(undefined), dateAs('', { month: 'short' })]).toEqual(['-', '-', '-']);
  });

  it('turns a typed time into the instant it means in the company, and back', () => {
    company('Africa/Juba');
    expect(companyInstant('2026-12-31T23:59')).toBe('2026-12-31T21:59:00.000Z');
    expect(companyInstant('2026-12-31T23:59:59')).toBe('2026-12-31T21:59:59.000Z');
    expect(companyInstant('2026-12-31')).toBe('2026-12-30T22:00:00.000Z');
    // Juba moved from UTC+3 to UTC+2 on 1 February 2021: a fixed offset would be wrong on one side.
    expect(companyInstant('2021-01-31T12:00')).toBe('2021-01-31T09:00:00.000Z');
    expect(companyInstant('2021-02-01T12:00')).toBe('2021-02-01T10:00:00.000Z');
    company('Africa/Kampala');
    expect(companyInstant('2026-12-31T23:59')).toBe('2026-12-31T20:59:00.000Z');
    const clock = companyClock(new Date('2026-12-31T20:59:00Z'));
    expect([localDay(clock), clock.getHours(), clock.getMinutes()]).toEqual(['2026-12-31', 23, 59]);
  });
});

it('a zone this browser does not know falls back to the device', () => {
  company('Mars/Olympus');
  expect(companyZone()).toBe(Intl.DateTimeFormat().resolvedOptions().timeZone);
});
