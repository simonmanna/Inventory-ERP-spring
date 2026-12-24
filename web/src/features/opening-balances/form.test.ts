import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/api', () => ({ api: {} }));

import type { OldBalanceEvent, OpeningAccount, OpeningEntryLine } from './api';
import {
  approvalStop, areaText, canPreview, debtState, emptyAccountRow, emptyInvoiceRow, emptyOpeningForm, entryAbout, entryParts, eventText, findingFor, fitsForm,
  formOf, formWords, inputOf, inTile, invoiceTotal, mayEnterAll, missingIn, openingLines, openKinds, otherFindings, postingNote, resultText, savedText, sortAccounts, VAT_ANSWERS, whoseOf,
  withAccount, withBalance, type AccountRow, type OpeningForm,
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

describe('suppliers', () => {
  const owed = (patch: Partial<OpeningForm> = {}): OpeningForm => ({ ...emptyOpeningForm('debt', 'supplier'), ...patch });

  it('enters old bills like old invoices, on the side of the supplier', () => {
    expect(openingLines(owed({ amount: '800000', reference: 'B-77' }), 's1')).toEqual([{ area: 'supplier_debt', partnerId: 's1', amount: 800000, reference: 'B-77' }]);
    const several = owed({ byInvoice: true, invoices: [invoice('B-1', '10'), invoice('B-2', '20', { dueDate: '2026-11-30' })] });
    expect(openingLines(several, 's1').map((l) => [l.area, l.reference, l.amount, l.dueDate])).toEqual([['supplier_debt', 'B-1', 10, undefined], ['supplier_debt', 'B-2', 20, '2026-11-30']]);
  });

  it('asks nothing about the VAT of an advance we paid', () => {
    const f: OpeningForm = { ...emptyOpeningForm('advance', 'supplier'), amount: '500000', vat: 'unknown' };
    expect(canPreview(f)).toBe(true);
    expect(openingLines(f, 's1')).toEqual([{ area: 'supplier_advance', partnerId: 's1', amount: 500000, vat: undefined }]);
  });

  it('speaks of bills, never of invoices or customers', () => {
    const words = Object.values(formWords('supplier')).flatMap((v) => (typeof v === 'string' ? [v] : typeof v === 'function' ? [v(100)] : Array.isArray(v) ? v : [v.label, v.hint]));
    expect(words.join(' ')).not.toMatch(/invoice|customer|receipt/i);
    expect(Object.keys(formWords('customer'))).toEqual(Object.keys(formWords('supplier')));
  });

  it('says what is missing in the words of a supplier', () => {
    const missing = (patch: Partial<OpeningForm>) => missingIn(owed(patch));
    expect(missing({ amount: '5' })).toBeUndefined();
    expect(missing({ byInvoice: true })).toBe('Enter at least one old bill.');
    expect(missing({ byInvoice: true, invoices: [invoice('B-1', '10'), invoice('B-2', '')] })).toBe('Every old bill needs an amount greater than zero.');
    expect(missing({ byInvoice: true, invoices: Array.from({ length: 101 }, (_, i) => invoice(`B-${i}`, '1')) })).toMatch(/^At most 100 old bills/);
  });

  it('comes back into the form when it is corrected', () => {
    const bill = { ...line, area: 'supplier_debt' as const, partnerId: 's1', partnerName: 'Owino Supplies' };
    expect(formOf({ lines: [bill] }, 'UGX')).toMatchObject({ whose: 'supplier', kind: 'debt', amount: '1000000' });
    expect(formOf({ lines: [{ ...bill, area: 'supplier_advance' }] }, 'UGX')).toMatchObject({ whose: 'supplier', kind: 'advance' });
    expect(fitsForm({ lines: [bill, { ...bill, reference: 'B-2' }] })).toBe(true);
    expect(fitsForm({ lines: [bill, { ...bill, area: 'supplier_advance' as const }] })).toBe(false);
    expect(fitsForm({ lines: [{ ...bill, area: 'supplier_advance' }, { ...bill, area: 'supplier_advance' }] })).toBe(false);
  });
});

describe('money and other accounts', () => {
  const account = (code: string, area: OpeningAccount['area'], more: Partial<OpeningAccount> = {}): OpeningAccount => ({
    id: `a${code}`, code, name: `Account ${code}`, area, side: 'debit', currencyCode: null, ...more,
  });
  const bank = account('1200', 'bank', { currencyCode: 'UGX' });
  const dollars = account('1210', 'bank', { currencyCode: 'USD' });
  const loan = account('2500', 'account', { side: 'credit' });
  const row = (a: OpeningAccount, amount: string, more: Partial<AccountRow> = {}): AccountRow => ({ ...withAccount(emptyAccountRow(), a, 'UGX'), amount, ...more });
  const form = (...accounts: AccountRow[]): OpeningForm => ({ ...emptyOpeningForm('none', 'account'), accounts });

  it('puts an account on its usual side and in the currency it is kept in', () => {
    expect(withAccount(emptyAccountRow(), loan, 'UGX')).toMatchObject({ side: 'credit', currencyCode: '' });
    expect(withAccount(emptyAccountRow(), dollars, 'UGX')).toMatchObject({ side: 'debit', currencyCode: 'USD' });
    expect(withAccount({ ...emptyAccountRow(), currencyCode: 'USD', exchangeRate: '3700' }, bank, 'UGX')).toMatchObject({ currencyCode: '', exchangeRate: '' });
  });

  it('sends one line for each account and leaves empty rows out', () => {
    expect(openingLines(form(row(bank, '10000000'), emptyAccountRow(), row(loan, '4000000', { reference: 'Loan 7' }), row(dollars, '100', { exchangeRate: '3700' })))).toEqual([
      { area: 'bank', accountId: 'a1200', side: 'debit', amount: 10000000 },
      { area: 'account', accountId: 'a2500', side: 'credit', amount: 4000000, reference: 'Loan 7' },
      { area: 'bank', accountId: 'a1210', side: 'debit', amount: 100, currencyCode: 'USD', exchangeRate: 3700 },
    ]);
  });

  it('asks the server only when every row has an account and an amount', () => {
    expect(canPreview(form(emptyAccountRow()))).toBe(false);
    expect(canPreview(form(row(bank, '5')))).toBe(true);
    expect(canPreview(form(row(bank, '')))).toBe(false);
    expect(canPreview(form(row(bank, '5'), { ...emptyAccountRow(), amount: '7' }))).toBe(false);
  });

  it('says what is missing in a row', () => {
    expect(missingIn(form(emptyAccountRow()))).toMatch(/Choose an account and enter/);
    expect(missingIn(form(row(bank, '5'), { ...emptyAccountRow(), amount: '7' }))).toMatch(/Choose the account/);
    expect(missingIn(form(row(bank, '5'), row(loan, '-1')))).toMatch(/greater than zero/);
    expect(missingIn(form(row(dollars, '5', { exchangeRate: '0' })))).toMatch(/exchange rate/);
    expect(missingIn(form(row(dollars, '5'), row(loan, '1')))).toBeUndefined();
  });

  it('comes back into the form when it is corrected, unless something would be lost', () => {
    const saved: OpeningEntryLine = {
      ...line, area: 'account', partnerId: null, partnerCode: null, partnerName: null, accountId: 'a2500', accountCode: '2500', accountName: 'Account 2500', side: 'credit',
      amount: '4000000.00', reference: 'Loan 7', oldDate: null, dueDate: null,
    };
    const lines = [saved, { ...saved, area: 'bank' as const, accountId: 'a1210', side: 'debit' as const, amount: '100', currencyCode: 'USD', exchangeRate: '3700.00000000', reference: null }];
    expect(fitsForm({ lines })).toBe(true);
    expect(openingLines(formOf({ lines }, 'UGX'))).toEqual([
      { area: 'account', accountId: 'a2500', side: 'credit', amount: 4000000, reference: 'Loan 7' },
      { area: 'bank', accountId: 'a1210', side: 'debit', amount: 100, currencyCode: 'USD', exchangeRate: 3700 },
    ]);
    for (const other of [{ description: 'A note' }, { oldDate: '2026-11-30' }, { addToExisting: true }]) {
      expect(fitsForm({ lines: [saved, { ...saved, ...other }] }), JSON.stringify(other)).toBe(false);
    }
    expect(fitsForm({ lines: [saved, line] }), 'a customer beside an account').toBe(false);
    expect(fitsForm({ lines: [line, saved] })).toBe(false);
  });

  it('lists money first, then taxes, then the rest', () => {
    const tax = account('2200', 'tax'); const till = account('1100', 'cash'); const deposit = account('1010', 'account');
    expect(sortAccounts([deposit, tax, dollars, till, bank]).map((a) => a.code)).toEqual(['1200', '1210', '1100', '2200', '1010']);
  });
});

describe('what an entry says about itself', () => {
  const none = { customerDebt: '0', customerAdvance: '0', supplierDebt: '0', supplierAdvance: '0', otherAssets: '0', otherLiabilities: '0' };
  const about = { ...none, partnerCount: 0, partnerName: null, accountCount: 0, accountName: null };

  it('names the parts it has, and only those', () => {
    expect(entryParts({ ...none, supplierDebt: '800000', otherAssets: '10000000.00' })).toEqual([
      { label: 'We owed suppliers', amount: 800000 }, { label: 'Money and other assets', amount: 10000000 },
    ]);
    const all = entryParts({ customerDebt: 1, customerAdvance: 2, supplierDebt: 3, supplierAdvance: 4, otherAssets: 5, otherLiabilities: 6 });
    expect(all.map((p) => p.amount)).toEqual([1, 2, 3, 4, 5, 6]);
    expect(new Set(all.map((p) => p.label)).size).toBe(6);
  });

  it('names one holder and counts several', () => {
    expect(entryAbout({ ...about, customerDebt: 1, partnerCount: 1, partnerName: 'ABC Trading Ltd' })).toBe('ABC Trading Ltd');
    expect(entryAbout({ ...about, customerDebt: 1, partnerCount: 3, partnerName: 'ABC Trading Ltd' })).toBe('3 customers');
    expect(entryAbout({ ...about, supplierDebt: 1, partnerCount: 2, partnerName: 'X' })).toBe('2 suppliers');
    expect(entryAbout({ ...about, supplierDebt: 1, customerAdvance: 1, partnerCount: 2, partnerName: 'X' })).toBe('2 customers and suppliers');
    expect(entryAbout({ ...about, otherAssets: 1, accountCount: 1, accountName: '1200 Bank', customerDebt: 1, partnerCount: 4 })).toBe('4 customers · 1200 Bank');
    expect(entryAbout({ ...about, otherAssets: 1, accountCount: 5, accountName: '1200 Bank' })).toBe('5 accounts');
    expect(entryAbout(about)).toBe('-');
  });

  it('knows whose balance a line is, and says it in plain words', () => {
    expect((['customer_debt', 'customer_advance', 'supplier_debt', 'supplier_advance', 'bank', 'cash', 'tax', 'account'] as const).map(whoseOf))
      .toEqual(['customer', 'customer', 'supplier', 'supplier', 'account', 'account', 'account', 'account']);
    expect(areaText({ area: 'tax', side: 'credit' })).toBe('We owe it');
    expect(areaText({ area: 'bank', side: 'debit' })).toBe('We have it');
    expect(areaText({ area: 'supplier_debt' })).toBe('We owe them');
  });

  it('offers suppliers and accounts only to people who may see them elsewhere, or who answer for the entries', () => {
    expect(openKinds(['opening_balance:create', 'invoice:read'])).toEqual(['customer']);
    expect(openKinds(['opening_balance:create', 'expense:read'])).toEqual(['customer', 'supplier']);
    expect(openKinds(['opening_balance:create', 'account:read'])).toEqual(['customer', 'account']);
    for (const p of ['approve', 'close', 'read']) expect(openKinds([`opening_balance:${p}`])).toEqual(['customer', 'supplier', 'account']);
  });

  it('offers to correct or cancel only what somebody may enter themselves', () => {
    const mixed = [{ area: 'customer_debt' as const }, { area: 'bank' as const }];
    expect(mayEnterAll([mixed[0]], ['opening_balance:create'])).toBe(true);
    expect(mayEnterAll(mixed, ['opening_balance:create'])).toBe(false);
    expect(mayEnterAll(mixed, ['opening_balance:create', 'account:read'])).toBe(true);
    expect(mayEnterAll(mixed, ['opening_balance:create', 'opening_balance:approve'])).toBe(true);
    expect(mayEnterAll(mixed, ['opening_balance:approve'])).toBe(false);
  });

  it('says what saving would do', () => {
    const totals = { customerDebt: 1, customerAdvance: 2, supplierDebt: 3, supplierAdvance: 4, assets: 500, liabilities: 70 };
    const p = { totals, currencyCode: 'UGX' };
    expect(resultText({ whose: 'supplier', kind: 'debt' }, p)).toMatch(/You will owe the supplier .*3.*not a new purchase/);
    expect(resultText({ whose: 'supplier', kind: 'advance' }, p)).toMatch(/holds .*4/);
    expect(resultText({ whose: 'customer', kind: 'debt' }, p)).toMatch(/customer will owe you .*1/);
    expect(resultText({ whose: 'account', kind: 'none' }, p)).toMatch(/500.*have.*70.*owe/);
    expect(resultText({ whose: 'account', kind: 'none' }, { ...p, totals: { ...totals, assets: 0 } })).not.toContain('500');
    expect(resultText({ whose: 'account', kind: 'none' }, { ...p, totals: { ...totals, liabilities: 0 } })).not.toMatch(/owe/);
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

  it('tells it from our side for a supplier', () => {
    const bill = (kind: OldBalanceEvent['kind'], reference: string | null, more: Partial<OldBalanceEvent> = {}) => eventText(step(kind, '-1', { area: 'supplier_debt', oldNumber: 'B-77', reference, ...more }));
    expect(bill('opened', 'OB-1')).toEqual({ title: 'Opening balance entered', detail: 'OB-1 · Old bill B-77' });
    expect(bill('payment', 'PAY-1').title).toBe('Payment made');
    expect(bill('debit_note', 'DN-1').title).toBe('Debit note');
    expect(bill('write_off', 'JE-1').title).toBe('Written off');
    expect(bill('used', 'BILL-9', { area: 'supplier_advance' })).toEqual({ title: 'Advance used', detail: 'for bill BILL-9' });
    expect(bill('given_back', 'BILL-9', { area: 'supplier_advance' }).detail).toBe('from bill BILL-9');
    expect(bill('opened', 'OB-2', { area: 'supplier_advance', oldNumber: 'PV-31' }).detail).toBe('OB-2 · Old payment PV-31');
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
