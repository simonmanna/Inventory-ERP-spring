import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

/**
 * A browser that keeps the login of this website fills it into any password field it finds: the password into the PIN box
 * and the e-mail into the nearest text box before it. On the till that is the search box, which then searched for the
 * cashier's e-mail after an item was deleted. "off" is ignored for passwords; these two values are respected.
 */
const POS = join(__dirname, '..');
const sources = (dir: string): string[] => readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
  e.isDirectory() ? (e.name === '__tests__' ? [] : sources(join(dir, e.name))) : e.name.endsWith('.tsx') ? [join(dir, e.name)] : []);

describe('PIN and password fields of the till', () => {
  it('keep the saved login of the browser out', () => {
    const fields = sources(POS).flatMap((file) =>
      [...readFileSync(file, 'utf8').matchAll(/type="password"[\s\S]*?\/>/g)].map((m) => ({ file: file.slice(POS.length + 1), field: m[0] })));
    expect(fields.length).toBeGreaterThan(8);
    expect(fields.filter((f) => !/autoComplete="(one-time-code|new-password)"/.test(f.field)).map((f) => f.file)).toEqual([]);
  });
});
