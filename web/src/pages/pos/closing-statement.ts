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
  /** ADR-S106: the shift's drawers of other currencies, each in its own currency. */
  currencies?: ClosingStatementCurrency[];
}

export interface ClosingStatementCurrency {
  currency: string;
  openingFloat?: number | string | null;
  cashCollected?: number | string | null;
  changeGiven?: number | string | null;
  cashRefunds?: number | string | null;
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
      return {
        currency: String(c.currency),
        openingFloat: c.openingFloat,
        cashCollected: c.cashCollected,
        changeGiven: c.changeGiven,
        cashRefunds: c.cashRefunds,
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
  out.push(two('TOTAL SALES', cur(totals.salesTotal ?? 0)));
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
  if (Number(totals.payInsTotal ?? 0) > 0) out.push(two('Cash in', cur(totals.payInsTotal)));
  if (Number(totals.payOutsTotal ?? 0) > 0) out.push(two('Cash out', cur(totals.payOutsTotal)));
  out.push('-'.repeat(W));
  out.push(two(tx('Cash Expected'), cur(p.expected)));
  out.push(two(tx('Cash Counted'), cur(p.counted)));
  const diff = Number(p.difference ?? 0);
  out.push(two('Difference', (diff > 0 ? '+' : '') + cur(diff)));
  // ADR-S106: one block per drawer of another currency. Amounts are in that currency and never added to the cash above.
  for (const c of p.currencies ?? []) {
    const amt = (n: number | string | null | undefined) => `${c.currency} ${money(n)}`;
    out.push('-'.repeat(W));
    out.push(center(`${c.currency} DRAWER`));
    if (c.openingFloat != null) out.push(two(tx('Opening Float'), amt(c.openingFloat)));
    if (Number(c.cashCollected ?? 0) !== 0) out.push(two('Cash received', amt(c.cashCollected)));
    if (Number(c.changeGiven ?? 0) !== 0) out.push(two('Change given', '-' + amt(c.changeGiven)));
    if (Number(c.cashRefunds ?? 0) !== 0) out.push(two('Refunds', '-' + amt(c.cashRefunds)));
    if (c.expected != null) out.push(two(tx('Cash Expected'), amt(c.expected)));
    if (c.counted != null) {
      out.push(two(tx('Cash Counted'), amt(c.counted)));
      const d = Number(c.difference ?? 0);
      out.push(two('Difference', (d > 0 ? '+' : '') + amt(d)));
    } else {
      out.push(two(tx('Cash Counted'), '—'));
    }
  }
  out.push('-'.repeat(W));
  out.push(two('Printed', when(new Date().toISOString())));
  out.push(center(tx('Thank you!')));
  out.push('='.repeat(W));
  return out.join('\n');
}

export function buildClosingStatementHtml(p: ClosingStatementInput): string {
  const text = buildClosingStatementText(p);
  const esc = (s: string) =>
    s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  return `<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>Closing Statement</title>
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
