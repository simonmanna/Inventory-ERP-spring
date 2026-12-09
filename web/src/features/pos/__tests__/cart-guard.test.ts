import { describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), warning: vi.fn() } }));

import { keepCartOnLogin } from '../cart-guard';

/* Readiness 2026-12-08, finding 2: a PIN login must not wipe a cart whose payment is still being confirmed. */
describe('keepCartOnLogin', () => {
  it('keeps the cart of a payment that is still waiting for the server', () => {
    expect(keepCartOnLogin({ operationPending: true, lines: [{ id: 'l1' }] })).toBe(true);
  });

  it('drops a plain draft left by an earlier session', () => {
    expect(keepCartOnLogin({ operationPending: false, lines: [{ id: 'l1' }] })).toBe(false);
  });

  it('drops an empty cart even if the pending flag was left raised', () => {
    expect(keepCartOnLogin({ operationPending: true, lines: [] })).toBe(false);
  });
});
