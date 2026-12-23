/**
 * The amounts the order panel shows (pure, unit-tested).
 *
 * The server prices the cart: a customer's price list, a quantity price, a branch price and the price of a size are all
 * applied by `POST /pos/orders/quote`. The panel used to add up the shelf prices the cart was filled with and print the
 * server's total under them, so for a wholesale customer the lines, the discount and the total did not add up. Here every
 * figure comes from the quote: the price charged per line, and a subtotal, discount and tax that lead to its total.
 */
import type { CartLine } from './types';

/** What the panel needs of a quote. */
export interface QuotedCart {
  /** One row per line sent, in the same order. `unitPrice` is the price charged, add-ons included. */
  baseLines?: Array<{ unitPrice?: number | string | null }> | null;
  /** The bill total, already rounded to the currency. */
  total?: number;
}

export interface PricedLine {
  unitPrice: number;
  /** Quantity × price less the line's own discount. */
  amount: number;
}

export interface PricedCart {
  /** By `lineId`. */
  lines: Record<string, PricedLine>;
  subtotal: number;
  /** The discount on the whole order (a line's own discount is already in its amount). */
  discount: number;
  /** Tax the bill adds to the prices, negative when it takes tax off (an exempt customer); 0 when prices hold the tax. */
  tax: number;
  total: number;
}

type OrderDiscount = { type?: string; percent?: number; amount?: number };

const round = (n: number, decimals: number): number => {
  const f = 10 ** decimals;
  return Math.round((n + Math.sign(n) * 1e-9) * f) / f;
};

/** The prices a quote charges, by `lineId`; empty when the quote does not list one row per line. */
export function chargedPrices(lines: readonly CartLine[], quote: QuotedCart | null | undefined): Record<string, number> {
  const rows = quote?.baseLines;
  const out: Record<string, number> = {};
  if (!Array.isArray(rows) || rows.length !== lines.length) return out;
  lines.forEach((l, i) => {
    const raw = rows[i]?.unitPrice;
    const price = raw == null || raw === '' ? NaN : Number(raw);
    if (Number.isFinite(price)) out[l.lineId] = price;
  });
  return out;
}

/**
 * A sale called back after its prices moved: the server's order still holds the prices it was parked with (`saved`, by
 * line), while today's price is what the till shows. It has to be saved once more before it can be paid.
 */
export function pricesMoved(saved: Record<string, number>, charged: Record<string, number>): boolean {
  return Object.entries(saved).some(([lineId, price]) => charged[lineId] != null && Math.abs(charged[lineId] - price) >= 0.005);
}

/**
 * The cart as the panel shows it. `known` holds the price last charged per line, so the figures do not jump back to the
 * shelf price while the next quote is on its way. A price the cashier has just changed wins over a remembered one.
 */
export function pricedCart(input: {
  lines: readonly CartLine[];
  quote?: QuotedCart | null;
  known?: Record<string, number>;
  orderDiscount?: OrderDiscount;
  /** ADR-S099: the service charge row the panel shows (before its own tax). */
  serviceCharge?: number;
  decimals?: number;
}): PricedCart {
  const { lines, quote, known = {}, orderDiscount, serviceCharge = 0, decimals = 2 } = input;
  const charged = chargedPrices(lines, quote);
  const priced: Record<string, PricedLine> = {};
  let exact = 0;
  for (const l of lines) {
    const unitPrice = charged[l.lineId] ?? l.overridePrice ?? known[l.lineId] ?? (Number(l.unitPrice) || 0);
    const gross = (Number(l.quantity) || 0) * unitPrice;
    const off = l.discountType === 'fixed_amount' ? Number(l.discountAmount ?? 0) : gross * ((Number(l.discountPercent) || 0) / 100);
    const amount = Math.max(0, gross - off);
    exact += amount;
    priced[l.lineId] = { unitPrice, amount: round(amount, decimals) };
  }
  let subtotal = round(exact, decimals);
  let discount = round(orderDiscount?.type === 'fixed_amount'
    ? Math.min(Number(orderDiscount.amount) || 0, exact)
    : exact * ((Number(orderDiscount?.percent) || 0) / 100), decimals);
  const total = quote?.total;
  if (total == null || !Number.isFinite(Number(total))) {
    return { lines: priced, subtotal, discount, tax: 0, total: round(Math.max(0, exact - discount) + serviceCharge, decimals) };
  }
  // What is left between the rows and the total is tax on top of the prices, or a few cents of rounding.
  const rest = round(Number(total) - serviceCharge - (subtotal - discount), decimals);
  const cents = (lines.length + 1) / 10 ** decimals;
  if (Math.abs(rest) > cents) return { lines: priced, subtotal, discount, tax: rest, total: Number(total) };
  if (discount > 0) discount = round(discount - rest, decimals);
  else subtotal = round(subtotal + rest, decimals);
  return { lines: priced, subtotal, discount, tax: 0, total: Number(total) };
}
