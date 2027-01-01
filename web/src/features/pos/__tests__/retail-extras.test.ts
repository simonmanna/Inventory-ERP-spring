import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({
  tx: (s: string, v?: Record<string, unknown>) => (v ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(v[k])) : s),
}));
import {
  addNoReceiptLine, fiscalCanResolve, fiscalCanRetry, fiscalResolveBlocker, giftCardCodeValid, giftCardTenderDefault,
  giftCardUsed, noReceiptBlocker, noReceiptLinesPayload, noReceiptRefundOptions, noReceiptTotal, noReceiptUnitPrice,
  parsePrefixes, retailSettingsError, retailSettingsForm, retailSettingsPatch, type NoReceiptLine,
} from '../retail-extras';
import { tenderLeg } from '@/pages/pos/tender-math';
import { promotionFormError, promotionOfferBody, promotionOfferLabel } from '@/features/sales/promotion-offer';

describe('retail settings form', () => {
  it('fills the documented defaults when the API sends nothing', () => {
    const f = retailSettingsForm(undefined);
    expect(f.cashRounding).toEqual({ increment: 0, mode: 'nearest', appliesTo: 'cash' });
    expect(f.serialCapture).toBe('prompt');
    expect(f.lotCapture).toBe('auto');
    expect(f.expiredStock).toBe('warn');
    expect(f.scaleBarcode.enabled).toBe(false);
    expect(f.scaleBarcode.prefixes).toBe('20, 21, 22, 23, 24, 25, 26, 27, 28, 29');
    expect(f.returnWindowDays).toBe('');
    expect(f.refundToStoreCredit).toBe(true);
    expect(f.taxExemptCustomers).toBe(true);
    expect(f.noSaleRequiresApproval).toBe(false);
    expect(f.belowCostRequiresApproval).toBe(false);
    expect(f.minimumMarginRequiresApproval).toBe(false);
    expect(f.autoPrintReceipt).toBe(false);
    expect(f.noReceiptReturns).toBe('store_credit');
  });

  it('round-trips stored values into the PATCH body', () => {
    const f = retailSettingsForm({
      cashRounding: { increment: 50, mode: 'down', appliesTo: 'all' }, serialCapture: 'required',
      scaleBarcode: { enabled: true, prefixes: ['21', '22'], itemDigits: 5, valueDigits: 5, valueType: 'price', valueDecimals: 0 },
      returnWindowDays: 30, noReceiptReturns: 'store_credit', refundToStoreCredit: false, belowCostRequiresApproval: true, minimumMarginRequiresApproval: true,
    });
    const p = retailSettingsPatch(f);
    expect(p.cashRounding).toEqual({ increment: 50, mode: 'down', appliesTo: 'all' });
    expect(p.scaleBarcode).toEqual({ enabled: true, prefixes: ['21', '22'], itemDigits: 5, valueDigits: 5, valueType: 'price', valueDecimals: 0 });
    expect(p.returnWindowDays).toBe(30);
    expect(p.noReceiptReturns).toBe('store_credit');
    expect(p.refundToStoreCredit).toBe(false);
    expect(p.serialCapture).toBe('required');
    expect(p.belowCostRequiresApproval).toBe(true);
    expect(p.minimumMarginRequiresApproval).toBe(true);
  });

  it('sends an empty return window as null (no limit)', () => {
    expect(retailSettingsPatch({ ...retailSettingsForm(undefined), returnWindowDays: ' ' }).returnWindowDays).toBeNull();
  });

  it('the controls at the till are off until the company switches them on', () => {
    const f = retailSettingsForm(undefined);
    expect([f.removalsRequireApproval, f.registeredTillsOnly, f.idleLockMinutes]).toEqual([false, false, '']);
    expect(retailSettingsPatch(f)).toMatchObject({ removalsRequireApproval: false, registeredTillsOnly: false, idleLockMinutes: null });
    const on = retailSettingsForm({ removalsRequireApproval: true, registeredTillsOnly: true, idleLockMinutes: 5 });
    expect(retailSettingsPatch(on)).toMatchObject({ removalsRequireApproval: true, registeredTillsOnly: true, idleLockMinutes: 5 });
    for (const wrong of ['0', '241', '2.5', 'x']) expect(retailSettingsError({ ...f, idleLockMinutes: wrong })).toMatch(/lock/);
    expect(retailSettingsError({ ...f, idleLockMinutes: '240' })).toBeNull();
  });

  it('parses prefixes and validates the form', () => {
    expect(parsePrefixes('20, 21 22;x 21')).toEqual(['20', '21', '22']);
    const f = retailSettingsForm(undefined);
    expect(retailSettingsError(f)).toBeNull();
    expect(retailSettingsError({ ...f, returnWindowDays: '-1' })).toMatch(/return window/);
    expect(retailSettingsError({ ...f, scaleBarcode: { ...f.scaleBarcode, enabled: true, prefixes: 'ab' } })).toMatch(/prefix/);
    expect(retailSettingsError({ ...f, scaleBarcode: { ...f.scaleBarcode, enabled: true, valueDecimals: 6 } })).toMatch(/decimals/);
  });
});

describe('gift card tender', () => {
  it('validates the code like the server (4–40 letters, digits, dashes)', () => {
    expect(giftCardCodeValid('GC-1234')).toBe(true);
    expect(giftCardCodeValid('abc')).toBe(false);
    expect(giftCardCodeValid('GC 1234')).toBe(false);
    expect(giftCardCodeValid('x'.repeat(41))).toBe(false);
  });

  it('defaults to min(balance left, remaining)', () => {
    expect(giftCardTenderDefault(50_000, 30_000)).toBe(30_000);
    expect(giftCardTenderDefault('20000', 30_000)).toBe(20_000);
    expect(giftCardTenderDefault(50_000, 30_000, 40_000)).toBe(10_000);
    expect(giftCardTenderDefault(10_000, 0)).toBe(0);
  });

  it('counts what tenders already draw from the same card (case-insensitive)', () => {
    const tenders = [{ method: 'gift_card', amount: 5_000, reference: 'GC-1' }, { method: 'cash', amount: 1_000 },
      { method: 'gift_card', amount: 2_000, reference: 'gc-1' }, { method: 'gift_card', amount: 9_000, reference: 'GC-2' }];
    expect(giftCardUsed(tenders, 'GC-1')).toBe(7_000);
  });

  it('caps a gift-card leg at the card balance', () => {
    expect(tenderLeg({ entered: 40_000, remaining: 30_000, method: 'gift_card', availableCredit: 12_000 })).toEqual({ amount: 12_000, raw: 12_000 });
    expect(tenderLeg({ entered: 5_000, remaining: 30_000, method: 'gift_card', availableCredit: 0 })).toBeNull();
  });
});

describe('no-receipt return', () => {
  const line = (over: Partial<NoReceiptLine> = {}): NoReceiptLine => ({
    key: 'p1:', productId: 'p1', name: 'Soap', quantity: 2, catalogPrice: 3_000, unitPrice: '', ...over,
  });

  it('prices each line at min(catalog, given)', () => {
    expect(noReceiptUnitPrice(line())).toBe(3_000);
    expect(noReceiptUnitPrice(line({ unitPrice: '2500' }))).toBe(2_500);
    expect(noReceiptUnitPrice(line({ unitPrice: '9000' }))).toBe(3_000);
    expect(noReceiptTotal([line(), line({ key: 'p2:', productId: 'p2', quantity: 1, unitPrice: '1000' })])).toBe(7_000);
  });

  it('merges a re-scanned product and keeps variants apart', () => {
    let ls = addNoReceiptLine([], { productId: 'p1', name: 'Soap', catalogPrice: 3_000 });
    ls = addNoReceiptLine(ls, { productId: 'p1', name: 'Soap', catalogPrice: 3_000 });
    ls = addNoReceiptLine(ls, { productId: 'p1', variantId: 'v1', name: 'Soap · big', catalogPrice: 5_000, quantity: 3 });
    expect(ls.map((l) => [l.key, l.quantity])).toEqual([['p1:', 2], ['p1:v1', 3]]);
  });

  it('sends unitPrice only when the cashier lowered it', () => {
    expect(noReceiptLinesPayload([line(), line({ key: 'x', variantId: 'v1', unitPrice: '2000' }), line({ key: 'y', unitPrice: '5000' })]))
      .toEqual([
        { productId: 'p1', quantity: 2 },
        { productId: 'p1', variantId: 'v1', quantity: 2, unitPrice: 2_000 },
        { productId: 'p1', quantity: 2 },
      ]);
  });

  it('follows retail.noReceiptReturns and mirrors the server refusals', () => {
    expect(noReceiptRefundOptions('off')).toEqual([]);
    expect(noReceiptRefundOptions(undefined)).toEqual([]);
    expect(noReceiptRefundOptions('store_credit')).toEqual(['store_credit']);
    expect(noReceiptRefundOptions('any')).toEqual(['cash', 'store_credit']);
    const base = { lines: [line()], reason: 'Damaged', refundTo: 'cash' as const, policy: 'any' };
    expect(noReceiptBlocker(base)).toBeNull();
    expect(noReceiptBlocker({ ...base, policy: 'off' })).toBe('No-receipt returns are turned off');
    expect(noReceiptBlocker({ ...base, policy: 'store_credit' })).toBe('No-receipt returns are refunded to store credit only');
    expect(noReceiptBlocker({ ...base, refundTo: 'store_credit' })).toBe('A refund to store credit needs a named customer');
    expect(noReceiptBlocker({ ...base, refundTo: 'store_credit', partnerId: 'c1' })).toBeNull();
    expect(noReceiptBlocker({ ...base, reason: ' ' })).toMatch(/reason/);
    expect(noReceiptBlocker({ ...base, lines: [] })).toMatch(/items/);
    expect(noReceiptBlocker({ ...base, lines: [line({ quantity: 0 })] })).toMatch(/quantity/);
  });
});

describe('fiscal operations', () => {
  it('offers retry while anything is not registered, resolve only for an unknown outcome', () => {
    expect(fiscalCanRetry([{ status: 'succeeded' }])).toBe(false);
    expect(fiscalCanRetry([{ status: 'succeeded' }, { status: 'failed' }])).toBe(true);
    expect(fiscalCanResolve({ status: 'review' })).toBe(true);
    expect(fiscalCanResolve({ status: 'unknown' })).toBe(true);
    expect(fiscalCanResolve({ status: 'failed' })).toBe(false);
    expect(fiscalCanResolve({ status: 'pending' })).toBe(false);
  });

  it('needs an FDN for "issued" and a note always', () => {
    expect(fiscalResolveBlocker('issued', '', 'checked portal')).toMatch(/FDN/);
    expect(fiscalResolveBlocker('issued', '123', '')).toMatch(/note/);
    expect(fiscalResolveBlocker('issued', '123', 'checked portal')).toBeNull();
    expect(fiscalResolveBlocker('not_received', '', 'not on portal')).toBeNull();
  });
});

describe('promotion offers', () => {
  it('labels buy X get Y and the classic kinds', () => {
    expect(promotionOfferLabel({ kind: 'buy_x_get_y', value: 0, buyQuantity: 2, freeQuantity: 1 })).toBe('Buy 2 get 1 free');
    expect(promotionOfferLabel({ kind: 'percent', value: '10' })).toBe('10% off');
  });

  it('sends both quantities and value 0 for buy X get Y', () => {
    const f = { name: 'B2G1', kind: 'buy_x_get_y', value: 10, buyQuantity: 2, freeQuantity: 1 };
    expect(promotionOfferBody(f)).toEqual({ kind: 'buy_x_get_y', value: 0, buyQuantity: 2, freeQuantity: 1 });
    expect(promotionOfferBody({ ...f, kind: 'percent' })).toEqual({ kind: 'percent', value: 10 });
    expect(promotionFormError(f)).toBeNull();
    expect(promotionFormError({ ...f, freeQuantity: 0 })).toMatch(/more than zero/);
    expect(promotionFormError({ ...f, name: '' })).toMatch(/name/);
  });
});
