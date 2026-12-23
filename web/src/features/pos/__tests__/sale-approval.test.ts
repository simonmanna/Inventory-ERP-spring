import { describe, expect, it } from 'vitest';
import { approvalAsked, approvalFor, approvalsNeeded, belowCostRow, givenReason, namedIn, reasonMissing } from '../sale-approval';

describe('approval of a sale', () => {
  const plain = { overridePrice: undefined };
  const changed = { overridePrice: 4000 };

  it('is needed for a discount above the company limit, as the server judges it', () => {
    expect(approvalsNeeded({ lines: [plain], authority: { requiresApproval: true }, mayChangePrice: true })).toEqual(['discount']);
    expect(approvalsNeeded({ lines: [plain], authority: { requiresApproval: false }, mayChangePrice: false })).toEqual([]);
    expect(approvalsNeeded({ lines: [plain], authority: undefined, mayChangePrice: false })).toEqual([]);
  });

  it('is needed for a changed price unless the cashier may change prices', () => {
    expect(approvalsNeeded({ lines: [plain, changed], authority: {}, mayChangePrice: false })).toEqual(['price_change']);
    expect(approvalsNeeded({ lines: [plain, changed], authority: {}, mayChangePrice: true })).toEqual([]);
  });

  it('names both when a sale has a high discount and a changed price', () => {
    expect(approvalsNeeded({ lines: [changed], authority: { requiresApproval: true }, mayChangePrice: false })).toEqual(['discount', 'price_change']);
  });

  it('is needed for a line below cost whoever is at the till, and is asked for first', () => {
    expect(approvalsNeeded({ lines: [plain], authority: { belowCostLines: [0] }, mayChangePrice: true })).toEqual(['below_cost']);
    expect(approvalsNeeded({ lines: [plain], authority: { belowCostLines: [] }, mayChangePrice: true })).toEqual([]);
    expect(approvalsNeeded({ lines: [changed], authority: { requiresApproval: true, belowCostLines: [0] }, mayChangePrice: false }))
      .toEqual(['below_cost', 'discount', 'price_change']);
  });

  it('goes with the payment together with the reason', () => {
    const given = { key: 'cart-1', managerId: 'm', pin: '1234', belowCostReason: 'Short date' };
    expect(approvalFor(given, 'cart-1')).toEqual({ overrideById: 'm', overridePin: '1234', belowCostReason: 'Short date' });
  });

  it('holds for the cart it was given for only', () => {
    const given = { key: 'cart-1', managerId: 'm', pin: '1234' };
    expect(approvalFor(given, 'cart-1')).toEqual({ overrideById: 'm', overridePin: '1234' });
    expect(approvalFor(given, 'cart-2')).toBeUndefined();
    expect(approvalFor(null, 'cart-1')).toBeUndefined();
  });
});

describe('a refusal of the server', () => {
  it('says what a manager is wanted for', () => {
    expect(approvalAsked('Selling below cost requires manager approval and PIN: Shelf price tag, Gin')).toBe('below_cost');
    expect(approvalAsked('A reason for selling below cost is required: Gin')).toBe('below_cost'); // approved for the discount only
    expect(approvalAsked('This price change requires manager approval and PIN')).toBe('price_change');
    expect(approvalAsked('This discount requires manager approval and PIN')).toBe('discount');
    expect(approvalAsked('Insufficient stock for Gin')).toBeNull();
    expect(approvalAsked('')).toBeNull();
  });

  it('names the items after its colon', () => {
    expect(namedIn('Selling below cost requires manager approval and PIN: Cola, Gin and 2 more')).toBe('Cola, Gin and 2 more');
    expect(namedIn('Not enough')).toBe('');
  });
});

describe('a line below cost', () => {
  const fmt = (n: number) => `UGX ${n}`;
  const priced = { lines: { a: { unitPrice: 5000, amount: 10000 }, b: { unitPrice: 10000, amount: 10000 } }, subtotal: 20000, discount: 0, tax: 0, total: 20000 };

  it('is shown with what it brings in, a discount on the whole sale included', () => {
    expect(belowCostRow({ lineId: 'a', name: 'Cola', quantity: 2 }, priced, fmt)).toBe('2 × Cola for UGX 10000: below cost');
    expect(belowCostRow({ lineId: 'a', name: 'Cola', quantity: 2 }, { ...priced, discount: 5000 }, fmt)).toBe('2 × Cola for UGX 7500: below cost');
  });

  it('brings the reason along that was already given for its price or its discount', () => {
    const lines = [{ discountReason: 'Dented' }, { priceOverrideReason: 'Price match', discountReason: 'x' }, {}];
    expect(givenReason(lines, [1], 'Regular customer')).toBe('Price match');
    expect(givenReason(lines, [2, 0], 'Regular customer')).toBe('Dented');
    expect(givenReason(lines, [2], 'Regular customer')).toBe('Regular customer');
    expect(givenReason(lines, [2], undefined)).toBe('');
    expect(givenReason(lines, undefined, null)).toBe('');
  });
});

describe('the reason of a discount', () => {
  it('is asked for once, and not again after it was given', () => {
    expect(reasonMissing({ lines: [{}], orderDiscount: 10 })).toBe(true);
    expect(reasonMissing({ lines: [{}], orderDiscount: 10, reason: '  ' })).toBe(true);
    expect(reasonMissing({ lines: [{}], orderDiscount: 10, reason: 'Regular customer' })).toBe(false);
  });

  it('is needed for a line that states none, by percent or by amount', () => {
    expect(reasonMissing({ lines: [{ discountPercent: 5 }], orderDiscount: 0 })).toBe(true);
    expect(reasonMissing({ lines: [{ discountAmount: 500 }], orderDiscount: 0 })).toBe(true);
    expect(reasonMissing({ lines: [{ discountPercent: 5, discountReason: 'Dented' }], orderDiscount: 0 })).toBe(false);
    expect(reasonMissing({ lines: [{ discountPercent: 0 }], orderDiscount: 0 })).toBe(false);
  });
});
