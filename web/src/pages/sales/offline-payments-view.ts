import type { ReportParams, ReportResult, ReportRow } from '@/features/sales/report-center-api';
import { tx } from '@/lib/i18n/tx';
import { col, localReport, sumOf, wants } from './reports/local-report';

/** One rep's offline payments of one day (`GET /sync/payment-reconciliation`), in the company's currency. */
export interface OfflinePaymentDay {
  userId: string | null; userName: string | null; day: string; payments: number; voided: number; received: number; requestedAllocation: number; allocated: number; onAccount: number;
  refused: number; refusedOpen: number; refusedAmount: number;
  /** Refused payments in another currency: counted, not in `refusedAmount`. */
  refusedForeign: number;
}

export const OFFLINE_PERIOD = 'last_30_days';
export const SHOW: Array<[string, string]> = [['on_account', tx('Money left on account')], ['refused', tx('Refused payments')], ['open', tx('Refused, still open')], ['voided', tx('Voided payments')]];
export const GROUPS: Array<[string, string]> = [['', tx('Rep and day')], ['rep', tx('Rep')], ['day', tx('Day')]];

const SHOWN: Record<string, (r: OfflinePaymentDay) => boolean> = {
  on_account: (r) => r.onAccount > 0, refused: (r) => r.refused > 0, open: (r) => r.refusedOpen > 0, voided: (r) => r.voided > 0,
};

export const pickPayments = (rows: OfflinePaymentDay[], s: ReportParams) => rows.filter((r) => wants(s.userId, r.userId ?? 'none') && (SHOWN[s.show ?? '']?.(r) ?? true));

const FIGURES = ['payments', 'voided', 'received', 'requestedAllocation', 'allocated', 'onAccount', 'refused', 'refusedOpen', 'refusedAmount', 'refusedForeign'] as const;

/** The rows added up per rep or per day, or as they are. */
export function groupPayments(rows: OfflinePaymentDay[], by: string | undefined): OfflinePaymentDay[] {
  if (by !== 'rep' && by !== 'day') return rows;
  const out = new Map<string, OfflinePaymentDay[]>();
  for (const r of rows) {
    const k = by === 'rep' ? r.userId ?? '' : r.day;
    out.set(k, [...(out.get(k) ?? []), r]);
  }
  return [...out.values()].map((g) => ({ ...g[0], ...Object.fromEntries(FIGURES.map((f) => [f, sumOf(g, (r) => r[f])])) } as OfflinePaymentDay));
}

export function offlineReport(rows: OfflinePaymentDay[], state: ReportParams, [from, to]: [string, string], applied: ReportResult['applied'] = []): ReportResult {
  const by = state.by;
  const line = (r: OfflinePaymentDay): ReportRow => ({ ...r, rep: r.userName ?? '(none)' });
  const days = groupPayments(rows, 'day').sort((a, b) => a.day.localeCompare(b.day));
  const reps = groupPayments(rows, 'rep').sort((a, b) => b.received - a.received);
  const total = (f: typeof FIGURES[number]) => sumOf(rows, (r) => r[f]);
  const foreign = total('refusedForeign');
  const shown = by === 'rep' ? reps : by === 'day' ? [...days].reverse() : rows;
  return localReport('offline-payments', 'Offline payment reconciliation', {
    from, to, filters: ['period'], applied,
    columns: [
      ...(by !== 'rep' ? [col('day', 'Day', 'date')] : []), ...(by !== 'day' ? [col('rep', 'Rep')] : []), col('payments', 'Payments', 'count'), col('voided', 'Voided', 'count'), col('received', 'Received', 'money'),
      col('requestedAllocation', 'Allocation asked', 'money'), col('allocated', 'Allocated', 'money'), col('onAccount', 'On account', 'money'), col('refused', 'Refused', 'count'),
      col('refusedOpen', 'Refused, still open', 'count'), col('refusedAmount', 'Amount refused', 'money'),
    ],
    rows: shown.map(line),
    totals: rows.length ? { [by === 'rep' ? 'rep' : 'day']: 'Total', ...Object.fromEntries(FIGURES.map((f) => [f, total(f)])) } : {},
    kpis: [
      { key: 'received', label: 'Received', value: total('received'), type: 'money', hint: tx('{{n}} payments', { n: total('payments') }) }, { key: 'allocated', label: 'Allocated', value: total('allocated'), type: 'money', hint: null },
      { key: 'onAccount', label: 'On account', value: total('onAccount'), type: 'money', hint: null },
      { key: 'notApplied', label: 'Asked and not allocated', value: Math.max(0, sumOf([total('requestedAllocation'), -total('allocated')], (n) => n)), type: 'money', hint: null },
      { key: 'refused', label: 'Amount refused', value: total('refusedAmount'), type: 'money', hint: tx('{{n}} still open', { n: total('refusedOpen') }) },
    ],
    chart: { kind: 'bar', x: by === 'rep' ? 'rep' : 'day', stacked: false, series: [{ key: 'received', label: 'Received', kind: 'bar' }, { key: 'allocated', label: 'Allocated', kind: 'bar' }, { key: 'refusedAmount', label: 'Amount refused', kind: 'bar' }] },
    chartData: (by === 'rep' ? reps : days).map(line),
    notes: [
      'Days are the days the payments were taken. Amounts are in the company\'s currency, at the rate each payment was booked at.', 'Voided payments are counted and not in the amounts.',
      ...(foreign ? [tx('{{n}} refused payments are in another currency: they are counted and not in the amount refused.', { n: foreign })] : []),
    ],
  });
}

/** Words of the table above, for the translators. */
export const OFFLINE_WORDS = [
  tx('Offline payment reconciliation'), tx('Voided'), tx('Received'), tx('Allocation asked'), tx('Allocated'), tx('On account'), tx('Refused'), tx('Amount refused'), tx('Asked and not allocated'), tx('Payments'),
  tx('Days are the days the payments were taken. Amounts are in the company\'s currency, at the rate each payment was booked at.'), tx('Voided payments are counted and not in the amounts.'),
];
