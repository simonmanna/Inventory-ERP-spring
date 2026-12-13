/**
 * Payment-term helpers for the sales document header: which category a term belongs to and when an invoice issued on
 * a given day falls due. The due date mirrors `PaymentTermService.computeDueDate` on the server (immediate / net days /
 * end of the following month + days), on the local calendar day.
 */
export type PaymentTermMethod = 'immediate' | 'net_days' | 'end_of_following_month';

export interface PaymentTermOpt {
  id: string;
  name?: string;
  code?: string;
  method?: PaymentTermMethod | string | null;
  netDays?: number | null;
  isActive?: boolean | null;
  sortOrder?: number | null;
}

export type PaymentTermGroup = 'immediate' | 'short' | 'long' | 'calendar';

/** Display order of the categories in a picker. */
export const PAYMENT_TERM_GROUPS: PaymentTermGroup[] = ['immediate', 'short', 'long', 'calendar'];

/** Longest net-days term still counted as short-term credit. */
export const SHORT_TERM_MAX_DAYS = 45;

/** Immediate (immediate or 0 days), short-term credit (up to 45 days), long-term credit, or calendar-based. */
export function paymentTermGroup(t: Pick<PaymentTermOpt, 'method' | 'netDays'>): PaymentTermGroup {
  if (t.method === 'end_of_following_month') return 'calendar';
  const days = Number(t.netDays ?? 0);
  if (t.method === 'immediate' || !(days > 0)) return 'immediate';
  return days <= SHORT_TERM_MAX_DAYS ? 'short' : 'long';
}

/** Terms by category, in category order; empty categories are left out. */
export function groupPaymentTerms<T extends PaymentTermOpt>(terms: T[]): Array<[PaymentTermGroup, T[]]> {
  return PAYMENT_TERM_GROUPS
    .map((g) => [g, terms.filter((t) => paymentTermGroup(t) === g)] as [PaymentTermGroup, T[]])
    .filter(([, list]) => list.length > 0);
}

/** Due date of an invoice issued on `issued` under the term (the issue day itself without a term). */
export function paymentTermDueDate(t: Pick<PaymentTermOpt, 'method' | 'netDays'> | null | undefined, issued: Date): Date {
  const day = new Date(issued.getFullYear(), issued.getMonth(), issued.getDate());
  if (!t || t.method === 'immediate') return day;
  const days = Number(t.netDays ?? 0);
  if (t.method === 'end_of_following_month') {
    // day 0 of the month after next = last day of the following month
    return new Date(day.getFullYear(), day.getMonth() + 2, 0 + days);
  }
  return new Date(day.getFullYear(), day.getMonth(), day.getDate() + days);
}
