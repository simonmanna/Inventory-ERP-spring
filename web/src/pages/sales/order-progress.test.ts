import { describe, expect, it } from 'vitest';
import { deliveryProgress, lineDelivery, orderProgress, pct } from './order-progress';

const line = (ordered: number, delivered: number, extra: Record<string, unknown> = {}) => ({
  productId: 'p', quantity: ordered, qty: { ordered, delivered, returned: 0, cancelled: 0 }, ...extra,
}) as never;

describe('order progress', () => {
  it('averages line ratios so units never mix', () => {
    // 50 of 100 m and 1 of 1 bag → (0.5 + 1) / 2
    expect(deliveryProgress([line(100, 50), line(1, 1)]).ratio).toBeCloseTo(0.75);
  });

  it('nets returns and drops closed-short quantity from what is deliverable', () => {
    const l = { productId: 'p', quantity: 10, qty: { ordered: 10, delivered: 8, returned: 2, cancelled: 4 } } as never;
    expect(lineDelivery(l)).toMatchObject({ deliverable: 6, delivered: 6, complete: true, remaining: 0 });
  });

  it('counts a line within its tolerance as complete', () => {
    expect(lineDelivery(line(100, 96, { tolerancePct: 5 })).complete).toBe(true);
    expect(lineDelivery(line(100, 94, { tolerancePct: 5 })).complete).toBe(false);
  });

  it('ignores lines without a product and returns null with nothing deliverable', () => {
    expect(deliveryProgress([{ productId: null, quantity: 3 } as never]).ratio).toBeNull();
  });

  it('invoicing nets credits and write-offs; collection waits for an invoice', () => {
    const p = orderProgress({ total: 1000, amountInvoiced: 800, amountCredited: 100, amountWrittenOff: 100, amountReceived: 300, lines: [] });
    expect(p.netInvoiced).toBe(600);
    expect(p.invoicing).toBeCloseTo(0.6);
    expect(p.collection).toBeCloseTo(0.5);
    expect(p.remainingToInvoice).toBe(400);
    expect(orderProgress({ total: 1000, amountInvoiced: 0, amountReceived: 0, lines: [] }).collection).toBeNull();
  });

  it('caps at 100% and formats', () => {
    expect(orderProgress({ total: 100, amountInvoiced: 150, amountReceived: 200, lines: [] }).invoicing).toBe(1);
    expect(pct(0.756)).toBe('76%');
    expect(pct(null)).toBe('—');
  });
});
