import { describe, expect, it } from 'vitest';
import {
  approvalAsked, approvalFor, approvalsAfterRefusal, approvalsNeeded, approved, givenReason, keptApproval, lowLines, lowPrice, lowPriceRow,
  lowPriceTitle, namedIn, reasonMissing, tillApprovalFor, type SaleApproval,
} from '../sale-approval';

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

  it('is needed in the same way for a line that leaves less than the smallest margin', () => {
    expect(approvalsNeeded({ lines: [plain], authority: { belowMarginLines: [0] }, mayChangePrice: true })).toEqual(['below_cost']);
    expect(approvalsNeeded({ lines: [plain], authority: { belowMarginLines: [] }, mayChangePrice: true })).toEqual([]);
  });

  it('is needed for a price list the customer does not have, unless the cashier may change prices', () => {
    const other = { needsApproval: true };
    expect(approvalsNeeded({ lines: [plain], authority: {}, priceList: other, mayChangePrice: false })).toEqual(['price_list']);
    expect(approvalsNeeded({ lines: [plain], authority: {}, priceList: other, mayChangePrice: true })).toEqual([]);
    expect(approvalsNeeded({ lines: [plain], authority: {}, priceList: { needsApproval: false }, mayChangePrice: false })).toEqual([]);
    expect(approvalsNeeded({
      lines: [changed], authority: { requiresApproval: true, belowMarginLines: [0] }, priceList: other, mayChangePrice: false,
    })).toEqual(['below_cost', 'price_list', 'discount', 'price_change']);
  });

  it('goes with the payment together with the reason', () => {
    const given: SaleApproval = { key: 'cart-1', managerId: 'm', pin: '1234', kinds: ['below_cost'], belowCostReason: 'Short date' };
    expect(approvalFor(given, 'cart-1')).toEqual({ overrideById: 'm', overridePin: '1234', belowCostReason: 'Short date', _approvedKind: 'below_cost' });
  });

  it('holds for the cart it was given for only', () => {
    const given: SaleApproval = { key: 'cart-1', managerId: 'm', pin: '1234', kinds: ['discount'] };
    expect(approvalFor(given, 'cart-1')).toEqual({ overrideById: 'm', overridePin: '1234', _approvedKind: 'discount' });
    expect(approvalFor(given, 'cart-2')).toBeUndefined();
    expect(approvalFor(null, 'cart-1')).toBeUndefined();
    expect(approved(given, 'cart-1', ['discount'])).toBe(true);
    expect(approved(given, 'cart-2', ['discount'])).toBe(false);
    expect(approved(null, 'cart-1', [])).toBe(false);
  });

  it('covers what was asked and no more: a low price also needs its reason', () => {
    const given: SaleApproval = { key: 'cart-1', managerId: 'm', pin: '1234', kinds: ['price_list', 'below_cost'] };
    expect(approved(given, 'cart-1', ['price_list'])).toBe(true);
    expect(approved(given, 'cart-1', ['price_list', 'discount'])).toBe(false);
    expect(approved(given, 'cart-1', ['below_cost', 'price_list'])).toBe(false);
    expect(approved({ ...given, belowCostReason: 'Short date' }, 'cart-1', ['below_cost', 'price_list'])).toBe(true);
  });

  it('that the server keeps with a parked sale counts as given, and sends no PIN', () => {
    const approvedAt = '2026-12-29T10:00:00.000Z';
    const kept = keptApproval({ managerId: 'm', managerName: 'Sara', kinds: ['price_list'], reason: null, approvedAt }, 'cart-1');
    expect(kept).toEqual({ key: 'cart-1', managerId: 'm', managerName: 'Sara', kinds: ['price_list'], kept: true, approvedAt });
    expect(approved(kept, 'cart-1', ['price_list'])).toBe(true);
    expect(approvalFor(kept, 'cart-1')).toBeUndefined();
    expect(keptApproval({ managerId: 'm', managerName: 'Sara', kinds: ['below_cost'], reason: 'Short date' }, 'k')?.belowCostReason).toBe('Short date');
    expect(keptApproval(null, 'cart-1')).toBeUndefined();
  });

  it('that the till checked by itself counts as long as there is no connection', () => {
    const own: SaleApproval = { key: 'cart-1', managerId: 'm', managerName: 'Sara', kinds: ['price_list'], approvedAt: '2026-12-29T10:00:00.000Z' };
    expect(approved(own, 'cart-1', ['price_list'], false)).toBe(true);
    expect(approved(own, 'cart-2', ['price_list'], false)).toBe(false);
    expect(approved(own, 'cart-1', ['price_list'], true)).toBe(false);
    expect(approved(own, 'cart-1', ['price_list'])).toBe(false);
    expect(approvalFor(own, 'cart-1')).toBeUndefined();
    // One the server checked still counts when the connection is gone.
    expect(approved({ ...own, pin: '1234' }, 'cart-1', ['price_list'], false)).toBe(true);
    expect(approved({ ...own, kept: true }, 'cart-1', ['price_list'], false)).toBe(true);
  });

  it('is told with a sale the till keeps for later: who, for what, when and why, and never the PIN', () => {
    const given: SaleApproval = {
      key: 'cart-1', managerId: 'm', managerName: 'Sara', pin: '1234', kinds: ['below_cost', 'price_list'], belowCostReason: 'Short date',
      approvedAt: '2026-12-29T10:00:00.000Z',
    };
    expect(tillApprovalFor(given, 'cart-1')).toEqual({
      approvedById: 'm', kinds: ['below_cost', 'price_list'], approvedAt: '2026-12-29T10:00:00.000Z', reason: 'Short date',
    });
    expect(tillApprovalFor(given, 'cart-2')).toBeUndefined();
    expect(tillApprovalFor(null, 'cart-1')).toBeUndefined();
    // Also one the server keeps with the parked sale: should a price have changed since, this is all that is known of it.
    expect(tillApprovalFor({ ...given, pin: undefined, kept: true }, 'cart-1')).toEqual(tillApprovalFor(given, 'cart-1'));
  });
});

describe('a refusal of the server', () => {
  it('says what a manager is wanted for', () => {
    expect(approvalAsked('Selling below cost requires manager approval and PIN: Shelf price tag, Gin')).toBe('below_cost');
    expect(approvalAsked('A reason for selling below cost is required: Gin')).toBe('below_cost'); // approved for the discount only
    expect(approvalAsked('Selling below cost or below the smallest margin requires manager approval and PIN: Gin')).toBe('below_cost');
    expect(approvalAsked('This price change requires manager approval and PIN')).toBe('price_change');
    expect(approvalAsked('This price list requires manager approval and PIN')).toBe('price_list');
    expect(approvalAsked('Selling below cost requires manager approval and PIN: Price list holder')).toBe('below_cost');
    expect(approvalAsked('This discount requires manager approval and PIN')).toBe('discount');
    expect(approvalAsked('Insufficient stock for Gin')).toBeNull();
    // used up by another sale: asked again for all that the sale needs, and for nothing else
    const used = 'The manager approval of this sale was used for another one. Ask for it again.';
    expect(approvalsAfterRefusal(approvalAsked(used, ['price_list', 'price_change'])!, ['price_list', 'price_change']))
      .toEqual(['price_list', 'price_change']);
    expect(approvalAsked(used)).toBe('price_list');
    expect(approvalAsked('')).toBeNull();
  });

  it('is answered with one approval for all the sale needs, a low price first', () => {
    expect(approvalsAfterRefusal('price_list', [])).toEqual(['price_list']);
    expect(approvalsAfterRefusal('discount', ['price_list'])).toEqual(['price_list', 'discount']);
    expect(approvalsAfterRefusal('below_cost', ['price_list', 'discount', 'price_change'])).toEqual(['below_cost', 'price_list', 'discount', 'price_change']);
    expect(approvalsAfterRefusal('price_change', ['price_change'])).toEqual(['price_change']);
  });

  it('names the items after its colon', () => {
    expect(namedIn('Selling below cost requires manager approval and PIN: Cola, Gin and 2 more')).toBe('Cola, Gin and 2 more');
    expect(namedIn('Not enough')).toBe('');
  });
});

describe('what a low price is below', () => {
  it('is said for each line: the cost, or only the smallest margin', () => {
    expect([...lowLines({ belowCostLines: [2], belowMarginLines: [0] })]).toEqual([[0, 'margin'], [2, 'cost']]);
    expect(lowLines(undefined).size).toBe(0);
  });

  it('is the cost for the whole sale as soon as one line is below it', () => {
    expect(lowPrice({ belowCostLines: [2], belowMarginLines: [0] })).toBe('cost');
    expect(lowPrice({ belowMarginLines: [0] })).toBe('margin');
    expect(lowPriceTitle('cost')).toBe('Manager approval: selling below cost');
    expect(lowPriceTitle('margin')).toBe('Manager approval: below the smallest margin');
  });

  it('is what the refusal says where there is no quote', () => {
    expect(lowPrice(null, 'Selling below cost requires manager approval and PIN: Gin')).toBe('cost');
    expect(lowPrice(null, 'Selling below cost or below the smallest margin requires manager approval and PIN: Gin')).toBe('margin');
  });
});

describe('a line below cost', () => {
  const fmt = (n: number) => `UGX ${n}`;
  const priced = { lines: { a: { unitPrice: 5000, amount: 10000 }, b: { unitPrice: 10000, amount: 10000 } }, subtotal: 20000, discount: 0, tax: 0, total: 20000 };

  it('is shown with what it brings in, a discount on the whole sale included', () => {
    expect(lowPriceRow({ lineId: 'a', name: 'Cola', quantity: 2 }, priced, fmt)).toBe('2 × Cola for UGX 10000: below cost');
    expect(lowPriceRow({ lineId: 'a', name: 'Cola', quantity: 2 }, { ...priced, discount: 5000 }, fmt)).toBe('2 × Cola for UGX 7500: below cost');
    expect(lowPriceRow({ lineId: 'b', name: 'Gin', quantity: 1 }, priced, fmt, 'margin')).toBe('1 × Gin for UGX 10000: below the smallest margin');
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
