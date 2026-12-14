import { describe, expect, it } from 'vitest';
import type { DeliveryPlan, DeliveryStage, SalesDelivery } from '@/features/sales/delivery-api';
import { emptyHandover } from '../../handover-draft';
import {
  PLAN_MAIN, PLAN_MORE, deliveryUnit, filledMore, groupDeliveries, isCovered, isLate, lineExceptions, nextAction, planBody, planDirty, planForm,
  planOnScreen, planPlace, showsAvailability,
} from '../delivery-view';

const PLAN: DeliveryPlan = {
  stage: 'ready', method: 'delivery', status: 'pending', locationId: 'yard', locationName: 'Main Yard', address: 'Plot 12', contactName: null,
  contactPhone: null, scheduledDate: '2026-12-14T00:00:00Z', notes: null, landmark: null, loadingSite: null, deliveryScope: null,
  offloadingEquipment: null, gpsCoordinates: null, offloadingSite: null, destinationLocationId: null, destinationLocationName: null,
  courierName: null, deliveredAt: null, deliveredByName: null, saved: true, deadline: '2026-12-20',
};
const trip = (id: string, stage: DeliveryStage) => ({ id, stage }) as SalesDelivery;
const ids = (l: SalesDelivery[]) => l.map((d) => d.id);

describe('delivery plan', () => {
  it('is clean after loading and dirty after an edit', () => {
    const f = planForm(PLAN);
    expect(f.scheduledDate).toBe('2026-12-14');
    expect(planDirty(f, PLAN)).toBe(false);
    expect(planDirty({ ...f, notes: 'Call first' }, PLAN)).toBe(true);
    expect(planDirty(null, PLAN)).toBe(false);
  });

  it('saves every plan field, empty as null, and nothing the order plan does not store', () => {
    const body = planBody(planForm(PLAN));
    expect(body).toMatchObject({ method: 'delivery', address: 'Plot 12', contactName: null, deliveryScope: null, deadline: '2026-12-20' });
    expect(Object.keys(body)).toHaveLength(16);
    for (const k of ['driver', 'vehicle', 'receivedBy', 'trackingNumber']) expect(body).not.toHaveProperty(k);
  });

  it('offers every field of a method exactly once', () => {
    for (const m of ['pickup', 'delivery', 'transfer', 'courier'] as const) {
      const all = [...PLAN_MAIN[m], ...PLAN_MORE[m]];
      expect(new Set(all).size).toBe(all.length);
      expect(all).toEqual(expect.arrayContaining(['locationId', 'scheduledDate', 'deadline', 'contactName', 'contactPhone', 'loadingSite']));
    }
    expect(PLAN_MAIN.transfer).toContain('destinationLocationId');
    expect(PLAN_MAIN.courier).toContain('courierName');
    expect(PLAN_MAIN.delivery).toContain('address');
  });

  it('counts folded-away values, without the hidden ones', () => {
    const f = { ...emptyHandover('delivery'), landmark: 'Total station', deadline: '2026-12-20', address: 'Plot 12' };
    expect(filledMore(f)).toBe(2);
    expect(filledMore(f, ['deadline'])).toBe(1);
  });

  it('names the place per method', () => {
    const name = (id: string) => ({ yard: 'Main Yard', store: 'Town Store' })[id] ?? null;
    const f = { ...emptyHandover('pickup'), locationId: 'yard', destinationLocationId: 'store', address: 'Plot 12', courierName: 'DHL' };
    expect(planPlace(f, name)).toBe('Main Yard');
    expect(planPlace({ ...f, method: 'transfer' }, name)).toBe('Town Store');
    expect(planPlace({ ...f, method: 'courier' }, name)).toBe('DHL · Plot 12');
    expect(planPlace(emptyHandover('delivery'), name)).toBeNull();
  });

  it('starts a new delivery from unsaved edits, cleared fields as null', () => {
    const p = planOnScreen(PLAN, { ...planForm(PLAN), address: 'Plot 99', locationId: '' });
    expect(p).toMatchObject({ address: 'Plot 99', locationId: null, locationName: 'Main Yard' });
    expect(planOnScreen(PLAN, null)).toBe(PLAN);
    expect(planOnScreen(undefined, planForm(PLAN))).toBeUndefined();
  });
});

describe('deliveries', () => {
  it('groups by what they wait for; a short delivery is proven and an exception', () => {
    const g = groupDeliveries([trip('s', 'scheduled'), trip('d', 'dispatched'), trip('t', 'in_transit'), trip('p', 'partially_delivered'),
      trip('ok', 'delivered'), trip('f', 'failed'), trip('r', 'returned'), trip('x', 'cancelled')]);
    expect(ids(g.onRoad)).toEqual(['d', 't']);
    expect(ids(g.proven)).toEqual(['p', 'ok']);
    expect(ids(g.problems)).toEqual(['p', 'f', 'r']);
  });

  it('takes the first primary action the user is offered', () => {
    expect(nextAction([{ key: 'depart' }, { key: 'confirm', primary: true }])?.key).toBe('confirm');
    expect(nextAction([{ key: 'edit' }])).toBeNull();
  });

  it('has no unit when products are measured differently', () => {
    expect(deliveryUnit({ uomCodes: 't' })).toBe('t');
    expect(deliveryUnit({ uomCodes: 'pcs,t' })).toBeNull();
    expect(deliveryUnit({ uomCodes: null })).toBeNull();
  });
});

describe('lines and stock', () => {
  it('adds up exceptions and flags late lines only while something is outstanding', () => {
    expect(lineExceptions({ rejected: 1, damaged: '2' as unknown as number, shortage: 0.5 })).toBe(3.5);
    expect(isLate('2026-12-13', 5, '2026-12-14')).toBe(true);
    expect(isLate('2026-12-14', 5, '2026-12-14')).toBe(false);
    expect(isLate('2026-12-13', 0, '2026-12-14')).toBe(false);
    expect(isLate(null, 5, '2026-12-14')).toBe(false);
  });

  it('shows stock only while planning or scheduling', () => {
    expect(showsAvailability('draft', [], 0)).toBe(true);
    expect(showsAvailability('confirmed', [{ toSchedule: 3 }], 0)).toBe(true);
    expect(showsAvailability('confirmed', [{ toSchedule: 0 }], 1)).toBe(true);
    expect(showsAvailability('confirmed', [{ toSchedule: 0 }], 0)).toBe(false);
    expect(showsAvailability('cancelled', [{ toSchedule: 3 }], 0)).toBe(false);
  });

  it('a line is covered when reserved in full or promised today', () => {
    expect(isCovered({ reserved: 5, quantity: 5, canPromiseToday: false })).toBe(true);
    expect(isCovered({ reserved: 2, quantity: 5, canPromiseToday: true })).toBe(true);
    expect(isCovered({ quantity: 5, canPromiseToday: false })).toBe(false);
  });
});
