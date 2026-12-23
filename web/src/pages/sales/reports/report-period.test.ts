import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import { asCustom, isDay, periodOf, periodRange, rangeOf, REPORT_PERIODS, requestParams, spanOf } from './report-period';
import { patched } from './report-filters';

/** Tuesday 22 December 2026, 23:30 in London and already the 23rd in Kampala. */
const LATE = new Date('2026-12-22T23:30:00Z');

beforeEach(() => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date('2026-12-22T09:00:00Z'));
  useAuthStore.setState({ organization: { id: 'o', code: 'DEMO', name: 'Demo', currencyCode: 'UGX', timezone: 'Africa/Kampala' } });
});
afterEach(() => { vi.useRealTimers(); });

describe('the days of a period', () => {
  it.each([
    ['today', '2026-12-22', '2026-12-22'], ['yesterday', '2026-12-21', '2026-12-21'], ['this_week', '2026-12-21', '2026-12-22'], ['last_week', '2026-12-14', '2026-12-20'],
    ['last_7_days', '2026-12-16', '2026-12-22'], ['this_month', '2026-12-01', '2026-12-22'], ['last_month', '2026-11-01', '2026-11-30'], ['last_30_days', '2026-11-23', '2026-12-22'],
    ['this_quarter', '2026-10-01', '2026-12-22'], ['last_quarter', '2026-07-01', '2026-09-30'], ['this_year', '2026-01-01', '2026-12-22'], ['last_year', '2025-01-01', '2025-12-31'],
    ['last_12_months', '2026-01-01', '2026-12-22'],
  ])('%s', (period, from, to) => {
    expect(periodRange(period)).toEqual([from, to]);
  });

  it('knows the days of every choice but the custom one', () => {
    for (const [p] of REPORT_PERIODS) expect(periodRange(p) === null).toBe(p === 'custom');
  });

  it('follows the day of the company, not of this device', () => {
    vi.setSystemTime(LATE);
    expect(periodRange('today')).toEqual(['2026-12-23', '2026-12-23']);
    vi.setSystemTime(new Date('2026-12-31T22:00:00Z'));
    expect(periodRange('this_year')).toEqual(['2027-01-01', '2027-01-01']);
    expect(periodRange('last_quarter')).toEqual(['2026-10-01', '2026-12-31']);
  });

  it('counts a Sunday to the week that began on Monday', () => {
    vi.setSystemTime(new Date('2026-12-20T09:00:00Z'));
    expect(periodRange('this_week')).toEqual(['2026-12-14', '2026-12-20']);
    expect(periodRange('last_week')).toEqual(['2026-12-07', '2026-12-13']);
  });
});

describe('the period of an address', () => {
  it('is a custom range when the address holds dates only', () => {
    expect(periodOf({ from: '2026-03-01', to: '2026-03-10' })).toBe('custom');
    expect(rangeOf({ from: '2026-03-01', to: '2026-03-10' })).toEqual(['2026-03-01', '2026-03-10']);
  });

  it('falls back to the usual one for a name nobody knows', () => {
    expect(periodOf({ period: 'fortnight' })).toBe('this_year');
    expect(periodOf({}, 'last_7_days')).toBe('last_7_days');
    expect(rangeOf({ period: 'fortnight' }, 'last_month')).toEqual(['2026-11-01', '2026-11-30']);
  });

  it('does not ask for a range that is half typed or reversed', () => {
    const year = ['2026-01-01', '2026-12-22'];
    expect(rangeOf({ period: 'custom', from: '2026-03-01' })).toEqual(year);
    expect(rangeOf({ period: 'custom', from: '0002-01-01', to: '2026-03-01' })).toEqual(year);
    expect(rangeOf({ period: 'custom', from: '2026-03-02', to: '2026-03-01' })).toEqual(year);
  });

  it('accepts real days only', () => {
    expect(isDay('2028-02-29')).toBe(true);
    for (const v of ['2026-02-29', '2026-13-01', '26-01-01', '', undefined]) expect(isDay(v)).toBe(false);
  });

  it('is sent as dates, without what only the page needs', () => {
    expect(requestParams({ r: 'sales-summary', view: 'chart', period: 'last_month', branchId: 'b1', teamId: '' })).toEqual({ branchId: 'b1', from: '2026-11-01', to: '2026-11-30', span: 'month' });
  });
});

describe('what the days of a period stand for', () => {
  it('is known for every choice but the custom one', () => {
    for (const [p] of REPORT_PERIODS) expect(spanOf({ period: p, from: '2026-03-01', to: '2026-03-10' }) === undefined).toBe(p === 'custom');
  });

  it('tells apart the month, the quarter and the year that began on the same day', () => {
    vi.setSystemTime(new Date('2027-01-20T09:00:00Z'));
    const asked = ['this_month', 'this_quarter', 'this_year'].map((period) => requestParams({ period }));
    expect(asked.map((p) => [p.from, p.to])).toEqual(Array(3).fill(['2027-01-01', '2027-01-20']));
    expect(asked.map((p) => p.span)).toEqual(['month', 'quarter', 'year']);
  });

  it('is left to the server for a custom range, unless the address says it', () => {
    const range = { period: 'custom', from: '2027-01-01', to: '2027-01-20' };
    expect(requestParams(range)).toEqual({ from: '2027-01-01', to: '2027-01-20' });
    expect(requestParams({ ...range, span: 'year' })).toEqual({ from: '2027-01-01', to: '2027-01-20', span: 'year' });
    expect(spanOf({ ...range, span: 'fortnight' })).toBeUndefined();
    expect(spanOf({ period: 'this_month', span: 'year' })).toBe('month');
  });

  it('stays the same when a choice becomes a custom range, until a day is changed', () => {
    vi.setSystemTime(new Date('2027-01-20T09:00:00Z'));
    const custom = patched(new URLSearchParams('period=this_year&branchId=b1'), asCustom({ period: 'this_year', branchId: 'b1' }));
    const state = Object.fromEntries(custom);
    expect(requestParams(state)).toEqual(requestParams({ period: 'this_year', branchId: 'b1' }));
    const moved = Object.fromEntries(patched(custom, { period: 'custom', from: '2027-01-01', to: '2027-01-10' }));
    expect(requestParams(moved)).toEqual({ branchId: 'b1', from: '2027-01-01', to: '2027-01-10' });
    expect(asCustom({}, 'last_7_days')).toEqual({ period: 'custom', from: '2027-01-14', to: '2027-01-20', span: 'days' });
  });

  it('is that of the usual period while a custom range is half typed', () => {
    expect(spanOf({ period: 'custom', from: '2026-03-01', span: 'week' })).toBe('year');
    expect(spanOf({}, 'last_7_days')).toBe('days');
  });
});
