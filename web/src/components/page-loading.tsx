import { Suspense, type ReactNode } from 'react';
import { Loader2 } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { usePageOpening } from '@/lib/lazy-page';

/** Shown while a lazily loaded screen's code arrives (pages are split into their own chunks). */
export function PageLoading() {
  return (
    <div className="flex h-40 items-center justify-center text-muted-foreground" role="status">
      <Loader2 className="mr-2 h-5 w-5 animate-spin" aria-hidden />
      {tx('Loading…')}
    </div>
  );
}

/** Suspense boundary for routed pages: keeps the surrounding shell on screen while a page loads. */
export function PageSuspense({ children }: { children: ReactNode }) {
  return <Suspense fallback={<PageLoading />}>{children}</Suspense>;
}

/**
 * A thin bar at the top while the next screen's code is on its way. Navigation keeps the current screen until the next
 * one is ready, so without it a click on a slow connection looks ignored.
 */
export function PageOpeningBar() {
  if (!usePageOpening()) return null;
  return (
    <div className="pointer-events-none fixed inset-x-0 top-0 z-[100] h-0.5 overflow-hidden" role="progressbar" aria-label={tx('Loading…')}>
      <div className="page-opening-bar h-full w-full origin-left bg-primary" />
    </div>
  );
}
