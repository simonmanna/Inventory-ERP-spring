import type { LineAtp } from '@/features/sales/api';
import type { DeliveryPlan, DeliveryStage, PlanMethod, SalesDelivery, SummaryLine } from '@/features/sales/delivery-api';
import type { HandoverForm } from '../handover-draft';

/** Presentation rules of the Deliveries tab. Pure: quantities and stages come from the server, nothing is posted here. */

const num = (v: unknown) => Number(v ?? 0);

// ---- order-level plan

/** Order-level plan values in form shape. */
export function planForm(p: DeliveryPlan): HandoverForm {
  return {
    method: p.method, locationId: p.locationId ?? '', address: p.address ?? '', contactName: p.contactName ?? '', contactPhone: p.contactPhone ?? '',
    scheduledDate: p.scheduledDate ? p.scheduledDate.slice(0, 10) : '', driver: '', vehicle: '', receivedBy: '', notes: p.notes ?? '',
    landmark: p.landmark ?? '', loadingSite: p.loadingSite ?? '', deliveryScope: p.deliveryScope ?? '', offloadingEquipment: p.offloadingEquipment ?? '',
    gpsCoordinates: p.gpsCoordinates ?? '', offloadingSite: p.offloadingSite ?? '', destinationLocationId: p.destinationLocationId ?? '',
    courierName: p.courierName ?? '', deadline: p.deadline ? p.deadline.slice(0, 10) : '',
  };
}

const PLAN_KEYS = ['method', 'locationId', 'address', 'contactName', 'contactPhone', 'scheduledDate', 'notes', 'landmark',
  'loadingSite', 'deliveryScope', 'offloadingEquipment', 'gpsCoordinates', 'offloadingSite', 'destinationLocationId', 'courierName',
  'deadline'] as const satisfies ReadonlyArray<keyof HandoverForm>;

export function planDirty(form: HandoverForm | null, saved: DeliveryPlan | undefined): boolean {
  if (!form || !saved) return false;
  const base = planForm(saved);
  return PLAN_KEYS.some((k) => (form[k] ?? '') !== (base[k] ?? ''));
}

/** Body of `PATCH /sales/orders/:id/handover`: every plan field, empty = null. */
export function planBody(form: HandoverForm): Record<string, unknown> {
  const body: Record<string, unknown> = {};
  for (const k of PLAN_KEYS) body[k] = form[k] || null;
  body.method = form.method;
  return body;
}

/** The plan a new delivery starts from: what is on screen, saved or not. */
export function planOnScreen(saved: DeliveryPlan | undefined, form: HandoverForm | null): DeliveryPlan | undefined {
  return saved && form ? ({ ...saved, ...planBody(form) } as DeliveryPlan) : saved;
}

type PlanField = Exclude<(typeof PLAN_KEYS)[number], 'method' | 'notes' | 'deliveryScope'>;

/** Fields always shown for a method. */
export const PLAN_MAIN: Record<PlanMethod, PlanField[]> = {
  pickup: ['locationId', 'scheduledDate', 'contactName', 'contactPhone'],
  delivery: ['address', 'scheduledDate', 'contactName', 'contactPhone'],
  transfer: ['destinationLocationId', 'scheduledDate'],
  courier: ['courierName', 'address', 'scheduledDate'],
};

/** Fields under "Location & site details". */
export const PLAN_MORE: Record<PlanMethod, PlanField[]> = {
  pickup: ['loadingSite', 'deadline'],
  delivery: ['locationId', 'deadline', 'landmark', 'gpsCoordinates', 'loadingSite', 'offloadingSite', 'offloadingEquipment'],
  transfer: ['locationId', 'deadline', 'address', 'landmark', 'gpsCoordinates', 'loadingSite', 'offloadingSite', 'contactName', 'contactPhone'],
  courier: ['locationId', 'deadline', 'contactName', 'contactPhone', 'landmark', 'gpsCoordinates', 'loadingSite', 'offloadingSite'],
};

/** How many folded-away fields hold a value, so nothing filled in is hidden silently. */
export const filledMore = (form: HandoverForm, hide: Array<keyof HandoverForm> = []) =>
  PLAN_MORE[form.method].filter((k) => !hide.includes(k) && !!form[k]).length;

/** Where the goods go, for the one-line plan summary. */
export function planPlace(form: HandoverForm, locationName: (id: string) => string | null): string | null {
  if (form.method === 'pickup') return form.locationId ? locationName(form.locationId) : null;
  if (form.method === 'transfer') return form.destinationLocationId ? locationName(form.destinationLocationId) : null;
  return [form.method === 'courier' ? form.courierName : null, form.address].filter(Boolean).join(' · ') || null;
}

// ---- deliveries

const ON_ROAD: DeliveryStage[] = ['dispatched', 'in_transit'];
const PROVEN: DeliveryStage[] = ['delivered', 'partially_delivered'];
const PROBLEM: DeliveryStage[] = ['failed', 'returned', 'partially_delivered'];

/** Deliveries awaiting confirmation, with a proof of delivery, and with an exception (a short delivery is in both). */
export function groupDeliveries(list: SalesDelivery[]) {
  return {
    onRoad: list.filter((d) => ON_ROAD.includes(d.stage)),
    proven: list.filter((d) => PROVEN.includes(d.stage)),
    problems: list.filter((d) => PROBLEM.includes(d.stage)),
  };
}

/** The one action a delivery is waiting for (the first one the user may take), or null. */
export const nextAction = <A extends { key: string; primary?: boolean }>(actions: A[]): A | null => actions.find((a) => a.primary) ?? null;

/** Unit of a delivery's totals; null when its products have different units (they do not add up). */
export const deliveryUnit = (d: Pick<SalesDelivery, 'uomCodes'>) => (d.uomCodes && !d.uomCodes.includes(',') ? d.uomCodes : null);

// ---- order lines and stock

export const lineExceptions = (l: Pick<SummaryLine, 'rejected' | 'damaged' | 'shortage'>) => num(l.rejected) + num(l.damaged) + num(l.shortage);

export const isLate = (deadline: string | null | undefined, outstanding: number, today: string) =>
  !!deadline && outstanding > 0 && deadline.slice(0, 10) < today;

/** Stock matters while something is still to plan or dispatch; afterwards the goods have already left. */
export function showsAvailability(orderStatus: string, lines: Array<Pick<SummaryLine, 'toSchedule'>>, scheduledTrips: number): boolean {
  if (orderStatus === 'draft') return true;
  return orderStatus === 'confirmed' && (scheduledTrips > 0 || lines.some((l) => num(l.toSchedule) > 0));
}

export const isCovered = (l: Pick<LineAtp, 'reserved' | 'quantity' | 'canPromiseToday'>) => num(l.reserved) >= num(l.quantity) || l.canPromiseToday;
