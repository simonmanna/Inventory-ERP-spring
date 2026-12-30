import { api } from '@/lib/api';

/** The list price of one line, or null: no list applies, or the user may not read lists. Never throws. */
export async function resolveListPrice(input: {
  partnerId?: string; productId: string; quantity?: number; uomId?: string; branchId?: string;
}): Promise<{ unitPrice: number | null; discountPercent: number } | null> {
  if (!input.partnerId) return null;
  try {
    const r = (await api.post<{ matched: boolean; unitPrice?: number | null; discountPercent?: number }>(
      '/price-lists/resolve', input)).data;
    return r.matched ? { unitPrice: r.unitPrice ?? null, discountPercent: r.discountPercent ?? 0 } : null;
  } catch {
    return null;
  }
}
