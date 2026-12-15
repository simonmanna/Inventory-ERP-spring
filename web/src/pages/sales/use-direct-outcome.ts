import { useEffect, useRef, useState } from 'react';
import { api } from '@/lib/api';
import type { DirectOutcome } from './direct-sale';

/**
 * What confirming a direct sale would do now — complete it, send it for approval, or be refused — asked of the server
 * while the Confirm sale form is open (`POST /sales/direct-sales/preview`, nothing is kept). `checking` is true until the
 * answer for the latest body is there. A failed check answers null: the confirm itself then says what is wrong.
 */
export function useDirectOutcome(body: Record<string, unknown> | null, delay = 350): { outcome: DirectOutcome | null; checking: boolean } {
  const json = body ? JSON.stringify(body) : null;
  const [answer, setAnswer] = useState<{ json: string; outcome: DirectOutcome | null } | null>(null);
  const seq = useRef(0);
  useEffect(() => {
    const mine = ++seq.current;
    if (!json) return;
    const t = setTimeout(async () => {
      const outcome = await api.post<{ directSale?: DirectOutcome }>('/sales/direct-sales/preview', JSON.parse(json))
        .then((r) => r.data.directSale ?? null, () => null);
      if (mine === seq.current) setAnswer({ json, outcome });
    }, delay);
    return () => clearTimeout(t);
  }, [json, delay]);
  // the last answer stays on screen while a changed payment is checked again, so the form does not jump
  return { outcome: json ? answer?.outcome ?? null : null, checking: !!json && answer?.json !== json };
}
