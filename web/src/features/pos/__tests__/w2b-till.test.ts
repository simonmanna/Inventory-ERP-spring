/** POS readiness W2b: the till rules behind the payment dialog, shift close and the settlement notice. */
import { describe, expect, it, vi } from 'vitest';
import { QueryClient } from '@tanstack/react-query';

vi.mock('@/stores/auth.store', () => ({
  useAuthStore: { getState: () => ({ organization: (globalThis as any).__org ?? null }) },
}));

import { cashDenominations, denominationTotal, orgCur } from '../currency';
import {
  creditOwed, creditProblem, creditStatusKey, lastKnownCredit, overrideOffered, paymentErrorMessage, recoveredSale, referenceMissing,
} from '../payment-rules';
import { visibleCash } from '../session-reconciliation';
import { unsettledSummary } from '@/features/money/unsettled';

describe('till currency', () => {
  it('is the organisation currency and never a guessed one', () => {
    (globalThis as any).__org = { currencyCode: 'UGX' };
    expect(orgCur()).toBe('UGX');
    (globalThis as any).__org = null;
    expect(orgCur()).toBe('');
  });

  it('counts the notes of the currency, largest first', () => {
    expect(cashDenominations('UGX')).toEqual([50000, 20000, 10000, 5000, 2000, 1000, 500, 200, 100, 50]);
    expect(cashDenominations('kes')[0]).toBe(1000);
    expect(cashDenominations('USD')).toContain(0.25);
    // a currency without a list of its own: whole units when it has no cents, down to 0.01 otherwise
    expect(cashDenominations('JPY').every((f) => Number.isInteger(f))).toBe(true);
    expect(cashDenominations('ZAR')).toContain(0.01);
    for (const code of ['UGX', 'USD', 'ZAR', undefined]) {
      const faces = cashDenominations(code);
      expect([...faces].sort((a, b) => b - a)).toEqual(faces);
    }
  });

  it('sums a note-by-note count on the cent grid', () => {
    expect(denominationTotal([50000, 1000], { 50000: '2', 1000: '3' })).toBe(103000);
    expect(denominationTotal([0.1, 0.05], { 0.1: '3', 0.05: '1' })).toBe(0.35);
    expect(denominationTotal([100], { 100: 'x' })).toBe(0);
  });
});

describe('payment dialog rules', () => {
  it('shows the server reason, not the transport error', () => {
    const refused = { message: 'Request failed with status code 400', response: { status: 400, data: { message: 'Insufficient stock for Cola: on hand 1, requested 2.' } } };
    expect(paymentErrorMessage(refused, 'Payment failed')).toBe('Insufficient stock for Cola: on hand 1, requested 2.');
    expect(paymentErrorMessage({ message: 'Request failed with status code 500', response: { status: 500, data: {} } }, 'Payment failed')).toBe('Payment failed');
    // a refusal made at the till itself keeps its own words
    expect(paymentErrorMessage(new Error('A current server price quote is required before payment'), 'Payment failed'))
      .toBe('A current server price quote is required before payment');
    expect(paymentErrorMessage({ idempotency: { message: 'This payment is still being confirmed.' }, response: { status: 409, data: { message: 'x' } } }, 'f'))
      .toBe('This payment is still being confirmed.');
    expect(paymentErrorMessage(Object.assign(new Error('timeout of 30000ms exceeded'), { keptOnDevice: true }), 'Payment failed')).toMatch(/never booked twice/);
    // a server error after the payment was sent: it may be booked, and the next press asks for the same one
    const broken = { response: { status: 500, data: { message: 'Internal server error' } } };
    expect(paymentErrorMessage({ ...broken, operationKey: 'key-1' }, 'Payment failed')).toMatch(/may already be saved.*never booked twice/);
    expect(paymentErrorMessage(broken, 'Payment failed')).toBe('Internal server error');
    expect(paymentErrorMessage(null, 'Payment failed')).toBe('Payment failed');
  });

  it('requires the reference only for a method set up to need it', () => {
    expect(referenceMissing({ requiresReference: true }, '  ')).toBe(true);
    expect(referenceMissing({ requiresReference: true }, 'MTN-1')).toBe(false);
    expect(referenceMissing({ requiresReference: false }, '')).toBe(false);
    expect(referenceMissing(undefined, '')).toBe(false);
  });

  it('offers the override above the organisation tier, not a fixed 10 %', () => {
    expect(overrideOffered(8, 5)).toBe(true);
    expect(overrideOffered(12, 20)).toBe(false);
    expect(overrideOffered(20, 20)).toBe(false);
    expect(overrideOffered(11, undefined)).toBe(true);
    expect(overrideOffered(10, undefined)).toBe(false);
    expect(overrideOffered(1, 0)).toBe(true);
  });

  it('turns a recovered payment into a receipt to open', () => {
    expect(recoveredSale({ invoiceId: 'i1', invoiceNumber: 'INV-1', receiptHtml: '<p/>', change: 0 }))
      .toEqual({ invoiceId: 'i1', invoiceNumber: 'INV-1', receiptHtml: '<p/>' });
    expect(recoveredSale({ invoiceNumber: 'OFF-1' })).toBeNull();
    expect(recoveredSale(undefined)).toBeNull();
  });

  it('adds up what a customer owes on account', () => {
    expect(creditOwed([{ amountResidual: 1500 }, { amountResidual: '2500.5' }, { amountResidual: 0 }])).toEqual({ total: 4000.5, count: 2 });
    expect(creditOwed(undefined)).toEqual({ total: 0, count: 0 });
  });
});

describe('blind close and settlement notice', () => {
  it('reads a hidden cash figure as hidden, never as zero', () => {
    expect(visibleCash(null)).toBeNull();
    expect(visibleCash(undefined)).toBeNull();
    expect(visibleCash('0')).toBe(0);
    expect(visibleCash('12500.00')).toBe(12500);
  });

  it('sums what is still with the providers and names methods posted straight to the bank', () => {
    const s = unsettledSummary([
      { accountName: 'MTN wallet', balance: '120000.00' },
      { accountName: 'Card clearing', balance: 80000 },
      { accountName: 'Airtel wallet', balance: '0' },
      { accountName: 'Stanbic current', balance: '500000', directToBank: true },
    ]);
    expect(s).toEqual({ total: 200000, accounts: 2, directToBank: ['Stanbic current'] });
    expect(unsettledSummary(null)).toEqual({ total: 0, accounts: 0, directToBank: [] });
  });
});

describe('why a sale cannot go on account', () => {
  const money = (n: number) => `UGX ${n}`;
  const customer = { creditLimit: 0, available: null, creditHold: false };

  it('says a customer without a limit may not buy on account when the shop does not allow it', () => {
    expect(creditProblem({ ...customer, allowUnlimited: false }, 1000, money)).toContain('no credit limit');
    expect(creditProblem({ ...customer, allowUnlimited: true }, 1000, money)).toBeNull();
    expect(creditProblem(customer, 1000, money)).toBeNull(); // an older server does not say
  });

  it('counts the credit left, and a hold comes first', () => {
    const limited = { creditLimit: 5000, available: 900, creditHold: false, allowUnlimited: false };
    expect(creditProblem(limited, 1000, money)).toContain('UGX 900');
    expect(creditProblem(limited, 900, money)).toBeNull();
    expect(creditProblem({ ...limited, creditHold: true }, 100, money)).toContain('credit hold');
    expect(creditProblem(null, 100, money)).toBeNull();
  });

  it('remembers what was last read of a customer, for whichever sale, and nothing of another one', () => {
    const qc = new QueryClient();
    const standing = (available: number) => ({ creditLimit: 5000, available, creditHold: false });
    expect(lastKnownCredit(qc, 'ann')).toBeUndefined();
    qc.setQueryData(creditStatusKey('ann', 'sale-1'), standing(900), { updatedAt: 2000 });
    qc.setQueryData(creditStatusKey('ann'), standing(1500), { updatedAt: 1000 });
    qc.setQueryData(creditStatusKey('ben'), standing(10), { updatedAt: 3000 });
    expect(lastKnownCredit(qc, 'ann')).toEqual(standing(900));
    expect(lastKnownCredit(qc, 'cleo')).toBeUndefined();
  });
});
