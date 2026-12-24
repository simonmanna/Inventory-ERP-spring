import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { sectionEnabled } from '@/lib/features';

/**
 * Guards the side menu while it is regrouped section by section. A mistyped address, a page listed twice or a parent
 * left out of its module's switch raises no error: the menu only looks odd, or offers pages the company switched off.
 */

const SRC = join(__dirname, '../..');

/** Sections already regrouped, with the module switch that hides them. Add a section here when its turn comes. */
const DONE: Record<string, string> = { 'Fleet and Transport': 'fleet' };

/** Parents that still show a sub-heading twice, until their turn comes. Take a parent out once it is put in order. */
const UNSORTED = ['Expenses'];

/** Pages two jobs share on purpose. */
const SHARED = ['/fleet/delivery-orders'];

interface Link { to: string; label: string; group?: string; feature?: string }
interface Parent { zone: string; title: string; links: Link[] }

const shell = readFileSync(join(SRC, 'components/layout/app-shell.tsx'), 'utf8');
const menu: Parent[] = shell
  .slice(shell.indexOf('const NAV_SECTIONS'), shell.indexOf('const EXACT_MATCH_ROUTES'))
  .split(/^ {2}\{$/m)
  .slice(1)
  .map((block) => ({
    zone: /^ {4}zone: '([^']+)'/m.exec(block)?.[1] ?? '',
    title: /^ {4}title: '([^']+)'/m.exec(block)?.[1] ?? '',
    links: [...block.matchAll(/\{ to: '([^']+)', label: tx\('([^']+)'\)(.*)\}/g)].map(([, to, label, rest]) => ({
      to, label, group: /group: (?:SALES_GROUPS\.|')([^',]+)/.exec(rest)?.[1], feature: /feature: '([^']+)'/.exec(rest)?.[1],
    })),
  }));
const links = menu.flatMap((p) => p.links);

const pagesIn = (dir: string): string[] =>
  readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const path = join(dir, e.name);
    if (e.isDirectory()) return pagesIn(path);
    return e.name.endsWith('.tsx') ? [...readFileSync(path, 'utf8').matchAll(/<Route path="([^"]+)"/g)].map((m) => m[1]) : [];
  });

/** Neighbours that are equal count once, so a value that comes back later shows up twice. */
const runs = (values: Array<string | undefined>) => values.filter((v, i) => v !== undefined && v !== values[i - 1]);
const repeated = (values: Array<string | undefined>) => values.filter((v, i) => values.indexOf(v) !== i);

describe('side menu', () => {
  it('shows each section heading once', () => {
    expect(menu.length).toBeGreaterThan(20);
    expect(repeated(runs(menu.map((p) => p.zone)))).toEqual([]);
  });

  it('shows each sub-heading once within a parent', () => {
    const twice = menu.filter((p) => repeated(runs(p.links.map((l) => l.group))).length > 0);
    expect(twice.map((p) => p.title)).toEqual(UNSORTED);
  });

  describe.each(Object.entries(DONE))('%s', (zone, feature) => {
    const parents = menu.filter((p) => p.zone === zone);
    const own = parents.flatMap((p) => p.links);

    it('has parents with links, each to a page that exists', () => {
      const pages = new Set(pagesIn(SRC));
      expect(parents.length).toBeGreaterThan(1);
      parents.forEach((p) => expect(p.links.length, p.title).toBeGreaterThan(0));
      expect(own.filter((l) => !pages.has(l.to))).toEqual([]);
    });

    it('lists every page once and gives no two pages the same name', () => {
      expect(own.filter((l) => links.filter((o) => o.to === l.to).length !== (SHARED.includes(l.to) ? 2 : 1))).toEqual([]);
      expect(own.filter((l) => links.some((o) => o.label === l.label && o.to !== l.to))).toEqual([]);
    });

    it('is hidden as a whole by its module switch and by the licence', () => {
      parents.forEach(({ title }) => {
        expect(sectionEnabled({}, title), title).toBe(true);
        expect(sectionEnabled({ [feature]: false }, title), title).toBe(false);
        expect(sectionEnabled({}, title, ['crm']), title).toBe(false);
      });
    });

    it('has headings the translation check knows', () => {
      const phrases = JSON.parse(readFileSync(join(SRC, 'lib/i18n/phrases/sw.json'), 'utf8')) as Record<string, string>;
      const headings = [zone, ...parents.map((p) => p.title), ...own.flatMap((l) => l.group ?? [])];
      expect(headings.filter((h) => !(h in phrases))).toEqual([]);
    });
  });

  it('keeps the module switch on links that stand outside their module', () => {
    const work = menu.find((p) => p.title === 'My Work');
    expect(work?.links.map((l) => [l.to, l.feature])).toEqual([['/fleet/my-trips', 'fleet'], ['/driver', 'fleet']]);
  });
});
