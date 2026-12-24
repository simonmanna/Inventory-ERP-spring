import type {
  EntryStatus, OldBalanceEvent, OldBalanceTotals, OpeningEntry, OpeningEntryLine, OpeningEntryStep, OpeningFinding, OpeningLineInput, OpeningMigration, OpeningPreview, VatStatus,
} from './api';
import { date, fromMinorUnits, toMinorUnits } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

/**
 * What somebody fills in about a customer's old balance (ADR-S108), and how it becomes the lines of an opening balance entry.
 * They say who owes whom; debit and credit are the server's business.
 */

export type OldBalanceKind = 'none' | 'debt' | 'advance';

export interface OldInvoiceRow {
  key: string;
  reference: string;
  oldDate: string;
  dueDate: string;
  amount: string;
}

export interface OpeningForm {
  kind: OldBalanceKind;
  amount: string;
  /** '' = the company's currency. */
  currencyCode: string;
  /** Blank = the rate table on the cut-off date. */
  exchangeRate: string;
  /** Old invoice number of a single amount; without one the amount is an old total. */
  reference: string;
  oldDate: string;
  dueDate: string;
  /** A note; with several old invoices it is about all of them. */
  description: string;
  /** The old invoices one by one instead of one amount. */
  byInvoice: boolean;
  invoices: OldInvoiceRow[];
  /** It comes on top of an old balance the customer has already. */
  addToExisting: boolean;
  /** Where the VAT of an advance stands; '' = not answered yet. VAT that was declared already comes with step 2c. */
  vat: Exclude<VatStatus, 'declared'> | '';
}

let rowKey = 0;
export const emptyInvoiceRow = (): OldInvoiceRow => ({ key: `r${(rowKey += 1)}`, reference: '', oldDate: '', dueDate: '', amount: '' });

export const emptyOpeningForm = (kind: OldBalanceKind = 'none'): OpeningForm => ({
  kind, amount: '', currencyCode: '', exchangeRate: '', reference: '', oldDate: '', dueDate: '', description: '', byInvoice: false,
  invoices: [emptyInvoiceRow()], addToExisting: false, vat: '',
});

const text = (v: string) => v.trim() || undefined;
const number = (v: string) => (v.trim() === '' || Number.isNaN(Number(v)) ? undefined : Number(v));

/** A row of the table somebody has started on. An untouched one is left out, wherever it stands. */
export const isFilled = (r: OldInvoiceRow) => [r.reference, r.oldDate, r.dueDate, r.amount].some((v) => v.trim() !== '');

/** The rows that are sent, in their order: line 1 of the answer is the first of them. */
export const sentInvoices = (f: OpeningForm) => f.invoices.filter(isFilled);

/** The lines of the entry. Empty when there is nothing to enter. */
export function openingLines(f: OpeningForm, partnerId?: string): OpeningLineInput[] {
  if (f.kind === 'none') return [];
  const shared = {
    partnerId,
    currencyCode: text(f.currencyCode),
    exchangeRate: f.currencyCode ? number(f.exchangeRate) : undefined,
    addToExisting: f.addToExisting || undefined,
  };
  if (f.kind === 'debt' && f.byInvoice) {
    return sentInvoices(f).map((r) => ({
      area: 'customer_debt', ...shared, amount: number(r.amount), reference: text(r.reference), oldDate: text(r.oldDate), dueDate: text(r.dueDate),
      description: text(f.description),
    }));
  }
  const line = { ...shared, amount: number(f.amount), reference: text(f.reference), oldDate: text(f.oldDate), description: text(f.description) };
  return f.kind === 'debt'
    ? [{ area: 'customer_debt', ...line, dueDate: text(f.dueDate) }]
    : [{ area: 'customer_advance', ...line, vat: f.vat ? { status: f.vat } : undefined }];
}

/** One entry takes this many old invoices (`OpeningBalanceEntryService.MAX_LINES`). */
const MAX_INVOICES = 100;

/** What has to be filled in or put right before the server can say what it would post; nothing when it can be asked. */
export function missingIn(f: OpeningForm): string | undefined {
  if (f.kind === 'none') return undefined;
  if (f.kind === 'debt' && f.byInvoice) {
    const rows = sentInvoices(f);
    if (rows.length === 0) return tx('Enter at least one old invoice.');
    if (!rows.every((r) => Number(r.amount) > 0)) return tx('Every old invoice needs an amount greater than zero.');
    if (rows.length > MAX_INVOICES) return tx('At most {{v1}} old invoices fit into one entry. Save these first, then enter the others.', { v1: MAX_INVOICES });
  } else if (!(Number(f.amount) > 0)) {
    return tx('Enter an amount greater than zero.');
  }
  if (f.currencyCode && f.exchangeRate.trim() !== '' && !(Number(f.exchangeRate) > 0)) return tx('The exchange rate must be greater than zero.');
  if (f.kind === 'advance' && !f.vat) return tx('Say whether the VAT on this advance was already declared.');
  return undefined;
}

/** Whether there is enough to ask the server what it would post. */
export const canPreview = (f: OpeningForm): boolean => f.kind !== 'none' && !missingIn(f);

/** The old invoices added up without rounding errors, as a decimal text. */
export function invoiceTotal(f: OpeningForm): string {
  return fromMinorUnits(sentInvoices(f).reduce((sum, r) => sum + toMinorUnits(r.amount), 0));
}

/** The first message about a field; `line` counts from 1 among the lines that were sent. */
export function findingFor(findings: OpeningFinding[] | undefined, line: number, ...fields: string[]): string | undefined {
  return findings?.find((f) => f.line === line && fields.includes(f.field))?.message;
}

/** Findings that belong to no field on the form: they are shown on their own. */
export function otherFindings(findings: OpeningFinding[] | undefined, shown: string[]): OpeningFinding[] {
  return (findings ?? []).filter((f) => !shown.includes(f.field));
}

const plain = (v: string | number | null | undefined) => (v == null ? '' : String(Number(v)));

/**
 * Whether the form of one customer can show everything an entry holds, so that correcting it there loses nothing. An entry
 * that came in another way (several customers, different notes on its invoices, VAT that was declared) is cancelled and
 * entered again instead.
 */
export function fitsForm(e: Pick<OpeningEntry, 'lines'>): boolean {
  const [first, ...more] = e.lines;
  if (!first || first.vat?.status === 'declared') return false;
  return more.every((l) => first.area === 'customer_debt' && l.area === first.area && l.partnerId === first.partnerId
    && l.currencyCode === first.currencyCode && Number(l.exchangeRate) === Number(first.exchangeRate) && l.addToExisting === first.addToExisting
    && (l.description ?? '') === (first.description ?? ''));
}

/** The form filled from an entry that is corrected. */
export function formOf(e: Pick<OpeningEntry, 'lines'>, baseCurrency: string): OpeningForm {
  const l = e.lines[0] as OpeningEntryLine;
  const form = emptyOpeningForm(l.area === 'customer_debt' ? 'debt' : 'advance');
  const foreign = l.currencyCode !== baseCurrency;
  const shared = {
    ...form, currencyCode: foreign ? l.currencyCode : '', exchangeRate: foreign ? plain(l.exchangeRate) : '',
    addToExisting: l.addToExisting, description: l.description ?? '',
  };
  if (e.lines.length > 1) {
    return {
      ...shared, byInvoice: true,
      invoices: e.lines.map((x) => ({
        ...emptyInvoiceRow(), reference: x.reference ?? '', oldDate: x.oldDate ?? '', dueDate: x.dueDate ?? '', amount: plain(x.amount),
      })),
    };
  }
  return {
    ...shared, amount: plain(l.amount), reference: l.reference ?? '', oldDate: l.oldDate ?? '', dueDate: l.dueDate ?? '',
    vat: !l.vat || l.vat.status === 'declared' ? '' : l.vat.status,
  };
}

/** What a step in the life of an old balance is called; `on` is the old invoice or receipt it is about. */
export function eventText(e: Pick<OldBalanceEvent, 'kind' | 'area' | 'reference' | 'oldNumber'>): { title: string; detail?: string } {
  const on = !e.oldNumber ? undefined : e.area === 'customer_debt' ? tx('Old invoice {{v1}}', { v1: e.oldNumber }) : tx('Old receipt {{v1}}', { v1: e.oldNumber });
  const ref = e.reference ?? undefined;
  const both = [ref, on].filter(Boolean).join(' · ') || undefined;
  switch (e.kind) {
    case 'opened':
      return { title: e.area === 'customer_debt' ? tx('Opening balance entered') : tx('Advance from the old books entered'), detail: both };
    case 'payment': return { title: tx('Payment received'), detail: both };
    case 'advance': return { title: tx('Paid from an advance'), detail: both };
    case 'credit_note': return { title: tx('Credit note'), detail: both };
    case 'debit_note': return { title: tx('Debit note'), detail: both };
    case 'used': return { title: tx('Advance used'), detail: ref && tx('for invoice {{v1}}', { v1: ref }) };
    case 'given_back': return { title: tx('Advance given back'), detail: ref && tx('from invoice {{v1}}', { v1: ref }) };
    case 'refunded': return { title: tx('Paid back to the customer'), detail: ref };
    default: return { title: tx('Opening balance reversed'), detail: both };
  }
}

/** The history with what was left after each step. Debts and advances are two accounts of the customer, so each has its own. */
export function withBalance(events: OldBalanceEvent[]): Array<OldBalanceEvent & { left: number }> {
  const left: Record<string, number> = {};
  return events.map((e) => {
    left[e.area] = (left[e.area] ?? 0) + toMinorUnits(e.amount);
    return { ...e, left: left[e.area] / 100 };
  });
}

/** An amount for a narrow tile: its line may break beside the currency, never inside the number. */
export function inTile(amount: string): string {
  return amount.replace(/([A-Z]{3})\u00a0/, '$1 ').replace(/\u00a0([A-Z]{3})/, ' $1');
}

/** "Overdue", "Settled", "Open": how an old debt stands. */
export function debtState(t: OldBalanceTotals): 'overdue' | 'open' | 'settled' {
  if (t.overdue && Number(t.overdue.amount) > 0) return 'overdue';
  return Number(t.left) > 0 ? 'open' : 'settled';
}

/** Said once when the entry is posted on another day than the cut-off date, because that day is closed. */
export function postingNote(p: Pick<OpeningPreview, 'cutOffDate' | 'postingDate' | 'canPostNow'>): string {
  if (!p.canPostNow || p.postingDate === p.cutOffDate) return '';
  return tx('The books of {{v1}} are closed, so it is posted on {{v2}}; reports still show it as an opening balance.', { v1: date(p.cutOffDate), v2: date(p.postingDate) });
}

/** The answers to "was the VAT already declared?". */
export const VAT_ANSWERS = (): Array<{ value: VatStatus; label: string; hint: string }> => [
  { value: 'not_declared', label: tx('No, not yet'), hint: tx('The next invoice carries the full VAT.') },
  { value: 'not_applicable', label: tx('VAT does not apply'), hint: tx('The advance is used without VAT.') },
  { value: 'declared', label: tx('Yes'), hint: tx('Not possible yet: a tax accountant has to approve how it is deducted. Choose “I don’t know” and decide later.') },
  { value: 'unknown', label: tx('I don’t know'), hint: tx('The advance cannot be used or paid back until somebody decides.') },
];

export const vatText = (v: VatStatus): string => ({
  not_declared: tx('VAT not declared yet'), not_applicable: tx('VAT does not apply'), declared: tx('VAT already declared'), unknown: tx('VAT to be decided'),
})[v];

export const statusText = (s: EntryStatus | 'waiting'): string => ({
  waiting: tx('Waiting for approval'), waiting_approval: tx('Waiting for approval'), returned: tx('Sent back'), posted: tx('Posted'), reversed: tx('Reversed'),
  cancelled: tx('Cancelled'),
})[s];

export const stepText = (what: OpeningEntryStep['what']): string => ({
  entered: tx('Entered'), corrected: tx('Corrected'), returned: tx('Sent back'), approved: tx('Approved and posted'), vat_decided: tx('VAT decided'),
  cancelled: tx('Cancelled'), reversed: tx('Reversed'),
})[what];

/** What became of an entry that was just saved. */
export function savedText(e: Pick<OpeningEntry, 'number' | 'status'>): string {
  return e.status === 'posted' ? tx('Opening balance {{v1}} is posted', { v1: e.number }) : tx('Opening balance {{v1}} is saved and waits for approval', { v1: e.number });
}

/** A saved line as it is sent, to ask what approving it would post. */
export function inputOf(l: OpeningEntryLine): OpeningLineInput {
  return {
    area: l.area, partnerId: l.partnerId, amount: Number(l.amount), currencyCode: l.currencyCode, exchangeRate: Number(l.exchangeRate),
    reference: l.reference ?? undefined, oldDate: l.oldDate ?? undefined, dueDate: l.dueDate ?? undefined, description: l.description ?? undefined,
    addToExisting: l.addToExisting, vat: l.vat ? { status: l.vat.status, taxId: l.vat.taxId ?? undefined, amount: l.vat.amount == null ? undefined : Number(l.vat.amount), invoiceNumber: l.vat.invoiceNumber ?? undefined, month: l.vat.month ?? undefined } : undefined,
  };
}

/** Why this user cannot approve a waiting entry now, or nothing. `today` is the company's day. */
export function approvalStop(e: Pick<OpeningEntry, 'cutOffDate' | 'makerIds' | 'approvalRequestId'>, m: Pick<OpeningMigration, 'enabled' | 'twoPersonRule'>,
  me: string | undefined, today: string): string | undefined {
  if (!m.enabled) return tx('Opening balances are switched off, so nothing can be posted.');
  if (today < e.cutOffDate) return tx('It can be posted from {{v1}} on.', { v1: date(e.cutOffDate) });
  if (m.twoPersonRule && !e.approvalRequestId && me && e.makerIds.includes(me)) return tx('You entered or corrected it, so somebody else has to approve it.');
  return undefined;
}
