/**
 * Lazily loaded screens that can be fetched before they are opened.
 *
 * Every screen is its own chunk. Fetching it only after the click makes each first visit wait for the network, so the
 * chunk is asked for as soon as the visit is likely: the pointer or the focus reaches a link
 * (`installLinkPreload`), or a list screen is idle next to its "New" button (`usePreloadPages`).
 */
import { isValidElement, lazy, useEffect, useSyncExternalStore, type ComponentType, type LazyExoticComponent, type ReactNode } from 'react';
import { matchRoutes, type RouteObject } from 'react-router';

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- same bound as React.lazy
type AnyComponent = ComponentType<any>;
type Loader<T extends AnyComponent> = () => Promise<{ default: T }>;
export type LazyPage<T extends AnyComponent> = LazyExoticComponent<T> & { preload: () => Promise<void> };

let preloading = 0;
/** True while a chunk is fetched ahead of a visit: its failure must not reload the page (see chunk-reload.ts). */
export const isPreloading = () => preloading > 0;

let opening = 0;
const listeners = new Set<() => void>();
const setOpening = (d: number) => { opening += d; listeners.forEach((l) => l()); };
const subscribe = (l: () => void) => { listeners.add(l); return () => { listeners.delete(l); }; };
/** True while a screen the user opened is still being fetched. */
export const usePageOpening = () => useSyncExternalStore(subscribe, () => opening > 0);

/** `React.lazy` with a `preload()`; a failed preload is forgotten, so opening the screen asks again. */
export function lazyPage<T extends AnyComponent>(load: Loader<T>): LazyPage<T> {
  let ahead: Promise<{ default: T }> | null = null;
  const open = async () => {
    setOpening(1);
    try {
      if (ahead) {
        try { return await ahead; } catch { /* the preload failed: ask again, this time as a real visit */ }
      }
      return await load();
    } finally {
      setOpening(-1);
    }
  };
  const preload = async () => {
    if (ahead) return;
    preloading += 1;
    const p = load().finally(() => { preloading -= 1; });
    ahead = p;
    try { await p; } catch { ahead = null; }
  };
  return Object.assign(lazy(open), { preload });
}

function preloadElement(node: ReactNode): void {
  if (Array.isArray(node)) { node.forEach(preloadElement); return; }
  if (!isValidElement(node)) return;
  const type = node.type as unknown as { preload?: () => Promise<void> };
  if (typeof type === 'object' && type && typeof type.preload === 'function') void type.preload();
  preloadElement((node.props as { children?: ReactNode }).children);
}

let routes: RouteObject[] = [];
/** The app's route table, so a path can be turned into the screen it opens. */
export function registerRoutes(table: RouteObject[]): void { routes = table; }

const done = new Set<string>();
/** Fetch the code of the screen at `path`; does nothing for an unknown path or on a data-saving connection. */
export function preloadPath(path: string): void {
  if (done.has(path)) return;
  if ((navigator as { connection?: { saveData?: boolean } }).connection?.saveData) return;
  done.add(path);
  for (const m of matchRoutes(routes, path) ?? []) preloadElement(m.route.element);
}

/** Fetch the screens a user is likely to open next, once the current one has settled. */
export function usePreloadPages(...paths: string[]): void {
  const key = paths.join('|');
  useEffect(() => {
    const t = setTimeout(() => key.split('|').filter(Boolean).forEach(preloadPath), 400);
    return () => clearTimeout(t);
  }, [key]);
}

/** Preload the target of any in-app link the pointer, a finger or the keyboard reaches. */
export function installLinkPreload(): void {
  const onReach = (e: Event) => {
    const a = (e.target as Element | null)?.closest?.('a[href]') as HTMLAnchorElement | null;
    if (!a || a.target === '_blank' || a.origin !== window.location.origin) return;
    preloadPath(a.pathname);
  };
  for (const type of ['pointerover', 'touchstart', 'focusin']) document.addEventListener(type, onReach, { passive: true });
}
