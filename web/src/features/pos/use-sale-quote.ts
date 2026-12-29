import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';
import { useCartStore } from './cart.store';
import { cartLinePayload } from './cart-payload';
import { quoteOrderType, type ServiceChargeQuote } from './service-charge';
import type { QuoteRounding } from './retail-money';

/** What the company's discount rules make of the cart (`POST /pos/orders/quote`, `authority`). */
export interface QuoteAuthority {
  maxDiscountPercent?: number;
  threshold?: number;
  discountAmount?: number;
  thresholdAmount?: number;
  requiresReason?: boolean;
  /** A manager has to approve before the sale can be settled. */
  requiresApproval?: boolean;
  hasDiscountPermission?: boolean;
  /**
   * The lines (from 0, in the order sent) that would be sold below what they cost, where the company wants a manager's
   * approval and a reason for that. Only which lines: the cost itself is not told to a till.
   */
  belowCostLines?: number[];
  /** The same for the lines above their cost that leave less than the company's smallest margin (ADR-S113). */
  belowMarginLines?: number[];
}

/** ADR-S113: the price list the cart is priced with, where the tills of the company use price lists. */
export interface QuotePriceList {
  id: string | null;
  name: string | null;
  /** Chosen for this sale; else the one the customer has anyway. */
  chosen: boolean;
  /** A manager has to approve the chosen list for this customer. */
  needsApproval: boolean;
  /** The one the sale would have without a choice. */
  automaticId: string | null;
}

export interface SaleQuote {
  total: number;
  subtotal: number;
  taxAmount: number;
  discountTotal: number;
  pricingVersion: number;
  /**
   * One row per line sent, in the same order: the price charged (price list, quantity price, size, add-ons), and for a
   * price the cashier changed the one before.
   */
  baseLines?: Array<{ unitPrice?: number | string | null; originalUnitPrice?: number | null }>;
  authority?: QuoteAuthority;
  priceList?: QuotePriceList;
  serviceCharge?: ServiceChargeQuote;
  rounding?: QuoteRounding;
}

/** `cashSessionId`: the shift the cart is sold in, which says what stock location the goods come from. */
export function useSaleQuote(cashSessionId?: string) {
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
    pricelistId: cart.pricelistId || undefined,
    cashSessionId: cashSessionId || undefined,
  };
  return useQuery({
    queryKey: ['pos-sale-quote', organizationId, body],
    queryFn: async () => (await api.post<SaleQuote>('/pos/orders/quote', body)).data,
    enabled: cart.lines.length > 0 && !!organizationId,
    staleTime: 15_000, retry: false,
  });
}
