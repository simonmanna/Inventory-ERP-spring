import { describe, expect, it } from 'vitest';
import { approvalFor, approvalsNeeded, reasonMissing } from '../sale-approval';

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

  it('holds for the cart it was given for only', () => {
    const given = { key: 'cart-1', managerId: 'm', pin: '1234' };
    expect(approvalFor(given, 'cart-1')).toEqual({ overrideById: 'm', overridePin: '1234' });
    expect(approvalFor(given, 'cart-2')).toBeUndefined();
    expect(approvalFor(null, 'cart-1')).toBeUndefined();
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
