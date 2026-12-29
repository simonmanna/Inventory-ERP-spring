import { describe, expect, it } from 'vitest';
import { approvalLine, approvalProblem, approvalWords, salesShown, TO_CHECK } from '../report-approval';
import type { PriceListSaleRow } from '../types';

type Approval = PriceListSaleRow['approval'];

const by = (more: Partial<NonNullable<Approval>>): Approval => ({
  approved: true, approvedByName: 'Martha K.', source: 'server_checked', problem: null, ...more,
});
const sale = (invoiceId: string, pricelistId: string, approval: Approval): PriceListSaleRow => ({
  invoiceId, invoiceNumber: invoiceId, saleDate: null, status: 'paid', registerName: null, cashierName: null, customerName: null,
  pricelistId, pricelistName: pricelistId, chosen: !!approval, amount: '8000.00', refunded: '0.00', net: '8000.00', approval,
});

describe('who approved the price list of a sale', () => {
  it('tells an approval the server checked from one that only a till reports', () => {
    expect(approvalWords(null)).toEqual({ text: 'Not needed', check: false });
    expect(approvalLine(null)).toBe('Not needed');
    expect(approvalLine(by({}))).toBe('Martha K. (checked by the server)');
    expect(approvalLine(by({ source: 'till_reported' }))).toBe('Martha K. (reported by the till)');
    expect(approvalWords(by({ source: 'till_reported' })).check).toBe(false);
  });

  it('says what is wrong with an approval that does not count', () => {
    const wrong = (problem: string | null, more: Partial<NonNullable<Approval>> = {}) => {
      const w = approvalWords(by({ approved: false, approvedByName: null, source: null, problem, ...more }));
      expect(w.check).toBe(true);
      expect(w.note).toBeUndefined();
      return w.text;
    };
    expect(wrong('no manager approval')).toBe('Sold offline without approval');
    expect(wrong('manager approval not verified')).toBe('Sold offline, approval could not be checked');
    const mayNot = 'approved by somebody who may not';
    expect(wrong(mayNot, { approvedByName: 'Peter O.', source: 'till_reported' })).toBe('Approved at the till by Peter O., who may not do that');
    expect(wrong(mayNot, { source: 'till_reported' })).toBe('Approved at the till by somebody this company does not know');
    expect(wrong(null)).toBe('Not approved');
    expect(approvalProblem('something newer')).toBe('something newer');
  });

  it('shows one list or the sales to check, and everything once the choice has no sales any more', () => {
    const rows = [
      sale('a', 'wholesale', by({})), sale('b', 'retail', null),
      sale('c', 'wholesale', by({ approved: false, problem: 'no manager approval' })),
    ];
    const ids = (choice: string, of = rows) => salesShown(of, choice).map((r) => r.invoiceId);
    expect(ids('')).toEqual(['a', 'b', 'c']);
    expect(ids('wholesale')).toEqual(['a', 'c']);
    expect(ids(TO_CHECK)).toEqual(['c']);
    expect(ids('last year')).toEqual(['a', 'b', 'c']);
    expect(ids(TO_CHECK, rows.slice(0, 2))).toEqual(['a', 'b']);
    expect(ids('wholesale', [])).toEqual([]);
  });
});
