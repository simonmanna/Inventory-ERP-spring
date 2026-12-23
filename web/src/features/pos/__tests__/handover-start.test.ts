import { describe, expect, it } from 'vitest';
import type { TillStaff } from '../api';
import { handoverStart } from '../handover-start';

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
