import { useEffect, useRef } from 'react';

/** Whether the till was left alone long enough. No minutes set = never. */
export const idleTooLong = (lastTouch: number, now: number, minutes?: number | null): boolean =>
  !!minutes && minutes > 0 && now - lastTouch >= minutes * 60_000;

const TOUCHES = ['pointerdown', 'keydown', 'wheel', 'touchstart'] as const;

/**
 * Calls `lock` once the till was not touched for `minutes`. While it is `busy` (a payment is on its way, a window waits
 * for an answer) it is not locked; the time starts again when that is over.
 */
export function useIdleLock(minutes: number | null | undefined, busy: boolean, lock: () => void): void {
  const last = useRef(Date.now());
  const act = useRef(lock);
  act.current = lock;
  useEffect(() => {
    if (!minutes || busy) return;
    last.current = Date.now();
    const touched = () => { last.current = Date.now(); };
    for (const t of TOUCHES) window.addEventListener(t, touched, { capture: true, passive: true });
    const id = setInterval(() => {
      if (!idleTooLong(last.current, Date.now(), minutes)) return;
      last.current = Date.now();
      act.current();
    }, 5_000);
    return () => {
      clearInterval(id);
      for (const t of TOUCHES) window.removeEventListener(t, touched, { capture: true });
    };
  }, [minutes, busy]);
}
