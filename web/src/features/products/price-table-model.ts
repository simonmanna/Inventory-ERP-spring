/**
 * The price table of a product (ADR-S115): units are the rows, price levels the columns. Retail is the product itself;
 * every other level is a pricelist. A price typed in a cell is the product's own; without one the level works it out.
 */
import { tx } from '@/lib/i18n/tx';
import { unitFactor, unitPrice, type UnitAwareProduct, type UomRef } from './units';

/** The rule a price came from (`GET /sales/pricing/product-prices`); null is the normal price. */
export interface PriceSource {
  id: string;
  scope: 'product' | 'category' | 'all';
  compute: 'fixed' | 'discount' | 'surcharge' | 'cost_plus';
  value: number;
  minQuantity: number;
  uomId: string | null;
  variantId: string | null;
  categoryName: string | null;
  /** The product's own price for one unit. */
  plain: boolean;
}

export interface LevelCell {
  uomId: string | null;
  own: number | null;
  /** What one unit costs today; not given for a product that is not sold. */
  price?: number;
  source?: PriceSource | null;
  /** What it would cost without the product's own prices on this list. */
  inherited?: number;
  inheritedSource?: PriceSource | null;
}

export interface PriceLevel<Rule = unknown> {
  id: string;
  name: string;
  branchName: string | null;
  currencyCode: string | null;
  isDefault: boolean;
  /** Its percentages are taken off another list, not off the normal price. */
  onList: boolean;
  cells?: LevelCell[];
  special?: Rule[];
}

export interface VariantPrices {
  id: string;
  name: string;
  /** Its own price for one sales unit, or null: `price` holds. */
  salesPrice: number | string | null;
  price: number | string;
  costPrice: number | string | null;
  packs: Array<{ uomId: string; salePrice: number | string }>;
}

export interface PriceTableData<Rule = unknown> {
  productId: string | null;
  variantId: string | null;
  packPricing: boolean;
  variant: VariantPrices | null;
  levels: PriceLevel<Rule>[];
}

/** One row: a unit the product is sold in. `retail` is the text of its own normal price, `worked` the price without one. */
export interface PriceRow {
  uomId: string | null;
  code: string;
  factor: number;
  cost: number | null;
  retail: string;
  worked: number | null;
  /** Where the normal price is typed: on the product, on one of its packs, on the variant; null: it is only worked out. */
  field: 'product' | 'pack' | 'variant' | 'variant-pack' | null;
}

/** Text of a cell to a price: null for an empty one, undefined for no number at all. */
export function priceOf(text: string | null | undefined): number | null | undefined {
  const t = (text ?? '').trim().replace(',', '.');
  if (t === '') return null;
  const n = Number(t);
  return Number.isFinite(n) && n >= 0 ? n : undefined;
}

/** A price as short as it is exact: 8.40, 0.675, 516,000. */
export function priceText(n: number): string {
  return n.toLocaleString(undefined, { minimumFractionDigits: Number.isInteger(n) ? 0 : 2, maximumFractionDigits: 4 });
}

const num = (v: unknown): number | null => (v === null || v === undefined || v === '' || !Number.isFinite(Number(v)) ? null : Number(v));

/** The units a product is sold in, with their normal prices as they stand in the form. */
export function priceRows(product: UnitAwareProduct, uoms: UomRef[], variant?: VariantPrices | null, variantText?: (uomId: string | null) => string | undefined,
  packPricing = false): PriceRow[] {
  const salesUnit = product.salesUomId || product.uomId || null;
  const priced: UnitAwareProduct = { ...product, salesPrice: variant ? variant.price : product.salesPrice };
  const cost = num(variant ? variant.costPrice : product.costPrice);
  const code = (id: string | null) => uoms.find((u) => u.id === id)?.code ?? '';
  const row = (uomId: string | null): PriceRow | null => {
    const factor = unitFactor(product, uomId);
    if (factor === null || !(factor > 0)) return null;
    const pack = product.units?.find((u) => u.uomId === uomId);
    const main = uomId === salesUnit;
    const base = { uomId, code: code(uomId), factor, cost: cost === null ? null : cost * factor };
    if (variant) {
      const typedMain = variantText?.(null) ?? (variant.salesPrice === null ? '' : String(num(variant.salesPrice)));
      if (main) return { ...base, retail: typedMain, worked: num(variant.price), field: 'variant' };
      const saved = variant.packs.find((p) => p.uomId === uomId);
      const each = (priceOf(typedMain) ?? num(variant.price) ?? 0) / (unitFactor(product, salesUnit) ?? 1);
      // A variant's pack price only counts where full packs have the pack price.
      return { ...base, retail: packPricing && pack ? variantText?.(uomId) ?? (saved ? String(num(saved.salePrice)) : '') : '', worked: each * factor,
        field: packPricing && pack ? 'variant-pack' : null };
    }
    const text = main ? product.salesPrice : pack?.salePrice;
    const without: UnitAwareProduct = { ...priced, units: product.units?.map((u) => ({ ...u, salePrice: null })) };
    return { ...base, retail: text === null || text === undefined ? '' : String(text), worked: main ? null : num(product.salesPrice) === null ? null : unitPrice(without, uomId ?? undefined, 'sales'),
      field: main ? 'product' : pack ? 'pack' : null };
  };
  const ids: Array<string | null> = [product.uomId || null];
  if (salesUnit && salesUnit !== product.uomId) ids.push(salesUnit);
  for (const u of [...(product.units ?? [])].sort((a, b) => Number(a.factor) - Number(b.factor))) {
    if (u.uomId && u.isActive && u.isSales && !ids.includes(u.uomId)) ids.push(u.uomId);
  }
  return ids.map(row).filter((r): r is PriceRow => r !== null);
}

/** The normal price of a row: typed, else worked out. */
export function retailOf(r: PriceRow): number | null {
  return priceOf(r.retail) ?? r.worked;
}

/** What was typed in a cell since the table was read, and the own price it stood on then. */
export interface PriceDraft { value: string; was: number | null }
export type PriceDrafts = Record<string, PriceDraft>;

/**
 * The drafts after a cell was typed. A draft keeps the price it was first typed over, so a change of somebody else
 * in between is still found when saving; only `keep` ("Keep mine") accepts the price of now. Typed back to it: no draft.
 */
export function typed(drafts: PriceDrafts, key: string, value: string, saved: number | null, keep = false): PriceDrafts {
  const next = { ...drafts };
  if (priceOf(value) === saved) delete next[key];
  else next[key] = { value, was: keep || !drafts[key] ? saved : drafts[key].was };
  return next;
}

/** Key of a cell; `level` null is the normal price of a variant. */
export const cellKey = (level: string | null, variantId: string | null, uomId: string | null) => `${level ?? ''}|${variantId ?? ''}|${uomId ?? ''}`;

export interface CellView {
  /** The product's own price as text; empty when it has none. */
  text: string;
  /** What one unit costs on this level, or null when nobody can say before it is saved. */
  price: number | null;
  /** Where a worked-out price is from. */
  from: string | null;
  /** The own price does not count: another rule of the list goes before it and gives this price. */
  beatenBy: number | null;
  /** Somebody saved another price since this one was typed; undefined when not. */
  changedTo?: number | null;
}

/** One cell of a price level, with what is typed in the form but not saved yet. */
export function cellView(level: PriceLevel, row: PriceRow, rows: PriceRow[], drafts: PriceDrafts, variantId: string | null, retailEdited: boolean): CellView {
  const saved = (r: PriceRow) => level.cells?.find((c) => c.uomId === r.uomId);
  const draftOf = (r: PriceRow) => drafts[cellKey(level.id, variantId, r.uomId)];
  const textOf = (r: PriceRow) => draftOf(r)?.value ?? (saved(r)?.own == null ? '' : String(saved(r)!.own));
  const cell = saved(row);
  const draft = draftOf(row);
  const text = textOf(row);
  const changedTo = draft && (cell?.own ?? null) !== draft.was ? { changedTo: cell?.own ?? null } : {};
  const own = priceOf(text);
  if (own !== null) {
    const beaten = !draft && own !== undefined && cell?.price !== undefined && Math.abs(cell.price - own) > 0.00001 ? cell.price : null;
    return { text, price: beaten ?? own ?? null, from: null, beatenBy: beaten, ...changedTo };
  }
  const touched = rows.some((r) => draftOf(r) !== undefined);
  const stock = rows.find((r) => r.factor === 1 && r !== row);
  const each = stock && touched ? priceOf(textOf(stock)) : null;
  if (stock && each != null) {
    return { text, price: each * row.factor, from: tx('from the price of 1 {{unit}}', { unit: stock.code }), beatenBy: null, ...changedTo };
  }
  const source = touched ? cell?.inheritedSource : cell?.source;
  const price = (touched ? cell?.inherited : cell?.price) ?? null;
  return { text, price: retailEdited ? again(price, source, row, level) : price, from: cell && price !== null ? sourceText(source ?? null, rows, row) : null,
    beatenBy: null, ...changedTo };
}

/** A worked-out price after the normal price was typed anew. */
function again(price: number | null, source: PriceSource | null | undefined, row: PriceRow, level: PriceLevel): number | null {
  const normal = retailOf(row);
  if (price === null || (source && level.onList && source.compute !== 'fixed' && source.compute !== 'cost_plus')) return price;
  if (!source) return normal;
  if (source.compute === 'discount') return normal === null ? null : normal * (1 - Number(source.value) / 100);
  if (source.compute === 'surcharge') return normal === null ? null : normal * (1 + Number(source.value) / 100);
  return source.compute === 'cost_plus' && row.cost !== null ? row.cost * (1 + Number(source.value) / 100) : price;
}

/** "10% off, all products", "from the price of 1 Bottle", "normal price". */
export function sourceText(s: PriceSource | null, rows: PriceRow[], row: PriceRow): string {
  if (!s) return tx('normal price');
  const v = Number(s.value);
  if (s.plain) {
    const unit = rows.find((r) => (s.uomId === null ? r.factor === 1 : r.uomId === s.uomId));
    if (unit && unit !== row) return tx('from the price of 1 {{unit}}', { unit: unit.code });
    return s.variantId ? tx('price of the variant') : tx('price of all variants');
  }
  const how = s.compute === 'discount' ? tx('{{v}}% off', { v }) : s.compute === 'surcharge' ? tx('{{v}}% more', { v })
    : s.compute === 'cost_plus' ? tx('Cost + {{v}}%', { v }) : tx('fixed price');
  const whom = s.scope === 'all' ? tx('all products') : s.scope === 'category' ? s.categoryName ?? tx('its category') : tx('special rule');
  return `${how}, ${whom}`;
}

/** Margin in percent of the price, or null without a cost or a price. */
export function marginOf(price: number | null, cost: number | null): number | null {
  return price === null || cost === null || !(price > 0) || !(cost > 0) ? null : ((price - cost) / price) * 100;
}

/** The list prices and variant prices to send with the product; the same price as before is not sent. */
export function pricesToSave(drafts: PriceDrafts) {
  const listPrices: Array<{ pricelistId: string; variantId?: string; uomId?: string; price: number | null; was: number | null }> = [];
  const variantPrices: Array<{ variantId: string; uomId?: string; price: number | null; was: number | null }> = [];
  for (const [key, d] of Object.entries(drafts)) {
    const [level, variantId, uomId] = key.split('|');
    const price = priceOf(d.value);
    if (price === undefined || price === d.was) continue;
    const rest = { ...(uomId ? { uomId } : {}), price, was: d.was };
    if (level) listPrices.push({ pricelistId: level, ...(variantId ? { variantId } : {}), ...rest });
    else if (variantId) variantPrices.push({ variantId, ...rest });
  }
  return { ...(listPrices.length ? { listPrices } : {}), ...(variantPrices.length ? { variantPrices } : {}) };
}

/** Whether something typed in the table is no price. */
export const badPrice = (drafts: PriceDrafts) => Object.values(drafts).some((d) => priceOf(d.value) === undefined);

/** "1 Carton + 1 Bottle": what a price was put together from. */
export function madeOfText(parts: Array<{ quantity: number; uomId: string | null; unitPrice: number }> | undefined, rows: Array<Pick<PriceRow, 'uomId' | 'code'>>): string {
  return (parts ?? []).map((p) => `${Number(p.quantity)} ${rows.find((r) => r.uomId === p.uomId)?.code ?? ''} × ${priceText(Number(p.unitPrice))}`).join(' + ');
}
