import { readFileSync, readdirSync } from 'node:fs';
import { join, relative } from 'node:path';
import { describe, expect, it } from 'vitest';

/**
 * Keeps new screens on the company's clock (ADR-S105). A day cut with `toISOString()` is the UTC day, and one read from
 * `new Date()` is the day of this device; both put the hours around midnight in another day than the server's reports.
 */

const SRC = join(__dirname, '../..');

/** Deliberate uses, with how many there are. Remove an entry when its last use goes. */
const ALLOWED: Record<string, number> = {
  'lib/dates.ts': 1, // addDays: arithmetic on a date without a time
  'pages/accounting/period-controls-card.tsx': 1, // the same, on a typed date
  'pages/fleet/dispatch/dispatch-format.ts': 1, // the same, on a typed date
  'pages/login.tsx': 1, // the copyright year
  'pages/fleet/VehicleFormPage.tsx': 1, // the newest model year a vehicle can have
};

/** Days of the calendar that are printed from a variable: they belong to no zone. */
const CALENDAR_PRINTS: Record<string, number> = {
  'components/ops-dashboard/charts.tsx': 1, // the days of a calendar chart
  'pages/sales/delivery/delivery-ui.tsx': 2, // a delivery day and time as typed
};

const CALENDAR = '(?:getFullYear|getMonth|getDate|getDay|getHours|setFullYear|setMonth|setDate|setHours|toDateString)';
const CUTS = [
  /toISOString\(\)\s*\.(?:slice|substring|substr|split)\(/g,
  new RegExp(`new Date\\(\\)\\.${CALENDAR}\\(`, 'g'),
  // the device's clock handed to a helper that reads its day; the helpers named here turn it into company time first
  /\b(?!(?:date|dateAs|dateTime|companyClock|localDateTimeInput|toLocalInput)\()\w+\(new Date\(\)\s*[,)]/g,
  // the text of a stored time: its first ten characters are the UTC day
  /\b(?:\w+At|postingDate|paymentDate|orderDate)\b[^;,\n]{0,30}?\.(?:(?:slice|substring|substr)\(0, ?1\d\)|(?:split|replace)\('T')/g,
];
const NOW = /(?:const|let) (\w+) = new Date\(\);/g;
const PRINT = /^\s*\.toLocale(?:Date|Time)?String\(/;

function sources(dir: string): string[] {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const path = join(dir, e.name);
    if (e.isDirectory()) return e.name === '__tests__' ? [] : sources(path);
    return /\.tsx?$/.test(e.name) && !/\.test\.tsx?$/.test(e.name) ? [path] : [];
  });
}

const files = sources(SRC).map((path) => ({
  name: relative(SRC, path).replace(/\\/g, '/'),
  // Comments may name what the code must not use.
  text: readFileSync(path, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|\s)\/\/.*$/gm, ''),
}));

/** Every place that cuts a day with the UTC clock or the clock of this device. */
function cuts(text: string): string[] {
  const found = CUTS.flatMap((p) => [...text.matchAll(p)].map((m) => m[0]));
  for (const m of text.matchAll(NOW)) {
    const after = text.slice(m.index! + m[0].length, m.index! + 600);
    found.push(...[...after.matchAll(new RegExp(`\\b${m[1]}\\.${CALENDAR}\\(`, 'g'))].map((use) => use[0]));
  }
  return found;
}

/** What stands between the bracket at `open` and its partner. */
function inside(text: string, open: number): string {
  let depth = 0;
  for (let i = open; i < text.length; i++) {
    if ('([{'.includes(text[i])) depth++;
    else if (')]}'.includes(text[i]) && --depth === 0) return text.slice(open + 1, i);
  }
  return text.slice(open + 1);
}

/** `new Date(y, m, d)` and the local midnight of a typed day are days of the calendar: they belong to no zone. */
const calendarDay = (args: string) => /T\d\d:\d\d/.test(args) || args.replace(/\([^()]*\)/g, '').includes(',');

/** Every stored time that is printed on the clock of this device. */
function prints(text: string): string[] {
  const found: string[] = [];
  for (const m of text.matchAll(/(?:(?:const|let) (\w+) = |\bformat\()?new Date\(/g)) {
    const args = inside(text, m.index! + m[0].length - 1);
    if (calendarDay(args)) continue;
    const end = m.index! + m[0].length + args.length + 1;
    const made = text.slice(m.index!, end);
    if (made.startsWith('format(')) found.push(made); // date-fns reads the device's clock
    const rest = m[1] ? text.slice(end, end + 600) : text.slice(end);
    const uses = m[1] ? [...rest.matchAll(new RegExp(`\\b${m[1]}(?=\\.toLocale)`, 'g'))].map((u) => u.index! + m[1].length) : [0];
    for (const at of uses) {
      const call = PRINT.exec(rest.slice(at, at + 40));
      if (call && !inside(rest, at + call[0].length - 1).includes('timeZone')) found.push(made + call[0]);
    }
  }
  return found;
}

describe('screens use the company clock', () => {
  it('finds the ways to cut a day on another clock', () => {
    expect(cuts('const day = new Date().toISOString().slice(0, 10);')).toHaveLength(1);
    expect(cuts("x.toISOString().split('T')[0]")).toHaveLength(1);
    expect(cuts('const year = new Date().getFullYear();')).toHaveLength(1);
    expect(cuts('const d = new Date(); d.setDate(d.getDate() - 1);')).toHaveLength(2);
    expect(cuts('const today = isoDate(new Date());')).toHaveLength(1);
    expect(cuts("useState(() => format(new Date(), 'yyyy-MM-dd'))")).toHaveLength(1);
    expect(cuts('o.completedAt?.slice(0, 10) === today')).toHaveLength(1);
    expect(cuts("String(r.countedAt).replace('T', ' ')")).toHaveLength(1);
    expect(cuts("(o.confirmedAt ?? o.createdAt ?? '').slice(0, 10)")).toHaveLength(1);
    expect(cuts('const now = new Date(); const active = new Date(a.expiresAt) > now;')).toHaveLength(0);
    expect(cuts('dateTime(new Date()); toLocalInput(new Date()); o.dueDate.slice(0, 10)')).toHaveLength(0);
  });

  it('finds the ways to print a stored time on another clock', () => {
    expect(prints('{new Date(r.createdAt).toLocaleString()}')).toHaveLength(1);
    expect(prints("new Date(a?.at ?? b(c)).toLocaleDateString(undefined, { month: 'short' })")).toHaveLength(1);
    expect(prints('const d = new Date(iso); return d.toLocaleTimeString();')).toHaveLength(1);
    expect(prints("format(new Date(p.closedAt), 'MMM d')")).toHaveLength(1);
    expect(prints('new Date(r.settledAt).toLocaleDateString(undefined, { timeZone })')).toHaveLength(0);
    expect(prints("new Date(y, m - 1, 1).toLocaleDateString(undefined, { month: 'short' })")).toHaveLength(0);
    expect(prints('new Date(`${d.date}T00:00:00`).toLocaleDateString()')).toHaveLength(0);
    expect(prints("format(companyClock(new Date(p.closedAt)), 'MMM d')")).toHaveLength(0);
  });

  it('cuts no new day with the UTC clock or the clock of this device', () => {
    const wrong = files.flatMap(({ name, text }) => {
      const found = cuts(text);
      return found.length === (ALLOWED[name] ?? 0) ? [] : [`${name}: ${found.join(', ') || 'none left'}`];
    });
    expect(wrong, 'use localDay(), localDayOf(), dayFromToday() or companyClock() from @/lib/dates').toEqual([]);
  });

  it('prints every stored time on the company clock', () => {
    const wrong = files.flatMap(({ name, text }) => {
      const found = prints(text);
      return found.length === (CALENDAR_PRINTS[name] ?? 0) ? [] : [`${name}: ${found.join(', ') || 'none left'}`];
    });
    expect(wrong, 'use date(), dateTime() or dateAs() from @/lib/format').toEqual([]);
  });

  it('sends every typed time as the company time', () => {
    const wrong = files
      .filter(({ text }) => text.includes('datetime-local') && !/\b(?:companyInstant|fromLocalInput)\(/.test(text))
      .map(({ name }) => name);
    expect(wrong, 'a datetime-local value has no zone: send companyInstant(value)').toEqual([]);
  });
});
