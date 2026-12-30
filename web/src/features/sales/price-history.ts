import { formatMoney, wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

/** One change of a selling price (`GET /sales/pricing/history`). */
export interface PriceChange {
  id: number;
  system: 'product' | 'variant' | 'pack' | 'variant_pack' | 'pricelist' | (string & {});
  action: string;
  listName: string | null;
  productName: string | null;
  variantName: string | null;
  uomCode: string | null;
  currency: string | null;
  oldValue: PriceTerms | null;
  newValue: PriceTerms | null;
  changedAt: string;
  /** Null: nobody is known, such as a job or a change from before persons were written down. */
  userName: string | null;
}

export interface PriceTerms {
  price?: number;
  /** A variant's surcharge on the price of the product. */
  extra?: number;
  compute?: string;
  value?: number;
  minQuantity?: number;
  validFrom?: string;
  validTo?: string;
  partnerId?: string;
  partnerCategoryId?: string;
  siteZone?: string;
  branchId?: string;
}

/** Which price it is: the normal one of the product or a pack, or the one on a list. */
export function priceChangePlace(c: Pick<PriceChange, 'system' | 'listName'>): string {
  if (c.system === 'pricelist') return c.listName ?? tx('Price list');
  return c.system === 'pack' || c.system === 'variant_pack' ? tx('Pack price') : tx('Normal price');
}

/** "8.40", "10% off, from 12", "Cost + 25 %, 1 Jan 2027 – …". A price that did not exist is a dash. */
export function priceTermsText(t: PriceTerms | null, currency?: string | null): string {
  if (!t) return '—';
  const cur = currency ?? undefined;
  const parts: string[] = [];
  if (t.price != null) parts.push(formatMoney(t.price, cur));
  if (t.extra != null) parts.push(tx('{{v}} on top of the normal price', { v: formatMoney(t.extra, cur) }));
  if (t.value != null) {
    const v = Number(t.value);
    parts.push(t.compute === 'discount' ? tx('{{v}}% off', { v }) : t.compute === 'surcharge' ? tx('{{v}}% more', { v })
      : t.compute === 'cost_plus' ? tx('Cost + {{v}}%', { v }) : formatMoney(v, cur));
  }
  if (Number(t.minQuantity ?? 0) > 0) parts.push(tx('from {{v}}', { v: Number(t.minQuantity) }));
  if (t.validFrom || t.validTo) parts.push(`${t.validFrom ? wallDate(t.validFrom) : '…'} – ${t.validTo ? wallDate(t.validTo) : '…'}`);
  if (t.partnerId || t.partnerCategoryId || t.siteZone || t.branchId) parts.push(tx('only for some customers or places'));
  return parts.join(', ') || '—';
}
