import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';
import { useCartStore } from './cart.store';
import { cartLinePayload } from './cart-payload';
import { quoteOrderType, type ServiceChargeQuote } from './service-charge';
import type { QuoteRounding } from './retail-money';

export function useSaleQuote() {
  const cart = useCartStore();
  const organizationId = useAuthStore((s) => s.organization?.id);
  const body = {
    lines: cart.lines.map(cartLinePayload), transactionDiscountPercent: cart.transactionDiscountPercent,
    transactionDiscountType: cart.transactionDiscountType, transactionDiscountAmount: cart.transactionDiscountAmount,
    // ADR-S099: what the cart is sold as, so the quote carries any service charge the settle will take.
    tableId: cart.tableId || undefined, orderType: quoteOrderType(cart.orderType, cart.tableId),
    // R-series: the bill's customer, so the quote has the customer's pricelist prices and tax exemption that the
    // settle applies (without it a wholesale customer's bill was refused with "The price has changed").
    partnerId: cart.customer?.id || undefined,
  };
  return useQuery({
    queryKey: ['pos-sale-quote', organizationId, body],
    queryFn: async () => (await api.post<{ total: number; subtotal: number; taxAmount: number; discountTotal: number; pricingVersion: number; serviceCharge?: ServiceChargeQuote; rounding?: QuoteRounding }>('/pos/orders/quote', body)).data,
    enabled: cart.lines.length > 0 && !!organizationId,
    staleTime: 15_000, retry: false,
  });
}
