import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));
import { posModeAllows, sectionEnabled } from '@/lib/features';
import { counterShop, isClosedOrderError, isPriceMovedError, isStaleOrderError, nextCourse, posModeOptions, resolveCapabilities, terminalShell, unsentCourses, withBlindClose } from '../capabilities';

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

  it('a blind close hides the sales totals too, unless the company switched that off', () => {
    for (const posMode of ['cafe', 'restaurant', 'takeaway', 'bar', 'retail', 'rental']) {
      expect(resolveCapabilities({ posMode }).blindSales).toBe(true);
    }
    const saved = withBlindClose({ blindSales: false }, true);
    expect(resolveCapabilities({ posMode: 'retail', ...saved })).toMatchObject({ blindClose: true, blindSales: false });
  });

  it('restaurant, takeaway and bar use the cafe shell', () => {
    expect(['restaurant', 'takeaway', 'bar', 'cafe', undefined].map(terminalShell)).toEqual(['cafe', 'cafe', 'cafe', 'cafe', 'cafe']);
    expect(terminalShell('retail')).toBe('retail');
    expect(terminalShell('rental')).toBe('rental');
  });

  it('only retail tills are a counter shop, as the API decides (PosCapabilitiesTest)', () => {
    expect(['cafe', 'retail', 'rental', 'restaurant', 'takeaway', 'bar', 'erp', 'hotel', undefined].filter(counterShop)).toEqual(['retail', 'erp']);
  });

  it('offers four modes and keeps an earlier one for a company that saved it', () => {
    const labels = (saved?: string) => posModeOptions(saved).map((o) => o.label);
    const four = ['Retail POS', 'ERP', 'Restaurant/Cafe POS', 'Hotel ERP'];
    for (const m of [undefined, 'cafe', 'retail', 'erp', 'hotel', 'restaurant', 'takeaway', 'bar']) {
      expect(labels(m)).toEqual(four);
      if (m) expect(posModeOptions(m).some((o) => o.value === m)).toBe(true); // saving the page changes nothing
    }
    expect(labels('rental')).toEqual([...four, 'Rental']);
  });

  it('ERP hides the Point of Sale menu; a hotel has the restaurant till', () => {
    expect(sectionEnabled({}, 'POS', undefined, 'erp')).toBe(false);
    expect(sectionEnabled({}, 'Sales', undefined, 'erp')).toBe(true);
    for (const m of ['retail', 'cafe', 'hotel', undefined]) expect(sectionEnabled({}, 'POS', undefined, m)).toBe(true);
    expect(posModeAllows(['cafe'], 'erp')).toBe(false);
    expect(posModeAllows(['cafe'], 'hotel')).toBe(true);
    expect(resolveCapabilities({ posMode: 'hotel' })).toEqual(resolveCapabilities({ posMode: 'restaurant' }));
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

  it('tells a moved price from a moved order: only the first needs the sale saved again', () => {
    const refused = (message: string) => ({ response: { status: 400, data: { message } } });
    const moved = refused('The price has changed. Review the refreshed quote before taking payment.');
    expect(isStaleOrderError(moved)).toBe(true);
    expect(isPriceMovedError(moved)).toBe(true);
    expect(isPriceMovedError(refused('The price changed. Refresh the quote before payment.'))).toBe(true);
    expect(isPriceMovedError(refused('The saved order changed. Review it before paying.'))).toBe(false);
    expect(isPriceMovedError(refused('Tenders sum 10 does not match amount due 12'))).toBe(false);
  });

  it('knows a sale that was cancelled or paid on another terminal', () => {
    const refused = (status: number, message: string) => isClosedOrderError({ response: { status, data: { message } } });
    expect(refused(400, 'Order is cancelled')).toBe(true);
    expect(refused(409, 'Order is cancelled')).toBe(true);
    expect(refused(400, 'This order is already billed; collect against its existing invoice')).toBe(true);
    expect(refused(409, 'Order is already billed and cannot be edited')).toBe(true);
    expect(refused(400, 'No open tab to settle on this table')).toBe(true);
    expect(refused(400, 'The order is empty')).toBe(false);
    expect(refused(500, 'Order is cancelled')).toBe(false);
    expect(isClosedOrderError(new Error('network'))).toBe(false);
  });

  // #111: Menu, Modifiers, Tables and Zones belong to every food-service mode, not only "cafe".
  it('the sidebar keeps the menu and table pages in restaurant, takeaway and bar modes', () => {
    for (const m of ['cafe', 'restaurant', 'takeaway', 'bar']) expect(posModeAllows(['cafe'], m)).toBe(true);
    for (const m of ['retail', 'rental']) expect(posModeAllows(['cafe'], m)).toBe(false);
    expect(posModeAllows(['retail'], 'retail')).toBe(true);
    expect(posModeAllows(['cafe'], undefined)).toBe(true);
  });
});
