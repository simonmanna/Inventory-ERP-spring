import { describe, expect, it } from 'vitest';
import type { PriceItem } from '@/features/sales-field/offline-sales';
import {
  chosenList, listChoices, listForNextCustomer, listInForce, listNeedsManager, listPricer, listRefused, listsOfAnybody,
  type AutomaticLists, type TillPriceList,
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
