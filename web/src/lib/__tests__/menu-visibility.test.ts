import { describe, expect, it, vi } from 'vitest';
vi.mock('@/features/pos/pos-sync', () => ({ posEngine: () => null }));
import { menuBands } from '@/components/layout/app-shell';
import { ALWAYS_SHOWN, pageShown, shownState, showPages, takenOut, type MenuPage, type Switches } from '@/lib/menu-visibility';

const t = (k: string) => k;
const bands = menuBands(t, null, 'cafe');
const all = bands.flatMap((b) => b.modules.flatMap((m) => m.pages));
const module = (key: string): MenuPage[] => bands.flatMap((b) => b.modules).find((m) => m.key === key)!.pages;
const band = (key: string): MenuPage[] => bands.find((b) => b.key === key)!.modules.flatMap((m) => m.pages);
const state = (f: Switches, pages: MenuPage[]) => shownState(f, pages).state;

describe('what the side menu shows', () => {
  it('lists every page once under its band and module, all shown until somebody takes one out', () => {
    expect(all.length).toBeGreaterThan(150);
    expect(new Set(all.map((p) => p.key)).size).toBe(all.length);
    expect(bands.find((b) => b.key === 'BI Intelligence and Reporting')!.modules.map((m) => m.key).slice(0, 2)).toEqual(['Decision Center', 'Reporting & Analytics']);
    expect(all.filter((p) => !pageShown({}, p))).toEqual([]);
  });

  it('takes out one page and leaves the rest', () => {
    const [first, ...rest] = module('Decision Center');
    const f = showPages({}, all, [first], false);
    expect(f).toEqual({ [first.key]: false });
    expect(takenOut(f, 'Decision Center', '/decision')).toBe(true);
    expect(rest.every((p) => pageShown(f, p))).toBe(true);
    expect(state(f, module('Decision Center'))).toBe('some');
    expect(state(f, band('BI Intelligence and Reporting'))).toBe('some');
    expect(showPages(f, all, [first], true)).toEqual({});
  });

  it('takes out everything below a band, and brings all of it back', () => {
    const pages = band('BI Intelligence and Reporting');
    const f = showPages({}, all, pages, false);
    expect(state(f, pages)).toBe('none');
    expect(f.decision).toBe(false);
    expect(all.filter((p) => !pages.includes(p) && !pageShown(f, p))).toEqual([]);
    const back = showPages(f, all, pages, true);
    expect(state(back, pages)).toBe('all');
    expect(Object.values(back)).not.toContain(false);
  });

  it('one page of a module that was off brings back that page only', () => {
    const [first, ...rest] = module('CRM');
    const f = showPages({ crm: false }, all, [first], true);
    expect(f.crm).toBe(true);
    expect(pageShown(f, first)).toBe(true);
    expect(rest.some((p) => pageShown(f, p))).toBe(false);
  });

  it('one of several modules on the same switch goes out alone', () => {
    const f = showPages({}, all, module('Weighbridge'), false);
    expect(f.fleet).not.toBe(false);
    expect(state(f, module('Weighbridge'))).toBe('none');
    expect(state(f, module('Fuel'))).toBe('all');
  });

  it('a module another one builds on stays on for it', () => {
    const f = showPages({}, all, module('Production'), false);
    expect(f.manufacturing).not.toBe(false);
    expect(state(f, module('PLM'))).toBe('all');
    expect(showPages(f, all, module('PLM'), false).manufacturing).toBe(false);
  });

  it('never takes out the page this list is on', () => {
    const f = showPages({}, all, all, false);
    expect(all.filter((p) => pageShown(f, p)).map((p) => p.key)).toEqual([`menu:Settings:${ALWAYS_SHOWN}`]);
    expect(takenOut({ [`menu:Settings:${ALWAYS_SHOWN}`]: false }, 'Settings', ALWAYS_SHOWN)).toBe(false);
  });

  it('leaves alone what the licence does not cover', () => {
    const bought = menuBands(t, ['manufacturing'], 'cafe').flatMap((b) => b.modules.flatMap((m) => m.pages));
    const crm = bought.filter((p) => p.switches.includes('crm'));
    expect(crm.every((p) => !p.licensed && !pageShown({}, p))).toBe(true);
    expect(showPages({}, bought, crm, false)).toEqual({});
    expect(showPages({}, bought, bought, false)).not.toHaveProperty('crm');
  });
});
