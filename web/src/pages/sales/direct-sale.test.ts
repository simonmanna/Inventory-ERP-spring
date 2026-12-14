import { describe, expect, it } from 'vitest';
import { waitsForDecision } from '@/features/sales/api';
import { checkTenders, keptTenders, startTenders, tenderBody, type DraftTender } from './direct-sale';

const t = (paymentModeId: string, amount: number | '', reference = ''): DraftTender => ({ key: paymentModeId + amount, paymentModeId, amount, reference });
const isCash = (id: string) => id === 'cash';

describe('direct sale tenders', () => {
  it('cash sale: split tenders, change out of the cash', () => {
    const c = checkTenders('cash', 236, [t('momo', 100), t('cash', 200)], isCash);
    expect(c).toEqual({ paid: 300, change: 64, due: 0, problem: null });
  });
  it('an empty line is not a tender: the cash sale is simply not paid yet', () => {
    expect(checkTenders('cash', 236, [t('cash', '')], isCash).problem).toMatch(/paid in full: 0.00 of 236.00/);
  });
  it('cash sale short of the total is refused', () => {
    expect(checkTenders('cash', 236, [t('cash', 200)], isCash).problem).toMatch(/paid in full: 200.00 of 236.00/);
  });
  it('change cannot come from a non-cash tender', () => {
    expect(checkTenders('cash', 236, [t('momo', 300)], isCash).problem).toMatch(/Only cash can be given back/);
  });
  it('credit sale: optional part payment, never more than the total', () => {
    expect(checkTenders('credit', 118, [], isCash)).toEqual({ paid: 0, change: 0, due: 118, problem: null });
    expect(checkTenders('credit', 118, [t('cash', 50)], isCash)).toMatchObject({ due: 68, problem: null });
    expect(checkTenders('credit', 118, [t('cash', 200)], isCash).problem).toMatch(/cannot be paid more/);
  });
  it('a tender needs a mode, an amount and, when the mode asks, a reference', () => {
    expect(checkTenders('credit', 100, [t('', 10)], isCash).problem).toMatch(/Choose a payment mode/);
    expect(checkTenders('credit', 100, [t('cash', 0)], isCash).problem).toMatch(/greater than 0/);
    expect(checkTenders('credit', 100, [t('momo', 10)], isCash, (id) => (id === 'momo' ? 'MoMo' : null)).problem).toBe('MoMo needs a reference');
  });
  it('rounds to cents; blank lines are not sent', () => {
    expect(checkTenders('cash', 0.3, [t('cash', 0.1), t('cash', 0.2)], isCash).problem).toBeNull();
    expect(tenderBody([t('', ''), t('cash', 5, ' R1 ')])).toEqual([{ paymentModeId: 'cash', amount: 5, reference: 'R1' }]);
  });
  it('the confirm form offers the total until a payment is typed', () => {
    const modes = [{ id: 'momo', label: 'MTN', kind: 'mobile_money' }, { id: 'cash', label: 'Cash', kind: 'cash' }] as unknown as Parameters<typeof startTenders>[3];
    const [first] = startTenders([], 'cash', 118, modes, null);
    expect(first).toMatchObject({ paymentModeId: 'cash', amount: 118 });
    // a changed total replaces the amount offered before; a typed amount, a reference or a second line stays
    expect(startTenders([first], 'cash', 236, modes, 118)[0].amount).toBe(236);
    expect(startTenders([t('cash', 200)], 'cash', 236, modes, 118)[0].amount).toBe(200);
    expect(startTenders([t('momo', 118, 'TX1')], 'cash', 236, modes, 118)[0].amount).toBe(118);
    expect(startTenders([t('cash', 18), t('momo', 100)], 'cash', 236, modes, 118)).toHaveLength(2);
    // on credit nothing is paid unless typed
    expect(startTenders([first], 'credit', 118, modes, 118)).toEqual([]);
  });
  it('a payment kept for an approval comes back into the form, and the offered total does not replace it', () => {
    const kept = keptTenders({ tenders: [{ paymentModeId: 'cash', label: 'Cash', amount: '50.00', reference: null }, { paymentModeId: 'momo', label: 'MTN', amount: '20.50', reference: 'MP1' }], takenById: 'u', takenAt: 'x' });
    expect(tenderBody(kept)).toEqual([{ paymentModeId: 'cash', amount: 50 }, { paymentModeId: 'momo', amount: 20.5, reference: 'MP1' }]);
    expect(startTenders(kept, 'credit', 118, [], null)).toEqual(kept);
    expect(startTenders(kept.slice(0, 1), 'credit', 118, [], null)).toEqual(kept.slice(0, 1));
    expect(keptTenders(null)).toEqual([]);
  });
  it('only a draft somebody else decides on is asked again', () => {
    expect(waitsForDecision({ status: 'draft', approvalStatus: 'pending' })).toBe(true);
    expect(waitsForDecision({ status: 'draft', approvalStatus: 'not_required', creditRequestPending: true })).toBe(true);
    expect(waitsForDecision({ status: 'draft', approvalStatus: 'approved', creditRequestPending: false })).toBe(false);
    expect(waitsForDecision({ status: 'done', approvalStatus: 'approved' })).toBe(false);
    expect(waitsForDecision(undefined)).toBe(false);
  });
});
