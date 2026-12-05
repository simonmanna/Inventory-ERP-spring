import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import type { SalesOrder, SalesOrderLine } from '@/features/sales/api';

export type OrderPreview = SalesOrder & { preview: true; lines: Array<SalesOrderLine & { lineDiscountPercent?: number | null }> };

export interface OrderPreviewState {
  /** The server's numbers for the latest body; null while none matches it (never an older body's numbers). */
  data: OrderPreview | null;
  loading: boolean;
  error: string | null;
  retry: () => void;
}

/**
 * Server preview of an unsaved order: `POST /sales/orders/preview` (or `/{id}/preview` for a draft), the same code as
 * the save, rolled back. Debounced; every request carries a sequence number and a reply older than the latest
 * request is dropped. On failure the numbers are cleared, so outdated totals are never shown as current.
 */
export function useOrderPreview(body: Record<string, unknown> | null, orderId: string | undefined, delay = 500): OrderPreviewState {
  const [data, setData] = useState<OrderPreview | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [attempt, setAttempt] = useState(0);
  const seq = useRef(0);
  const json = body ? JSON.stringify(body) : null;

  useEffect(() => {
    const mine = ++seq.current;
    setData(null);
    setError(null);
    if (!json) { setLoading(false); return; }
    setLoading(true);
    const t = setTimeout(async () => {
      try {
        const url = orderId ? `/sales/orders/${orderId}/preview` : '/sales/orders/preview';
        const res = await api.post<OrderPreview>(url, JSON.parse(json));
        if (mine !== seq.current) return;
        setData(res.data);
      } catch (e) {
        if (mine !== seq.current) return;
        setError(apiErrorMessage(e, tx('Preview unavailable')));
      } finally {
        if (mine === seq.current) setLoading(false);
      }
    }, delay);
    return () => clearTimeout(t);
  }, [json, orderId, delay, attempt]);

  const retry = useCallback(() => setAttempt((a) => a + 1), []);
  return { data, loading, error, retry };
}
