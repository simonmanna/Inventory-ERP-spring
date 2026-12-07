import { useCallback, useEffect, useRef } from 'react';
import { tx } from '@/lib/i18n/tx';

/**
 * Unsaved-changes protection for the Sales Order form. The app uses <BrowserRouter> (not a data router), so React
 * Router's `useBlocker` is unavailable; instead this guards
 *  - reload / tab close (`beforeunload`),
 *  - in-app links (a capture-phase click on a same-origin `<a href>` asks first),
 *  - Back / Forward (a sentinel history entry; leaving asks first, staying restores the entry).
 * Buttons that navigate in code (Duplicate, Create proforma, the Quotation button) call the returned `confirmLeave()`
 * first: true when there is nothing unsaved or the user agreed to leave. Pass `dirty` false to switch the guard off
 * (Sales → Settings "Ask before leaving an order with unsaved changes").
 */
export function useUnsavedGuard(dirty: boolean, message = tx('You have unsaved changes. Leave this page and lose them?')): () => boolean {
  const dirtyRef = useRef(dirty);
  dirtyRef.current = dirty;

  useEffect(() => {
    if (!dirty) return undefined;
    const beforeUnload = (e: BeforeUnloadEvent) => { e.preventDefault(); e.returnValue = ''; };
    const click = (e: MouseEvent) => {
      if (!dirtyRef.current || e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
      const a = (e.target as HTMLElement | null)?.closest?.('a[href]') as HTMLAnchorElement | null;
      if (!a || a.target === '_blank' || a.hasAttribute('download')) return;
      const url = new URL(a.href, window.location.href);
      if (url.origin !== window.location.origin) return;
      if (url.pathname === window.location.pathname && url.search === window.location.search) return;
      if (!window.confirm(message)) { e.preventDefault(); e.stopPropagation(); }
    };
    // Back / Forward: keep a sentinel entry on top while dirty
    window.history.pushState({ __unsavedGuard: true }, '', window.location.href);
    const popstate = () => {
      if (!dirtyRef.current) return;
      if (window.confirm(message)) { dirtyRef.current = false; window.history.back(); } else window.history.pushState({ __unsavedGuard: true }, '', window.location.href);
    };
    window.addEventListener('beforeunload', beforeUnload);
    document.addEventListener('click', click, true);
    window.addEventListener('popstate', popstate);
    return () => {
      window.removeEventListener('beforeunload', beforeUnload);
      document.removeEventListener('click', click, true);
      window.removeEventListener('popstate', popstate);
      // drop the sentinel when the form became clean without leaving (saved)
      if ((window.history.state as { __unsavedGuard?: boolean } | null)?.__unsavedGuard) window.history.back();
    };
  }, [dirty, message]);

  return useCallback(() => !dirtyRef.current || window.confirm(message), [message]);
}
