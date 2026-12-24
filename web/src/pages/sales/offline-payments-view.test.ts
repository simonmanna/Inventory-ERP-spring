import { describe, expect, it } from 'vitest';
import { groupPayments, offlineReport, pickPayments, type OfflinePaymentDay } from './offline-payments-view';

const row = (userId: string | null, day: string, o: Partial<OfflinePaymentDay> = {}): OfflinePaymentDay => ({
  userId, userName: userId && `Rep ${userId}`, day, payments: 1, voided: 0, received: 100, requestedAllocation: 100, allocated: 80, onAccount: 20, refused: 0, refusedOpen: 0, refusedAmount: 0, refusedForeign: 0, ...o,
});
const rows = [
  row('a', '2026-12-02', { received: 0.1, allocated: 0.1, requestedAllocation: 0.1, onAccount: 0 }), row('a', '2026-12-01', { received: 0.2, allocated: 0.2, requestedAllocation: 0.2, onAccount: 0, voided: 1 }),
  row('b', '2026-12-01', { refused: 2, refusedOpen: 1, refusedAmount: 30, refusedForeign: 1 }), row(null, '2026-12-02'),
];
const span: [string, string] = ['2026-12-01', '2026-12-31'];

describe('offline payments', () => {
  it('filters by rep, "not known" included, and by what is wrong', () => {
    expect(pickPayments(rows, { userId: 'a' })).toHaveLength(2);
    expect(pickPayments(rows, { userId: 'none' }).map((r) => r.day)).toEqual(['2026-12-02']);
    expect(pickPayments(rows, { show: 'refused' }).map((r) => r.userId)).toEqual(['b']);
    expect(pickPayments(rows, { show: 'on_account', userId: 'a' })).toEqual([]);
    expect(pickPayments(rows, { show: 'nonsense' })).toHaveLength(4);
  });

  it('adds up per rep and per day without a rest', () => {
    expect(groupPayments(rows, 'rep').map((r) => [r.userId, r.received, r.payments])).toEqual([['a', 0.3, 2], ['b', 100, 1], [null, 100, 1]]);
    expect(groupPayments(rows, 'day').map((r) => [r.day, r.received])).toEqual([['2026-12-02', 100.1], ['2026-12-01', 100.2]]);
    expect(groupPayments(rows, undefined)).toBe(rows);
  });

  it('has the same totals however it is grouped', () => {
    const totals = ['', 'rep', 'day'].map((by) => offlineReport(rows, { by }, span).totals).map(({ received, allocated, refusedAmount }) => ({ received, allocated, refusedAmount }));
    expect(totals).toEqual(Array(3).fill({ received: 200.3, allocated: 160.3, refusedAmount: 30 }));
  });

  it('draws the days in order and lists the latest first', () => {
    const r = offlineReport(rows, { by: 'day' }, span);
    expect(r.chartData?.map((x) => x.day)).toEqual(['2026-12-01', '2026-12-02']);
    expect(r.rows.map((x) => x.day)).toEqual(['2026-12-02', '2026-12-01']);
  });

  it('says that payments in another currency are not in the amount', () => {
    expect(offlineReport(rows, {}, span).notes.join(' ')).toContain('1 refused payments are in another currency');
    expect(offlineReport(rows.slice(0, 2), {}, span).notes).toHaveLength(2);
    expect(offlineReport([], {}, span).totals).toEqual({});
  });
});
