import { describe, expect, it } from 'vitest';
import { approvalFor, approvalNeeded, reasonMissing } from '../sale-approval';

describe('approval of a sale', () => {
  const plain = { overridePrice: undefined };
  const changed = { overridePrice: 4000 };

  it('is needed for a discount above the company limit, as the server judges it', () => {
    expect(approvalNeeded({ lines: [plain], authority: { requiresApproval: true }, mayChangePrice: true })).toBe('discount');
    expect(approvalNeeded({ lines: [plain], authority: { requiresApproval: false }, mayChangePrice: false })).toBeNull();
    expect(approvalNeeded({ lines: [plain], authority: undefined, mayChangePrice: false })).toBeNull();
  });

  it('is needed for a changed price unless the cashier may change prices', () => {
    expect(approvalNeeded({ lines: [plain, changed], authority: {}, mayChangePrice: false })).toBe('price_change');
    expect(approvalNeeded({ lines: [plain, changed], authority: {}, mayChangePrice: true })).toBeNull();
  });

  it('is one approval for a sale with both', () => {
    expect(approvalNeeded({ lines: [changed], authority: { requiresApproval: true }, mayChangePrice: false })).toBe('discount');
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
