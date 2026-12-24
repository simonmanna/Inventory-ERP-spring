import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/api', () => ({ api: {} }));

import type { OldBalanceEvent, OpeningEntryLine } from './api';
import {
  approvalStop, canPreview, debtState, emptyInvoiceRow, emptyOpeningForm, eventText, findingFor, fitsForm, inTile, formOf, inputOf, invoiceTotal, missingIn, openingLines,
  otherFindings, postingNote, savedText, VAT_ANSWERS, withBalance, type OpeningForm,
} from './form';
import { date } from '@/lib/format';

const invoice = (reference: string, amount: string, more = {}) => ({ ...emptyInvoiceRow(), reference, amount, ...more });
const debt = (patch: Partial<OpeningForm> = {}): OpeningForm => ({ ...emptyOpeningForm('debt'), ...patch });
const advance = (patch: Partial<OpeningForm> = {}): OpeningForm => ({ ...emptyOpeningForm('advance'), ...patch });

const line: OpeningEntryLine = {
  id: 'l1', lineNumber: 1, area: 'customer_debt', status: 'waiting', partnerId: 'p1', partnerCode: 'C-1', partnerName: 'ABC Trading Ltd', amount: '1000000',
  currencyCode: 'UGX', exchangeRate: '1', baseAmount: '1000000', reference: 'OLD-001', oldDate: '2026-10-12', dueDate: '2026-11-11', description: null,
  addToExisting: false, vat: null, document: null, deposit: null, journalEntry: null, reversal: null,
};
const vat = { status: 'unknown' as const, taxId: null, amount: null, invoiceNumber: null, month: null, decidedAt: null };

describe('what is sent for an old balance', () => {
  it('sends nothing when there is no opening balance', () => {
    expect(openingLines(emptyOpeningForm())).toEqual([]);
    expect(canPreview(emptyOpeningForm())).toBe(false);
  });

  it('sends one line for a total, and leaves out what was not filled in', () => {
    expect(openingLines(debt({ amount: ' 2500000 ', dueDate: '2026-12-31' }), 'p1')).toEqual([
      { area: 'customer_debt', partnerId: 'p1', amount: 2500000, dueDate: '2026-12-31' },
    ]);
  });

  it('sends the old invoices one by one and skips empty rows', () => {
    const f = debt({
      byInvoice: true, amount: '99',
      invoices: [invoice('OLD-001', '1000000', { oldDate: '2026-10-12', dueDate: '2026-11-11' }), emptyInvoiceRow(), invoice('OLD-002', '750000'), invoice('OLD-003', '750000')],
    });
    expect(openingLines(f, 'p1').map((l) => [l.reference, l.amount, l.oldDate, l.dueDate])).toEqual([
      ['OLD-001', 1000000, '2026-10-12', '2026-11-11'], ['OLD-002', 750000, undefined, undefined], ['OLD-003', 750000, undefined, undefined],
    ]);
    expect(invoiceTotal(f)).toBe('2500000.00');
    expect(canPreview(f)).toBe(true);
  });

  it('asks the server only when every line has an amount', () => {
    expect(canPreview(debt({ byInvoice: true, invoices: [invoice('OLD-001', '10'), invoice('OLD-002', '')] }))).toBe(false);
    expect(canPreview(debt({ byInvoice: true }))).toBe(false);
    for (const amount of ['', '0', '-5', 'abc']) expect(canPreview(debt({ amount }))).toBe(false);
    expect(canPreview(debt({ amount: '0.5' }))).toBe(true);
  });

  it('says what is missing instead of a button that does nothing', () => {
    const rows = (n: number, amount = '1') => Array.from({ length: n }, (_, i) => invoice(`OLD-${i}`, amount));
    expect(missingIn(emptyOpeningForm())).toBeUndefined();
    expect(missingIn(debt())).toMatch(/amount greater than zero/);
    expect(missingIn(debt({ byInvoice: true }))).toMatch(/at least one/);
    expect(missingIn(debt({ byInvoice: true, invoices: [invoice('OLD-1', '5'), invoice('OLD-2', '')] })), 'a number without an amount').toMatch(/Every old invoice/);
    expect(missingIn(debt({ byInvoice: true, invoices: rows(100) }))).toBeUndefined();
    expect(missingIn(debt({ byInvoice: true, invoices: rows(101) }))).toMatch(/At most 100/);
    for (const exchangeRate of ['0', '-3700']) expect(missingIn(debt({ amount: '10', currencyCode: 'USD', exchangeRate })), exchangeRate).toMatch(/rate/);
    expect(missingIn(debt({ amount: '10', currencyCode: 'USD' })), 'the rate table').toBeUndefined();
    expect(missingIn(debt({ amount: '10', exchangeRate: '0' })), 'no foreign currency').toBeUndefined();
    expect(missingIn(advance({ amount: '10' }))).toMatch(/VAT/);
    expect(missingIn(advance({ amount: '10', vat: 'unknown' }))).toBeUndefined();
  });

  it('keeps the note when the old invoices are entered one by one', () => {
    const f = debt({ byInvoice: true, description: ' From the old ledger ', invoices: [invoice('OLD-001', '10'), invoice('OLD-002', '20')] });
    expect(openingLines(f, 'p1').map((l) => l.description)).toEqual(['From the old ledger', 'From the old ledger']);
  });

  it('wants to know about the VAT of an advance first', () => {
    expect(canPreview(advance({ amount: '1000000' }))).toBe(false);
    const f = advance({ amount: '1000000', vat: 'not_declared', dueDate: '2026-12-31' });
    expect(canPreview(f)).toBe(true);
    expect(openingLines(f)).toEqual([{ area: 'customer_advance', amount: 1000000, vat: { status: 'not_declared' } }]);
  });

  it('sends a rate only with a foreign currency', () => {
    expect(openingLines(debt({ amount: '10', exchangeRate: '3700' }))[0].exchangeRate).toBeUndefined();
    expect(openingLines(debt({ amount: '10', currencyCode: 'USD', exchangeRate: '3700' }))[0]).toMatchObject({ currencyCode: 'USD', exchangeRate: 3700 });
    expect(openingLines(debt({ amount: '10', currencyCode: 'USD' }))[0].exchangeRate).toBeUndefined();
  });

  it('adds cents up without rounding errors', () => {
    expect(invoiceTotal(debt({ invoices: [invoice('A', '0.1'), invoice('B', '0.2')] }))).toBe('0.30');
  });

  it('puts a finding into the row it is about, and shows the others on their own', () => {
    const findings = [{ line: 2, field: 'reference', message: 'Entered already' }, { line: 1, field: 'partnerId', message: 'Merged' }];
    expect(findingFor(findings, 2, 'reference')).toBe('Entered already');
    expect(findingFor(findings, 1, 'reference')).toBeUndefined();
    expect(findingFor(undefined, 1, 'amount')).toBeUndefined();
    expect(otherFindings(findings, ['reference'])).toEqual([findings[1]]);
  });
});

describe('an entry that is corrected', () => {
  it('comes back into the form as it was entered, one invoice or several', () => {
    const one = formOf({ lines: [{ ...line, amount: '1000000.00', description: 'Cement' }] }, 'UGX');
    expect(openingLines(one, 'p1')).toEqual([{
      area: 'customer_debt', partnerId: 'p1', amount: 1000000, reference: 'OLD-001', oldDate: '2026-10-12', dueDate: '2026-11-11', description: 'Cement',
    }]);
    const several = formOf({ lines: [line, { ...line, id: 'l2', lineNumber: 2, reference: 'OLD-002', amount: '750000', oldDate: null, dueDate: null }] }, 'UGX');
    expect(several.byInvoice).toBe(true);
    expect(openingLines(several, 'p1').map((l) => [l.reference, l.amount])).toEqual([['OLD-001', 1000000], ['OLD-002', 750000]]);
    const noted = formOf({ lines: [{ ...line, description: 'Cement' }, { ...line, id: 'l2', lineNumber: 2, reference: 'OLD-002', description: 'Cement' }] }, 'UGX');
    expect(openingLines(noted, 'p1').map((l) => l.description)).toEqual(['Cement', 'Cement']);
    const usd = formOf({ lines: [{ ...line, currencyCode: 'USD', exchangeRate: '3700.50000000', addToExisting: true }] }, 'UGX');
    expect(openingLines(usd, 'p1')[0]).toMatchObject({ currencyCode: 'USD', exchangeRate: 3700.5, addToExisting: true });
    expect(openingLines(formOf({ lines: [{ ...line, area: 'customer_advance', reference: null, oldDate: null, dueDate: null, vat }] }, 'UGX'), 'p1')[0].vat)
      .toEqual({ status: 'unknown' });
  });

  it('is corrected on the form only when the form can show all of it', () => {
    expect(fitsForm({ lines: [line] })).toBe(true);
    expect(fitsForm({ lines: [{ ...line, description: 'A note' }] })).toBe(true);
    expect(fitsForm({ lines: [line, { ...line, reference: 'OLD-002' }] })).toBe(true);
    expect(fitsForm({ lines: [{ ...line, description: 'A note' }, { ...line, description: 'A note' }] })).toBe(true);
    for (const other of [{ partnerId: 'p2' }, { area: 'customer_advance' as const }, { currencyCode: 'USD' }, { addToExisting: true }, { description: 'A note' }]) {
      expect(fitsForm({ lines: [line, { ...line, ...other }] }), JSON.stringify(other)).toBe(false);
    }
    expect(fitsForm({ lines: [{ ...line, area: 'customer_advance', vat: { ...vat, status: 'declared' } }] })).toBe(false);
    expect(fitsForm({ lines: [] })).toBe(false);
  });

  it('is shown to the approver with everything that was entered', () => {
    expect(inputOf({ ...line, vat: { ...vat, status: 'declared', taxId: 't1', amount: '152542', invoiceNumber: 'TI-44', month: '2026-11' } })).toEqual({
      area: 'customer_debt', partnerId: 'p1', amount: 1000000, currencyCode: 'UGX', exchangeRate: 1, reference: 'OLD-001', oldDate: '2026-10-12', dueDate: '2026-11-11',
      description: undefined, addToExisting: false, vat: { status: 'declared', taxId: 't1', amount: 152542, invoiceNumber: 'TI-44', month: '2026-11' },
    });
  });
});

describe('what became of an old balance', () => {
  const step = (kind: OldBalanceEvent['kind'], amount: string, more: Partial<OldBalanceEvent> = {}): OldBalanceEvent => ({
    at: '2026-12-01T00:00:00Z', kind, area: 'customer_debt', reference: 'OB-2026-00007-1', oldNumber: 'OLD-001', amount, ...more,
  });

  it('tells it without debit and credit', () => {
    expect(eventText(step('opened', '1000000'))).toEqual({ title: 'Opening balance entered', detail: 'OB-2026-00007-1 · Old invoice OLD-001' });
    expect(eventText(step('payment', '-750000', { reference: 'PAY-1' }))).toEqual({ title: 'Payment received', detail: 'PAY-1 · Old invoice OLD-001' });
    expect(eventText(step('advance', '-1', { reference: 'PAY-2', oldNumber: null }))).toEqual({ title: 'Paid from an advance', detail: 'PAY-2' });
    expect(eventText(step('used', '-1', { area: 'customer_advance', reference: 'INV-9' }))).toEqual({ title: 'Advance used', detail: 'for invoice INV-9' });
    expect(eventText(step('refunded', '-1', { reference: null }))).toEqual({ title: 'Paid back to the customer', detail: undefined });
    expect(eventText(step('opened', '1', { area: 'customer_advance', oldNumber: 'RCP-88' }))).toEqual({
      title: 'Advance from the old books entered', detail: 'OB-2026-00007-1 · Old receipt RCP-88',
    });
    const texts = (['opened', 'payment', 'advance', 'credit_note', 'used', 'refunded', 'given_back', 'reversed'] as const).map((k) => eventText(step(k, '1')).title);
    expect(new Set(texts).size).toBe(8);
    expect(texts.join(' ')).not.toMatch(/debit|journal/i);
    expect(eventText(step('debit_note', '50000', { reference: 'DBN-OUT-1' }))).toEqual({ title: 'Debit note', detail: 'DBN-OUT-1 · Old invoice OLD-001' });
  });

  it('says what was left after each step, for debts and advances apart', () => {
    const steps = withBalance([
      step('opened', '2500000'), step('opened', '300000.50', { area: 'customer_advance' }), step('payment', '-750000'), step('used', '-0.50', { area: 'customer_advance' }),
    ]);
    expect(steps.map((s) => s.left)).toEqual([2500000, 300000.5, 1750000, 300000]);
  });

  it('lets an amount break beside its currency and never inside the number', () => {
    expect(inTile('UGX\u00a035,125,000.00')).toBe('UGX 35,125,000.00');
    expect(inTile('35\u00a0125\u00a0000,00\u00a0UGX')).toBe('35\u00a0125\u00a0000,00 UGX');
    expect(inTile('3')).toBe('3');
  });

  it('knows an overdue debt from an open and a settled one', () => {
    const t = { count: 1, total: '10', waiting: 0 };
    expect(debtState({ ...t, left: '10', overdue: { amount: '10', days: 5 } })).toBe('overdue');
    expect(debtState({ ...t, left: '10' })).toBe('open');
    expect(debtState({ ...t, left: '0' })).toBe('settled');
  });
});

describe('posting', () => {
  it('explains another posting day, and nothing when it is the cut-off date', () => {
    expect(postingNote({ cutOffDate: '2026-12-01', postingDate: '2026-12-01', canPostNow: true })).toBe('');
    expect(postingNote({ cutOffDate: '2027-01-01', postingDate: '2026-12-24', canPostNow: false })).toBe('');
    const note = postingNote({ cutOffDate: '2026-12-01', postingDate: '2027-01-10', canPostNow: true });
    expect(note).toContain(date('2026-12-01'));
    expect(note).toContain(date('2027-01-10'));
  });

  it('never offers the VAT that was declared already, and offers "I don’t know"', () => {
    expect(VAT_ANSWERS().map((a) => a.value)).toEqual(['not_declared', 'not_applicable', 'declared', 'unknown']);
    expect(VAT_ANSWERS().find((a) => a.value === 'declared')?.hint).toMatch(/not possible yet/i);
  });

  it('says why somebody cannot approve', () => {
    const entry = { cutOffDate: '2026-12-01', makerIds: ['me'], approvalRequestId: null };
    const on = { enabled: true, twoPersonRule: false };
    expect(approvalStop(entry, on, 'me', '2026-12-01')).toBeUndefined();
    expect(approvalStop(entry, on, 'me', '2026-11-30')).toContain(date('2026-12-01'));
    expect(approvalStop(entry, { ...on, twoPersonRule: true }, 'me', '2026-12-24')).toMatch(/somebody else/);
    expect(approvalStop(entry, { ...on, twoPersonRule: true }, 'you', '2026-12-24')).toBeUndefined();
    expect(approvalStop({ ...entry, approvalRequestId: 'r1' }, { ...on, twoPersonRule: true }, 'me', '2026-12-24'), 'the workflow decides who').toBeUndefined();
    expect(approvalStop(entry, { ...on, enabled: false }, 'you', '2026-12-24')).toMatch(/switched off/);
  });

  it('names the entry after saving', () => {
    expect(savedText({ number: 'OB-2026-00007', status: 'posted' })).toBe('Opening balance OB-2026-00007 is posted');
    expect(savedText({ number: 'OB-2026-00007', status: 'waiting_approval' })).toContain('waits for approval');
  });
});
