import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));
import { posModeAllows } from '@/lib/features';
import { isStaleOrderError, nextCourse, resolveCapabilities, terminalShell, unsentCourses, withBlindClose } from '../capabilities';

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

  it('the blind-closing switch works both ways in every mode, also where the mode closes blind by default', () => {
    // showClosingAmounts alone cannot switch it off in retail: that is why the switch stores an override
    expect(resolveCapabilities({ posMode: 'retail', showClosingAmounts: true }).blindClose).toBe(true);
    for (const posMode of ['cafe', 'restaurant', 'takeaway', 'bar', 'retail', 'rental']) {
      for (const on of [true, false]) {
        const saved = withBlindClose({ tips: true }, on);
        expect(resolveCapabilities({ posMode, ...saved })).toMatchObject({ blindClose: on, tips: true });
        expect(saved.showClosingAmounts).toBe(!on);
      }
    }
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
    // #111: a missing version is a client bug, not "the order moved" — show the real message.
    expect(isStaleOrderError({ response: { status: 409, data: { message: 'An order version is required before replacing saved items' } } })).toBe(false);
    expect(isStaleOrderError({ response: { status: 400, data: { message: 'An order version is required before clearing saved items' } } })).toBe(false);
    expect(isStaleOrderError({ response: { status: 400, data: { message: 'Saved order changed; review the current order before billing' } } })).toBe(true);
    expect(isStaleOrderError({ response: { status: 400, data: { message: 'The split price changed. Refresh the bill before paying' } } })).toBe(true);
  });

  // #111: Menu, Modifiers, Tables and Zones belong to every food-service mode, not only "cafe".
  it('the sidebar keeps the menu and table pages in restaurant, takeaway and bar modes', () => {
    for (const m of ['cafe', 'restaurant', 'takeaway', 'bar']) expect(posModeAllows(['cafe'], m)).toBe(true);
    for (const m of ['retail', 'rental']) expect(posModeAllows(['cafe'], m)).toBe(false);
    expect(posModeAllows(['retail'], 'retail')).toBe(true);
    expect(posModeAllows(['cafe'], undefined)).toBe(true);
  });
});
