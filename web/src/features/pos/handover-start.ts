import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import type { TillStaff } from './api';

/** POS Settings: whether a manager approves a handover, and whether that may be one of the two cashiers. */
export interface HandoverRules {
  needsManager: boolean;
  cashierMayApprove: boolean;
}

const ALWAYS: HandoverRules = { needsManager: true, cashierMayApprove: false };

/** An older server says neither: always a manager, who is neither of the two. */
export function handoverRules(settings: { handoverNeedsManager?: boolean; handoverCashierMayApprove?: boolean } | null | undefined): HandoverRules {
  return { needsManager: settings?.handoverNeedsManager !== false, cashierMayApprove: settings?.handoverCashierMayApprove === true };
}

/** The approval is the PIN: a manager who has set none cannot give it. */
const hasPin = (u: TillStaff) => u.hasPin !== false;

/**
 * The managers with a PIN to choose from, and those who may approve but are left out because they hand over or take over this till.
 * The window names the latter: a shop whose two managers run the till saw an empty list and no reason.
 */
export function handoverApprovers(staff: TillStaff[], outgoingId: string | null | undefined, incomingId: string, rules: HandoverRules): { choices: TillStaff[]; leftOut: TillStaff[] } {
  const may = staff.filter((u) => u.canApproveShift !== false && hasPin(u));
  if (rules.cashierMayApprove) return { choices: may, leftOut: [] };
  const own = (u: TillStaff) => u.id === outgoingId || u.id === incomingId;
  return { choices: may.filter((u) => !own(u)), leftOut: may.filter((u) => own(u) && u.canApproveShift === true) };
}

/**
 * Whom the handover window starts with when somebody else than the shift's own cashier opens it. Who may approve a
 * handover is there to hand one cashier's till to another, so they start as the approver; a colleague without that
 * right starts it to take the till over. Both can be changed in the window.
 */
export function handoverStart(me: TillStaff | undefined, outgoingId?: string | null, rules: HandoverRules = ALWAYS): { incoming: string; approver: string } {
  if (!me) return { incoming: '', approver: '' };
  if (me.id === outgoingId) return { incoming: '', approver: rules.cashierMayApprove && me.canApproveShift && hasPin(me) ? me.id : '' };
  if (me.canApproveShift) return { incoming: '', approver: hasPin(me) ? me.id : '' };
  return { incoming: me.canSell === false ? '' : me.id, approver: '' };
}

/**
 * Why a handover did not go through, for the window. A request without an answer (no connection, or the server is
 * starting) may have been carried out: the same amounts again are safe. Everything else says its own reason.
 */
export function handoverProblem(error: any): string {
  const said = apiErrorMessage(error, '');
  if (said) return said;
  const status = Number(error?.response?.status ?? 0);
  if (error?.isAxiosError && (!status || status >= 500)) {
    return tx('The server has not answered, so this may already be saved. Try again with the same amounts: it is never booked twice.');
  }
  return (!error?.isAxiosError && error?.message) || tx('Handover failed');
}
