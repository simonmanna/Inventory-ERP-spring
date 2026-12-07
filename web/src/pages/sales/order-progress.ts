import type { OrderDeliveryProgress, SalesOrder, SalesOrderLine } from '@/features/sales/api';

/**
 * Sales Order Detail progress (docs/spec/sales-order-flow.md). Ratios only: every amount comes from the server
 * (`SalesOutcomeService`: gross, order currency, posted documents); nothing here recomputes money.
 */
export interface DeliveryProgress {
  /** 0..1, or null when the order has no deliverable line. */
  ratio: number | null;
  linesComplete: number;
  linesTotal: number;
  /** Sales → Settings "Delivery progress counts": by lines (mean of line %) or by value (weighted by net line value). */
  basis?: 'lines' | 'value';
}

export interface OrderProgress {
  delivery: DeliveryProgress;
  /** (invoiced − credited − written off) ÷ current total, capped to 0..1; null when the total is 0. */
  invoicing: number | null;
  /** received ÷ net invoiced, 0..1; null until something is invoiced. */
  collection: number | null;
  netInvoiced: number;
  /** current total − net invoiced, floored at 0. */
  remainingToInvoice: number;
}

const num = (v: unknown) => {
  const x = Number(v ?? 0);
  return Number.isFinite(x) ? x : 0;
};
const clamp = (x: number) => Math.min(1, Math.max(0, x));

type LineLike = Pick<SalesOrderLine, 'productId' | 'quantity' | 'qty' | 'qtyCancelled' | 'closedShort'> & { tolerancePct?: number | string | null };

/** Per line: what can still be delivered (ordered − closed short / cancelled) and what was delivered net of returns. */
export function lineDelivery(l: LineLike) {
  const ordered = num(l.qty?.ordered ?? l.quantity);
  const cancelled = num(l.qty?.cancelled ?? l.qtyCancelled);
  const deliverable = Math.max(0, ordered - cancelled);
  const delivered = Math.max(0, num(l.qty?.delivered) - num(l.qty?.returned));
  const tolerance = Math.max(0, num(l.tolerancePct)) / 100;
  // a line within its delivery tolerance counts as complete (sales.md: tolerancePct)
  const complete = deliverable > 0 ? delivered >= deliverable * (1 - tolerance) : true;
  return { deliverable, delivered: Math.min(delivered, deliverable), complete, remaining: Math.max(0, deliverable - delivered) };
}

export function deliveryProgress(lines: LineLike[] | undefined): DeliveryProgress {
  const rows = (lines ?? []).filter((l) => !!l.productId).map(lineDelivery).filter((r) => r.deliverable > 0);
  // Mean of the line ratios: each line compares quantities in its own unit, so metres and bags never get added up.
  const ratio = rows.length === 0 ? null : clamp(rows.reduce((s, r) => s + (r.complete ? 1 : r.delivered / r.deliverable), 0) / rows.length);
  return { ratio, linesComplete: rows.filter((r) => r.complete).length, linesTotal: rows.length };
}

export function orderProgress(o: Pick<SalesOrder, 'total' | 'amountInvoiced' | 'amountCredited' | 'amountWrittenOff' | 'amountReceived'> & { lines?: LineLike[]; deliveryProgress?: OrderDeliveryProgress }): OrderProgress {
  const total = num(o.total);
  const netInvoiced = num(o.amountInvoiced) - num(o.amountCredited) - num(o.amountWrittenOff);
  return {
    // the server's figure (SalesDeliveryProgress, by the organization's basis); the line mean when it is absent
    delivery: o.deliveryProgress ?? { ...deliveryProgress(o.lines), basis: 'lines' },
    invoicing: total > 0 ? clamp(netInvoiced / total) : null,
    collection: netInvoiced > 0 ? clamp(num(o.amountReceived) / netInvoiced) : null,
    netInvoiced,
    remainingToInvoice: Math.max(0, total - netInvoiced),
  };
}

export const pct = (r: number | null) => (r == null ? '—' : `${Math.round(r * 100)}%`);
