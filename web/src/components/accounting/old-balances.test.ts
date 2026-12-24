import { describe, expect, it } from 'vitest';
import { leftOutText, ofWhichOld, oldDebtsText, oldBalanceText, oldDocumentText } from './old-balances';
import { dueDay } from '@/features/invoicing/api';
import { date } from '@/lib/format';

const line = { date: '2026-12-01T00:00:00Z', entryId: 'e1', entryNumber: 'OPEN-1', reference: 'OB-2026-00007-1', description: null, amount: '1000000' };

describe('old balances in lists and reports', () => {
  it('names the old invoice by its own number and date', () => {
    expect(oldDocumentText({ oldNumber: 'OLD-001', oldDate: '2026-10-12' })).toBe(`Old invoice OLD-001 · ${date('2026-10-12')}`);
    expect(oldDocumentText({ oldNumber: 'BILL-7' }, true)).toBe('Old bill BILL-7');
    expect(oldDocumentText({ oldNumber: null, oldDate: '2026-10-12' })).toBe(`Old invoice · ${date('2026-10-12')}`);
  });

  it('says nothing about an ordinary document', () => {
    expect(oldDocumentText({})).toBeUndefined();
    expect(oldDocumentText({ oldNumber: null, oldDate: null })).toBeUndefined();
  });

  it('describes one old balance of a statement', () => {
    expect(oldBalanceText({ ...line, oldNumber: 'OLD-001', oldDate: null, dueDate: '2026-11-01T00:00:00Z' })).toBe(
      `of which: Old invoice OLD-001 · due ${date('2026-11-01T00:00:00Z')}`,
    );
    expect(oldBalanceText({ ...line, oldNumber: null, oldDate: null, dueDate: null })).toBe('of which: Old balance OB-2026-00007-1');
  });

  it('shows the part of an opening figure only when there is one, also when it is negative', () => {
    const format = (v: string | number) => `UGX ${v}`;
    expect(ofWhichOld('3000000', format)).toBe('of which old balances entered in this period: UGX 3000000');
    expect(ofWhichOld(-540000, format)).toBe('of which old balances entered in this period: UGX -540000');
    for (const nothing of [undefined, null, 0, '0', '0.00']) expect(ofWhichOld(nothing, format)).toBeUndefined();
  });

  it('says that old debts do not count yet, and nothing without any', () => {
    const format = (v: number) => `UGX ${v}`;
    expect(oldDebtsText(2500000, format)).toBe('Old debts of UGX 2500000 do not count yet: the move from the old books is not finished.');
    for (const nothing of [undefined, null, 0]) expect(oldDebtsText(nothing, format)).toBeUndefined();
    expect(leftOutText(3)).toBe('3 left out until the move from the old books is finished');
    for (const nobody of [undefined, 0]) expect(leftOutText(nobody)).toBeUndefined();
  });

  it('knows no due day of an old debt without a due date, and takes the date of an ordinary invoice', () => {
    const issueDate = '2026-12-01T00:00:00Z';
    expect(dueDay({ dueDate: null, issueDate, sourceType: 'opening_balance' })).toBeNull();
    expect(dueDay({ dueDate: null, issueDate, sourceType: null })).toBe(issueDate);
    expect(dueDay({ dueDate: '2026-11-01', issueDate, sourceType: 'opening_balance' })).toBe('2026-11-01');
  });
});
