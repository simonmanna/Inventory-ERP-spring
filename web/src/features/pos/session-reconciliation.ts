import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';

/** One tender account's movement across a shift, as the ledger recorded it. */
export interface ReconAccount {
  accountId: string;
  receipts: string;
  refunds: string;
  net: string;
  settled?: string;
  pendingSettlement?: string;
  name?: string;
  code?: string;
  /**
   * Server-computed shift expectation (sessionProviderExpectations). The close
   * validation uses exactly these figures, so the dialog must not re-derive them.
   */
  opening?: string;
  openingKnown?: boolean;
  settledOut?: string;
  settledIn?: string;
  movementsIn?: string;
  movementsOut?: string;
  expected?: string;
}

/** An order still open on the floor (org-wide while the shift is open). */
export interface OpenOrderSummary {
  id: string;
  orderNumber: string;
  orderType: string | null;
  tableName: string | null;
  waiterName: string | null;
  cashSessionId: string | null;
  openedAt: string;
  totalAmount: string;
}

/**
 * ADR-S106: one drawer of another currency on a shift. The cash figures are null for a caller who closes blind; the
 * count is there once the shift is closed.
 */
export interface ReconCurrency {
  currency: string;
  decimals: number;
  accountId?: string;
  accountCode?: string;
  accountName?: string;
  openingFloat: string | null;
  cashCollected?: string | null;
  changeGiven?: string | null;
  cashRefunds?: string | null;
  payInsTotal?: string | null;
  payOutsTotal?: string | null;
  adjustments?: string | null;
  expectedCash: string | null;
  ledgerBalance?: string | null;
  carryingValue?: string | null;
  closingCounted?: string | null;
  closingExpected?: string | null;
  closingDifference?: string | null;
  closingDifferenceBase?: string | null;
}

export interface SessionReconciliationData {
  /** null when the server hides the cash figures from this caller (blind close). */
  ledgerCash: string | null;
  /** True when the cash figures of this open shift are hidden from the caller (blind close, enforced by the server). */
  blind?: boolean;
  unsettledOrders: number;
  /** Full count — the blocker. `openOrders` holds at most the first 50. */
  openOrderCount?: number;
  openOrders?: OpenOrderSummary[];
  pendingPayments: number;
  pendingPostings: number;
  issues: string[];
  accounts: ReconAccount[];
  byMethod: { method: string; count: number; total: string }[];
  /** ADR-S106: the shift's drawers of other currencies; absent on a shift without one. */
  currencies?: ReconCurrency[];
  report: any;
}

/**
 * A cash figure the server may hide for a blind close: `null` is "hidden", never a zero.
 * Returns the number, or null when hidden.
 */
export function visibleCash(value: unknown): number | null {
  if (value === null || value === undefined || value === '') return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

/**
 * Close-readiness + per-account evidence for one cash session.
 *
 * Shared by the Cash Register page and the Close Shift dialog on one query key,
 * so the two never show the cashier different numbers.
 */
export function useSessionReconciliation(sessionId?: string, refetchMs = 20_000) {
  return useQuery({
    queryKey: ['session-reconciliation', sessionId],
    enabled: !!sessionId,
    queryFn: async () =>
      (await api.get(`/cash-sessions/${sessionId}/reconciliation`)).data as SessionReconciliationData,
    // Asked again each time a window opens: what it said half a minute ago may be paid or closed by now.
    staleTime: 0,
    refetchInterval: refetchMs,
  });
}

export interface BlockerGroup {
  text: string;
  hint: string;
  /** Raw server findings behind this group, if it stands for more than itself. */
  items?: string[];
  /** How many problems the group stands for when `items` is only a sample. */
  count?: number;
}

/**
 * Turn raw readiness counters into things a cashier can act on.
 *
 * The ledger checks are grouped rather than listed one-per-line: a drawer with
 * seven unverified payments would otherwise repeat the same advice seven times,
 * which reads as seven separate problems.
 */
export function closeBlockers(recon?: SessionReconciliationData, shop = false): BlockerGroup[] {
  if (!recon) return [];
  const out: BlockerGroup[] = [];
  const openCount = recon.openOrderCount ?? recon.unsettledOrders;
  if (openCount) {
    const listed = recon.openOrders ?? [];
    const items = listed.map((o) => openOrderLine(o, shop));
    if (openCount > listed.length && listed.length) items.push(tx('+{{n}} more', { n: openCount - listed.length }));
    out.push({
      text: shop
        ? openCount === 1 ? tx('1 parked sale must be paid or deleted') : tx('{{n}} parked sales must be paid or deleted', { n: openCount })
        : openCount === 1 ? tx('1 open order must be settled or voided') : tx('{{n}} open orders must be settled or voided', { n: openCount }),
      hint: shop ? tx('Call it back from Orders and take the payment, or delete it there with a reason. Then check again.')
        : tx('Settle them, or void them through the normal order controls (manager approval applies), then check again.'),
      items: items.length ? items : undefined,
      count: openCount,
    });
  }
  if (recon.pendingPayments) {
    out.push({
      text: recon.pendingPayments === 1 ? tx('1 sale is not fully paid') : tx('{{n}} sales are not fully paid', { n: recon.pendingPayments }),
      hint: tx('Take the balance, or move it to the customer’s house account.'),
    });
  }
  // Stock postings are not listed: they never block the close (the server posts
  // this shift's due jobs on every check, and anything left is a stock matter
  // for the Posting Monitor, not the drawer).
  const issues = recon.issues ?? [];
  if (issues.length) {
    out.push({
      text: issues.length === 1 ? tx('1 bookkeeping check did not pass') : tx('{{n}} bookkeeping checks did not pass', { n: issues.length }),
      hint: tx('A manager needs to look at these before the drawer closes.'),
      items: issues,
    });
  }
  return out;
}

const orderTypeLabel = (type: string | null): string =>
  ({ dine_in: tx('Dine-in'), takeaway: tx('Takeaway'), delivery: tx('Delivery'), counter: tx('Counter') })[type ?? ''] ?? tx('Order');

/** "Table 4 · ORD-123 · Mary · 45,000": enough for a cashier to find it. A shop has neither tables nor order types. */
export function openOrderLine(o: OpenOrderSummary, shop = false): string {
  const where = shop ? null : o.tableName ? tx('Table {{name}}', { name: o.tableName }) : orderTypeLabel(o.orderType);
  const total = toNum(o.totalAmount).toLocaleString();
  return [where, o.orderNumber, o.waiterName, total].filter(Boolean).join(' · ');
}

/** How many distinct problems to announce in the heading. */
export function blockerCount(groups: BlockerGroup[]): number {
  return groups.reduce((n, g) => n + (g.count ?? g.items?.length ?? 1), 0);
}

/* ------------------------------------------- per-account tender reconciliation */

/** One wallet / bank / clearing account's shift movement, ready to render. */
export interface TenderAccountRow {
  accountId: string;
  /** The payment method(s) that collect into this account, e.g. "MTN MoMo". */
  label: string;
  accountName: string;
  accountCode: string;
  opening: number;
  /** False when nobody recorded an opening balance for this account. */
  openingKnown: boolean;
  received: number;
  refunds: number;
  /** Settlements and drawer transfers in (+) / out (−) of the account this shift. */
  otherMovements: number;
  /** opening + received − refunds + otherMovements (server-computed). */
  expected: number;
  /** Still sitting with the provider, not yet swept to the bank. */
  pendingSettlement: number;
  /** What the cashier says the provider shows now, or null if not counted. */
  counted: number | null;
  /** counted − expected, or null when uncounted. */
  variance: number | null;
}

const toNum = (v: unknown) => {
  const n = Number(v ?? 0);
  return Number.isFinite(n) ? n : 0;
};

/**
 * Fold the ledger's per-account movement together with the opening balances
 * captured at shift open and whatever the cashier has counted so far.
 *
 * Shared by the Cash Register panel and the Close Shift dialog so the two can
 * never show a cashier different numbers for the same account. Physical drawer
 * cash is deliberately absent — it is counted on its own, with pay-ins,
 * pay-outs and adjustments the server folds into `expectedCash`.
 */
export function tenderAccountRows(input: {
  /** Accounts to report on, from `shiftTrackedAccounts(methods)`. */
  accounts: { accountId: string; label: string; accountName: string; accountCode: string }[];
  recon?: SessionReconciliationData;
  /** `CashSession.openingAccounts` — accountId → observation. */
  openingAccounts?: Record<string, any>;
  /** Closing figures being entered right now, accountId → amount. */
  counted?: Record<string, number>;
}): TenderAccountRow[] {
  const byAccount = new Map<string, ReconAccount>();
  for (const a of input.recon?.accounts ?? []) byAccount.set(a.accountId, a);

  return input.accounts.map((a) => {
    const r = byAccount.get(a.accountId);
    // Opening observations are stored as `{ observed, ledger, difference }` by
    // accountObservations(); older sessions stored a bare number.
    const raw = input.openingAccounts?.[a.accountId];
    const received = toNum(r?.receipts);
    const refunds = toNum(r?.refunds);
    // Prefer the server's figures: they are what the close is validated against.
    // The fallback only covers an older API that does not send them yet.
    const openingKnown = r?.openingKnown ?? raw != null;
    const opening = r?.opening != null ? toNum(r.opening) : toNum(typeof raw === 'object' && raw !== null ? raw.observed : raw);
    const expected = r?.expected != null ? toNum(r.expected) : opening + received - refunds - toNum(r?.settled);
    const countedRaw = input.counted?.[a.accountId];
    const counted = countedRaw == null || Number.isNaN(countedRaw) ? null : Number(countedRaw);
    return {
      accountId: a.accountId,
      label: a.label,
      accountName: a.accountName,
      accountCode: a.accountCode,
      opening,
      openingKnown,
      received,
      refunds,
      expected,
      otherMovements: toNum(r?.settledIn) - toNum(r?.settledOut) + toNum(r?.movementsIn) - toNum(r?.movementsOut),
      pendingSettlement: toNum(r?.pendingSettlement),
      counted,
      variance: counted == null ? null : counted - expected,
    };
  });
}

/**
 * The wallet and bank balances a shift is closed with: what the cashier typed, and 0 for an account nothing went
 * through. Nothing is filled in before the figures of the shift are there: a zero that comes too early stays, and
 * reports all that account took in as missing. An account marked as not counted has no balance.
 */
export function closingBalances(rows: readonly TenderAccountRow[], typed: Record<string, number>,
  notCounted: Record<string, string>, loaded: boolean): Record<string, number> {
  const idle = loaded ? rows.filter((r) => r.expected === 0).map((r) => [r.accountId, 0] as const) : [];
  return Object.fromEntries([...idle, ...Object.entries(typed)].filter(([id]) => !(id in notCounted)));
}
