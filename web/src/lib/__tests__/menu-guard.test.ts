import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { sectionEnabled } from '@/lib/features';

/**
 * Guards the side menu while it is regrouped section by section. A mistyped address, a page listed twice or a parent
 * left out of its module's switch raises no error: the menu only looks odd, or offers pages the company switched off.
 */

const SRC = join(__dirname, '../..');

/**
 * Sections already regrouped: their parents in menu order, each with what hides it: a module switch, a build flag, or
 * nothing (null). Add a section here when its turn comes.
 */
const DONE: Record<string, Record<string, string | null>> = {
  'Assets & Maintenance': { 'Fixed Assets': 'assets', 'Repair & Maintenance': 'repair' },
  'Fleet and Transportation': {
    Fleet: 'fleet', 'Transport & Dispatch': 'fleet', Weighbridge: 'fleet', Drivers: 'fleet', Fuel: 'fleet',
    'Fleet Maintenance': 'fleet', 'Compliance & Safety': 'fleet',
  },
  'HR & Payroll': {
    'Human Resources': 'VITE_ENABLE_HR', 'Attendance & Leave': 'VITE_ENABLE_HR', Payroll: 'VITE_ENABLE_HR',
    'Recruitment & Talent': 'VITE_ENABLE_HR', 'Performance & Goals': 'performance',
  },
  'Projects & Office': {
    Projects: null, 'Task Management': 'taskBoard', Documents: null, Helpdesk: null, Communication: 'communication',
  },
};

/** Parents that still show a sub-heading twice, until their turn comes. Take a parent out once it is put in order. */
const UNSORTED = ['Expenses'];

/** Pages two jobs share on purpose. */
const SHARED = ['/fleet/delivery-orders'];

/** Different pages with the same name: hours of employees and of projects. */
const SAME_NAME = ['Timesheets'];

interface Link { to: string; label: string; group?: string; feature?: string }
interface Parent { zone: string; title: string; flag?: string; links: Link[]; aiOps: boolean }

const shell = readFileSync(join(SRC, 'components/layout/app-shell.tsx'), 'utf8');
const menu: Parent[] = shell
  .slice(shell.indexOf('const NAV_SECTIONS'), shell.indexOf('const EXACT_MATCH_ROUTES'))
  .split(/^ {2}\{$/m)
  .slice(1)
  .map((block) => ({
    zone: /^ {4}zone: '([^']+)'/m.exec(block)?.[1] ?? '',
    title: /^ {4}title: '([^']+)'/m.exec(block)?.[1] ?? '',
    flag: /^ {4}flag: '([^']+)'/m.exec(block)?.[1],
    links: [...block.matchAll(/\{ to: '([^']+)', label: tx\('([^']+)'\)(.*)\}/g)].map(([, to, label, rest]) => ({
      to, label, group: /group: (?:SALES_GROUPS\.|')([^',]+)/.exec(rest)?.[1], feature: /feature: '([^']+)'/.exec(rest)?.[1],
    })),
    aiOps: block.includes('to: AI_OPS_PATH'),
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
  it('starts Purchases with the purchase orders, as the owner wants it', () => {
    expect(menu.find((p) => p.title === 'Purchases')?.links[0].to).toBe('/procurement/purchase-orders');
  });

  it('shows each section heading once', () => {
    expect(menu.length).toBeGreaterThan(20);
    expect(repeated(runs(menu.map((p) => p.zone)))).toEqual([]);
  });

  it('shows each sub-heading once within a parent', () => {
    const twice = menu.filter((p) => repeated(runs(p.links.map((l) => l.group))).length > 0);
    expect(twice.map((p) => p.title)).toEqual(UNSORTED);
  });

  describe.each(Object.entries(DONE))('%s', (zone, switches) => {
    const parents = menu.filter((p) => p.zone === zone);
    const own = parents.flatMap((p) => p.links);

    it('has its parents, with links that each lead to a page', () => {
      const pages = new Set(pagesIn(SRC));
      expect(parents.map((p) => p.title)).toEqual(Object.keys(switches));
      parents.forEach((p) => expect(p.links.length, p.title).toBeGreaterThan(0));
      expect(own.filter((l) => !pages.has(l.to))).toEqual([]);
    });

    it('lists every page once and gives no two pages the same name', () => {
      expect(own.filter((l) => links.filter((o) => o.to === l.to).length !== (SHARED.includes(l.to) ? 2 : 1))).toEqual([]);
      expect(own.filter((l) => !SAME_NAME.includes(l.label) && links.some((o) => o.label === l.label && o.to !== l.to))).toEqual([]);
    });

    it('hides each parent by its module switch and by the licence, or by the build flag', () => {
      parents.forEach(({ title, flag }) => {
        const by = switches[title];
        const feature = by?.startsWith('VITE_') ? null : by;
        expect(flag, title).toBe(feature ? undefined : by ?? undefined);
        expect(sectionEnabled({}, title), title).toBe(true);
        if (!feature) return;
        expect(sectionEnabled({ [feature]: false }, title), title).toBe(false);
        expect(sectionEnabled({}, title, ['some other module']), title).toBe(false);
      });
    });

    it('has headings the translation check knows', () => {
      const phrases = JSON.parse(readFileSync(join(SRC, 'lib/i18n/phrases/sw.json'), 'utf8')) as Record<string, string>;
      const headings = [zone, ...parents.map((p) => p.title), ...own.flatMap((l) => l.group ?? [])];
      const named = (h: string) => h in phrases || shell.includes(`  '${h}': 'nav.`); // or by a name of the locale files
      expect(headings.filter((h) => !named(h))).toEqual([]);
    });
  });

  it('has Rentals as the last parent under Sales', () => {
    const sales = menu.filter((p) => p.zone === 'Sales').map((p) => p.title);
    expect(sales).toEqual(['CRM', 'Sales', 'Customers', 'POS', 'Rentals']); // POS shows as Point of Sale
  });

  it('has Reports below Expenses under Finance and Accounting', () => {
    const finance = menu.filter((p) => p.zone === 'Finance and Accounting').map((p) => p.title);
    expect(finance).toEqual(['Cash and Banks', 'Accounting', 'Expenses', 'Reports']);
  });

  it('has AI Operations Intelligence as the last entry of BI Intelligence and Reporting, and only there', () => {
    const reporting = menu.filter((p) => p.zone === 'BI Intelligence and Reporting');
    expect(menu.filter((p) => p.aiOps)).toEqual([reporting[reporting.length - 1]]);
    // the old name of the section: a parent that still uses it would draw a second heading
    expect(menu.map((p) => p.zone)).not.toContain('Insights');
  });

  it("leaves the driver's own pages out (owner 2026-12-24)", () => {
    expect(menu.map((p) => p.title)).not.toContain('My Work');
    expect(links.filter((l) => l.to === '/fleet/my-trips' || l.to.startsWith('/driver'))).toEqual([]);
  });

  it('keeps the module switch on links that stand outside their module', () => {
    const outside = menu.filter((p) => p.zone !== 'Fleet and Transportation').flatMap((p) => p.links);
    expect(outside.filter((l) => l.to.startsWith('/fleet')).map((l) => [l.to, l.feature])).toEqual([['/fleet/delivery-orders', 'fleet']]);
  });
});
