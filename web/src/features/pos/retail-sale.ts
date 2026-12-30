/**
 * Retail till sale helpers (R-series, audit 2026-12-01 P0-4/P0-5). Pure parts are unit-tested; `recordLineVoid` is
 * the one network helper (it goes through the same REST-or-sync-op routing as every other POS write).
 */
import type { CartLine } from './types';
import { cartLinePayload } from './cart-payload';
import { keptOnDevice } from './refusal';

/**
 * Settling an order-backed cart failed: sell it through the offline-capable checkout instead?
 * Only when the server could not be reached (no HTTP answer, or the client's own "needs connection" refusal of a
 * write it could not route offline, e.g. a cash session opened offline). A business refusal (any real 4xx/5xx answer) keeps the cart and shows the message.
 * Never when the payment itself was sent (`keptOnDevice`): the server may have booked it and only the answer was lost.
 * It is asked again under its own key; the same cart sold once more would be a second sale.
 */
export function shouldFallbackToCheckout(e: unknown): boolean {
  if (!e || keptOnDevice(e)) return false;
  const err = e as { response?: unknown; needsConnection?: boolean };
  return !err.response || err.needsConnection === true;
}

/** Checkout line body for a cart line (contract fields only when set, so an older server never sees them). */
export function checkoutLine(l: CartLine) {
  const p = cartLinePayload(l);
  return {
    ...p,
    discountPercent: l.discountPercent > 0 ? p.discountPercent : undefined,
    modifiers: l.modifiers && l.modifiers.length > 0 ? l.modifiers : undefined,
    accompanimentOptionIds: l.accompanimentOptionIds?.length ? l.accompanimentOptionIds : undefined,
  };
}

export interface LineVoidLine {
  productId?: string;
  variantId?: string;
  menuItemId?: string;
  description: string;
  quantity: number;
  unitPrice: number;
}

/** `POST /pos/line-voids` line for `quantity` of a cart line. */
export function lineVoidLine(l: CartLine, quantity: number): LineVoidLine {
  return {
    productId: l.productId, variantId: l.variantId, menuItemId: l.menuItemId,
    description: l.name, quantity, unitPrice: Number(l.unitPrice) || 0,
  };
}

export interface LineVoidBody {
  orderId?: string;
  cashSessionId?: string;
  reason: string;
  lines: LineVoidLine[];
  approvedById?: string;
  occurredAt?: string;
}

/**
 * Tracks quantity drops on cart lines so a lowered quantity is recorded as a void — once per burst of edits, not per
 * numpad keystroke (typing 10 → 1 → 15 is an increase, not a void of 9). `note` is called before each change with
 * the line as it was; `flush` reports every line whose settled quantity is below where the burst started.
 */
export class QtyDropTracker {
  private baseline = new Map<string, { line: CartLine; qty: number }>();

  note(line: CartLine): void {
    if (!this.baseline.has(line.lineId)) this.baseline.set(line.lineId, { line, qty: Number(line.quantity) || 0 });
  }

  /** Lines (with dropped quantity) whose quantity ended below their baseline; clears the tracked ones. */
  flush(current: CartLine[], only?: string): Array<{ line: CartLine; dropped: number }> {
    const out: Array<{ line: CartLine; dropped: number }> = [];
    for (const [id, b] of [...this.baseline]) {
      if (only && id !== only) continue;
      this.baseline.delete(id);
      const now = current.find((l) => l.lineId === id);
      if (!now) continue; // the line left the cart through a recorded void or a sale
      const dropped = Math.round((b.qty - (Number(now.quantity) || 0)) * 1e6) / 1e6;
      if (dropped > 0) out.push({ line: b.line, dropped });
    }
    return out;
  }

  forget(lineId?: string): void {
    if (lineId) this.baseline.delete(lineId);
    else this.baseline.clear();
  }

  get size(): number {
    return this.baseline.size;
  }
}

/** Serials still to capture for a line: one per unit (whole units only). */
export function serialsNeeded(line: Pick<CartLine, 'quantity' | 'serialNumbers'>): number {
  return Math.max(0, Math.ceil(Number(line.quantity) || 0) - (line.serialNumbers?.length ?? 0));
}

/** The server wants a manager's PIN for what this save, or this cancelling, takes off the sale. */
export function removalRefused(e: any): boolean {
  return e?.response?.status === 403 && /manager approval/i.test(String(e?.response?.data?.message ?? ''));
}

const sameItem = (a: CartLine, b: CartLine): boolean =>
  (a.productId ?? null) === (b.productId ?? null) && (a.variantId ?? null) === (b.variantId ?? null)
  && (a.menuItemId ?? null) === (b.menuItemId ?? null) && (a.comboId ?? null) === (b.comboId ?? null)
  && (a.productId || a.menuItemId || a.comboId ? true : a.name === b.name);

const count = (lines: readonly CartLine[]): number => lines.reduce((s, l) => s + (Number(l.quantity) || 0), 0);

/**
 * The cart with everything back that the saved sale holds and the cart does not: the manager said no to taking it off.
 * What was added since stays.
 */
export function putBack(cart: readonly CartLine[], saved: readonly CartLine[]): CartLine[] {
  const out = cart.map((l) => ({ ...l }));
  for (const line of saved) {
    const first = saved.findIndex((l) => sameItem(l, line));
    if (saved[first] !== line) continue; // counted with the first line of the same item
    const missing = Math.round((count(saved.filter((l) => sameItem(l, line))) - count(out.filter((l) => sameItem(l, line)))) * 1e6) / 1e6;
    if (missing <= 0) continue;
    const here = out.find((l) => sameItem(l, line));
    if (here) here.quantity = Math.round(((Number(here.quantity) || 0) + missing) * 1e6) / 1e6;
    else out.push({ ...line, quantity: missing });
  }
  return out;
}
