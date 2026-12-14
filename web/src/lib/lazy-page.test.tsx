import { describe, expect, it, vi } from 'vitest';
import { createElement } from 'react';
import { isPreloading, lazyPage, preloadPath, registerRoutes } from './lazy-page';

const Screen = () => null;
const Guard = ({ children }: { children: unknown }) => children as null;

describe('lazyPage', () => {
  it('preloads once and finds the screen behind its permission guard', async () => {
    const load = vi.fn(async () => ({ default: Screen }));
    const Page = lazyPage(load);
    registerRoutes([{ path: '/', children: [{ path: '/sales/orders/new', element: createElement(Guard, null, createElement(Page)) }] }]);
    preloadPath('/sales/orders/new');
    preloadPath('/sales/orders/new');
    preloadPath('/not/a/route');
    expect(load).toHaveBeenCalledTimes(1);
    await Page.preload();
    expect(load).toHaveBeenCalledTimes(1);
  });

  it('marks a chunk fetched ahead of a visit, and forgets a failure so the visit asks again', async () => {
    let fail = true;
    const load = vi.fn(async () => {
      if (fail) throw new Error('404');
      return { default: Screen };
    });
    const Page = lazyPage(load);
    const p = Page.preload();
    expect(isPreloading()).toBe(true);
    await p; // never rejects
    expect(isPreloading()).toBe(false);
    fail = false;
    await Page.preload();
    expect(load).toHaveBeenCalledTimes(2);
  });
});
