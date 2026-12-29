/**
 * The price list of a till sale (ADR-S113; pure, unit-tested).
 *
 * A sale has the prices of the list its customer has anyway: their own, the one of their category, or the default one.
 * The cashier may choose another one of the lists offered at the till. No list is known by its name here: which ones are
 * offered, which is the default and which a customer has comes from the server, and the server prices the sale.
 */
import { estimatePrice, validOn, type CustomerCredit, type PriceItem, type PriceList } from '@/features/sales-field/offline-sales';
import { tx } from '@/lib/i18n/tx';
import type { QuotePriceList } from './use-sale-quote';

/** A list as `GET /pos/catalog/price-lists` sends it; one that is not `offered` is only there because another is taken from it. */
export interface TillPriceList extends PriceList {
  code?: string | null;
  offered: boolean;
}

/** The lists a customer has without anybody choosing one: `id` prices their sales, and any of `ids` needs no manager. */
export interface AutomaticLists {
  id: string | null;
  name: string | null;
  ids: string[];
}

/** One button of the till; `id` null is a company without a default list: the catalogue prices. */
export interface ListChoice {
  id: string | null;
  name: string;
  /** The sale is priced with it. */
  current: boolean;
}

/** The lists of a sale to nobody in particular: the default one, if there is one. */
export function listsOfAnybody(lists: readonly TillPriceList[]): AutomaticLists {
  const standard = lists.find((l) => l.isDefault);
  return standard ? { id: standard.id, name: standard.name, ids: [standard.id] } : { id: null, name: null, ids: [] };
}

/**
 * The lists the sale has without a choice, as far as the till knows. `known`: what the server said about the customer, once
 * it has; until then they count as nobody. The quote of the cart is surer, because its list made the prices on the screen.
 */
export function listsOfSale(lists: readonly TillPriceList[], known: AutomaticLists | undefined, quoted?: QuotePriceList | null): AutomaticLists {
  const told = known ?? listsOfAnybody(lists);
  if (!quoted || quoted.automaticId === undefined || quoted.automaticId === told.id) return told;
  const id = quoted.automaticId;
  if (id == null) return { ...told, id, name: null };
  const name = lists.find((l) => l.id === id)?.name ?? (quoted.id === id ? quoted.name : null);
  return { id, name, ids: [...new Set([id, ...told.ids])] };
}

/** The list a sale is priced with: the chosen one, else the one the customer has anyway. */
export const listInForce = (automatic: AutomaticLists, chosen: string | null | undefined): string | null => chosen ?? automatic.id;

/**
 * What the till offers for this sale, the usual list first. A customer's own list is among them also when it is not
 * offered to everybody. Empty when there is nothing to choose.
 */
export function listChoices(lists: readonly TillPriceList[], automatic: AutomaticLists, chosen: string | null | undefined): ListChoice[] {
  const offered = lists.filter((l) => l.offered).map((l) => ({ id: l.id as string | null, name: l.name }));
  if (!offered.length) return [];
  if (automatic.id == null) offered.unshift({ id: null, name: tx('Normal prices') });
  else if (!offered.some((l) => l.id === automatic.id)) offered.unshift({ id: automatic.id, name: automatic.name ?? tx('Own prices') });
  if (offered.length < 2) return [];
  const inForce = listInForce(automatic, chosen);
  return offered.map((l) => ({ ...l, current: l.id === inForce }));
}

/** What a sale keeps when the cashier picks a button: nothing for the list it has anyway. */
export const chosenList = (picked: string | null, automatic: AutomaticLists): string | null => (picked === automatic.id ? null : picked);

/** True when a manager has to approve the chosen list for this customer (the server judges it again at the payment). */
export const listNeedsManager = (automatic: AutomaticLists, chosen: string | null | undefined): boolean =>
  chosen != null && !automatic.ids.includes(chosen);

/**
 * The choice after another customer was picked. A list chosen for the sale stays. The default list does not: it was
 * chosen for somebody who has another one, and the next customer has the list they have anyway.
 */
export function listForNextCustomer(lists: readonly TillPriceList[], chosen: string | null | undefined): string | null {
  return chosen != null && !lists.find((l) => l.id === chosen)?.isDefault ? chosen : null;
}

/** A refusal of the server because this list is not one a cashier may choose at this till (any more). */
export const listRefused = (status: number | undefined, message: string): boolean =>
  (status === 400 && /price list cannot be used/i.test(message)) || (status === 403 && /price lists are turned off/i.test(message));

/* ============== Without a connection ============== */

/** The price lists a registered till has synced (`priceLists`), and what decides which of them price a till sale. */
export interface SyncedLists {
  priceLists: readonly PriceList[];
  /** The company's own currency: a till bill is in it, and so are the lists that may price one. */
  currency: string;
  today: string;
}

/** The lists that price till sales today, whoever they are for (the server's `VALID_LIST`). */
const usable = ({ priceLists, currency, today }: SyncedLists): PriceList[] => priceLists.filter((l) =>
  !l.customerSiteId && validOn(l, today) && (!l.currencyCode || l.currencyCode.toUpperCase() === currency.toUpperCase()));

const standardOf = (lists: readonly PriceList[]) => lists.find((l) => l.isDefault && !l.branchId);

/** Whether the till can price a sale on this list by itself: it has synced the list, and the list is good today. Without one it can. */
export const canPriceOn = (synced: SyncedLists, id: string | null | undefined): boolean =>
  id == null || usable(synced).some((l) => l.id === id);

/**
 * What `GET /pos/catalog/price-lists` answers for a till of this branch, from what it has synced. Undefined when that does
 * not say which lists are offered (an older server sent it).
 */
export function syncedTillLists(synced: SyncedLists, branchId?: string | null): TillPriceList[] | undefined {
  if (!synced.priceLists.length || synced.priceLists.some((l) => l.tillSelectable === undefined)) return undefined;
  const lists = usable(synced).filter((l) => !l.branchId || l.branchId === branchId);
  const standard = standardOf(lists);
  const rows = lists.map((l): TillPriceList => ({ ...l, isDefault: l === standard, offered: l === standard || l.tillSelectable === true }))
    .sort((a, b) => Number(b.isDefault) - Number(a.isDefault) || a.name.localeCompare(b.name));
  if (!rows.some((l) => l.offered && !l.isDefault)) return [];
  const needed = rows.filter((l) => l.offered);
  for (const l of needed) {
    const base = rows.find((r) => r.id === l.basePricelistId);
    if (base && !needed.includes(base)) needed.push(base); // looked at in its turn: it may have a base as well
  }
  return needed;
}

/**
 * What `GET /pos/customers/:id/price-list` answers, from what the till has synced (`customerCredit` for the customer).
 * Undefined for a customer it does not know, or whose category an older server did not send.
 */
export function syncedCustomerLists(synced: SyncedLists, customer: CustomerCredit | undefined): AutomaticLists | undefined {
  if (!synced.priceLists.length || customer?.categoryPricelistId === undefined) return undefined;
  const lists = usable(synced);
  const ids = [...new Set([customer.pricelistId, customer.categoryPricelistId, standardOf(lists)?.id])]
    .filter((id): id is string => lists.some((l) => l.id === id));
  return { id: ids[0] ?? null, name: lists.find((l) => l.id === ids[0])?.name ?? null, ids };
}

type Row = Record<string, unknown>;

/**
 * What one of a product costs on the list of the sale, for the tiles and the sizes. The answer is null for a product that
 * is not on that list and for a price only the server can work out (`Estimate.guess`); the pricer itself is null on the
 * default list and for a list whose rules the till does not have. All of these show the shelf price as ever.
 */
export function listPricer(input: { lists: readonly TillPriceList[]; inForce: string | null; customerId?: string; today: string }):
  ((product: Row, variant?: { id: string; price: number }) => number | null) | null {
  const { inForce, today } = input;
  const list = input.lists.find((l) => l.id === inForce);
  if (!list || list.isDefault) return null;
  // Without the default list to fall back on: only a price of this list counts. The rules of a product are looked up, not
  // searched for: every tile asks, and a list may have thousands.
  const byProduct = input.lists.map(({ items, ...l }) => {
    const own = new Map<unknown, PriceItem[]>();
    for (const i of items) {
      const rules = i.scope === 'product' ? own.get(i.productId) : undefined;
      if (rules) rules.push(i);
      else if (i.scope === 'product') own.set(i.productId, [i]);
    }
    return { list: { ...l, isDefault: false }, own, others: items.filter((i) => i.scope !== 'product') };
  });
  const customer = { id: input.customerId ?? '', pricelistId: list.id };
  return (product, variant) => {
    const priceLists = byProduct.map(({ list: l, own, others }) => ({ ...l, items: [...(own.get(product.id) ?? []), ...others] }));
    const units = Array.isArray(product.units) ? (product.units as Row[]) : [];
    const factor = Number(units.find((u) => u.uomId === product.salesUomId)?.factor);
    // Sold in a unit the till cannot convert: a price for the base unit would be a wrong one.
    if (product.salesUomId && product.salesUomId !== product.uomId && !(factor > 0)) return null;
    const e = estimatePrice({
      product, quantity: 1, today, variantId: variant?.id, variantPrice: variant?.price, priceLists, customer, salesUnitFactor: factor,
    });
    return e.source === 'price_list' && !e.guess ? Math.round((e.unitPrice * (1 - e.discountPercent / 100) + Number.EPSILON) * 100) / 100 : null;
  };
}
