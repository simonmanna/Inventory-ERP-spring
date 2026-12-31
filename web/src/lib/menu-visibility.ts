/**
 * Which entries of the side menu a company shows (Developer Settings): bands, their modules and the pages in them.
 *
 * Kept in the same `features` map as the module switches: a page taken out of the menu has the key
 * `menu:<module>:<address>` = false. A module is off once none of its pages is shown, and on again with the first one.
 * This is about the menu only: a page left out still opens by its address for whoever has the right to it.
 */
import type { PosNavVisibility } from '@/features/pos/api';

export type Switches = Record<string, boolean>;

/** Who takes this one out of the menu could not bring anything back. */
export const ALWAYS_SHOWN = '/settings/developer';

export interface MenuPage {
  key: string;
  label: string;
  /** Module switches it needs, see `switchesOf`. */
  switches: string[];
  /** Covered by the licence. */
  licensed: boolean;
  /** Cannot be taken out. */
  locked: boolean;
  /** Pages with a switch of their own in the POS settings, which is used instead of a key here. */
  posSwitch?: keyof PosNavVisibility;
}
export interface MenuModule { key: string; /** None for pages that stand directly in the band. */ label?: string; pages: MenuPage[] }
export interface MenuBand { key: string; label: string; modules: MenuModule[] }

export const menuKey = (module: string | undefined, to: string): string => `menu:${module ?? ''}:${to}`;

/** Taken out of the menu by itself, whatever its module's switch says. */
export const takenOut = (features: Switches | undefined, module: string | undefined, to: string): boolean =>
  to !== ALWAYS_SHOWN && features?.[menuKey(module, to)] === false;

export const pageShown = (features: Switches, page: MenuPage): boolean =>
  page.locked || (page.licensed && features[page.key] !== false && page.switches.every((s) => features[s] !== false));

/** A box for several pages: all, none or some of them. Pages that cannot change here do not count. */
export function shownState(features: Switches, pages: MenuPage[]): { on: number; of: number; state: 'all' | 'some' | 'none' } {
  const free = pages.filter((p) => p.licensed && !p.locked);
  const on = free.filter((p) => pageShown(features, p)).length;
  return { on, of: free.length, state: on === 0 ? 'none' : on === free.length ? 'all' : 'some' };
}

/**
 * The switches after `changed` pages were shown or taken out. `all` are the pages of the whole menu: a module's switch
 * follows its pages, and every other page stays as it was.
 */
export function showPages(features: Switches, all: MenuPage[], changed: MenuPage[], on: boolean): Switches {
  const keys = new Set(changed.map((p) => p.key));
  const shown = new Map(all.map((p) => [p.key, p.licensed && !p.locked && keys.has(p.key) ? on : pageShown(features, p)]));
  const needed = new Set(all.filter((p) => shown.get(p.key)).flatMap((p) => p.switches));
  const next = { ...features };
  // What the licence leaves out keeps its switch: it is as it was once the licence covers it.
  for (const s of new Set(all.filter((p) => p.licensed).flatMap((p) => p.switches))) {
    if (!needed.has(s)) next[s] = false;
    else if (next[s] === false) next[s] = true;
  }
  for (const p of all) {
    if (!p.licensed || p.locked) continue;
    // With its module off a page needs no key of its own.
    if (!shown.get(p.key) && p.switches.every((s) => next[s] !== false)) next[p.key] = false;
    else delete next[p.key];
  }
  return next;
}
