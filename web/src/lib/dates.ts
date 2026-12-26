import { useAuthStore } from '@/stores/auth.store';

/**
 * The company's calendar (ADR-S105). "Today", "this month", the day of a stored time and a typed time all follow the
 * company's time zone (Settings → Company), like the server's reports. `Date#toISOString()` is UTC, so slicing it gives
 * yesterday until 02:00 or 03:00 in East Africa and starts "this month" a day early; the zone of this device can differ
 * from the company's too.
 *
 * A stored time that is exactly midnight UTC is a date that was typed without a time: it keeps its date in every zone.
 */

const DAY_MS = 86_400_000;
const pad = (n: number) => String(n).padStart(2, '0');

let checked: { name: string; known: boolean } | null = null;

function knownZone(name?: string | null): string | null {
  if (!name) return null;
  if (checked?.name !== name) {
    try {
      new Intl.DateTimeFormat('en-CA', { timeZone: name });
      checked = { name, known: true };
    } catch {
      checked = { name, known: false };
    }
  }
  return checked.known ? name : null;
}

const deviceZone = () => Intl.DateTimeFormat().resolvedOptions().timeZone;

/** The company's IANA time zone; this device's until the company is known. */
export function companyZone(): string {
  return knownZone(useAuthStore.getState().organization?.timezone) ?? deviceZone();
}

/** {@link companyZone} for a component, which renders again when the zone is changed in Settings. */
export function useOrgTimezone(): string {
  return knownZone(useAuthStore((s) => s.organization?.timezone)) ?? deviceZone();
}

const clocks = new Map<string, Intl.DateTimeFormat>();

/** The wall time in a zone at an instant: year, month (1 to 12), day, hour, minute, second. */
function wall(at: Date, zone: string): [number, number, number, number, number, number] {
  let f = clocks.get(zone);
  if (!f) {
    f = new Intl.DateTimeFormat('en-US', {
      timeZone: zone, hourCycle: 'h23', year: 'numeric', month: 'numeric', day: 'numeric', hour: 'numeric',
      minute: 'numeric', second: 'numeric',
    });
    clocks.set(zone, f);
  }
  const p: Record<string, number> = {};
  for (const { type, value } of f.formatToParts(at)) p[type] = Number(value);
  return [p.year, p.month, p.day, p.hour, p.minute, p.second];
}

/**
 * The company's clock at an instant (now when omitted), as a Date whose local fields (getFullYear, getMonth, getDate,
 * getHours…) read the company's wall time. For calendar arithmetic and form defaults. It is not that instant when this
 * device is in another zone, so never send it or compare it with a stored time.
 */
export function companyClock(at: Date = new Date()): Date {
  const [y, mo, d, h, mi, s] = wall(at, companyZone());
  return new Date(y, mo - 1, d, h, mi, s);
}

/**
 * The instant a wall time means on the company's clock, as an ISO text to send: `2026-12-31T23:59` (a datetime-local
 * input) is 21:59 UTC in Juba and 20:59 UTC in Kampala.
 */
export function companyInstant(wallTime: string): string {
  const zone = companyZone();
  const target = Date.parse(`${wallTime.length === 10 ? `${wallTime}T00:00` : wallTime}Z`);
  const offset = (at: number) => {
    const [y, mo, d, h, mi, s] = wall(new Date(at), zone);
    return Date.UTC(y, mo - 1, d, h, mi, s) - Math.floor(at / 1000) * 1000;
  };
  // The offset at the first guess can be the one before a clock change; the second look settles it.
  return new Date(target - offset(target - offset(target))).toISOString();
}

/** A Date's local fields as YYYY-MM-DD: today in the company when omitted. */
export function localDay(d: Date = companyClock()): string {
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

/** First day of the month containing `d` (this month in the company when omitted), as YYYY-MM-DD. */
export function firstOfMonth(d: Date = companyClock()): string {
  return localDay(new Date(d.getFullYear(), d.getMonth(), 1));
}

/** Last day of the month containing `d` (this month in the company when omitted), as YYYY-MM-DD. */
export function lastOfMonth(d: Date = companyClock()): string {
  return localDay(new Date(d.getFullYear(), d.getMonth() + 1, 0));
}

/** First day of the year containing `d` (this year in the company when omitted), as YYYY-MM-DD. */
export function firstOfYear(d: Date = companyClock()): string {
  return localDay(new Date(d.getFullYear(), 0, 1));
}

/** Whole days added to a YYYY-MM-DD date: calendar arithmetic, no time zone. */
export function addDays(ymd: string, days: number): string {
  const [y, m, d] = ymd.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10);
}

/** The company's date that many days from today: -1 is yesterday. */
export function dayFromToday(days: number): string {
  return addDays(localDay(), days);
}

/** A till's day starts at this hour of the company's clock (the server's `OrgDates.TRADING_DAY_START_HOUR`). */
const TILL_DAY_START_HOUR = 6;

/**
 * The day a till counts a moment in (now when omitted), as YYYY-MM-DD. What is sold after midnight belongs to the
 * evening before, so at 01:00 the till's "today" is still yesterday's date.
 */
export function tillDay(at: Date = new Date()): string {
  const clock = companyClock(at);
  return addDays(localDay(clock), clock.getHours() < TILL_DAY_START_HOUR ? -1 : 0);
}

/** Calendar date (YYYY-MM-DD) of an instant in a zone. */
export function ymdInZone(timeZone: string, at: Date = new Date()): string {
  const [y, m, d] = wall(at, timeZone);
  return `${y}-${pad(m)}-${pad(d)}`;
}

/**
 * The zone to show a stored time's day in: the company's, or UTC for a typed day. Those are stored as its first moment
 * (`…T00:00:00.000Z`) or, for the end of a period, as its last (`…T23:59:59.999Z`), and keep their date everywhere.
 */
export function zoneOfDay(at: Date): string {
  const time = at.getTime() % DAY_MS;
  return time === 0 || time === DAY_MS - 1 ? 'UTC' : companyZone();
}

/** The company's calendar day of a stored time, as YYYY-MM-DD. A text that is only a date stays as it is. */
export function localDayOf(value: string | Date | null | undefined): string {
  if (!value) return '';
  const d = typeof value === 'string' ? new Date(value) : value;
  return Number.isNaN(d.getTime()) ? String(value).slice(0, 10) : ymdInZone(zoneOfDay(d), d);
}
