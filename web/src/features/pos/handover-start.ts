import type { TillStaff } from './api';

/**
 * Whom the handover window starts with when somebody else than the shift's own cashier opens it. Who may approve a
 * handover is there to hand one cashier's till to another, so they start as the approver; a colleague without that
 * right starts it to take the till over. Both can be changed in the window.
 */
export function handoverStart(me: TillStaff | undefined, outgoingId?: string | null): { incoming: string; approver: string } {
  if (!me || me.id === outgoingId) return { incoming: '', approver: '' };
  if (me.canApproveShift) return { incoming: '', approver: me.id };
  return { incoming: me.canSell === false ? '' : me.id, approver: '' };
}
