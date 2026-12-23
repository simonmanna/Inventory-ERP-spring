import { useMemo, useRef } from 'react';
import { currencyDecimals } from '@/lib/format';
import { useCartStore } from './cart.store';
import { orgCur } from './currency';
import { chargedPrices, pricedCart, type PricedCart, type QuotedCart } from './priced-cart';

/**
 * The cart priced as the server charges it. The price last charged per line stands in while the next quote is on its
 * way, so the figures do not flicker back to the shelf price.
 */
export function usePricedCart(quote: QuotedCart | null | undefined, serviceCharge = 0): PricedCart {
  const lines = useCartStore((s) => s.lines);
  const type = useCartStore((s) => s.transactionDiscountType);
  const percent = useCartStore((s) => s.transactionDiscountPercent);
  const amount = useCartStore((s) => s.transactionDiscountAmount);
  const lastCharged = useRef<Record<string, number>>({});
  return useMemo(() => {
    lastCharged.current = { ...lastCharged.current, ...chargedPrices(lines, quote) };
    return pricedCart({
      lines, quote, known: lastCharged.current, serviceCharge, orderDiscount: { type, percent, amount },
      decimals: currencyDecimals(orgCur()),
    });
  }, [lines, quote, serviceCharge, type, percent, amount]);
}
