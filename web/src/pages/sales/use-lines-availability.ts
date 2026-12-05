import { useQuery, keepPreviousData } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import type { AtpLine } from '@/features/sales/api';

export interface AvailabilityInput { productId: string | null; variantId?: string | null; quantity: number; uomId?: string | null }

/**
 * Available-to-promise for the lines being typed (`POST /sales/atp`, the same service the confirm stock check uses),
 * at the order's warehouse (none = every warehouse). Debounced; one result per input line (null when no product).
 */
export function useLinesAvailability(lines: AvailabilityInput[], locationId: string, enabled: boolean) {
  const input = lines.map((l) => (l.productId ? { productId: l.productId, variantId: l.variantId || undefined, quantity: l.quantity > 0 ? l.quantity : 1, uomId: l.uomId || undefined } : null));
  const key = useDebouncedValue(JSON.stringify({ input, locationId }), 400);
  const query = useQuery({
    queryKey: ['sales', 'atp-lines', key],
    enabled: enabled && input.some(Boolean),
    placeholderData: keepPreviousData,
    staleTime: 30_000,
    queryFn: async () => {
      const parsed = JSON.parse(key) as { input: Array<AvailabilityInput | null>; locationId: string };
      const asked = parsed.input.filter(Boolean);
      const r = (await api.post<{ lines: AtpLine[] }>('/sales/atp', { locationId: parsed.locationId || undefined, lines: asked })).data.lines;
      let k = 0;
      return parsed.input.map((l) => (l ? r[k++] ?? null : null));
    },
  });
  return { rows: query.data ?? [], isFetching: query.isFetching, isError: query.isError };
}
