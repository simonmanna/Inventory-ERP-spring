import { describe, expect, it } from 'vitest';
import { groupPaymentTerms, paymentTermDueDate, paymentTermGroup } from './payment-terms';

const ymd = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
const issued = new Date(2026, 11, 13, 15, 30); // 13 Dec 2026, afternoon

describe('paymentTermDueDate', () => {
  it.each([
    ['Immediate Payment', 'immediate', 0, '2026-12-13'],
    ['7 Days', 'net_days', 7, '2026-12-20'],
    ['15 Days', 'net_days', 15, '2026-12-28'],
    ['30 Days', 'net_days', 30, '2027-01-12'],
    ['45 Days', 'net_days', 45, '2027-01-27'],
    ['End of Following Month', 'end_of_following_month', 0, '2027-01-31'],
    ['10 Days After End of Next Month', 'end_of_following_month', 10, '2027-02-10'],
  ])('%s', (_name, method, netDays, due) => {
    expect(ymd(paymentTermDueDate({ method, netDays }, issued))).toBe(due);
  });

  it('is the issue day without a term', () => {
    expect(ymd(paymentTermDueDate(null, issued))).toBe('2026-12-13');
  });

  it('takes the real last day of a short following month', () => {
    expect(ymd(paymentTermDueDate({ method: 'end_of_following_month', netDays: 0 }, new Date(2027, 0, 31)))).toBe('2027-02-28');
  });
});

describe('paymentTermGroup', () => {
  it('sorts terms into categories', () => {
    expect(paymentTermGroup({ method: 'immediate', netDays: 0 })).toBe('immediate');
    expect(paymentTermGroup({ method: 'net_days', netDays: 0 })).toBe('immediate');
    expect(paymentTermGroup({ method: 'net_days', netDays: 45 })).toBe('short');
    expect(paymentTermGroup({ method: 'net_days', netDays: 60 })).toBe('long');
    expect(paymentTermGroup({ method: 'end_of_following_month', netDays: 10 })).toBe('calendar');
  });

  it('groups in category order and drops empty ones', () => {
    const groups = groupPaymentTerms([
      { id: 'a', method: 'net_days', netDays: 90 },
      { id: 'b', method: 'immediate', netDays: 0 },
      { id: 'c', method: 'net_days', netDays: 7 },
    ]);
    expect(groups.map(([g, list]) => [g, list.map((t) => t.id)])).toEqual([['immediate', ['b']], ['short', ['c']], ['long', ['a']]]);
  });
});
