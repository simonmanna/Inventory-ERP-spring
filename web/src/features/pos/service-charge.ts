// ADR-S099 — restaurant service charge. The server prices it (quote, settle, split bills, refunds); the terminal only
// tells the quote what the cart will be sold as and shows the line the quote returns.
import type { OrderType } from './cart.store';

/** The service charge a quote carries (absent when none applies). */
export interface ServiceChargeQuote {
  label: string;
  percent: number;
  taxable: boolean;
  base: number;
  amount: number;
  taxAmount: number;
  total: number;
}

/** POS settings `serviceCharge` (GET /pos/settings, PATCH accepts a partial object). */
export interface ServiceChargeSettings {
  enabled: boolean;
  percent: number;
  taxable: boolean;
  label: string;
  appliesTo: 'dine_in' | 'all';
  taxId?: string | null;
  active?: boolean;
}

export const SERVICE_CHARGE_DEFAULTS: ServiceChargeSettings = {
  enabled: false, percent: 0, taxable: true, label: 'Service charge', appliesTo: 'dine_in', taxId: null,
};

/**
 * The order type the quote is priced as, matching what the settle will bill: a table tab is a dine-in order; a counter
 * sale is sold as the checkout sends it (dine-in, takeaway, else delivery).
 */
export function quoteOrderType(storeType: OrderType | undefined, tableId: string | undefined | null): 'dine_in' | 'takeaway' | 'delivery' {
  if (tableId) return 'dine_in';
  return storeType === 'dine-in' ? 'dine_in' : storeType === 'takeaway' ? 'takeaway' : 'delivery';
}

/** The settings form value: stored values over the defaults; the percent clamped to 0–100. */
export function serviceChargeForm(stored: Partial<ServiceChargeSettings> | undefined | null): ServiceChargeSettings {
  const out = { ...SERVICE_CHARGE_DEFAULTS, ...(stored ?? {}) };
  const pct = Number(out.percent);
  out.percent = Number.isFinite(pct) ? Math.min(100, Math.max(0, pct)) : 0;
  if (out.appliesTo !== 'all') out.appliesTo = 'dine_in';
  return out;
}
