// ADR-S098 / C4 — what this POS mode can do. The API resolves the profile (mode default + organisation overrides) and
// serves it on GET /pos/settings as `capabilities`; this mirror only fills in for an API that predates it (C5). Screens
// read capabilities, never the mode name.
import { tx } from '@/lib/i18n/tx';
import type { CartLine } from './types';

export interface PosCapabilities {
  tables: boolean;
  courses: boolean;
  kds: boolean;
  autoFireOnSave: boolean;
  holdRecall: boolean;
  splitBySeat: boolean;
  blindClose: boolean;
  /** ADR-S099: the restaurant service charge may be taken (the POS setting must also enable it). */
  serviceCharge: boolean;
  /** ADR-S100: tips may be taken with a payment and paid out from the drawer. */
  tips: boolean;
  /** R-series: a cashier may override a line's price (manager approval unless pos:price_override). */
  priceOverride: boolean;
  /** R-series: the customer's sales pricelist prices POS lines. */
  pricelists: boolean;
  /** A blind close hides the sales totals of the open shift too. No effect without `blindClose`. */
  blindSales: boolean;
}

const KEYS: (keyof PosCapabilities)[] = ['tables', 'courses', 'kds', 'autoFireOnSave', 'holdRecall', 'splitBySeat', 'blindClose', 'serviceCharge', 'tips', 'priceOverride', 'pricelists', 'blindSales'];

const PROFILES: Record<string, boolean[]> = {
  // tables courses kds autoFire hold seat blind service tips priceOverride pricelists blindSales
  cafe: [true, false, true, true, true, false, false, false, false, false, false, true],
  restaurant: [true, true, true, false, true, true, false, true, true, false, false, true],
  takeaway: [false, false, true, true, true, false, false, false, false, false, false, true],
  bar: [true, false, true, true, true, false, false, false, false, false, false, true],
  retail: [false, false, false, true, true, false, true, false, false, true, true, true],
  rental: [false, false, false, true, false, false, false, false, false, false, false, true],
  erp: [false, false, false, true, true, false, true, false, false, true, true, true],
  hotel: [true, true, true, false, true, true, false, true, true, false, false, true],
};

/** Labels for the settings page (blind close and blind sales have switches of their own there). */
export const CAPABILITY_LABELS: Partial<Record<keyof PosCapabilities, string>> = {
  tables: tx('Tables and floor plan'),
  courses: tx('Courses (send each course to the kitchen)'),
  kds: tx('Kitchen display'),
  autoFireOnSave: tx('Send to kitchen when items are saved'),
  holdRecall: tx('Hold and recall orders'),
  splitBySeat: tx('Split bills by seat'),
  serviceCharge: tx('Service charge on bills'),
  tips: tx('Tips at payment, paid out from the drawer'),
  priceOverride: tx('Price override at the till'),
  pricelists: tx("Customer pricelists price the till's lines"),
};

/** The modes a company can choose from. The API also keeps the earlier ones (see `posModeOptions`). */
export const POS_MODE_OPTIONS = [
  { value: 'retail', label: tx('Retail POS'), desc: tx('Direct product selling with barcode scanning, no tables, no kitchen.') },
  { value: 'erp', label: tx('ERP'), desc: tx('The back office without a till: the Point of Sale menu is hidden.') },
  { value: 'cafe', label: tx('Restaurant/Cafe POS'), desc: tx('Menu, tables and kitchen display. Courses, service charge and tips can be switched on in POS Settings.') },
  { value: 'hotel', label: tx('Hotel ERP'), desc: tx("The full ERP with a till for the hotel's restaurant and bar: tables, courses, service charge and tips.") },
];

/** Earlier modes: no longer offered, still working for a company that saved one. */
const EARLIER_FOOD_MODES = ['restaurant', 'takeaway', 'bar'];

/**
 * The choices for a company whose saved mode is `saved`. An earlier food-service mode stands for Restaurant/Cafe POS and
 * keeps its own value, so saving the page does not change how its tills work; Rental is listed only where it is in use.
 */
export function posModeOptions(saved: string | undefined) {
  if (saved && EARLIER_FOOD_MODES.includes(saved)) return POS_MODE_OPTIONS.map((o) => (o.value === 'cafe' ? { ...o, value: saved } : o));
  if (saved === 'rental') {
    return [...POS_MODE_OPTIONS, { value: 'rental', label: tx('Rental'), desc: tx('Hire-out of serialized assets: agreements, deposits, returns, inspection and settlement.') }];
  }
  return POS_MODE_OPTIONS;
}

/** The capabilities from settings, or the mode profile for an older API. */
export function resolveCapabilities(settings: { posMode?: string; capabilities?: Partial<PosCapabilities>; showClosingAmounts?: boolean } | undefined | null): PosCapabilities {
  const profile = PROFILES[settings?.posMode ?? 'cafe'] ?? PROFILES.cafe;
  const out = Object.fromEntries(KEYS.map((k, i) => [k, profile[i]])) as unknown as PosCapabilities;
  if (settings?.showClosingAmounts === false) out.blindClose = true;
  const served = settings?.capabilities ?? {};
  for (const k of KEYS) if (typeof served[k] === 'boolean') out[k] = served[k] as boolean;
  return out;
}

/**
 * The settings that switch blind closing on or off. The choice is stored as an override, because a mode may close blind
 * by default (retail): `showClosingAmounts` alone can turn it on but never off. It is kept in step for older clients.
 */
export function withBlindClose(overrides: Partial<PosCapabilities>, on: boolean): { capabilities: Partial<PosCapabilities>; showClosingAmounts: boolean } {
  return { capabilities: { ...overrides, blindClose: on }, showClosingAmounts: !on };
}

/** Which terminal shell a mode uses — the one place that maps a mode to a screen. */
export function terminalShell(posMode: string | undefined): 'cafe' | 'retail' | 'rental' {
  if (posMode === 'erp') return 'retail'; // products, no menu or tables; its till is hidden (`usesTill`)
  return posMode === 'retail' || posMode === 'rental' ? posMode : 'cafe';
}

/** False for a company that works without tills (ERP mode): the Point of Sale menu is hidden. */
export function usesTill(posMode: string | undefined): boolean {
  return posMode !== 'erp';
}

/** The tills are a counter shop's: cashiers instead of waiters, no tables, no kitchen (the API's `counterShop`). */
export function counterShop(posMode: string | undefined): boolean {
  return terminalShell(posMode) === 'retail';
}

/** Courses that still have quantity not sent to the kitchen, ascending (null = lines without a course). */
export function unsentCourses(lines: Pick<CartLine, 'course' | 'quantity' | 'kitchenPrintedQty'>[]): (number | null)[] {
  const set = new Set<number | null>();
  for (const l of lines) {
    if (Number(l.quantity) - Number(l.kitchenPrintedQty ?? 0) > 0.000001) set.add(l.course ?? null);
  }
  return [...set].sort((a, b) => (a ?? 0) - (b ?? 0));
}

/** Next course for the course chip: none → 1 → 2 → 3 → none. */
export function nextCourse(current: number | undefined | null): number | undefined {
  if (current == null) return 1;
  return current >= 3 ? undefined : current + 1;
}

/**
 * Settle refused because the order or its price moved under the cashier (another terminal edited it, a price changed):
 * reload and re-quote rather than leave the cashier with a bare error.
 */
export function isStaleOrderError(e: any): boolean {
  const status = Number(e?.response?.status);
  const msg = String(e?.response?.data?.message ?? '');
  // Only the explicit "it moved" refusals: a bare 409 can also mean "the same payment is still in progress", and
  // reloading then would mint a new idempotency key — a second charge. Those keep the existing recovery path.
  return (status === 400 || status === 409)
    && /saved order changed|price (has )?changed|refresh the quote|refresh the bill|changed on another terminal/i.test(msg);
}

/** The refusal is about the price: the saved order keeps the old one until it is saved again. */
export function isPriceMovedError(e: any): boolean {
  return isStaleOrderError(e) && /price (has )?changed|refresh the (quote|bill)/i.test(String(e?.response?.data?.message ?? ''));
}

/** Refused because the order was cancelled, or paid, on another terminal: nothing can be added to it or paid on it. */
export function isClosedOrderError(e: any): boolean {
  const status = Number(e?.response?.status);
  return (status === 400 || status === 409)
    && /^Order is (cancelled|closed)\b|already billed|^No open tab to settle/i.test(String(e?.response?.data?.message ?? ''));
}
