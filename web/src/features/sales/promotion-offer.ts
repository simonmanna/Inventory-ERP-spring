/**
 * Sales promotions: how an offer reads in the list, and the body of a new promotion (incl. buy X get Y). Pure.
 */
import { tx } from '@/lib/i18n/tx';

export type PromotionKind = 'percent' | 'fixed_price' | 'amount_off' | 'buy_x_get_y';

export interface PromotionOffer {
  kind: string;
  value: number | string;
  buyQuantity?: number | string | null;
  freeQuantity?: number | string | null;
}

/** "10% off", "Fixed price 5,000", "5,000 off", "Buy 2 get 1 free". */
export function promotionOfferLabel(p: PromotionOffer): string {
  const v = Number(p.value);
  switch (p.kind) {
    case 'buy_x_get_y':
      return tx('Buy {{buy}} get {{free}} free', { buy: Number(p.buyQuantity ?? 0), free: Number(p.freeQuantity ?? 0) });
    case 'percent':
      return tx('{{v}}% off', { v });
    case 'fixed_price':
      return tx('Fixed price {{v}}', { v: v.toLocaleString() });
    case 'amount_off':
      return tx('{{v}} off', { v: v.toLocaleString() });
    default:
      return `${p.kind} · ${v}`;
  }
}

/** Why the promotion cannot be added (null = it can). */
export function promotionFormError(f: { name: string; kind: string; value: number; buyQuantity: number; freeQuantity: number }): string | null {
  if (!f.name.trim()) return tx('Enter a name');
  if (f.kind === 'buy_x_get_y') {
    if (!(f.buyQuantity > 0) || !(f.freeQuantity > 0)) return tx('Buy and free quantities must be more than zero');
    return null;
  }
  if (!(f.value >= 0)) return tx('The value must be zero or more');
  return null;
}

/** The kind-specific fields of `POST /sales/promotions`: buy X get Y sends both quantities and value 0. */
export function promotionOfferBody(f: { kind: string; value: number; buyQuantity: number; freeQuantity: number }) {
  return f.kind === 'buy_x_get_y'
    ? { kind: f.kind, value: 0, buyQuantity: f.buyQuantity, freeQuantity: f.freeQuantity }
    : { kind: f.kind, value: f.value };
}
