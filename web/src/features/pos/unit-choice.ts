/**
 * Which unit is sold (pure, unit-tested): a product that is marked for it (`askUnitAtTill`) is sold by the piece, the
 * packet or the carton, and the till asks when it is tapped.
 *
 * The answer only says how many go on the sale. A packet of 20 is added as 20 pieces: stock, returns and the price stay
 * those of the product, and full packs have the pack price by the rule of ADR-S115. So the same goods cost the same,
 * whichever button was pressed.
 */
import { estimatePrice, unitsByProduct, type Pack, type PriceList } from '@/features/sales-field/offline-sales';

type Row = Record<string, any>;

export interface UnitChoice {
  uomId: string;
  name: string;
  /** How many of the product's sales unit go on the sale for one of this unit. */
  quantity: number;
}

const whole = (n: number): number | null => {
  const r = Math.round(n);
  return r >= 1 && Math.abs(n - r) < 1e-6 ? r : null;
};

/** The synced products with their synced units (`uomConversions`), in the shape the till catalogue has them. */
export function withSyncedUnits<T extends Row>(products: readonly T[], conversions: readonly Row[]): T[] {
  const units = unitsByProduct(conversions);
  return products.map((p) => ({
    ...p, units: (units.get(String(p.id)) ?? []).map((u) => ({ ...u, uom: { id: u.uomId, code: u.uomCode, name: u.uomName } })),
  }));
}

const nameOf = (uom: Row | null | undefined): string => String(uom?.name || uom?.code || '');

const sellingUnits = (product: Row): Row[] =>
  (Array.isArray(product.units) ? (product.units as Row[]) : []).filter((u) => u.isSales !== false && u.isActive !== false && Number(u.factor) > 0);

/** Stock units in one sales unit, or null when the till does not know. */
function salesFactor(product: Row): number | null {
  if (!product.salesUomId || product.salesUomId === product.uomId) return 1;
  const own = (Array.isArray(product.units) ? (product.units as Row[]) : []).find((u) => u.uomId === product.salesUomId);
  return Number(own?.factor) > 0 ? Number(own!.factor) : null;
}

/**
 * The units a product is sold in, the smallest first. A unit that is not a whole number of sales units is left out: a
 * line counts in the sales unit. Fewer than two answers are no question.
 */
export function unitChoices(product: Row | null | undefined): UnitChoice[] {
  if (!product || product.hasVariants) return [];
  const per = salesFactor(product);
  if (per === null || !product.uomId) return [];
  const own = product.salesUomId && product.salesUomId !== product.uomId
    ? product.salesUom ?? sellingUnits(product).find((u) => u.uomId === product.salesUomId)?.uom : product.uom;
  const out: UnitChoice[] = [{ uomId: String(product.salesUomId ?? product.uomId), name: nameOf(own), quantity: 1 }];
  const all = [{ uomId: product.uomId, uom: product.uom, factor: 1 }, ...sellingUnits(product)];
  for (const u of all) {
    const quantity = whole(Number(u.factor) / per);
    if (quantity === null || out.some((o) => o.uomId === u.uomId)) continue;
    out.push({ uomId: String(u.uomId), name: nameOf(u.uom), quantity });
  }
  return out.sort((a, b) => a.quantity - b.quantity);
}

/** The packs of a catalogue product whose full ones have the pack price (`pack`, as the synced units say it). */
export const catalogPacks = (product: Row): Pack[] => sellingUnits(product).filter((u) => u.pack === true)
  .map((u) => ({ uomId: String(u.uomId), factor: Number(u.factor), price: u.salePrice == null ? null : Number(u.salePrice) }));

/**
 * What so many of a product cost, in the company's currency: with full packs, and on the price list of the sale. The
 * quote of the server has the last word, as for the prices on the tiles.
 */
export function choicePrice(input: {
  product: Row; quantity: number; priceLists: readonly PriceList[]; inForce: string | null; customerId?: string; today: string;
}): number {
  const { product, quantity } = input;
  const e = estimatePrice({
    product, quantity, today: input.today, priceLists: [...input.priceLists], chosenListId: input.inForce,
    customer: input.customerId ? { id: input.customerId } : undefined,
    salesUnitFactor: salesFactor(product) ?? undefined, packs: catalogPacks(product),
  });
  return quantity * e.unitPrice * (1 - e.discountPercent / 100);
}

/** A quantity in full packs and single ones, "1 × Packet of 20 + 3 × Piece"; empty when no pack is full. */
export function inUnits(product: Row | null | undefined, quantity: number): string {
  const units = unitChoices(product);
  if (units.length < 2 || !(quantity > 0)) return '';
  let rest = quantity;
  const parts: string[] = [];
  for (const u of [...units].reverse()) {
    const n = u.quantity > 1 ? Math.floor(rest / u.quantity + 1e-9) : Math.round(rest * 1e6) / 1e6;
    if (!(n > 0)) continue;
    parts.push(`${n} × ${u.name}`);
    rest -= n * u.quantity;
  }
  return units.some((u) => u.quantity > 1 && quantity >= u.quantity) ? parts.join(' + ') : '';
}
