// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { TimeZoneSelect, zoneClock, zoneNames } from '../TimeZoneSelect';

/** The company's time zone is picked, not typed (ADR-S105, owner's request of 2026-12-20). */
afterEach(cleanup);
beforeAll(() => {
  // jsdom lays nothing out
  Element.prototype.scrollIntoView = () => {};
  globalThis.ResizeObserver ??= class { observe() {} unobserve() {} disconnect() {} } as unknown as typeof ResizeObserver;
});

describe('zoneClock', () => {
  it('follows a country that changed its offset', () => {
    expect(zoneClock('Africa/Juba', Date.parse('2021-01-31T12:00:00Z'))).toEqual({ offset: 'UTC+03:00', time: '15:00' });
    expect(zoneClock('Africa/Juba', Date.parse('2026-12-20T12:00:00Z'))).toEqual({ offset: 'UTC+02:00', time: '14:00' });
    expect(zoneClock('Africa/Kampala', Date.parse('2026-12-20T22:30:00Z'))).toEqual({ offset: 'UTC+03:00', time: '01:30' });
    expect(zoneClock('UTC', Date.parse('2026-12-20T00:00:00Z'))).toEqual({ offset: 'UTC+00:00', time: '00:00' });
  });
});

describe('TimeZoneSelect', () => {
  it('offers every zone of the world, UTC included', () => {
    expect(zoneNames()).toEqual(expect.arrayContaining(['UTC', 'Africa/Juba', 'Africa/Kampala', 'America/New_York']));
    expect(zoneNames().length).toBeGreaterThan(300);
  });

  it('finds a city and hands over the zone name', () => {
    const onValueChange = vi.fn();
    render(<TimeZoneSelect value="Africa/Kampala" onValueChange={onValueChange} />);
    fireEvent.click(screen.getByRole('button', { name: 'Africa/Kampala' }));
    fireEvent.change(screen.getByPlaceholderText('Search a city, e.g. Juba'), { target: { value: 'juba' } });
    expect(screen.queryByText('Africa/Cairo')).toBeNull();
    fireEvent.click(screen.getByText('Africa/Juba'));
    expect(onValueChange).toHaveBeenCalledWith('Africa/Juba');
  });

  it('still shows a stored name the browser does not know', () => {
    render(<TimeZoneSelect value="Mars/Olympus" onValueChange={() => {}} />);
    expect(screen.getByRole('button', { name: 'Mars/Olympus' })).toBeTruthy();
  });
});
