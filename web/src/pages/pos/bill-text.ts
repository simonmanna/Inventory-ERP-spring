/**
 * The bill, the kitchen ticket and the receipt of a sale made without the server, as the till prints them by itself:
 * 44 columns of text on 80 mm paper. Pure, unit-tested.
 *
 * It carries the shop's own head and foot, the ones the server's receipts have (`GET /pos/settings` → `receipt`, kept on
 * the device). An item's name continues on the next row, the amount columns are as wide as the largest amount needs, and
 * the rows lead to the total, as on the server's receipt.
 */
import { ccyAmount, changeText } from '@/features/pos/till-currency';
import { dateAs, fromMinorUnits, toMinorUnits } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import type { ChangeLegInput, PaymentTender } from './types';

export const PAPER_COLUMNS = 44;
const W = PAPER_COLUMNS;
/** The narrowest item column: below it a name no longer reads. */
const MIN_ITEM = 12;

/** What stands at the head and the foot of the shop's receipts. */
export interface ShopHead {
  businessName?: string | null;
  /** Address, phone… one row each. */
  contact?: string[] | null;
  taxId?: string | null;
  footer?: string | null;
  /** The company's second currency on receipts, `rate` of its own money for one unit; absent: none is printed. */
  equivalent?: { currency: string; rate: number | string; decimals: number } | null;
}

export interface ReceiptLine {
  name: string;
  quantity: number;
  unitPrice: number;
  discountPercent: number;
  /** A discount given as an amount on the whole line. */
  discountAmount?: number;
  note?: string;
  /** Selected modifier names, e.g. ["Large", "Extra shot"]. Printed under the item. */
  modifiers?: string[];
  variantName?: string;
  accompanimentNames?: string[];
}

/** What was paid and given back. */
export interface BillPaid {
  /** `handed`: what was handed over in another currency ("USD 35"); `amount` is always in the company's. */
  tenders: Array<{ method: string; amount: number; handed?: string }>;
  /** Everything handed over: the cash, and what was paid in another way. */
  tendered: number;
  /** The change as it is given; `rounding` is what that is more (or less) than was due. */
  change: number;
  rounding?: number;
  /** The change in its currencies when part of it is in another one ("USD 5 + UGX 10,300"). */
  changeText?: string;
  /** The tip that came with the payment (ADR-S100): no part of the bill, nor of the change. */
  tip?: number;
  /** Sold on account: what the customer still owes. Without it the paper reads as if the goods were paid. */
  owed?: number;
}

/** A sale on account: nothing was paid. */
export const onAccount = (billed: number): BillPaid => ({ tenders: [], tendered: 0, change: 0, owed: billed });

/** What the till's own receipt says was paid, for a sale the server has not answered yet. */
export function billPaid(input: {
  tenders: PaymentTender[]; amountTendered?: number; change?: ChangeLegInput[]; changeValue?: number; changeGiven?: number;
  tip?: { amount: number };
}, billed: number): BillPaid {
  // ADR-S106: with another currency in the sale the cash handed over is on its tenders; its value is what was paid plus
  // the change due.
  const tendered = input.amountTendered ?? input.tenders.reduce((s, t) => s + (t.amount || 0), 0) + (input.changeValue ?? 0);
  const due = input.changeValue ?? Math.max(0, tendered - billed);
  const change = input.changeGiven ?? due;
  return {
    tenders: input.tenders.map((t) => ({
      method: t.method, amount: t.amount, ...(t.tenderCurrency ? { handed: ccyAmount(t.tenderAmount ?? 0, t.tenderCurrency, 6) } : {}),
    })),
    tendered, change,
    ...(Math.abs(change - due) > 1e-6 ? { rounding: Number((change - due).toFixed(6)) } : {}),
    // only a part in another currency has a rate
    ...(input.change?.some((l) => l.rateId) ? { changeText: changeText({ changeLines: input.change }, String) } : {}),
    ...(input.tip ? { tip: input.tip.amount } : {}),
  };
}

export interface BillInput {
  type: 'bill' | 'kot';
  shop: ShopHead;
  lines: ReceiptLine[];
  total: number;
  /** Rows under the head: receipt number, time, who served. */
  info?: string[];
  discountPercent?: number;
  /** The discount on the whole order. A line's own discount is on its line. */
  discountAmount?: number;
  /** Tax the bill adds to the prices (0 when the prices hold it). */
  tax?: number;
  /** What cash rounding added or took off. */
  rounding?: number;
  orderTypeLabel?: string;
  tableLabel?: string;
  customerName?: string;
  subtitle?: string;
  /** For additional bills: what was billed before, and the total of all. */
  previousSubtotal?: number;
  grandTotal?: number;
  /** ADR-S099: the bill's service charge (net of tax), printed as its own row. */
  serviceCharge?: { label: string; amount: number };
  paid?: BillPaid;
  /** The company's currency and its decimals. */
  currency: string;
  decimals: number;
  /** How a payment method is called. */
  methodLabel?: (method: string) => string;
}

/** Breaks at blanks; a word longer than the column is cut into pieces. Never empty. */
export function wrapText(text: string, width: number): string[] {
  const out: string[] = [];
  let row = '';
  for (const word of text.trim().split(/\s+/)) {
    let rest = word;
    if (row && row.length + 1 + rest.length > width) { out.push(row); row = ''; }
    while (rest.length > width) { out.push(rest.slice(0, width)); rest = rest.slice(width); }
    row = row ? `${row} ${rest}` : rest;
  }
  if (row || out.length === 0) out.push(row);
  return out;
}

const center = (s: string) => ' '.repeat(Math.max(0, Math.floor((W - s.length) / 2))) + s;
const two = (l: string, r: string) => l + ' '.repeat(Math.max(1, W - l.length - r.length)) + r;

/** A time on paper, the way the server prints it ("05 Dec 2026, 21:05"): in figures alone it reads as 5 December or 12 May. */
export const paperTime = (at: Date | string): string =>
  dateAs(at, { year: 'numeric', month: 'short', day: '2-digit', hour: '2-digit', minute: '2-digit' }, 'en-GB');

/** The rows of a receipt the till prints without the server: its number until the sale is posted, the time, who served. */
export function offlineReceiptInfo(number: string | undefined, servedBy: string | undefined, at: Date = new Date()): string[] {
  const time = paperTime(at);
  return [
    ...(number ? [`${tx('Receipt')}: ${number}`] : []),
    `${tx('Date')}: ${time}`,
    ...(servedBy ? [`${tx('Cashier')}: ${servedBy}`] : []),
  ];
}

/** What came off a line. */
export function lineDiscount(l: ReceiptLine): number {
  const gross = l.quantity * l.unitPrice;
  if (l.discountAmount != null && l.discountAmount > 0) return Math.min(gross, l.discountAmount);
  return gross * (Math.max(0, l.discountPercent || 0) / 100);
}

export function billText(p: BillInput): string {
  const out: string[] = [];
  const money = (n: number) => Number(n || 0).toLocaleString('en-US', { maximumFractionDigits: p.decimals });
  const amount = (n: number) => `${p.currency} ${money(n)}`.trim();
  // A percentage has decimals of its own: 3.3 % is not 3 %, also where the money has none.
  const percent = (n: number) => `${Number(n || 0).toLocaleString('en-US', { maximumFractionDigits: 2 })}%`;
  const middle = (s: string) => { for (const row of wrapText(s, W)) out.push(center(row)); };

  /** The total in the second currency, as the server's receipts print it under theirs. */
  const equivalent = (total: number) => {
    const e = p.shop.equivalent;
    const rate = Number(e?.rate);
    if (!e || !(rate > 0)) return;
    const value = Number(fromMinorUnits(toMinorUnits(total / rate, e.decimals), e.decimals));
    if (!value) return;
    const digits = { minimumFractionDigits: e.decimals, maximumFractionDigits: e.decimals };
    const at = rate.toLocaleString('en-US', { maximumSignificantDigits: 8 });
    out.push(two(`In ${e.currency} (at ${at})`, `${e.currency} ${value.toLocaleString('en-US', digits)}`));
  };

  out.push('='.repeat(W));
  if (p.shop.businessName?.trim()) middle(p.shop.businessName.trim().toUpperCase());
  for (const row of p.shop.contact ?? []) if (row?.trim()) middle(row);
  if (p.shop.taxId?.trim() && p.type === 'bill') middle(`TIN: ${p.shop.taxId.trim()}`);
  if (p.orderTypeLabel) middle(p.orderTypeLabel);
  if (p.tableLabel) middle(p.tableLabel);
  if (p.customerName) middle(`${tx('Customer')}: ${p.customerName}`);
  if (p.subtitle) middle(p.subtitle);
  if (p.type === 'kot') middle('** KITCHEN ORDER TICKET **');
  if (p.info?.length) {
    out.push('-'.repeat(W));
    for (const row of p.info) out.push(...wrapText(row, W));
  }
  out.push('-'.repeat(W));

  if (p.type === 'kot') {
    // Kitchen ticket: quantity + item + modifiers/notes, no prices.
    if (p.lines.length === 0) middle(tx('No items'));
    for (const it of p.lines) {
      const name = wrapText(it.name, W - 6);
      out.push(`${`x${it.quantity}`.padStart(4)}  ${name[0]}`);
      for (const more of name.slice(1)) out.push(`      ${more}`);
      if (it.variantName) out.push(`       ${it.variantName}`);
      if (it.accompanimentNames?.length) out.push(`       + ${it.accompanimentNames.join(', ')}`);
      if (it.modifiers?.length) out.push(`       + ${it.modifiers.join(', ')}`);
      if (it.note) out.push(`       Note: ${it.note}`);
    }
    out.push('-'.repeat(W));
    middle(tx('Prepare and serve with care'));
    return out.join('\n');
  }

  const widest = (min: number, values: string[]) => Math.max(min, ...values.map((v) => v.length));
  const qtyW = widest(3, p.lines.map((l) => String(l.quantity)));
  const priceW = widest(7, p.lines.map((l) => money(l.unitPrice)));
  const totalW = widest(5, p.lines.map((l) => money(l.unitPrice * l.quantity)));
  const itemW = Math.max(MIN_ITEM, W - qtyW - priceW - totalW - 3);
  out.push(`${'Item'.padEnd(itemW)} ${'Qty'.padStart(qtyW)} ${'Price'.padStart(priceW)} ${'Total'.padStart(totalW)}`);
  out.push('-'.repeat(W));
  if (p.lines.length === 0) middle(tx('No items'));
  let gross = 0;
  let offLines = 0;
  for (const it of p.lines) {
    const full = it.unitPrice * it.quantity;
    gross += full;
    const name = wrapText(it.name, itemW);
    out.push(`${name[0].padEnd(itemW)} ${String(it.quantity).padStart(qtyW)} ${money(it.unitPrice).padStart(priceW)} ${money(full).padStart(totalW)}`);
    out.push(...name.slice(1));
    if (it.variantName) out.push(`  ${it.variantName}`);
    if (it.accompanimentNames?.length) out.push(`  + ${it.accompanimentNames.join(', ')}`);
    if (it.modifiers?.length) out.push(`  + ${it.modifiers.join(', ')}`);
    const off = lineDiscount(it);
    offLines += off;
    if (off > 0) out.push(it.discountPercent > 0 && !it.discountAmount ? `  (discount ${percent(it.discountPercent)}: -${money(off)})` : `  (discount: -${money(off)})`);
    if (it.note) out.push(`  Note: ${it.note}`);
  }
  out.push('-'.repeat(W));
  out.push(two('Subtotal', amount(gross)));
  const offOrder = p.discountAmount || (gross - offLines) * (Math.max(0, p.discountPercent ?? 0) / 100);
  if (offLines + offOrder > 0) {
    const pct = p.discountPercent && p.discountPercent > 0 && offLines === 0 ? ` (${percent(p.discountPercent)})` : '';
    out.push(two(`Discount${pct}`, `-${amount(offLines + offOrder)}`));
  }
  if (p.serviceCharge && p.serviceCharge.amount > 0) out.push(two(p.serviceCharge.label, amount(p.serviceCharge.amount)));
  if (p.tax) out.push(two(tx('Tax'), amount(p.tax)));
  if (p.rounding) out.push(two(tx('Rounding'), amount(p.rounding)));
  if (p.subtitle && p.previousSubtotal != null && p.grandTotal != null) {
    out.push(two(tx('Previous Total'), amount(p.previousSubtotal)));
    out.push(two(tx('Additional Total'), amount(p.total)));
    out.push('='.repeat(W));
    out.push(two(tx('Grand Total Due'), amount(p.grandTotal)));
    equivalent(p.grandTotal);
  } else {
    out.push('='.repeat(W));
    out.push(two('TOTAL', amount(p.total)));
    equivalent(p.total);
  }
  if (p.paid && p.paid.tenders.length > 0) {
    const label = p.methodLabel ?? ((m: string) => m.replace(/_/g, ' '));
    for (const t of p.paid.tenders) out.push(two(`${tx('Paid')}: ${label(t.method)}${t.handed ? ` ${t.handed}` : ''}`, amount(t.amount)));
    const { change, rounding, tip, tendered } = p.paid;
    if (rounding || tendered > p.paid.tenders.reduce((s, t) => s + t.amount, 0) + 0.001) {
      out.push(two(tx('Cash tendered'), amount(tendered - p.paid.tenders.reduce((s, t) => s + (t.method === 'cash' ? 0 : t.amount), 0))));
    }
    if (rounding) out.push(two(tx('Rounding'), amount(rounding)));
    if (tip) out.push(two(tx('Tip'), amount(tip)));
    if (change > 0 || rounding) {
      out.push(two(tx('Change'), amount(change)));
      if (p.paid.changeText) out.push(`  ${p.paid.changeText}`);
    }
  }
  if (p.paid?.owed) out.push(two(tx('On credit, not paid yet'), amount(p.paid.owed)));
  out.push('-'.repeat(W));
  for (const row of (p.shop.footer?.trim() || tx('Thank you for your visit!')).split('\n')) middle(row);
  return out.join('\n');
}
