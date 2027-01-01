import { useAuthStore } from '@/stores/auth.store';
import { tx } from '@/lib/i18n/tx';
import { paperTime } from './bill-text';

/**
 * Cash Register Closing Statement Summary — previewed after a shift close.
 * Same 44-column monospace ticket the bill / KOT use: the HTML wraps it in the
 * 72mm paper for the on-screen preview, and the text is what
 * POST /pos/receipts/print-closing-statement sends to the thermal printer.
 */
const W = 44;

import { orgCur } from '@/features/pos/currency';
import { differenceKind } from '@/features/pos/currency-drawers';
const orgName = () => useAuthStore.getState().organization?.name ?? '';
// 'en-US' as on the receipts: a browser that writes Arabic digits would send the printer signs it cannot print.
const money = (n: number | string | null | undefined) => Number(n || 0).toLocaleString('en-US');
const cur = (n: number | string | null | undefined) => `${orgCur()} ${money(n)}`;

const center = (s: string) => {
  const pad = Math.max(0, Math.floor((W - s.length) / 2));
  return ' '.repeat(pad) + s;
};
const two = (l: string, r: string) => l + ' '.repeat(Math.max(1, W - l.length - r.length)) + r;
const methodLabel = (m: string) =>
  m.replace(/[_-]/g, ' ').replace(/\b\w/g, (c) => c.toUpperCase());

const when = (iso: string | null | undefined) => (iso ? paperTime(iso) : '—');

export interface ClosingStatementInput {
  openingFloat: number | string | null | undefined;
  openedAt?: string | null;
  closedAt?: string | null;
  registerName?: string | null;
  cashierName?: string | null;
  /** From the reconciliation / Z report: { salesTotal, saleCount, refundedTotal, payInsTotal, payOutsTotal, ... }. */
  totals?: Record<string, number | string | null | undefined>;
  /** Per-tender sales: [{ method, count, total }]. */
  byMethod?: Array<{ method: string; count: number; total: string | number }>;
  counted?: number | string | null;
  expected?: number | string | null;
  difference?: number | string | null;
  /** Why the drawer was over or short, as the cashier wrote it. */
  varianceReason?: string | null;
  /** ADR-S106: the shift's drawers of other currencies, each in its own currency. */
  currencies?: ClosingStatementCurrency[];
}

export interface ClosingStatementCurrency {
  currency: string;
  openingFloat?: number | string | null;
  cashCollected?: number | string | null;
  changeGiven?: number | string | null;
  cashRefunds?: number | string | null;
  /** Put in and taken out by hand, bank deposits and corrections included. */
  cashIn?: number | string | null;
  cashOut?: number | string | null;
  expected?: number | string | null;
  counted?: number | string | null;
  difference?: number | string | null;
}

/**
 * The drawers of other currencies for the statement: the frozen Z-report's block when there is one (it has the
 * movements), else what the close answered (expected, counted, difference).
 */
export function statementCurrencies(
  reportBlock: Array<Record<string, any>> | null | undefined,
  closeResult: Array<Record<string, any>> | null | undefined,
): ClosingStatementCurrency[] {
  const counted = new Map((closeResult ?? []).map((c) => [String(c.currency), c]));
  if (reportBlock && reportBlock.length > 0) {
    return reportBlock.map((c) => {
      const closed = counted.get(String(c.currency));
      const adjust = Number(c.adjustments ?? 0) || 0;
      return {
        currency: String(c.currency),
        openingFloat: c.openingFloat,
        cashCollected: c.cashCollected,
        changeGiven: c.changeGiven,
        cashRefunds: c.cashRefunds,
        cashIn: Number(c.payInsTotal ?? 0) + Math.max(adjust, 0),
        cashOut: Number(c.payOutsTotal ?? 0) + Math.max(-adjust, 0),
        expected: c.closingExpected ?? closed?.expected ?? c.expectedCash,
        counted: c.closingCounted ?? closed?.counted,
        difference: c.closingDifference ?? closed?.difference,
      };
    });
  }
  return (closeResult ?? []).map((c) => ({
    currency: String(c.currency), expected: c.expected, counted: c.counted, difference: c.difference,
  }));
}

/** The company's own drawer as a block like the others; null for a shift that took no other money. */
function ownDrawer(p: ClosingStatementInput): ClosingStatementCurrency | null {
  const n = (k: string) => Number(p.totals?.[k] ?? 0) || 0;
  const mixed = n('changeForOtherCurrencies') !== 0 || (p.currencies ?? []).some((c) => Number(c.cashCollected ?? 0) !== 0);
  if (!mixed || p.totals?.cashCollected == null) return null;
  return {
    currency: orgCur(), openingFloat: p.openingFloat, cashCollected: n('cashCollected'), changeGiven: n('changeForOtherCurrencies'),
    cashRefunds: n('cashRefunds'), cashIn: n('payInsTotal') + Math.max(n('adjustments'), 0),
    cashOut: n('payOutsTotal') + n('supplierPayouts') + Math.max(-n('adjustments'), 0),
    expected: p.expected, counted: p.counted, difference: p.difference,
  };
}

/** How the count ended: "Shortage" or "Overage" with the amount, or a difference of nothing. */
const outcome = (difference: number | string | null | undefined, amount: (n: number) => string): string => {
  const kind = differenceKind(difference);
  if (kind === null) return two('Difference', amount(0));
  return two(kind === 'shortage' ? tx('Shortage') : tx('Overage'), amount(Math.abs(Number(difference))));
};

export function buildClosingStatementText(p: ClosingStatementInput): string {
  const out: string[] = [];
  const totals = p.totals ?? {};

  out.push('='.repeat(W));
  if (orgName()) out.push(center(orgName().toUpperCase()));
  out.push(center('CASH REGISTER CLOSING'));
  out.push(center('STATEMENT SUMMARY'));
  out.push('-'.repeat(W));
  if (p.registerName) out.push(two('Register', p.registerName.slice(0, 30)));
  if (p.cashierName) out.push(two('Cashier', p.cashierName.slice(0, 30)));
  out.push(two('Opened', when(p.openedAt)));
  out.push(two('Closed', when(p.closedAt)));
  out.push('-'.repeat(W));
  out.push(two(tx('Opening Float'), cur(p.openingFloat)));
  out.push('-'.repeat(W));
  // null: the closed shift's figures could not be read and the last ones known were blanked (blind close)
  if (totals.salesTotal !== null) out.push(two('TOTAL SALES', cur(totals.salesTotal ?? 0)));
  if (totals.saleCount != null) out.push(two('Transactions', String(totals.saleCount)));
  if (Number(totals.refundedTotal ?? 0) > 0) {
    out.push(two('Refunds', '-' + cur(totals.refundedTotal)));
    out.push(two(tx('Net Sales'), cur(totals.netSalesAfterRefunds ?? totals.salesTotal ?? 0)));
  }
  out.push('-'.repeat(W));
  out.push(center('SALES BY PAYMENT MODE'));
  if (Number(totals.refundedTotal ?? 0) > 0) out.push(center('(refunds taken off)'));
  const modes = (p.byMethod ?? []).filter((m) => Number(m.total || 0) !== 0);
  if (!modes.length) out.push(center(tx('No sales recorded')));
  for (const m of modes) {
    out.push(two(methodLabel(m.method).slice(0, 30), cur(m.total)));
    if (m.count) out.push(`   ${m.count} transaction${m.count === 1 ? '' : 's'}`);
  }
  // With these the modes add up to the sales: what was sold on credit, and money that came in for earlier sales.
  if (Number(totals.unpaidTotal ?? 0) !== 0) out.push(two(tx('On credit, not paid yet'), cur(totals.unpaidTotal)));
  if (Number(totals.olderDebtsPaid ?? 0) !== 0) out.push(two(tx('Paid on older sales'), '-' + cur(totals.olderDebtsPaid)));
  // ADR-S106: one block per drawer, each in its own currency. The company's own gets one when other money was taken: not
  // all of the cash sales above is in it then, and its change for that money is in no other line.
  const own = ownDrawer(p);
  if (!own) {
    if (Number(totals.payInsTotal ?? 0) > 0) out.push(two('Cash in', cur(totals.payInsTotal)));
    if (Number(totals.payOutsTotal ?? 0) > 0) out.push(two('Cash out', cur(totals.payOutsTotal)));
    out.push('-'.repeat(W));
    out.push(two(tx('Cash Expected'), cur(p.expected)));
    out.push(two(tx('Cash Counted'), cur(p.counted)));
    out.push(outcome(p.difference, cur));
  }
  for (const c of [...(own ? [own] : []), ...(p.currencies ?? [])]) {
    const amt = (n: number | string | null | undefined) => `${c.currency} ${money(n)}`;
    out.push('-'.repeat(W));
    out.push(center(`${c.currency} DRAWER`));
    if (c.openingFloat != null) out.push(two(tx('Opening Float'), amt(c.openingFloat)));
    if (Number(c.cashCollected ?? 0) !== 0) out.push(two('Cash received', amt(c.cashCollected)));
    if (Number(c.changeGiven ?? 0) !== 0) out.push(two('Change given', '-' + amt(c.changeGiven)));
    if (Number(c.cashRefunds ?? 0) !== 0) out.push(two('Refunds', '-' + amt(c.cashRefunds)));
    if (Number(c.cashIn ?? 0) !== 0) out.push(two('Cash in', amt(c.cashIn)));
    if (Number(c.cashOut ?? 0) !== 0) out.push(two('Cash out', '-' + amt(c.cashOut)));
    if (c.expected != null) out.push(two(tx('Cash Expected'), amt(c.expected)));
    if (c.counted != null) {
      out.push(two(tx('Cash Counted'), amt(c.counted)));
      out.push(outcome(c.difference, amt));
    } else {
      out.push(two(tx('Cash Counted'), '—'));
    }
  }
  if (p.varianceReason?.trim()) out.push('-'.repeat(W), ...wrap(`${tx('Reason')}: ${p.varianceReason}`));
  out.push('-'.repeat(W));
  out.push(two('Printed', when(new Date().toISOString())));
  out.push(center(tx('Thank you!')));
  out.push('='.repeat(W));
  return out.join('\n');
}

/** A shift handed over in the middle of the day: who gave the till to whom, who approved it, and the cash that went along. */
export interface HandoverSlipInput {
  /** The shift that ended; the server prints the slip of a shift that is closed. */
  outgoingSessionId: string;
  registerName?: string | null;
  shiftOpenedAt?: string | null;
  handedOverAt?: string | null;
  outgoingCashierName?: string | null;
  incomingCashierName?: string | null;
  approvedByName?: string | null;
  openingFloat?: number | string | null;
  /** Left out where the count is blind: the cashier's copy then has only what was counted. */
  expected?: number | string | null;
  counted?: number | string | null;
  difference?: number | string | null;
  varianceReason?: string | null;
  carriedOpenOrders?: number | null;
  currencies?: Array<{ currency: string; expected?: number | string | null; counted?: number | string | null; difference?: number | string | null }>;
}

const plus = (n: number, amount: (v: number) => string) => (n > 0 ? '+' : '') + amount(n);
/** Words over as many rows as they need. */
const wrap = (s: string): string[] => s.trim().split(/\s+/).reduce<string[]>((rows, w) => {
  const last = rows[rows.length - 1];
  if (last != null && (last + ' ' + w).length <= W) rows[rows.length - 1] = last + ' ' + w;
  else rows.push(w.slice(0, W));
  return rows;
}, []);

export function buildHandoverSlipText(p: HandoverSlipInput): string {
  const name = (s: string | null | undefined) => (s || '—').slice(0, 26);
  const out: string[] = ['='.repeat(W)];
  if (orgName()) out.push(center(orgName().toUpperCase()));
  out.push(center(tx('SHIFT HANDOVER')));
  out.push('-'.repeat(W));
  if (p.registerName) out.push(two(tx('Register'), name(p.registerName)));
  if (p.shiftOpenedAt) out.push(two(tx('Shift opened'), when(p.shiftOpenedAt)));
  out.push(two(tx('Handed over'), when(p.handedOverAt)));
  out.push('-'.repeat(W));
  out.push(two(tx('Outgoing cashier'), name(p.outgoingCashierName)));
  out.push(two(tx('Incoming cashier'), name(p.incomingCashierName)));
  // A company may hand over without an approval: the paper then has no manager on it.
  if (p.approvedByName) out.push(two(tx('Approved by'), name(p.approvedByName)));
  out.push('-'.repeat(W));
  if (p.openingFloat != null) out.push(two(tx('Opening Float'), cur(p.openingFloat)));
  if (p.expected != null) out.push(two(tx('Cash Expected'), cur(p.expected)));
  out.push(two(tx('Cash Counted'), cur(p.counted)));
  if (p.difference != null) out.push(two(tx('Difference'), plus(Number(p.difference), cur)));
  for (const c of p.currencies ?? []) {
    const amt = (n: number | string | null | undefined) => `${c.currency} ${money(n)}`;
    if (c.expected != null) out.push(two(`${c.currency} ${tx('Expected')}`, amt(c.expected)));
    if (c.counted != null) out.push(two(`${c.currency} ${tx('Counted')}`, amt(c.counted)));
    if (c.difference != null) out.push(two(`${c.currency} ${tx('Difference')}`, plus(Number(c.difference), amt)));
  }
  if (p.varianceReason) out.push(...wrap(`${tx('Reason')}: ${p.varianceReason}`));
  out.push('-'.repeat(W));
  out.push(two(tx('Cash handed over'), cur(p.counted)));
  // Both cashiers sign for the money of other currencies too.
  for (const c of p.currencies ?? []) if (Number(c.counted ?? 0) !== 0) out.push(two('', `${c.currency} ${money(c.counted)}`));
  if (p.carriedOpenOrders) out.push(two(tx('Open orders handed over'), String(p.carriedOpenOrders)));
  out.push('-'.repeat(W));
  for (const who of [tx('Outgoing cashier'), tx('Incoming cashier'), ...(p.approvedByName ? [tx('Manager')] : [])]) out.push('', `${who}:`, '', '_'.repeat(W));
  out.push('', two(tx('Printed'), when(new Date().toISOString())));
  out.push('='.repeat(W));
  return out.join('\n');
}

export const buildClosingStatementHtml = (p: ClosingStatementInput): string => ticketHtml(buildClosingStatementText(p), 'Closing Statement');

/** The ticket on its 72 mm paper, for the preview and for printing through the browser. */
export function ticketHtml(text: string, title: string): string {
  const esc = (s: string) =>
    s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  return `<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>${esc(title)}</title>
<style>
  * { margin:0; padding:0; box-sizing:border-box; }
  html,body { margin:0; padding:0; width:72mm; height:auto; }
  body { font-family:'Courier New',Courier,monospace; font-size:10px; line-height:1.25; white-space:pre; padding:1mm 1mm 14mm; }
  @media print { @page { margin:0; size:72mm 297mm; } html,body { width:72mm; height:auto; } }
</style></head>
<body>${esc(text).replace(/\n/g, '<br>')}<script>
  window.onload = function () {
    var mm = Math.max(40, Math.ceil(document.body.scrollHeight * 25.4 / 96) + 4);
    var s = document.createElement('style');
    s.textContent = '@page { size:72mm ' + mm + 'mm; margin:0; }';
    document.head.appendChild(s);
  };
</script></body></html>`;
}
