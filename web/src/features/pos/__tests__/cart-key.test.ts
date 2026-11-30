import { beforeAll, describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));

const mem = new Map<string, string>();
beforeAll(() => {
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => mem.get(k) ?? null,
    setItem: (k: string, v: string) => void mem.set(k, v),
    removeItem: (k: string) => void mem.delete(k),
  });
});

// W6: the checkout Idempotency-Key is stable for one sale, rotates for the next, and never rotates while a
// payment is in flight (rotating then would let a retry charge twice).
describe('cart idempotency key', () => {
  it('stable while the cart is edited, new after clear, frozen while a payment is pending', async () => {
    const { useCartStore } = await import('../cart.store');
    const s = useCartStore.getState();
    s.clear();
    const k1 = useCartStore.getState().idempotencyKey;
    useCartStore.getState().addLine({ productId: 'p1', name: 'Soup', quantity: 1, unitPrice: 5000 } as never);
    expect(useCartStore.getState().idempotencyKey).toBe(k1);

    useCartStore.setState({ operationPending: true });
    useCartStore.getState().clear();
    expect(useCartStore.getState().idempotencyKey).toBe(k1);
    expect(useCartStore.getState().lines).toHaveLength(1);

    useCartStore.setState({ operationPending: false });
    useCartStore.getState().clear();
    expect(useCartStore.getState().idempotencyKey).not.toBe(k1);
    expect(useCartStore.getState().lines).toHaveLength(0);
  });

  // #113 review: the order-create key names the sale. When the cart's order is detached (closed elsewhere, emptied and
  // cancelled), the next create is a new sale and must not replay the old order.
  it('detaching the cart from its order starts a new sale key; binding one keeps it', async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.setState({ operationPending: false });
    useCartStore.getState().clear();
    const k1 = useCartStore.getState().idempotencyKey;
    useCartStore.getState().setOrderId('order-1');
    expect(useCartStore.getState().idempotencyKey).toBe(k1);
    useCartStore.getState().setOrderId(undefined);
    expect(useCartStore.getState().idempotencyKey).not.toBe(k1);
  });
});
