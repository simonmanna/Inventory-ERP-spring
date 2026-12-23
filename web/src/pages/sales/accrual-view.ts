import type { ReportParams, ReportResult, ReportRow } from '@/features/sales/report-center-api';
import { companyClock, localDay } from '@/lib/dates';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { monthName } from './reports/report-format';
import { col, localReport, sumOf, wants } from './reports/local-report';

/** Unbilled revenue accruals (ADR-S094 C7b) as the server sends them. */
export interface AccrualLine {
  orderId: string; number: string; partnerId: string | null; partnerName: string | null; branchId: string | null; branchName: string | null; orderLineId: string; description: string | null; productName?: string | null;
  qtyDispatched: number; qtyReturned: number; qtyWrittenOff: number; qtyInvoiced: number; qtyNotBillable: number; quantity: number; currencyCode: string | null; exchangeRate: number; amount: number;
}
export interface Preview {
  periodEnd: string; reverseOn: string; currencyCode: string; amount: number; lineCount: number; lines: AccrualLine[]; problems: Array<{ orderId: string; number: string; message: string }>;
  existing: { id: string; number: string; amount: number } | null;
}
export interface Accrual {
  id: string; number: string; periodEnd: string; reverseOn: string; status: 'posted' | 'cancelled'; currencyCode: string | null; amount: number; lineCount: number;
  entryNumber: string | null; reversalEntryNumber: string | null; notes: string | null; createdAt: string; createdByName: string | null; cancelledAt: string | null; cancelReason: string | null;
}
export interface AccrualDetail extends Accrual { cancelledByName: string | null; lines: AccrualLine[] }

/** Last days of the past `count` months, newest first. */
export function monthEnds(count: number): string[] {
  const t = companyClock();
  return Array.from({ length: count }, (_, i) => localDay(new Date(t.getFullYear(), t.getMonth() - i, 0)));
}
export const endName = (day: string) => tx('End of {{month}}', { month: monthName(day.slice(0, 7)) });

export const pickLines = (rows: AccrualLine[], s: ReportParams) => rows.filter((l) => wants(s.partnerId, l.partnerId) && wants(s.branchId, l.branchId ?? 'none'));
export const pickAccruals = (rows: Accrual[], s: ReportParams) => rows.filter((a) => wants(s.status, a.status) && (!s.year || a.periodEnd.startsWith(s.year)));

/** The sale lines of an accrual; `title` and `day` name it on paper and in files. */
export function linesReport(key: string, title: string, day: string, lines: AccrualLine[], applied: ReportResult['applied'] = []): ReportResult {
  const branches = lines.some((l) => l.branchName);
  const lost = lines.some((l) => Number(l.qtyNotBillable));
  const amount = sumOf(lines, (l) => l.amount);
  return localReport(key, title, {
    asOf: day, applied,
    columns: [
      col('number', 'Sale'), col('customer', 'Customer'), ...(branches ? [col('branch', 'Branch')] : []), col('item', 'Item'), col('qtyDispatched', 'Dispatched', 'qty'), col('qtyReturned', 'Returned', 'qty'),
      col('qtyWrittenOff', 'Written off', 'qty'), ...(lost ? [col('qtyNotBillable', 'Not billable', 'qty')] : []), col('qtyInvoiced', 'Invoiced', 'qty'), col('quantity', 'Not invoiced', 'qty'), col('amount', 'Amount', 'money'),
    ],
    rows: lines.map((l): ReportRow => ({
      id: l.orderLineId, _route: `/sales/orders/${l.orderId}`, number: l.number, customer: l.partnerName, branch: l.branchName, item: l.description ?? l.productName ?? null, qtyDispatched: Number(l.qtyDispatched),
      qtyReturned: Number(l.qtyReturned), qtyWrittenOff: Number(l.qtyWrittenOff), qtyNotBillable: Number(l.qtyNotBillable), qtyInvoiced: Number(l.qtyInvoiced), quantity: Number(l.quantity), amount: Number(l.amount),
    })),
    totals: lines.length ? { number: 'Total', amount } : {},
    kpis: [
      { key: 'amount', label: 'Amount', value: amount, type: 'money', hint: null }, { key: 'sales', label: 'Sales', value: new Set(lines.map((l) => l.orderId)).size, type: 'count', hint: null },
      { key: 'lines', label: 'Sale lines', value: lines.length, type: 'count', hint: null }, { key: 'customers', label: 'Customers', value: new Set(lines.map((l) => l.partnerId)).size, type: 'count', hint: null },
    ],
    notes: lost ? ['Not billable: damaged, missing or refused on delivery, or decided not to be billed.'] : [],
  });
}

export function accrualsReport(rows: Accrual[], applied: ReportResult['applied'] = []): ReportResult {
  const posted = rows.filter((a) => a.status === 'posted');
  const total = sumOf(posted, (a) => a.amount);
  return localReport('unbilled-accruals', 'Unbilled Revenue Accruals', {
    applied,
    columns: [
      col('number', 'Number'), col('periodEnd', 'Period end', 'date'), col('reverseOn', 'Reversed on', 'date'), col('amount', 'Amount', 'money'), col('lineCount', 'Lines', 'count'), col('entries', 'Journal entries'),
      col('by', 'Posted by'), col('status', 'Status', 'status'),
    ],
    rows: rows.map((a): ReportRow => ({
      id: a.id, number: a.number, periodEnd: a.periodEnd, reverseOn: a.reverseOn, amount: Number(a.amount), lineCount: a.lineCount, entries: [a.entryNumber, a.reversalEntryNumber].filter(Boolean).join(' · '),
      by: a.createdByName, status: a.status,
    })),
    totals: rows.length ? { number: 'Total', amount: total } : {},
    kpis: [
      { key: 'posted', label: 'Accruals posted', value: posted.length, type: 'count', hint: null }, { key: 'amount', label: 'Amount accrued', value: total, type: 'money', hint: null },
      { key: 'last', label: 'Last period end', value: posted[0]?.periodEnd ?? null, type: 'date', hint: null },
    ],
    notes: rows.length > posted.length ? ['Cancelled accruals are listed and not counted.'] : [],
  });
}

/** Why an accrual cannot be posted now, or null. */
export function blockedBy(p: Preview | undefined): string | null {
  if (!p) return tx('The figures are still loading.');
  if (p.existing) return tx('Already accrued for this day: {{v1}}. Cancel it to post again.', { v1: p.existing.number });
  if (p.problems.length > 0) return tx('Some sale lines cannot be valued.');
  return p.lines.length === 0 ? tx('Nothing was delivered without an invoice by {{day}}.', { day: date(p.periodEnd) }) : null;
}

/** Words of the tables above, for the translators. */
export const ACCRUAL_WORDS = [
  tx('Unbilled Revenue Accruals'), tx('Unbilled revenue'), tx('Unbilled revenue accrual'), tx('Sale'), tx('Item'), tx('Dispatched'), tx('Returned'), tx('Written off'), tx('Not billable'), tx('Invoiced'), tx('Not invoiced'), tx('Sale lines'),
  tx('Not billable: damaged, missing or refused on delivery, or decided not to be billed.'),
  tx('Reversed on'), tx('Journal entries'), tx('Posted by'), tx('Posted'), tx('Accruals posted'), tx('Amount accrued'), tx('Last period end'), tx('Cancelled accruals are listed and not counted.'), tx('Lines'),
];
