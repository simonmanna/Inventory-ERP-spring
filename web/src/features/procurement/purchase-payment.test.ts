import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { PoLifecycle, PoPayable, PurchasePaymentAccount } from './api';

const get = vi.fn();
const permissions = new Set<string>();
vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));
vi.mock('@/lib/api', () => ({ api: { get } }));
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: { getState: () => ({ hasPermission: (p: string) => permissions.has(p) }) },
}));

const { orderPayment, payPageAfterReceipt, preselectedAccount } = await import('./api');

const payable = (paymentType: string, canPay: boolean) => get.mockResolvedValue({ data: { paymentType, canPay } });

describe('payPageAfterReceipt: receiving goods never pays the supplier, it leads to the payment', () => {
  beforeEach(() => {
    get.mockReset();
    permissions.clear();
    permissions.add('purchase_order:pay');
  });

  it('opens the Pay screen of an order that is paid on receipt', async () => {
    payable('cash', true);
    expect(await payPageAfterReceipt('po-1')).toBe('/procurement/purchase-orders/po-1/pay?received=1');
    expect(get).toHaveBeenCalledWith('/procurement/purchase-orders/po-1/payable');
  });

  it('leaves an order that is paid later alone', async () => {
    payable('credit', true);
    expect(await payPageAfterReceipt('po-1')).toBeNull();
  });

  it('does not open a payment when nothing is due', async () => {
    payable('cash', false);
    expect(await payPageAfterReceipt('po-1')).toBeNull();
  });

  it('asks nothing for a user who may not pay, or for a receipt without an order', async () => {
    permissions.clear();
    expect(await payPageAfterReceipt('po-1')).toBeNull();
    permissions.add('purchase_order:pay');
    expect(await payPageAfterReceipt(null)).toBeNull();
    expect(get).not.toHaveBeenCalled();
  });

  it('never turns a recorded receipt into an error', async () => {
    get.mockRejectedValue(new Error('offline'));
    expect(await payPageAfterReceipt('po-1')).toBeNull();
  });
});

describe('preselectedAccount: money never leaves an account nobody chose', () => {
  const wallet = (id: string, isDefault = false): PurchasePaymentAccount =>
    ({ id, code: id, name: id, accountType: 'mobile_money', isDefault });

  it('takes the default account', () => {
    expect(preselectedAccount([wallet('mtn'), wallet('airtel', true)])).toBe('airtel');
  });

  it('takes the only account', () => {
    expect(preselectedAccount([wallet('mtn')])).toBe('mtn');
  });

  it('leaves the choice open between several without a default, and with none', () => {
    expect(preselectedAccount([wallet('mtn'), wallet('airtel')])).toBe('');
    expect(preselectedAccount([])).toBe('');
  });
});

describe('orderPayment: an order is paid by a payment or a settled bill, never by receiving it', () => {
  const order = (over: object = {}) => ({ status: 'received', totalAmount: '320', totalPaid: '0', paymentStatus: 'not_paid', ...over });
  /** The server's figures of an order of 320, received in full, nothing billed or paid, unless stated. */
  const figures = (over: Partial<PoPayable> = {}) =>
    ({ received: '320', billed: '0', billOnly: '0', claimed: '0', paid: '0', appliedToBills: '0', remaining: '320', ...over }) as PoPayable;
  const bill = (status: string, amountResidual: string) => [{ status, amountResidual }] as PoLifecycle['bills'];

  it('leaves received goods unpaid', () => {
    expect(orderPayment(order(), figures(), [])).toEqual({ state: 'not_paid', due: 320, onBill: 0 });
  });

  it('counts the goods still to come before the order is complete', () => {
    const half = figures({ received: '160', paid: '160', remaining: '0' });
    expect(orderPayment(order({ status: 'partially_received', totalPaid: '160', paymentStatus: 'partial' }), half, []))
      .toEqual({ state: 'partial', due: 160, onBill: 0 });
  });

  it('follows the bill that took the goods over', () => {
    const billed = figures({ billed: '320', remaining: '0' });
    expect(orderPayment(order(), billed, bill('posted', '320')).state).toBe('on_bill');
    expect(orderPayment(order(), billed, bill('paid', '0')).state).toBe('paid');
    expect(orderPayment(order(), billed, bill('cancelled', '0')).state).toBe('on_bill');
    expect(orderPayment(order(), billed, undefined).state).toBe('on_bill');
  });

  it('keeps the unbilled rest due on the order', () => {
    expect(orderPayment(order(), figures({ billed: '100', remaining: '220' }), bill('paid', '0')))
      .toEqual({ state: 'not_paid', due: 220, onBill: 100 });
  });

  it('never calls services paid: no bill names them', () => {
    const service = figures({ received: '0', billOnly: '320', remaining: '0' });
    expect(orderPayment(order(), service, [])).toEqual({ state: 'on_bill', due: 0, onBill: 320 });
    expect(orderPayment(order(), service, bill('paid', '0')).state).toBe('on_bill');
  });

  it('takes what is due after a return or a short close from the server', () => {
    const returned = figures({ received: '200', remaining: '200' });
    expect(orderPayment(order(), returned, []).due).toBe(200);
    const settled = figures({ received: '200', paid: '200', remaining: '0' });
    expect(orderPayment(order({ status: 'closed', totalPaid: '200', paymentStatus: 'partial' }), settled, []))
      .toEqual({ state: 'paid', due: 0, onBill: 0 });
  });

  it('does not call an order paid when a claim settled it without a payment', () => {
    expect(orderPayment(order(), figures({ claimed: '320', remaining: '0' }), [])).toEqual({ state: 'not_paid', due: 0, onBill: 0 });
  });

  it('shows the order as recorded while the figures are missing', () => {
    expect(orderPayment(order({ totalPaid: '120', paymentStatus: 'partial' }))).toEqual({ state: 'partial', due: 200, onBill: 0 });
    expect(orderPayment(order({ totalPaid: '320', paymentStatus: 'paid' })).state).toBe('paid');
  });
});
