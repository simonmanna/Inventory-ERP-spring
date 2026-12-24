import type {
  EntryStatus, OldBalanceEvent, OldBalanceTotals, OpeningAccount, OpeningArea, OpeningEntry, OpeningEntryLine, OpeningEntryRow, OpeningEntryStep,
  OpeningFinding, OpeningLineInput, OpeningMigration, OpeningPreview, OpeningSide, VatStatus,
} from './api';
import { PERMISSIONS } from '@erp/shared';
import { date, fromMinorUnits, money, toMinorUnits } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

/**
 * What somebody fills in about an old balance (ADR-S108), and how it becomes the lines of an opening balance entry.
 * They say who owes whom; debit and credit are the server's business.
 */

/** Whose old balance it is: a customer's, a supplier's, or one on an account of the company itself. */
export type OpeningWhose = 'customer' | 'supplier' | 'account';
export type OldBalanceKind = 'none' | 'debt' | 'advance';

export const whoseOf = (area: OpeningArea): OpeningWhose =>
  area === 'customer_debt' || area === 'customer_advance' ? 'customer' : area === 'supplier_debt' || area === 'supplier_advance' ? 'supplier' : 'account';

/**
 * Whose old balances somebody may see and enter, as on the server (`OpeningArea.openTo`). The right to enter them is also
 * given to people who look after customers only: suppliers and the company's own money are open to them here only if they may
 * see them elsewhere too.
 */
export function openKinds(permissions: string[]): OpeningWhose[] {
  const may = (...any: string[]) => any.some((p) => permissions.includes(p));
  const all = may(PERMISSIONS.openingBalance.approve, PERMISSIONS.openingBalance.close, PERMISSIONS.openingBalance.read);
  return ['customer', ...(all || may(PERMISSIONS.expense.read) ? ['supplier' as const] : []), ...(all || may(PERMISSIONS.account.read) ? ['account' as const] : [])];
}

/** Whether somebody may enter everything an entry holds, and so correct or cancel it. Whoever has to decide on it only reads it. */
export function mayEnterAll(lines: Array<{ area: OpeningArea }>, permissions: string[]): boolean {
  const kinds = openKinds(permissions);
  return permissions.includes(PERMISSIONS.openingBalance.create) && lines.every((l) => kinds.includes(whoseOf(l.area)));
}

const isDebt = (area: OpeningArea) => area === 'customer_debt' || area === 'supplier_debt';

export interface OldInvoiceRow {
  key: string;
  reference: string;
  oldDate: string;
  dueDate: string;
  amount: string;
}

/** What the company has or owes on one of its own accounts. */
export interface AccountRow {
  key: string;
  account: Pick<OpeningAccount, 'id' | 'code' | 'name' | 'area' | 'currencyCode'> | null;
  side: OpeningSide;
  amount: string;
  currencyCode: string;
  exchangeRate: string;
  /** Tells two balances of one account apart, such as two loans. */
  reference: string;
}

export interface OpeningForm {
  whose: OpeningWhose;
  /** Of a customer or supplier; an account has rows instead. */
  kind: OldBalanceKind;
  amount: string;
  /** '' = the company's currency. */
  currencyCode: string;
  /** Blank = the rate table on the cut-off date. */
  exchangeRate: string;
  /** Old invoice or bill number of a single amount; without one the amount is an old total. */
  reference: string;
  oldDate: string;
  dueDate: string;
  /** A note; with several old invoices it is about all of them. */
  description: string;
  /** The old invoices or bills one by one instead of one amount. */
  byInvoice: boolean;
  invoices: OldInvoiceRow[];
  accounts: AccountRow[];
  /** It comes on top of an old balance they have already. */
  addToExisting: boolean;
  /** Where the VAT of a customer's advance stands; '' = not answered yet. VAT that was declared already comes with step 2c. */
  vat: Exclude<VatStatus, 'declared'> | '';
}

let rowKey = 0;
export const emptyInvoiceRow = (): OldInvoiceRow => ({ key: `r${(rowKey += 1)}`, reference: '', oldDate: '', dueDate: '', amount: '' });

export const emptyAccountRow = (): AccountRow => ({
  key: `a${(rowKey += 1)}`, account: null, side: 'debit', amount: '', currencyCode: '', exchangeRate: '', reference: '',
});

export const emptyOpeningForm = (kind: OldBalanceKind = 'none', whose: OpeningWhose = 'customer'): OpeningForm => ({
  whose, kind, amount: '', currencyCode: '', exchangeRate: '', reference: '', oldDate: '', dueDate: '', description: '', byInvoice: false,
  invoices: [emptyInvoiceRow()], accounts: [emptyAccountRow()], addToExisting: false, vat: '',
});

const text = (v: string) => v.trim() || undefined;
const number = (v: string) => (v.trim() === '' || Number.isNaN(Number(v)) ? undefined : Number(v));

/** A row of the table somebody has started on. An untouched one is left out, wherever it stands. */
export const isFilled = (r: OldInvoiceRow) => [r.reference, r.oldDate, r.dueDate, r.amount].some((v) => v.trim() !== '');

/** The rows that are sent, in their order: line 1 of the answer is the first of them. */
export const sentInvoices = (f: OpeningForm) => f.invoices.filter(isFilled);
export const sentAccounts = (f: OpeningForm) => f.accounts.filter((r) => !!r.account || r.amount.trim() !== '' || r.reference.trim() !== '');

/** The row with another account: it stands on its usual side, and money is entered in the currency it is kept in. */
export const withAccount = (r: AccountRow, a: OpeningAccount | undefined, baseCurrency: string): AccountRow => ({
  ...r, account: a ?? null, side: a?.side ?? 'debit', currencyCode: a?.currencyCode && a.currencyCode !== baseCurrency ? a.currencyCode : '', exchangeRate: '',
});

/** The lines of the entry. Empty when there is nothing to enter. */
export function openingLines(f: OpeningForm, partnerId?: string): OpeningLineInput[] {
  if (f.whose === 'account') {
    return sentAccounts(f).map((r) => ({
      area: r.account?.area ?? 'account', accountId: r.account?.id, side: r.side, amount: number(r.amount), currencyCode: text(r.currencyCode),
      exchangeRate: r.currencyCode ? number(r.exchangeRate) : undefined, reference: text(r.reference), addToExisting: f.addToExisting || undefined,
    }));
  }
  if (f.kind === 'none') return [];
  const area: OpeningArea = `${f.whose}_${f.kind}`;
  const shared = {
    area,
    partnerId,
    currencyCode: text(f.currencyCode),
    exchangeRate: f.currencyCode ? number(f.exchangeRate) : undefined,
    addToExisting: f.addToExisting || undefined,
  };
  if (f.kind === 'debt' && f.byInvoice) {
    return sentInvoices(f).map((r) => ({
      ...shared, amount: number(r.amount), reference: text(r.reference), oldDate: text(r.oldDate), dueDate: text(r.dueDate),
      description: text(f.description),
    }));
  }
  const line = { ...shared, amount: number(f.amount), reference: text(f.reference), oldDate: text(f.oldDate), description: text(f.description) };
  return f.kind === 'debt'
    ? [{ ...line, dueDate: text(f.dueDate) }]
    : [{ ...line, vat: f.whose === 'customer' && f.vat ? { status: f.vat } : undefined }];
}

/** One entry takes this many old balances (`OpeningBalanceEntryService.MAX_LINES`). */
const MAX_LINES = 100;

const badRate = (r: { currencyCode: string; exchangeRate: string }) => !!r.currencyCode && r.exchangeRate.trim() !== '' && !(Number(r.exchangeRate) > 0);

/** What has to be filled in or put right before the server can say what it would post; nothing when it can be asked. */
export function missingIn(f: OpeningForm): string | undefined {
  if (f.whose === 'account') {
    const rows = sentAccounts(f);
    if (rows.length === 0) return tx('Choose an account and enter its amount.');
    if (!rows.every((r) => r.account)) return tx('Choose the account for every amount.');
    if (!rows.every((r) => Number(r.amount) > 0)) return tx('Every account needs an amount greater than zero.');
    return rows.some(badRate) ? tx('The exchange rate must be greater than zero.') : undefined;
  }
  if (f.kind === 'none') return undefined;
  if (f.kind === 'debt' && f.byInvoice) {
    const rows = sentInvoices(f);
    const w = formWords(f.whose);
    if (rows.length === 0) return w.needsOne;
    if (!rows.every((r) => Number(r.amount) > 0)) return w.needsAmounts;
    if (rows.length > MAX_LINES) return w.tooMany(MAX_LINES);
  } else if (!(Number(f.amount) > 0)) {
    return tx('Enter an amount greater than zero.');
  }
  if (badRate(f)) return tx('The exchange rate must be greater than zero.');
  if (f.whose === 'customer' && f.kind === 'advance' && !f.vat) return tx('Say whether the VAT on this advance was already declared.');
  return undefined;
}

/** Whether there is enough to ask the server what it would post. */
export const canPreview = (f: OpeningForm): boolean => (f.whose === 'account' || f.kind !== 'none') && !missingIn(f);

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
 * Whether the form of one customer, one supplier or the accounts can show everything an entry holds, so that correcting it
 * there loses nothing. An entry that came in another way (several customers, different notes on its invoices, VAT that was
 * declared) is cancelled and entered again instead.
 */
export function fitsForm(e: Pick<OpeningEntry, 'lines'>): boolean {
  const [first, ...more] = e.lines;
  if (!first || first.vat?.status === 'declared') return false;
  if (first.accountId) {
    return e.lines.every((l) => !!l.accountId && !l.description && !l.oldDate && !l.dueDate && l.addToExisting === first.addToExisting);
  }
  return more.every((l) => isDebt(first.area) && l.area === first.area && l.partnerId === first.partnerId
    && l.currencyCode === first.currencyCode && Number(l.exchangeRate) === Number(first.exchangeRate) && l.addToExisting === first.addToExisting
    && (l.description ?? '') === (first.description ?? ''));
}

/** The form filled from an entry that is corrected. */
export function formOf(e: Pick<OpeningEntry, 'lines'>, baseCurrency: string): OpeningForm {
  const l = e.lines[0] as OpeningEntryLine;
  const whose = whoseOf(l.area);
  if (whose === 'account') {
    return {
      ...emptyOpeningForm('none', whose), addToExisting: l.addToExisting,
      accounts: e.lines.map((x) => {
        const foreign = x.currencyCode !== baseCurrency;
        return {
          ...emptyAccountRow(), side: x.side ?? 'debit', amount: plain(x.amount), currencyCode: foreign ? x.currencyCode : '',
          exchangeRate: foreign ? plain(x.exchangeRate) : '', reference: x.reference ?? '',
          account: { id: x.accountId ?? '', code: x.accountCode ?? '', name: x.accountName ?? '', area: x.area, currencyCode: null },
        };
      }),
    };
  }
  const form = emptyOpeningForm(isDebt(l.area) ? 'debt' : 'advance', whose);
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

/** The number an old balance had in the old books, by what it was there. */
function oldNumberText(area: OldBalanceEvent['area'], v1: string): string {
  switch (area) {
    case 'customer_debt': return tx('Old invoice {{v1}}', { v1 });
    case 'customer_advance': return tx('Old receipt {{v1}}', { v1 });
    case 'supplier_debt': return tx('Old bill {{v1}}', { v1 });
    default: return tx('Old payment {{v1}}', { v1 });
  }
}

/** What a step in the life of an old balance is called, with the old number it is about. */
export function eventText(e: Pick<OldBalanceEvent, 'kind' | 'area' | 'reference' | 'oldNumber'>): { title: string; detail?: string } {
  const theirs = whoseOf(e.area) === 'customer';
  const on = e.oldNumber ? oldNumberText(e.area, e.oldNumber) : undefined;
  const ref = e.reference ?? undefined;
  const both = [ref, on].filter(Boolean).join(' · ') || undefined;
  switch (e.kind) {
    case 'opened':
      return { title: isDebt(e.area) ? tx('Opening balance entered') : tx('Advance from the old books entered'), detail: both };
    case 'payment': return { title: theirs ? tx('Payment received') : tx('Payment made'), detail: both };
    case 'advance': return { title: tx('Paid from an advance'), detail: both };
    case 'credit_note': return { title: tx('Credit note'), detail: both };
    case 'debit_note': return { title: tx('Debit note'), detail: both };
    case 'write_off': return { title: tx('Written off'), detail: both };
    case 'used': return { title: tx('Advance used'), detail: ref && (theirs ? tx('for invoice {{v1}}', { v1: ref }) : tx('for bill {{v1}}', { v1: ref })) };
    case 'given_back': return { title: tx('Advance given back'), detail: ref && (theirs ? tx('from invoice {{v1}}', { v1: ref }) : tx('from bill {{v1}}', { v1: ref })) };
    case 'refunded': return { title: tx('Paid back to the customer'), detail: ref };
    default: return { title: tx('Opening balance reversed'), detail: both };
  }
}

/** The history with what was left after each step. Debts and advances are two accounts of theirs, so each has its own. */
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
    area: l.area, partnerId: l.partnerId ?? undefined, accountId: l.accountId, side: l.side, amount: Number(l.amount), currencyCode: l.currencyCode, exchangeRate: Number(l.exchangeRate),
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

/** What a line of an entry says about its customer, supplier or account. */
export function areaText(l: Pick<OpeningEntryLine, 'area' | 'side'>): string {
  switch (l.area) {
    case 'customer_debt': return tx('Owes us');
    case 'customer_advance': return tx('Paid in advance');
    case 'supplier_debt': return tx('We owe them');
    case 'supplier_advance': return tx('We paid in advance');
    default: return l.side === 'credit' ? tx('We owe it') : tx('We have it');
  }
}

/** What kind of account it is, for the list to choose from. */
export const accountKind = (area: OpeningArea): string =>
  area === 'bank' ? tx('Bank') : area === 'cash' ? tx('Cash') : area === 'tax' ? tx('Tax') : tx('Other account');

const ACCOUNT_ORDER: OpeningArea[] = ['bank', 'cash', 'tax', 'account'];

/** Money first, then taxes, then the rest; within each by code. */
export const sortAccounts = (all: OpeningAccount[]): OpeningAccount[] =>
  [...all].sort((a, b) => ACCOUNT_ORDER.indexOf(a.area) - ACCOUNT_ORDER.indexOf(b.area) || a.code.localeCompare(b.code));

type EntryTotals = Pick<OpeningEntryRow, 'customerDebt' | 'customerAdvance' | 'supplierDebt' | 'supplierAdvance' | 'otherAssets' | 'otherLiabilities'>;

/** What an entry brings over, part by part and in plain words. */
export function entryParts(e: EntryTotals): Array<{ label: string; amount: number }> {
  return [
    { label: tx('Customers owed us'), amount: Number(e.customerDebt) },
    { label: tx('Customers had paid in advance'), amount: Number(e.customerAdvance) },
    { label: tx('We owed suppliers'), amount: Number(e.supplierDebt) },
    { label: tx('We had paid suppliers in advance'), amount: Number(e.supplierAdvance) },
    { label: tx('Money and other assets'), amount: Number(e.otherAssets) },
    { label: tx('Other debts'), amount: Number(e.otherLiabilities) },
  ].filter((p) => p.amount !== 0);
}

/** Who or what an entry is about: its one customer, supplier or account by name, several by their number. */
export function entryAbout(e: EntryTotals & Pick<OpeningEntryRow, 'partnerCount' | 'partnerName' | 'accountCount' | 'accountName'>): string {
  const customers = Number(e.customerDebt) + Number(e.customerAdvance) > 0;
  const suppliers = Number(e.supplierDebt) + Number(e.supplierAdvance) > 0;
  const partners = e.partnerCount <= 1 ? e.partnerName
    : customers && suppliers ? tx('{{v1}} customers and suppliers', { v1: e.partnerCount })
      : suppliers ? tx('{{v1}} suppliers', { v1: e.partnerCount }) : tx('{{v1}} customers', { v1: e.partnerCount });
  const accounts = e.accountCount <= 1 ? e.accountName : tx('{{v1}} accounts', { v1: e.accountCount });
  return [partners, accounts].filter(Boolean).join(' · ') || '-';
}

/** What saving would do, in one sentence. */
export function resultText(f: Pick<OpeningForm, 'whose' | 'kind'>, p: Pick<OpeningPreview, 'totals' | 'currencyCode'>): string {
  const shown = (v: string | number) => money(v, p.currencyCode);
  if (f.whose === 'account') {
    const have = Number(p.totals.assets);
    const owe = Number(p.totals.liabilities);
    if (have > 0 && owe > 0) return tx('{{v1}} is added to what you have, and {{v2}} to what you owe.', { v1: shown(have), v2: shown(owe) });
    return have > 0 ? tx('{{v1}} is added to what you have.', { v1: shown(have) }) : tx('{{v1}} is added to what you owe.', { v1: shown(owe) });
  }
  if (f.whose === 'supplier') {
    return f.kind === 'debt'
      ? tx('You will owe the supplier {{v1}}. It is not a new purchase and does not change this month’s costs.', { v1: shown(p.totals.supplierDebt) })
      : tx('The supplier holds {{v1}} for you. To use it for a bill, open it under Supplier Payments and choose Allocate advance.', { v1: shown(p.totals.supplierAdvance) });
  }
  return f.kind === 'debt'
    ? tx('The customer will owe you {{v1}}. It is not a new sale and does not change this month’s income.', { v1: shown(p.totals.customerDebt) })
    : tx('You will hold {{v1}} for the customer. To use it for an invoice, open Customer Deposits and choose Apply.', { v1: shown(p.totals.customerAdvance) });
}

/** The words of the form for a customer and for a supplier. */
export function formWords(whose: 'customer' | 'supplier') {
  return whose === 'customer' ? {
    ask: tx('Did this customer owe you money, or had they paid in advance, before you started here?'),
    debt: { label: tx('Owes my business'), hint: tx('Invoices from the old books that are not paid yet') },
    advance: { label: tx('Paid in advance'), hint: tx('Money we hold for future invoices') },
    amountOfDebt: tx('Amount the customer owes'),
    amountOfAdvance: tx('Amount the customer has paid'),
    withoutDueDate: tx('Without a due date this debt never counts as overdue.'),
    number: tx('Old invoice number (optional)'),
    numberOfAdvance: tx('Old receipt number (optional)'),
    emptyNumber: tx('Leave it empty when the amount is the total of several invoices.'),
    day: tx('Date of the old invoice (optional)'),
    oneByOne: tx('Enter the old invoices one by one'),
    whyOneByOne: tx('So a payment can be matched to the invoice it is for.'),
    columns: [tx('Old invoice number'), tx('Invoice date'), tx('Due date'), tx('Amount')],
    add: tx('Add invoice'),
    needsOne: tx('Enter at least one old invoice.'),
    needsAmounts: tx('Every old invoice needs an amount greater than zero.'),
    tooMany: (most: number) => tx('At most {{v1}} old invoices fit into one entry. Save these first, then enter the others.', { v1: most }),
    noCutOff: tx('To enter what customers owed before you started here, set the cut-off date first.'),
  } : {
    ask: tx('Did you owe this supplier money, or had you paid them in advance, before you started here?'),
    debt: { label: tx('We owe them'), hint: tx('Bills from the old books that are not paid yet') },
    advance: { label: tx('We paid in advance'), hint: tx('Money they hold for our future bills') },
    amountOfDebt: tx('Amount we owe'),
    amountOfAdvance: tx('Amount we have paid'),
    withoutDueDate: tx('Without a due date this bill never counts as overdue.'),
    number: tx('Old bill number (optional)'),
    numberOfAdvance: tx('Old payment number (optional)'),
    emptyNumber: tx('Leave it empty when the amount is the total of several bills.'),
    day: tx('Date of the old bill (optional)'),
    oneByOne: tx('Enter the old bills one by one'),
    whyOneByOne: tx('So a payment can be matched to the bill it is for.'),
    columns: [tx('Old bill number'), tx('Bill date'), tx('Due date'), tx('Amount')],
    add: tx('Add bill'),
    needsOne: tx('Enter at least one old bill.'),
    needsAmounts: tx('Every old bill needs an amount greater than zero.'),
    tooMany: (most: number) => tx('At most {{v1}} old bills fit into one entry. Save these first, then enter the others.', { v1: most }),
    noCutOff: tx('To enter what you owed suppliers before you started here, set the cut-off date first.'),
  };
}
