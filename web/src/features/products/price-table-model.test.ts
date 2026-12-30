import { describe, expect, it } from 'vitest';
import { badPrice, cellKey, cellView, madeOfText, marginOf, priceOf, priceRows, pricesToSave, retailOf, type PriceLevel, type PriceSource, type VariantPrices, typed } from './price-table-model';

const uoms = [{ id: 'b', code: 'Bottle' }, { id: 'c', code: 'Carton' }];
const cola = {
  uomId: 'b', salesUomId: null, uom: uoms[0], salesPrice: '0.75', costPrice: '0.45',
  units: [{ uomId: 'c', factor: '12', isPurchase: true, isSales: true, salePrice: '8.40', isActive: true }],
};
const tenOff: PriceSource = { id: 'r', scope: 'all', compute: 'discount', value: 10, minQuantity: 0, uomId: null, variantId: null, categoryName: null, plain: false };
const own: PriceSource = { ...tenOff, id: 'o', scope: 'product', compute: 'fixed', value: 0.65, plain: true };
const level = (cells: PriceLevel['cells']): PriceLevel => ({ id: 'w', name: 'Wholesale', branchName: null, currencyCode: null, isDefault: false, onList: false, cells });
const wholesale = level([
  { uomId: 'b', own: 0.65, price: 0.65, source: own, inherited: 0.675, inheritedSource: tenOff },
  { uomId: 'c', own: null, price: 7.8, source: own, inherited: 7.56, inheritedSource: tenOff },
]);
const rows = priceRows(cola, uoms);

describe('price table of a product', () => {
  it('has a row for every unit it is sold in, with cost and margin per unit', () => {
    expect(rows.map((r) => [r.code, r.factor, r.retail, r.field])).toEqual([['Bottle', 1, '0.75', 'product'], ['Carton', 12, '8.40', 'pack']]);
    expect(rows[1].cost).toBeCloseTo(5.4);
    expect(marginOf(retailOf(rows[1]), rows[1].cost)).toBeCloseTo(35.7, 1);
    const plain = priceRows({ ...cola, units: [{ ...cola.units[0], salePrice: '' }] }, uoms);
    expect(retailOf(plain[1])).toBeCloseTo(9);
    expect(priceRows({ ...cola, units: [{ ...cola.units[0], isSales: false }] }, uoms)).toHaveLength(1);
  });

  it('takes the price of the sales unit from the product when that is a pack', () => {
    const r = priceRows({ ...cola, salesUomId: 'c', salesUom: uoms[1], salesPrice: '8.40', units: [{ ...cola.units[0], salePrice: null }] }, uoms);
    expect(r[0]).toMatchObject({ code: 'Bottle', field: null, retail: '' });
    expect(r[0].worked).toBeCloseTo(0.7);
    expect(r[1]).toMatchObject({ code: 'Carton', field: 'product', retail: '8.40' });
  });

  it('shows an own price, and says where any other one is from', () => {
    expect(cellView(wholesale, rows[0], rows, {}, null, false)).toMatchObject({ text: '0.65', price: 0.65, from: null });
    expect(cellView(wholesale, rows[1], rows, {}, null, false)).toMatchObject({ text: '', price: 7.8, from: 'from the price of 1 Bottle' });
  });

  it('shows what applies after a cell was emptied, before it is saved', () => {
    const drafts = { [cellKey('w', null, 'b')]: { value: '', was: 0.65 } };
    expect(cellView(wholesale, rows[0], rows, drafts, null, false)).toMatchObject({ text: '', price: 0.675, from: '10% off, all products' });
    expect(cellView(wholesale, rows[1], rows, drafts, null, false)).toMatchObject({ price: 7.56, from: '10% off, all products' });
    const typed = { [cellKey('w', null, 'b')]: { value: '0.60', was: 0.65 } };
    expect(cellView(wholesale, rows[1], rows, typed, null, false).price).toBeCloseTo(7.2);
  });

  it('follows a normal price that is typed anew', () => {
    const none = level([{ uomId: 'b', own: null, price: 0.675, source: tenOff, inherited: 0.675, inheritedSource: tenOff },
      { uomId: 'c', own: null, price: 8.4, source: null, inherited: 8.4, inheritedSource: null }]);
    const now = priceRows({ ...cola, salesPrice: '1.00' }, uoms);
    expect(cellView(none, now[0], now, {}, null, true).price).toBeCloseTo(0.9);
    expect(cellView(none, now[1], now, {}, null, true)).toMatchObject({ price: 8.4, from: 'normal price' });
  });

  it('tells when another rule goes before the own price, and when somebody else changed it', () => {
    const beaten = level([{ uomId: 'b', own: 0.65, price: 0.7, source: tenOff }]);
    expect(cellView(beaten, rows[0], rows, {}, null, false).beatenBy).toBe(0.7);
    const drafts = { [cellKey('w', null, 'b')]: { value: '0.60', was: 0.68 } };
    expect(cellView(wholesale, rows[0], rows, drafts, null, false).changedTo).toBe(0.65);
  });

  it('prices a variant by itself; its packs only where full packs count', () => {
    const large: VariantPrices = { id: 'v', name: 'Large', salesPrice: null, price: 1, costPrice: 0.6, packs: [{ uomId: 'c', salePrice: 11 }] };
    const on = priceRows(cola, uoms, large, undefined, true);
    expect(on.map((r) => [r.retail, r.field])).toEqual([['', 'variant'], ['11', 'variant-pack']]);
    expect(retailOf(on[0])).toBe(1);
    const off = priceRows(cola, uoms, large);
    expect(off[1]).toMatchObject({ retail: '', field: null, worked: 12 });
  });

  it('keeps the price a cell was first typed over, until "Keep mine"', () => {
    const first = typed({}, 'k', '0.6', 0.65);
    expect(first.k).toEqual({ value: '0.6', was: 0.65 });
    const later = typed(first, 'k', '0.61', 0.7); // somebody saved 0.70 in between
    expect(later.k).toEqual({ value: '0.61', was: 0.65 });
    expect(typed(later, 'k', '0.61', 0.7, true).k).toEqual({ value: '0.61', was: 0.7 });
    expect(typed(later, 'k', '0.7', 0.7)).toEqual({});
  });

  it('says what a price was put together from', () => {
    expect(madeOfText([{ quantity: 1, uomId: 'c', unitPrice: 8.4 }, { quantity: 1, uomId: 'b', unitPrice: 0.75 }], rows)).toBe('1 Carton × 8.40 + 1 Bottle × 0.75');
    expect(madeOfText(undefined, rows)).toBe('');
  });

  it('sends only what changed, with the price the user saw', () => {
    const drafts = {
      [cellKey('w', null, 'b')]: { value: '0.60', was: 0.65 },
      [cellKey('w', null, 'c')]: { value: '', was: 7.5 },
      [cellKey('d', 'v', 'c')]: { value: '8', was: 8 },
      [cellKey(null, 'v', 'c')]: { value: '11,5', was: null },
    };
    expect(pricesToSave(drafts)).toEqual({
      listPrices: [{ pricelistId: 'w', uomId: 'b', price: 0.6, was: 0.65 }, { pricelistId: 'w', uomId: 'c', price: null, was: 7.5 }],
      variantPrices: [{ variantId: 'v', uomId: 'c', price: 11.5, was: null }],
    });
    expect(pricesToSave({})).toEqual({});
    expect(badPrice(drafts)).toBe(false);
    expect(badPrice({ x: { value: '-1', was: null } })).toBe(true);
    expect(priceOf('abc')).toBeUndefined();
  });
});
