import { describe, expect, it } from 'vitest';
import { salesMarginPercent, type UnitAwareProduct } from './units';

const bottle = { id: 'btl', code: 'BTL', factor: 1, categoryId: 'count' };
const carton = { uomId: 'ctn', factor: '12', isPurchase: true, isSales: true, isActive: true };
const product = (over: Partial<UnitAwareProduct>): UnitAwareProduct =>
  ({ uomId: 'btl', uom: bottle, costPrice: '0.45', salesPrice: '0.75', units: [carton], ...over });

describe('margin of a product', () => {
  it('compares price and cost of the stock unit', () => {
    expect(salesMarginPercent(product({}))).toBeCloseTo(40, 6);
    expect(salesMarginPercent(product({ salesUomId: 'btl' }))).toBeCloseTo(40, 6);
  });

  it('takes the cost of a whole carton when the product is sold by the carton', () => {
    expect(salesMarginPercent(product({ salesUomId: 'ctn', salesPrice: '8.40' }))).toBeCloseTo(35.714286, 5);
    expect(salesMarginPercent(product({ salesUomId: 'ctn', salesPrice: '5.00' }))).toBeCloseTo(-8, 6);
  });

  it('converts a sales unit of the same kind that the product does not list itself', () => {
    const dozen = { id: 'dz', code: 'DZ', factor: 12, categoryId: 'count' };
    expect(salesMarginPercent(product({ salesUomId: 'dz', salesUom: dozen, units: [], salesPrice: '9' }))).toBeCloseTo(40, 6);
  });

  it('shows nothing rather than a wrong margin', () => {
    expect(salesMarginPercent(product({ salesUomId: 'unknown' }))).toBeNull();
    expect(salesMarginPercent(product({ costPrice: null }))).toBeNull();
    expect(salesMarginPercent(product({ costPrice: '0' }))).toBeNull();
    expect(salesMarginPercent(product({ salesPrice: null }))).toBeNull();
    expect(salesMarginPercent(undefined)).toBeNull();
  });

  it('needs no conversion for a product without a stock unit', () => {
    expect(salesMarginPercent({ salesPrice: '10', costPrice: '6' })).toBeCloseTo(40, 6);
  });
});
