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
  'features/communication/discuss-format.ts': 2, // chat shows the reader's own clock
};

const CALENDAR = '(?:getFullYear|getMonth|getDate|getDay|getHours|setFullYear|setMonth|setDate|setHours|toDateString)';
const CUTS = [
  /toISOString\(\)\s*\.(?:slice|substring|substr|split)\(/g,
  new RegExp(`new Date\\(\\)\\.${CALENDAR}\\(`, 'g'),
];
const NOW = /(?:const|let) (\w+) = new Date\(\);/g;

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

describe('screens use the company clock', () => {
  it('finds the ways to cut a day on another clock', () => {
    expect(cuts('const day = new Date().toISOString().slice(0, 10);')).toHaveLength(1);
    expect(cuts("x.toISOString().split('T')[0]")).toHaveLength(1);
    expect(cuts('const year = new Date().getFullYear();')).toHaveLength(1);
    expect(cuts('const d = new Date(); d.setDate(d.getDate() - 1);')).toHaveLength(2);
    expect(cuts('const now = new Date(); const active = new Date(a.expiresAt) > now;')).toHaveLength(0);
  });

  it('cuts no new day with the UTC clock or the clock of this device', () => {
    const wrong = files.flatMap(({ name, text }) => {
      const found = cuts(text);
      return found.length === (ALLOWED[name] ?? 0) ? [] : [`${name}: ${found.join(', ') || 'none left'}`];
    });
    expect(wrong, 'use localDay(), localDayOf(), dayFromToday() or companyClock() from @/lib/dates').toEqual([]);
  });

  it('sends every typed time as the company time', () => {
    const wrong = files
      .filter(({ text }) => text.includes('datetime-local') && !/\b(?:companyInstant|fromLocalInput)\(/.test(text))
      .map(({ name }) => name);
    expect(wrong, 'a datetime-local value has no zone: send companyInstant(value)').toEqual([]);
  });
});
