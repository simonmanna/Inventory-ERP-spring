import { describe, expect, it } from 'vitest';
import type { CustomerCredit, PriceItem, PriceList } from '@/features/sales-field/offline-sales';
import {
  canPriceOn, chosenList, listChoices, listForNextCustomer, listInForce, listNeedsManager, listPricer, listRefused, listsOfAnybody, listsOfSale,
  syncedCustomerLists, syncedTillLists, type AutomaticLists, type SyncedLists, type TillPriceList,
} from '../till-price-lists';

const rule = (over: Partial<PriceItem> = {}): PriceItem =>
  ({ id: 'r', scope: 'product', productId: 'gin', compute: 'fixed', value: 850, ...over });
const list = (id: string, over: Partial<TillPriceList> = {}): TillPriceList => ({ id, name: `${id} prices`, offered: true, items: [], ...over });

// No list is known by its name: these are called what a company might call them.
const shelf = list('shelf', { isDefault: true, items: [rule({ value: 1000 })] });
const government = list('government', { items: [rule(), rule({ value: 800, minQuantity: 10 })] });
const staff = list('staff', { basePricelistId: 'contract', items: [rule({ scope: 'all', productId: null, compute: 'discount', value: 10 })] });
const contract = list('contract', { offered: false, items: [rule({ value: 700 })] });
const lists = [shelf, government, staff, contract];
const nobody = listsOfAnybody(lists);
/** A customer whose category has the contract list, which is not offered to anybody else. */
const builder: AutomaticLists = { id: 'contract', name: 'contract prices', ids: ['contract', 'shelf'] };

const shown = (all: TillPriceList[], automatic: AutomaticLists, chosen?: string | null) =>
  listChoices(all, automatic, chosen).map((c) => c.name + (c.current ? ' *' : ''));

describe('the price lists a cashier may choose from', () => {
  it('are the ones offered at the till, with the list the sale has anyway as the current one', () => {
    expect(shown(lists, nobody)).toEqual(['shelf prices *', 'government prices', 'staff prices']);
    expect(shown(lists, nobody, 'government')).toEqual(['shelf prices', 'government prices *', 'staff prices']);
    expect(shown(lists, nobody, null)).toEqual(['shelf prices *', 'government prices', 'staff prices']);
  });

  it('include the own list of the customer, although nobody else is offered it', () => {
    expect(shown(lists, builder)).toEqual(['contract prices *', 'shelf prices', 'government prices', 'staff prices']);
    expect(shown(lists, builder, 'shelf')).toEqual(['contract prices', 'shelf prices *', 'government prices', 'staff prices']);
  });

  it('include the normal prices of a company without a default list', () => {
    expect(shown([government], listsOfAnybody([government]))).toEqual(['Normal prices *', 'government prices']);
    expect(listChoices([government], listsOfAnybody([government]), 'government')[0]).toEqual({ id: null, name: 'Normal prices', current: false });
  });

  it('are none when there is nothing to choose: the till looks as before', () => {
    expect(shown([], listsOfAnybody([]))).toEqual([]);
    expect(shown([], builder)).toEqual([]);
    expect(shown([shelf], nobody)).toEqual([]);
    expect(shown([contract], listsOfAnybody([contract]))).toEqual([]);
  });
});

describe('the lists a sale has without a choice', () => {
  const quote = (automaticId: string | null, id = automaticId) => ({ id, name: id && `${id} prices`, chosen: id !== automaticId, needsApproval: false, automaticId });

  it('are what the server says about the customer; until it has, they count as nobody', () => {
    expect(listsOfSale(lists, builder)).toBe(builder);
    expect(listsOfSale(lists, undefined)).toEqual(nobody);
    expect(listsOfSale(lists, builder, quote('contract'))).toBe(builder);
    expect(listsOfSale(lists, undefined, null)).toEqual(nobody);
  });

  it('are those of the quote where the two differ: it made the prices on the screen', () => {
    expect(listsOfSale(lists, undefined, quote('contract'))).toEqual(builder); // the customer's lists were not told
    expect(listsOfSale(lists, undefined, quote('contract', 'government'))).toEqual(builder);
    expect(listsOfSale([shelf, government], undefined, quote('contract'))).toEqual(builder); // one the tills do not offer
    expect(listsOfSale([shelf, government], undefined, quote('contract', 'government')).name).toBeNull(); // shown as "Own prices"
    expect(listsOfSale(lists, nobody, quote(null))).toEqual({ id: null, name: null, ids: ['shelf'] });
    expect(shown([shelf, government], listsOfSale([shelf, government], undefined, quote('contract')))).toEqual(['contract prices *', 'shelf prices', 'government prices']);
  });
});

describe('a chosen list', () => {
  it('is nothing to remember when it is the one the sale has anyway', () => {
    expect(chosenList('shelf', nobody)).toBeNull();
    expect(chosenList('contract', builder)).toBeNull();
    expect(chosenList('shelf', builder)).toBe('shelf');
    expect(chosenList('government', nobody)).toBe('government');
    expect(listInForce(builder, null)).toBe('contract');
    expect(listInForce(builder, 'government')).toBe('government');
  });

  it('needs a manager unless the customer has it anyway: their own, or the default one', () => {
    expect(listNeedsManager(nobody, 'government')).toBe(true);
    expect(listNeedsManager(builder, 'government')).toBe(true);
    expect(listNeedsManager(builder, 'shelf')).toBe(false);
    expect(listNeedsManager(nobody, 'contract')).toBe(true);
    expect(listNeedsManager({ id: 'government', name: null, ids: ['government', 'shelf'] }, 'government')).toBe(false);
    expect(listNeedsManager(nobody, null)).toBe(false);
    expect(listNeedsManager(nobody, undefined)).toBe(false);
  });

  it('stays when a customer is picked, but the default list is not forced on the next one', () => {
    expect(listForNextCustomer(lists, 'government')).toBe('government');
    expect(listForNextCustomer(lists, 'shelf')).toBeNull();
    expect(listForNextCustomer(lists, null)).toBeNull();
    expect(listForNextCustomer(lists, undefined)).toBeNull();
  });

  it('is given up when the server says that it is not offered here (any more), for no other refusal', () => {
    expect(listRefused(400, 'This price list cannot be used at this till. Choose another price list.')).toBe(true);
    expect(listRefused(403, 'Price lists are turned off for this till')).toBe(true);
    expect(listRefused(403, 'This price list requires manager approval and PIN')).toBe(false);
    expect(listRefused(400, 'Product not found')).toBe(false);
    expect(listRefused(undefined, '')).toBe(false);
  });
});

describe('the lists of a till without a connection, from what it has synced', () => {
  const row = (id: string, over: Partial<PriceList> = {}): PriceList => ({ id, name: `${id} prices`, tillSelectable: false, items: [], ...over });
  const synced = (...priceLists: PriceList[]): SyncedLists => ({ priceLists, currency: 'UGX', today: '2026-12-29' });
  const rows = [
    row('staff', { tillSelectable: true, basePricelistId: 'contract' }), row('contract', { basePricelistId: 'import' }), row('import'), row('plain'),
    row('shelf', { isDefault: true }), row('government', { tillSelectable: true }),
  ];
  const told = (all: TillPriceList[] | undefined) => all?.map((l) => `${l.id}${l.isDefault ? ', default' : ''}${l.offered ? '' : ', not offered'}`);

  it('are the default one first, then the offered ones, and those they are taken from', () => {
    expect(told(syncedTillLists(synced(...rows)))).toEqual(['shelf, default', 'government', 'staff', 'contract, not offered', 'import, not offered']);
  });

  it('are none when only the default one is offered, and unknown when an older server did not say which ones are', () => {
    expect(syncedTillLists(synced(row('shelf', { isDefault: true }), row('contract')))).toEqual([]);
    expect(syncedTillLists(synced())).toBeUndefined();
    expect(syncedTillLists(synced(row('shelf', { isDefault: true }), row('old', { tillSelectable: undefined })))).toBeUndefined();
  });

  it('are only those that may price a sale at this till today', () => {
    const offered = { tillSelectable: true };
    const all = synced(row('shelf', { isDefault: true }), row('fair', offered), row('over', { ...offered, validTo: '2026-12-28T00:00:00.000Z' }),
      row('next', { ...offered, validFrom: '2026-12-30' }), row('site', { ...offered, customerSiteId: 's' }), row('dollars', { ...offered, currencyCode: 'USD' }),
      row('shillings', { ...offered, currencyCode: 'ugx' }), row('north', { ...offered, branchId: 'north' }));
    expect(told(syncedTillLists(all))).toEqual(['shelf, default', 'fair', 'shillings']);
    expect(told(syncedTillLists(all, 'north'))).toEqual(['shelf, default', 'fair', 'north', 'shillings']);
    expect(['fair', 'shillings', null, undefined].map((id) => canPriceOn(all, id))).toEqual([true, true, true, true]);
    expect(['over', 'next', 'site', 'dollars', 'unknown'].map((id) => canPriceOn(all, id))).toEqual([false, false, false, false, false]);
  });

  it('are for a customer their own, the one of their category and the default one; the first of them prices the sale', () => {
    const of = (c: Partial<CustomerCredit>) => syncedCustomerLists(synced(...rows), { id: 'c', categoryPricelistId: null, ...c });
    expect(of({ pricelistId: 'contract', categoryPricelistId: 'government' }))
      .toEqual({ id: 'contract', name: 'contract prices', ids: ['contract', 'government', 'shelf'] });
    expect(of({ categoryPricelistId: 'government' })).toEqual({ id: 'government', name: 'government prices', ids: ['government', 'shelf'] });
    expect(of({ pricelistId: 'gone', categoryPricelistId: 'shelf' })).toEqual({ id: 'shelf', name: 'shelf prices', ids: ['shelf'] });
    expect(of({})).toEqual({ id: 'shelf', name: 'shelf prices', ids: ['shelf'] });
  });

  it('are unknown for a customer the till does not have, or whose category it was not told: then a manager is asked', () => {
    expect(syncedCustomerLists(synced(...rows), undefined)).toBeUndefined();
    expect(syncedCustomerLists(synced(...rows), { id: 'c', pricelistId: 'government' })).toBeUndefined();
    expect(syncedCustomerLists(synced(), { id: 'c', categoryPricelistId: null })).toBeUndefined();
  });
});

describe('the prices on the tiles', () => {
  const gin = { id: 'gin', salesPrice: '1000', uomId: 'bottle', categoryId: 'spirits' };
  const on = (inForce: string | null, customerId?: string) => listPricer({ lists, inForce, customerId, today: '2026-12-29' });

  it('stay as they are on the default list, without a list, and on one the till does not have', () => {
    expect(on('shelf')).toBeNull();
    expect(on(null)).toBeNull();
    expect(on('unknown')).toBeNull();
  });

  it('are those of the list for one piece, also when it takes them from another list', () => {
    expect(on('government')!(gin)).toBe(850);
    expect(on('staff')!(gin)).toBe(630);
  });

  it('are left alone for a product that is not on the list, and for a price only the server can work out', () => {
    expect(on('government')!({ ...gin, id: 'wine' })).toBeNull();
    const costPlus = list('cost', { items: [rule({ compute: 'cost_plus', value: null as never })] });
    expect(listPricer({ lists: [shelf, costPlus], inForce: 'cost', today: '2026-12-29' })!(gin)).toBeNull();
    const taken = (compute: 'discount' | 'surcharge' | 'fixed') => listPricer({
      lists: [shelf, costPlus, list('taken', { basePricelistId: 'cost', items: [rule({ compute, value: 5 })] })], inForce: 'taken', today: '2026-12-29',
    })!(gin);
    expect([taken('discount'), taken('surcharge'), taken('fixed')]).toEqual([null, null, 5]); // 5 % of a price nobody here knows
  });

  it('are left alone for a customer when a rule of the list is for one category of customers: the till does not know theirs', () => {
    const forBuilders = list('government', { items: [rule(), rule({ value: 820, partnerCategoryId: 'builders' })] });
    const price = (customerId?: string, productId = 'gin') =>
      listPricer({ lists: [shelf, forBuilders], inForce: 'government', customerId, today: '2026-12-29' })!({ ...gin, id: productId });
    expect(price('ministry')).toBeNull();
    expect(price()).toBe(850); // nobody in particular is in no category
    expect(price('ministry', 'wine')).toBeNull(); // not on the list at all
  });

  it('are for the unit the product is sold in, or not shown when the till cannot convert it', () => {
    const byCarton = { ...gin, salesUomId: 'carton' };
    expect(on('government')!({ ...byCarton, units: [{ uomId: 'carton', factor: '12' }] })).toBe(800 * 12); // 12 bottles
    expect(on('government')!(byCarton)).toBeNull();
    expect(on('government')!({ ...gin, salesUomId: 'bottle' })).toBe(850);
  });

  it('follow the size', () => {
    const sizes = list('sizes', { items: [rule({ variantId: 'large', value: 1900 }), rule({ scope: 'all', productId: null, compute: 'discount', value: 5 })] });
    const price = listPricer({ lists: [shelf, sizes], inForce: 'sizes', today: '2026-12-29' })!;
    expect(price(gin, { id: 'large', price: 2000 })).toBe(1900);
    expect(price(gin, { id: 'small', price: 600 })).toBe(570);
  });

  it('are the ones agreed with the customer where there are any', () => {
    const agreed = list('government', { items: [rule(), rule({ value: 820, partnerId: 'ministry' })] });
    expect(listPricer({ lists: [shelf, agreed], inForce: 'government', customerId: 'ministry', today: '2026-12-29' })!(gin)).toBe(820);
    expect(listPricer({ lists: [shelf, agreed], inForce: 'government', customerId: 'other', today: '2026-12-29' })!(gin)).toBe(850);
  });
});
