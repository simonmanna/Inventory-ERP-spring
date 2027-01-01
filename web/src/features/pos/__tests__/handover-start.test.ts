import { describe, expect, it } from 'vitest';
import type { TillStaff } from '../api';
import { handoverApprovers, handoverProblem, handoverRules, handoverStart } from '../handover-start';

const person = (id: string, rights: Partial<TillStaff> = {}): TillStaff =>
  ({ id, firstName: id, lastName: null, email: `${id}@shop.test`, hasPin: true, roles: [], canSell: true, ...rights });

describe('whom a shift handover starts with', () => {
  it('has a manager who opens it approve it, and asks who comes in', () => {
    expect(handoverStart(person('manager', { canApproveShift: true }), 'cashier')).toEqual({ incoming: '', approver: 'manager' });
  });

  it('has a colleague who may not approve it take the till over', () => {
    expect(handoverStart(person('colleague', { canApproveShift: false }), 'cashier')).toEqual({ incoming: 'colleague', approver: '' });
    // An older server does not say who may approve: as before.
    expect(handoverStart(person('colleague'), 'cashier')).toEqual({ incoming: 'colleague', approver: '' });
  });

  it('does not offer the till to somebody who may not take payments', () => {
    expect(handoverStart(person('clerk', { canSell: false, canApproveShift: false }), 'cashier')).toEqual({ incoming: '', approver: '' });
  });

  it('chooses nobody when the cashier hands over their own shift, manager or not', () => {
    expect(handoverStart(person('cashier'), 'cashier')).toEqual({ incoming: '', approver: '' });
    expect(handoverStart(person('cashier', { canApproveShift: true }), 'cashier')).toEqual({ incoming: '', approver: '' });
    expect(handoverStart(undefined, 'cashier')).toEqual({ incoming: '', approver: '' });
  });
});

describe('who may approve a shift handover', () => {
  const nora = person('nora', { canApproveShift: true });
  const karl = person('karl', { canApproveShift: true });
  const olga = person('olga', { canApproveShift: true });
  const staff = [nora, karl, olga, person('eve', { canApproveShift: false })];
  const ids = (l: TillStaff[]) => l.map((u) => u.id);

  it('is always a manager who is neither cashier until the company says otherwise', () => {
    expect(handoverRules(undefined)).toEqual({ needsManager: true, cashierMayApprove: false });
    expect(handoverRules({})).toEqual({ needsManager: true, cashierMayApprove: false });
    expect(handoverRules({ handoverNeedsManager: false, handoverCashierMayApprove: true })).toEqual({ needsManager: false, cashierMayApprove: true });
  });

  it('names the managers it leaves out because they run this till', () => {
    const { choices, leftOut } = handoverApprovers(staff, 'nora', 'karl', handoverRules({}));
    expect(ids(choices)).toEqual(['olga']);
    expect(ids(leftOut)).toEqual(['nora', 'karl']);
  });

  it('offers both once the company allows it, and never somebody without the right', () => {
    const { choices, leftOut } = handoverApprovers(staff, 'nora', 'karl', handoverRules({ handoverCashierMayApprove: true }));
    expect(ids(choices)).toEqual(['nora', 'karl', 'olga']);
    expect(leftOut).toEqual([]);
  });

  it('starts with the manager who hands over their own till once that is allowed', () => {
    expect(handoverStart(nora, 'nora', handoverRules({ handoverCashierMayApprove: true }))).toEqual({ incoming: '', approver: 'nora' });
    expect(handoverStart(person('eve', { canApproveShift: false }), 'eve', handoverRules({ handoverCashierMayApprove: true }))).toEqual({ incoming: '', approver: '' });
  });

  it('leaves out a manager who has no PIN, also the one who opens the window', () => {
    const office = person('office', { canApproveShift: true, hasPin: false });
    const all = handoverApprovers([...staff, office], 'nora', 'karl', handoverRules({ handoverCashierMayApprove: true }));
    expect(ids(all.choices)).toEqual(['nora', 'karl', 'olga']);
    const { choices, leftOut } = handoverApprovers([...staff, office], 'office', 'karl', handoverRules({}));
    expect(ids(choices)).toEqual(['nora', 'olga']);
    expect(ids(leftOut)).toEqual(['karl']);
    expect(handoverStart(office, 'nora')).toEqual({ incoming: '', approver: '' });
    expect(handoverStart(office, 'office', handoverRules({ handoverCashierMayApprove: true }))).toEqual({ incoming: '', approver: '' });
  });
});

describe('why a shift handover did not go through', () => {
  it('is said in the words of the server or of the device', () => {
    expect(handoverProblem({ isAxiosError: true, response: { status: 401, data: { message: 'Invalid override PIN' } } })).toBe('Invalid override PIN');
    expect(handoverProblem(new Error('Sign in before recording a payment'))).toBe('Sign in before recording a payment');
  });

  it('is that nobody answered when the connection was lost or the server is starting', () => {
    expect(handoverProblem({ isAxiosError: true, message: 'Network Error' })).toMatch(/has not answered/);
    expect(handoverProblem({ isAxiosError: true, message: 'x', response: { status: 502, data: '<html>' } })).toMatch(/has not answered/);
  });

  it('never shows a technical text', () => {
    expect(handoverProblem({ isAxiosError: true, message: 'Request failed with status code 404', response: { status: 404 } })).toBe('Handover failed');
  });
});
