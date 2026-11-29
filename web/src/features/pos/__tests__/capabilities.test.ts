import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));
import { isStaleOrderError, nextCourse, resolveCapabilities, terminalShell, unsentCourses } from '../capabilities';

// ADR-S098 / C4: screens read capabilities; older APIs (no `capabilities`) fall back to the mode profile (C5).
describe('POS capabilities', () => {
  it('uses what the API serves, filling gaps from the mode profile', () => {
    expect(resolveCapabilities({ posMode: 'restaurant', capabilities: { autoFireOnSave: true } as any }).autoFireOnSave).toBe(true);
    const old = resolveCapabilities({ posMode: 'restaurant' });
    expect(old.courses).toBe(true);
    expect(old.autoFireOnSave).toBe(false);
    expect(resolveCapabilities(undefined).autoFireOnSave).toBe(true);
    expect(resolveCapabilities({ posMode: 'cafe', showClosingAmounts: false }).blindClose).toBe(true);
  });

  it('restaurant, takeaway and bar use the cafe shell', () => {
    expect(['restaurant', 'takeaway', 'bar', 'cafe', undefined].map(terminalShell)).toEqual(['cafe', 'cafe', 'cafe', 'cafe', 'cafe']);
    expect(terminalShell('retail')).toBe('retail');
    expect(terminalShell('rental')).toBe('rental');
  });

  it('lists courses with unsent quantity, uncoursed first', () => {
    expect(unsentCourses([
      { course: 2, quantity: 1, kitchenPrintedQty: 0 },
      { course: 1, quantity: 2, kitchenPrintedQty: 2 },
      { course: undefined, quantity: 1, kitchenPrintedQty: 0 },
      { course: 3, quantity: 2, kitchenPrintedQty: 1 },
    ])).toEqual([null, 2, 3]);
  });

  it('course chip cycles none → 1 → 2 → 3 → none', () => {
    expect([undefined, 1, 2, 3].map(nextCourse)).toEqual([1, 2, 3, undefined]);
  });

  it('reloads only on explicit "it moved" refusals, never on an in-progress payment', () => {
    expect(isStaleOrderError({ response: { status: 400, data: { message: 'The saved order changed. Review it before paying.' } } })).toBe(true);
    expect(isStaleOrderError({ response: { status: 400, data: { message: 'The price changed. Refresh the quote before payment.' } } })).toBe(true);
    expect(isStaleOrderError({ response: { status: 409, data: { message: 'A request with this Idempotency-Key is still in progress' } } })).toBe(false);
    expect(isStaleOrderError({ response: { status: 400, data: { message: 'Insufficient tender' } } })).toBe(false);
    expect(isStaleOrderError(new Error('network'))).toBe(false);
  });
});
