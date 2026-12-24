import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import { accrualsReport, blockedBy, linesReport, monthEnds, pickAccruals, pickLines, type Accrual, type AccrualLine, type Preview } from './accrual-view';

beforeEach(() => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date('2028-03-15T09:00:00Z'));
  useAuthStore.setState({ organization: { id: 'o', code: 'DEMO', name: 'Demo', currencyCode: 'UGX', timezone: 'Africa/Kampala' } });
});
afterEach(() => { vi.useRealTimers(); });

const line = (orderId: string, amount: number, o: Partial<AccrualLine> = {}): AccrualLine => ({
  orderId, number: `SO-${orderId}`, partnerId: 'c1', partnerName: 'Acme', branchId: null, branchName: null, orderLineId: `${orderId}-1`, description: 'Slab', qtyDispatched: 5, qtyReturned: 0, qtyWrittenOff: 0,
  qtyInvoiced: 2, qtyNotBillable: 0, quantity: 3, currencyCode: 'UGX', exchangeRate: 1, amount, ...o,
});
const accrual = (id: string, status: Accrual['status'], amount: number, periodEnd: string): Accrual => ({
  id, number: `UA-${id}`, periodEnd, reverseOn: periodEnd, status, currencyCode: 'UGX', amount, lineCount: 1, entryNumber: 'JE-1', reversalEntryNumber: null, notes: null, createdAt: '', createdByName: 'Asha', cancelledAt: null, cancelReason: null,
});
const preview = (o: Partial<Preview> = {}): Preview => ({ periodEnd: '2028-02-29', reverseOn: '2028-03-01', currencyCode: 'UGX', amount: 100, lineCount: 1, lines: [line('1', 100)], problems: [], existing: null, ...o });

describe('unbilled revenue accruals', () => {
  it('offers the last days of the past months, leap years included', () => {
    expect(monthEnds(4)).toEqual(['2028-02-29', '2028-01-31', '2027-12-31', '2027-11-30']);
  });

  it('filters the lines by customer and branch, "no branch" included', () => {
    const lines = [line('1', 10), line('2', 20, { branchId: 'b1', branchName: 'Kampala' }), line('3', 30, { partnerId: 'c2' })];
    expect(pickLines(lines, { branchId: 'none', partnerId: 'c1' }).map((l) => l.orderId)).toEqual(['1']);
    expect(pickLines(lines, { branchId: 'b1,none' })).toHaveLength(3);
  });

  it('counts a sale once however many lines it has', () => {
    const r = linesReport('k', 'T', '2028-02-29', [line('1', 10.1), line('1', 20.2, { orderLineId: '1-2' }), line('2', 5)]);
    expect(Object.fromEntries(r.kpis.map((k) => [k.key, k.value]))).toEqual({ amount: 35.3, sales: 2, lines: 3, customers: 1 });
    expect(r.columns.some((c) => c.key === 'branch')).toBe(false);
    expect(linesReport('k', 'T', '', [line('1', 1, { branchId: 'b', branchName: 'Kampala' })]).columns.some((c) => c.key === 'branch')).toBe(true);
  });

  it('says why some of what was dispatched is not accrued', () => {
    const whole = linesReport('k', 'T', '2028-02-29', [line('1', 100)]);
    expect([whole.columns.some((c) => c.key === 'qtyNotBillable'), whole.notes]).toEqual([false, []]);
    const broken = linesReport('k', 'T', '2028-02-29', [line('1', 100, { qtyDispatched: 6, qtyNotBillable: 1 })]);
    expect(broken.columns.some((c) => c.key === 'qtyNotBillable')).toBe(true);
    expect(broken.notes).toHaveLength(1);
  });

  it('lists a cancelled accrual and does not count it', () => {
    const rows = [accrual('2', 'cancelled', 900, '2028-02-29'), accrual('1', 'posted', 100, '2027-12-31')];
    const r = accrualsReport(rows);
    expect(r.totals.amount).toBe(100);
    expect(r.kpis.map((k) => k.value)).toEqual([1, 100, '2027-12-31']);
    expect(pickAccruals(rows, { year: '2028' }).map((a) => a.id)).toEqual(['2']);
    expect(pickAccruals(rows, { status: 'posted' }).map((a) => a.id)).toEqual(['1']);
  });

  it('says why nothing can be posted', () => {
    expect(blockedBy(undefined)).not.toBeNull();
    expect(blockedBy(preview({ existing: { id: 'x', number: 'UA-7', amount: 1 } }))).toContain('UA-7');
    expect(blockedBy(preview({ problems: [{ orderId: '1', number: 'SO-1', message: 'no price' }] }))).not.toBeNull();
    expect(blockedBy(preview({ lines: [], lineCount: 0, amount: 0 }))).not.toBeNull();
    expect(blockedBy(preview())).toBeNull();
  });
});
