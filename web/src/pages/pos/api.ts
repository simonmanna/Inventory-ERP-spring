import { useEffect, useReducer } from 'react';
import type { TipInput } from '@/features/pos/tips';
import { CUSTOMERS_KEPT, CUSTOMERS_SHOWN, matchingCustomers } from '@/features/pos/customer-search';
import { idempotentPost } from '@/lib/idempotent-request';
import { chosenPricelist, draftPricing } from '@/features/pos/cart-payload';
import type { ApprovalKind, OverrideKind, TillApproval } from '@/features/pos/sale-approval';
import { creditStatusKey, lastKnownCredit } from '@/features/pos/payment-rules';
import type { QuoteRounding } from '@/features/pos/retail-money';
import { offlineShifts, posEngine, routePosWrite } from '@/features/pos/pos-sync';
import { keepShift, keptShift } from '@/features/pos/kept-shift';
import { isRecordedOffline } from '@/features/pos/pos-ops';
import { submitCashOperation } from '@/features/pos/cash-operation';
import type { CashCounterpart } from '@/features/pos/till-cash';
import type { RegisterDrawer } from '@/features/pos/till-cash-book';
import { useAuthStore } from '@/stores/auth.store';
import { pointDeviceAtRegister, REGISTER_CHANGED } from '@/features/pos/till-register';
import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import { submitEntitySaleOperation, submitSaleOperation, syncSessionOperations } from '@/features/pos/offline-queue';
/**
 * POS terminal — API client.
 *
 * Builds on top of `@/features/pos/api` (cart store hooks) and adds the
 * domain pieces the terminal UI needs:
 *   - Product categories (strip)
 *   - Partner (customer) search + create
 *   - Cash registers + sessions (shift open/close)
 *
 * Endpoint map:
 *   /products                    → Product list (with category included)
 *   /product-categories          → Category strip
 *   /partners                    → Customer search
 *   /cash-registers              → List of registers
 *   /cash-sessions               → Open / close shift
 *   /pos/checkout                → POST sale
 *   /pos/holds                   → Hold / recall / cancel
 *   /pos/reports/{x,z}-report    → Shift reports
 *   /pos/reports/{sales-by-hour,top-items}
 *   /pos/override/{verify,pin}   → Manager PIN flow
 */
import { useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { serverUnreachable } from '@/lib/api';
import { api } from '@/lib/api';
import { useCartStore } from '@/features/pos/cart.store';
import type { PaginatedResult } from '@erp/shared';
import type {
  CashRegister, CashSession, Category, Customer, Product, MovementsResponse,
  ChangeLegInput, Order, InvoiceResult, PaymentResult, PaymentTender, Receipt, ReceiptLine,
  CreditStatus, SettleMode,
  BelowCostRow, PriceListSalesReport, ReportCurrencies, TillProfitReport, ShiftHandoverRow, CurrencyTakingsReport,
} from './types';

/* ============== Catalog ============== */

export function useCategories() {
  return useQuery({
    queryKey: ['pos-categories'],
    queryFn: async () => (await api.get<PaginatedResult<Category>>('/product-categories', { params: { pageSize: 200 } })).data?.data ?? [],
    staleTime: 60_000,
  });
}

export function useProductsForPos(params: { search?: string; categoryId?: string | null } = {}) {
  return useQuery({
    queryKey: ['pos-products', params],
    queryFn: async () => {
      // F19 — filter by category ON THE SERVER. The old code fetched only page 1
      // (200 rows) across all categories and filtered client-side, so a category
      // whose products fell beyond that first page showed up empty. The server
      // already supports `categoryId`; scoping the query means the 200-row window
      // is per-category, not global.
      const res = await api.get<{ data: Product[]; meta?: { total?: number } }>('/products', {
        params: {
          page: 1,
          pageSize: 200,
          search: params.search || undefined,
          categoryId: params.categoryId || undefined,
        },
      });
      return (res.data.data ?? []) as unknown as Product[];
    },
    staleTime: 30_000,
  });
}

/** Barcode/SKU lookup — runs only when sku is non-empty. */
export function useLookupSku(sku: string | null) {
  return useQuery({
    queryKey: ['pos-lookup', sku],
    queryFn: async () => {
      if (!sku) return [];
      const res = await api.get<Product[]>('/pos/lookup', { params: { sku } });
      return res.data;
    },
    enabled: !!sku,
    staleTime: 60_000,
  });
}

/* ============== Customers (Partners with isCustomer=true) ============== */

/**
 * Active customers, for the sale. The list stays on the device; a search asks the server, and looks in that list until it
 * answers. Without a connection the list is all there is.
 */
export function useCustomers(q?: string): { data: Customer[] } {
  const read = async (search?: string) => (await api.get<PaginatedResult<Customer>>('/partners', {
    params: {
      type: 'customer', status: 'active', sortBy: 'name', sortOrder: 'asc', pageSize: search ? CUSTOMERS_SHOWN : CUSTOMERS_KEPT, search,
    },
  })).data?.data ?? [];
  const kept = useQuery({ queryKey: ['pos-customers', ''], queryFn: () => read() });
  const found = useQuery({ queryKey: ['pos-customers', q], enabled: !!q, queryFn: () => read(q) });
  return { data: (q && found.data) || matchingCustomers(kept.data ?? [], q ?? '').slice(0, CUSTOMERS_SHOWN) };
}

export function useCreateCustomer() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { name: string; phone?: string; email?: string }) => {
      const full = { ...body, isCustomer: true };
      // ADR-S083 O2: offline on a registered device → customer.upsert op; the device-minted id is the server id too.
      try {
        await routePosWrite('/partners', full, undefined, false);
      } catch (e) {
        if (isRecordedOffline(e)) {
          return { id: e.op.clientId, name: body.name, phone: body.phone ?? null, email: body.email ?? null,
            isCustomer: true } as unknown as Customer;
        }
        throw e;
      }
      return (await api.post<Customer>('/partners', full)).data;
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-customers'] }),
  });
}

/* ============== Cash registers + sessions (shifts) ============== */

/** The registers of the Cash Register page. A cashier without `cash_register:read` gets the list of the till. */
export function useCashRegisters(): { data?: Array<Pick<CashRegister, 'id' | 'code' | 'name'>> } {
  const all = tillUserCan('cash_register:read');
  const full = useQuery({
    queryKey: ['cash-registers'],
    queryFn: async () => (await api.get<PaginatedResult<CashRegister>>('/cash-registers')).data?.data ?? [],
    enabled: all,
    staleTime: 5 * 60_000,
  });
  const till = useTillRegisters(!all);
  return all ? full : till;
}

/** A register as the till's open-shift dialog lists it. */
export interface TillRegister {
  id: string;
  code: string;
  name: string;
  branchId: string | null;
  locationId: string | null;
}

/**
 * W4: the active registers a cashier may open a shift on (`GET /cash-registers/for-till`, `cash_session:open`).
 * The back-office list above needs `cash_register:read`, which a till role does not hold.
 */
export function useTillRegisters(enabled = true) {
  return useQuery({
    queryKey: ['pos-till-registers'],
    queryFn: async () => (await api.get<TillRegister[]>('/cash-registers/for-till')).data ?? [],
    enabled: enabled && tillUserCan('cash_session:open'),
    staleTime: 5 * 60_000,
  });
}

/** What the GL says is currently in a register's drawer — the figure the open-shift dialog compares against. */
export function useDrawerBalance(registerId?: string, enabled = true) {
  return useQuery({
    queryKey: ['cash-register-drawer-balance', registerId],
    queryFn: async () => (await api.get<{
      ledger: number;
      /** ADR-S106: the register's drawers of other currencies and what the ledger says each holds. */
      currencies?: Array<{ currencyCode: string; decimals: number; accountId: string; ledger: number | string }>;
      /** ADR-S106 section 20: all its drawers by name, the company's own last; only where it has more than one. */
      drawers?: RegisterDrawer[];
    }>(`/cash-registers/${registerId}/drawer-balance`)).data,
    enabled: !!registerId && enabled,
    staleTime: 10_000,
    retry: false,
  });
}

/**
 * W5: point this device at a register whose shift is already open (a waiter's own tablet, on which no cashier has
 * signed in). The device remembers the register exactly as it does when a shift is opened or found on it, so every
 * till screen then works on that shift.
 */
export function joinTill(cashRegisterId: string): void {
  pointDeviceAtRegister(useAuthStore.getState().organization?.id, cashRegisterId);
}

/** One open shift a device may join: who runs it and on which register; no amounts. */
export interface OpenTill {
  id: string;
  cashRegisterId: string;
  userId: string;
  status: string;
  openedAt: string;
  cashierName: string | null;
  cashRegister: { id: string; code: string; name: string; branchId: string | null; locationId: string | null; branchName: string | null };
}

/** W5: the shifts that are open now (`GET /cash-sessions/open-tills`, `pos:read`), asked for while the till is locked. */
export function useOpenTills(enabled = true) {
  return useQuery({
    queryKey: ['cash-session', 'open-tills'],
    queryFn: async () => (await api.get<OpenTill[]>('/cash-sessions/open-tills')).data ?? [],
    enabled,
    staleTime: 0,
    refetchInterval: 15_000, // a shift a cashier opens a moment later shows up without signing in again
    retry: false,
  });
}

/** Returns the cashier's currently-open session (across all registers), if any. */
export function useOpenSession() {
  const org = useAuthStore((s) => s.organization?.id);
  const operator = usePosAuthStore((s) => s.user?.userId);
  // W5: re-read the remembered register when the device joins another till.
  const [, registerChanged] = useReducer((n: number) => n + 1, 0);
  useEffect(() => {
    window.addEventListener(REGISTER_CHANGED, registerChanged);
    return () => window.removeEventListener(REGISTER_CHANGED, registerChanged);
  }, []);
  const registerId = localStorage.getItem(`pos-register:${org}`) ?? undefined;
  return useQuery({
    queryKey: ['cash-session', 'open', org, operator, registerId],
    networkMode: 'always', // overlays offline-opened shifts when the server is unreachable (ADR-S083 O2)
    queryFn: async () => {
      // ADR-S083 O2: a shift opened offline on this device is the open shift until the server has it.
      const local = (await offlineShifts(registerId))[0] as unknown as CashSession | undefined;
      try {
        // W4: staff without cash_session:read (a waiter on a till whose shift a cashier opened) ask the till route,
        // which names the open shift and carries no amounts.
        const route = tillUserCan('cash_session:read') ? '/cash-sessions/open' : '/cash-sessions/open-for-till';
        const res = await api.get<CashSession | null>(route, { params: { registerId } });
        // W4: the till remembers the register of a shift it finds (as it does when the shift is opened here), so staff
        // who sign in by PIN after the cashier find the same shift.
        if (!registerId && org && res.data?.cashRegisterId) localStorage.setItem(`pos-register:${org}`, res.data.cashRegisterId);
        keepShift(org, operator, res.data);
        return res.data ?? local ?? null;
      } catch (e: any) {
        // No answer at all: the till goes on with the shift it knows, also after its computer was restarted.
        const known = e?.response ? undefined : local ?? (keptShift(org, operator, registerId) as CashSession | null);
        if (known) return known;
        throw e;
      }
    },
    // While the first answer is on its way the till goes on with the shift it knows, instead of asking for a new one.
    placeholderData: () => (keptShift(org, operator, registerId) as CashSession | null) ?? undefined,
    // Open session is stable; rely on mutation invalidation, not polling.
    // Long staleTime prevents flicker; no refetchInterval needed. One from the device is asked for again at once.
    staleTime: (q) => ((q.state.data as { kept?: boolean } | null | undefined)?.kept ? 0 : 5 * 60_000),
    refetchOnMount: true,
    refetchOnReconnect: true,
    refetchOnWindowFocus: false,
    retry: 1,
  });
}

/** The open shift on a register, whichever cashier runs it (null when closed). */
export function useRegisterOpenSession(registerId?: string) {
  const org = useAuthStore((s) => s.organization?.id);
  return useQuery({
    queryKey: ['cash-session', 'register-open', org, registerId],
    queryFn: async () => (await api.get<CashSession | null>('/cash-sessions/open', { params: { registerId } })).data ?? null,
    enabled: !!registerId,
    staleTime: 30_000,
  });
}

export function useOpenShift() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { openingCurrencies?: Array<{ currency: string; amount: number; denomination?: Record<string, number> }>; openingSourceAccountId?: string; cashRegisterId: string; openingFloat?: number; notes?: string; openingAccounts?: Record<string, number>; autoAdjust?: boolean; adjustmentReason?: string; approverEmail?: string; managerPin?: string }) =>
      submitCashOperation('/cash-sessions/open', body),
    onSuccess: (session: any) => { if (session?.cashRegisterId) localStorage.setItem(`pos-register:${useAuthStore.getState().organization?.id}`, session.cashRegisterId); qc.invalidateQueries({ queryKey: ['cash-session'] }); },
  });
}

export function useCloseShift() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: {
      closingCounted: number;
      closingAccounts?: Record<string, number>;
      /** Tracked tender accounts deliberately not counted: accountId → reason (manager approval). */
      uncountedAccounts?: Record<string, string>;
      notes?: string;
      varianceReason?: string;
      varianceStatus?: string;
      /** Accepted drawer difference: auto-recorded as a pay-out / pay-in movement. */
      autoAdjustCash?: boolean;
      /** The manager who signs off, chosen from the staff of the till; by e-mail where that list cannot be read. */
      approvedById?: string;
      approverEmail?: string;
      managerPin?: string;
      closingDenomination?: Record<string, number>;
      /** ADR-S106: the count of each drawer of another currency. */
      closingCurrencies?: Array<{ currency: string; counted: number; denomination?: Record<string, number> }>;
      sessionId?: string;
      /** Supervisor's reason for closing over payments that are unconfirmed or refused (pos:override, or their PIN). */
      syncOverrideReason?: string;
    }) => {
      // Best-effort: try to clear this session's unsynced device payments
      // first — the replay is idempotent and works under any sign-in, so a
      // payment the server already recorded (its response was lost) clears
      // itself.
      const left = await syncSessionOperations(body.sessionId);
      // ADR-S083 O2: a registered device pushes its offline ops first, so the close sees them on the server.
      const engine = await posEngine();
      if (engine && !serverUnreachable()) await engine.sync().catch(() => undefined);
      // Readiness 2026-12-08 (finding 3): the server is told how many payments this till still holds (it was
      // always told 0). Their cash is in the drawer but not in the books, so a browser till's close then needs a
      // supervisor's reason; a registered sync device pushes them later and is only warned (ADR-S083).
      return submitCashOperation('/cash-sessions/close', { ...body, pendingSyncCount: left.length });
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/**
 * Manager force-close of another cashier's abandoned shift (blind count +
 * reason). Closed shifts are never reopened; corrections go into a current shift.
 */
export function useForceCloseShift() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ sessionId, ...body }: {
      sessionId: string;
      closingCounted: number;
      notes: string;
      varianceReason?: string;
      closingAccounts?: Record<string, number>;
      uncountedAccounts?: Record<string, string>;
      closingDenomination?: Record<string, number>;
      /** ADR-S106: the count of each drawer of another currency. */
      closingCurrencies?: Array<{ currency: string; counted: number; denomination?: Record<string, number> }>;
    }) => idempotentPost(`/cash-sessions/${sessionId}/force-close`, body),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'history'] });
    },
  });
}

/**
 * Shift handover (module 8) — close the outgoing cashier's session and open a
 * new one on the same register for the incoming cashier in a single atomic step.
 * Requires the incoming cashier's PIN and a manager approval.
 */
export function useShiftHandover() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: {
      cashRegisterId: string;
      closingCounted: number;
      closingAccounts?: Record<string, number>;
      incomingUserId: string;
      incomingPin: string;
      approvedById: string;
      managerPin: string;
      varianceReason?: string;
      openingFloat?: number;
      notes?: string;
      closingDenomination?: Record<string, number>;
      /** ADR-S106: the count of each drawer of another currency; the incoming shift opens with it. */
      closingCurrencies?: Array<{ currency: string; counted: number; denomination?: Record<string, number> }>;
      uncountedAccounts?: Record<string, string>;
    }) => submitCashOperation('/pos/shift/handover', body),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['cash-session'] }),
  });
}

export function useExpectedCash(sessionId?: string) {
  return useQuery({
    queryKey: ['cash-session', 'expected', sessionId],
    queryFn: async () => (await api.get<{ expectedCash: string }>(`/cash-sessions/${sessionId}/expected`)).data,
    enabled: !!sessionId,
    refetchInterval: 15_000,
  });
}

export function useRecordMovement() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { sessionId?: string; movementType: 'pay_in' | 'pay_out' | 'adjustment'; amount: number; /** ADR-S106: the drawer of another currency the movement is of. */ currency?: string; reason?: string; counterpartAccountId?: string; correctionOfSessionId?: string; approvedById?: string; approverEmail?: string; managerPin?: string }) =>
      submitCashOperation('/cash-sessions/movement', body),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/** A cash-drawer opening (LP2b). "No sale" opens the drawer without a sale; loss prevention counts these. */
export function useRecordDrawerOpening() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { sessionId?: string; cashRegisterId?: string; reason: 'sale' | 'refund' | 'cash_movement' | 'no_sale' | 'float' | 'other'; note?: string; overrideById?: string; overridePin?: string }) =>
      submitCashOperation('/pos/cash-drawer/openings', body),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
    },
  });
}

export function useSessionMovements(sessionId?: string) {
  return useQuery({
    queryKey: ['cash-session', 'movements', sessionId],
    queryFn: async () => (await api.get<MovementsResponse>(`/cash-sessions/${sessionId}/movements`)).data,
    enabled: !!sessionId,
    refetchInterval: 10_000,
  });
}

export function useSessionHistory(page = 1, perPage = 20, registerId?: string) {
  return useQuery({
    queryKey: ['cash-session', 'history', page, perPage, registerId],
    queryFn: async () => (await api.get('/cash-sessions/history', { params: { page, perPage, registerId } })).data,
  });
}

export function useRecordBankDeposit() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ sessionId, ...body }: { sessionId: string; amount: number; bankName: string; destinationAccountId?: string; reference?: string; notes?: string; exchangeRate?: number; /** ADR-S106: bank a drawer of another currency; `receivedAmount` is what a bank in the company's currency credited. */ currency?: string; receivedAmount?: number }) =>
      submitCashOperation(`/cash-sessions/${sessionId}/banking`, body),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/** W3: the safe and bank accounts the cashier of a shift may send drawer cash to (no balances). */
export interface DropTarget extends CashCounterpart { bankName?: string | null }
export interface DropTargets {
  sessionId: string; status: string; safes: DropTarget[]; banks: DropTarget[];
  /** Mobile money, and what a cash-out may be spent on. */
  wallets?: DropTarget[]; expenses?: DropTarget[];
  /** Only for those who may read accounts. */
  owner?: DropTarget[]; owed?: DropTarget[];
  /** ADR-S106: the shift's drawers of other currencies; absent on a shift without one. */
  currencies?: Array<{ currency: string; decimals: number }>;
}

/** `GET /cash-sessions/{id}/drop-targets` (cash_session:open). Read when a till cash dialog opens. */
export function useDropTargets(sessionId: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['cash-session', 'drop-targets', sessionId],
    queryFn: async () => (await api.get<DropTargets>(`/cash-sessions/${sessionId}/drop-targets`)).data,
    enabled: !!sessionId && enabled,
    staleTime: 60_000,
    retry: false,
  });
}

/**
 * W3: whether the user a till request runs as holds a permission: the till user who PINned in, else the signed-in
 * user. Used to leave out a request the server would refuse (a refusal shows a message and a console error).
 */
export function tillUserCan(permission: string): boolean {
  const posUser = usePosAuthStore.getState().user;
  return posUser ? posUser.permissions.includes(permission) : useAuthStore.getState().hasPermission(permission);
}

/** W3: what the till can still sell at its stock location (`GET /pos/stock-levels`, pos:read). */
export interface TillStockLevels {
  locationId: string | null;
  products: Array<{ productId: string; variantId: string | null; available: string }>;
  menuItems: Array<{ menuItemId: string; servings: number }>;
}

const NO_LEVELS: TillStockLevels = { locationId: null, products: [], menuItems: [] };

/**
 * Stock levels for the tile badges, refreshed every minute while the till is open. Tolerates an API that predates
 * the route (404 → no badges) and never blocks the till: a failed read shows no badge.
 */
export function useTillStockLevels(cashSessionId: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['pos-stock-levels', cashSessionId ?? null],
    queryFn: async (): Promise<TillStockLevels> => {
      try {
        return (await api.get<TillStockLevels>('/pos/stock-levels', { params: { cashSessionId } })).data ?? NO_LEVELS;
      } catch (e: any) {
        if (e?.response?.status === 404) return NO_LEVELS;
        throw e;
      }
    },
    enabled,
    refetchInterval: 60_000,
    staleTime: 30_000,
    retry: false,
  });
}

export function useUpdateVariance() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { sessionId: string; reason: string; status?: string }) =>
      (await api.patch(`/cash-sessions/${body.sessionId}/variance`, { reason: body.reason, status: body.status })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['cash-session'] }),
  });
}

/**
 * Wave D9: mark a closed shift reconciled. A period closes only when every shift up to its end is reconciled, and
 * no screen offered the step. The cashier of the shift may not do it; an open variance must be reviewed first.
 */
export function useReconcileSession() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { sessionId: string; notes?: string }) =>
      (await api.patch(`/cash-sessions/${body.sessionId}/reconcile`, body.notes ? { notes: body.notes } : {})).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['close-checklist'] });
    },
  });
}

export interface ReconcileDayResult {
  date: string;
  totalSessions: number;
  reconciledCount: number;
  reconciled: string[];
  skippedCount: number;
  skipped: { sessionId: string; reason: string }[];
}

/** Wave D9: reconcile every closed shift opened on one business day; the answer lists the shifts it left out. */
export function useReconcileDay() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (date: string) =>
      (await api.post<ReconcileDayResult>('/cash-sessions/reconcile/daily', { date })).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['close-checklist'] });
    },
  });
}

export function useDailyReconciliation(date?: string) {
  return useQuery({
    queryKey: ['cash-session', 'reconciliation', date],
    queryFn: async () => (await api.get('/cash-sessions/report/daily', { params: { date } })).data,
    enabled: !!date,
  });
}

export function useSessionDetail(sessionId?: string) {
  return useQuery({
    queryKey: ['cash-session', 'detail', sessionId],
    queryFn: async () => (await api.get(`/cash-sessions/${sessionId}`)).data,
    enabled: !!sessionId,
  });
}



/* ============== Held orders ============== */

export function useHeldOrders(status: 'open' | 'recalled' | 'cancelled' = 'open') {
  return useQuery({
    queryKey: ['pos-holds', status],
    queryFn: async () => (await api.get<any[]>('/pos/holds', { params: { status } })).data ?? [],
    refetchInterval: 10_000,
  });
}

export function useCreateHold() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: any) => (await api.post('/pos/holds', body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-holds'] }),
  });
}

export function useRecallHold() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.post(`/pos/holds/${id}/recall`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-holds'] }),
  });
}

export function useCancelHold() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/pos/holds/${id}`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-holds'] }),
  });
}

/* ============== Checkout ============== */

function uuid(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) return (crypto as any).randomUUID();
  return Math.random().toString(36).slice(2) + Date.now().toString(36);
}

export interface CheckoutBody {
  expectedTotal?: number; expectedVersion?: number;
  lines: Array<{
    productId?: string;
    menuItemId?: string;
    sku?: string;
    description: string;
    quantity: number;
    unitPrice: number;
    taxId?: string;
    discountPercent?: number;
    discountType?: 'percentage' | 'fixed_amount';
    discountAmount?: number;
    discountReason?: string;
    note?: string;
    modifiers?: Array<{ modifierId: string; name: string; priceDelta: number }>;
    comboId?: string;
    taxInclusive?: boolean;
  }>;
  tenders?: Array<{
    method: 'cash' | 'bank' | 'card' | 'mobile_money' | 'store_credit' | 'gift_card'; amount: number; reference?: string;
    /** ADR-S106: a tender in a till currency, or (tenderAmount alone) cash handed over in the company's currency. */
    tenderCurrency?: string; tenderAmount?: number; rateId?: string;
  }>;
  paymentMethod?: 'cash' | 'bank' | 'card' | 'mobile_money';
  amountTendered?: number;
  /** ADR-S106: how the change is given when part of it is in another currency. */
  change?: ChangeLegInput[];
  tip?: TipInput;
  transactionDiscountPercent?: number;
  transactionDiscountType?: 'percentage' | 'fixed_amount';
  transactionDiscountAmount?: number;
  discountReason?: string;
  overrideById?: string;
  overridePin?: string;
  /** Why the sale goes below cost (with a manager's approval). */
  belowCostReason?: string;
  /** ADR-S113: what a manager approved at a till without a connection. Only in a sale it keeps for later, never sent over REST. */
  tillApproval?: TillApproval;
  cashSessionId?: string;
  branchId?: string;
  reference?: string;
  notes?: string;
  partnerId?: string;
  /** ADR-S113: the price list chosen for the sale. */
  pricelistId?: string;
  tableId?: string;
  guestCount?: number;
  orderType?: 'dine_in' | 'takeaway' | 'delivery';
  /** 'credit' books the whole bill to the customer's AR — nothing is collected
   *  now, no tenders are sent, and the invoice stays unpaid until settled. */
  settleMode?: SettleMode;
  /** Client-only: the cart's stable Idempotency-Key. Stripped before POST so it
   *  never reaches the (forbidNonWhitelisted) DTO; sent as the header instead. */
  _idemKey?: string;
  /** Client-only: what the manager approved, for the question that goes out with their PIN (`submitSaleOperation`). */
  _approvedKind?: ApprovalKind;
}

export function useCheckout() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ _idemKey, ...body }: CheckoutBody) =>
      submitSaleOperation('/pos/checkout', body, _idemKey ?? uuid()),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-holds'] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-orders', 'open'] });
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['pos-credit'] });
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'expected'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/* ============== Open-tab dine-in (M4) ============== */

export interface TabDocument {
  id: string;
  orderNumber: string;
  status: string;
  /** H2 — optimistic-lock token echoed back on save to reject stale overwrites. */
  version: number;
  subtotal: string;
  discountTotal: string;
  taxAmount: string;
  totalAmount: string;
  lines: Array<{
    id: string; description: string; quantity: string; unitPrice: string; total: string;
    modifiers?: Array<{ modifierId: string | null; name: string; priceDelta: string }>;
  }>;
}

/** The running bill for a table's open tab (null when none is open). */
export function useTab(tableId?: string) {
  return useQuery({
    queryKey: ['pos-tab', tableId],
    enabled: !!tableId,
    queryFn: async () => (await api.get<TabDocument | null>(`/pos/tabs/${tableId}`)).data,
  });
}

/** Add a round of items to a table's tab (creates the tab on the first round). */
export function useAddToTab() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ tableId, ...body }: {
      tableId: string;
      lines: CheckoutBody['lines'];
      partnerId?: string;
      guestCount?: number;
      sendToKitchen?: boolean;
      overrideById?: string;
      transactionDiscountPercent?: number;
      // tableId travels in the URL only — the API DTOs use forbidNonWhitelisted,
      // so leaving it in the body returns 400 "property tableId should not exist".
    }) => (await api.post(`/pos/tabs/${tableId}/items`, { cashSessionId: useCartStore.getState().cashSessionId, ...body })).data,
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-tab', v.tableId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
    },
  });
}

/** Settle a table's tab — posts, takes payment, issues stock, frees the table. */
export function useSettleTab() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ tableId, _idemKey, ...body }: {
      tableId: string;
      expectedTotal?: number; expectedVersion?: number;
      overrideById?: string;
      overridePin?: string;
      /** Why the sale goes below cost (with a manager's approval). */
      belowCostReason?: string;
      tenders?: CheckoutBody['tenders'];
      paymentMethod?: 'cash' | 'bank' | 'card' | 'mobile_money';
      amountTendered?: number;
      change?: ChangeLegInput[];
      tip?: TipInput;
      transactionDiscountPercent?: number;
      transactionDiscountType?: 'percentage' | 'fixed_amount';
      transactionDiscountAmount?: number;
      discountReason?: string;
      cashSessionId?: string;
      settleMode?: SettleMode;
      /** Customer picked at charge time; moved onto the order before billing. */
      partnerId?: string;
      _idemKey?: string;
    }) => submitSaleOperation(`/pos/tabs/${tableId}/settle`, body, _idemKey ?? uuid()),
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-tab', v.tableId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-orders', 'open'] });
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['pos-credit'] });
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'expected'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/* ============== Odoo-style multi-order (Orders panel) ============== */

export interface OpenOrderRow {
  id: string;
  orderNumber: string;
  orderType: 'dine_in' | 'takeaway' | 'delivery' | null;
  status: string;
  openedAt: string;
  tableId: string | null;
  tableName: string | null;
  waiterId: string | null;
  waiterName: string | null;
  partnerId: string | null;
  customerName: string | null;
  guestCount: number | null;
  totalAmount: number;
  /** The shift the order was opened in and its till: it is paid there, and refused at any other. */
  cashSessionId?: string | null;
  registerName?: string | null;
  /** ADR-S113: the price list chosen for it, null for none. */
  pricelistId?: string | null;
  pricelistName?: string | null;
}

export interface OpenOrdersFeed { count: number; rows: OpenOrderRow[]; }

/** Rehydrated open order for the terminal to resume from (tab view + cart context). */
export type OrderResumeView = TabDocument & {
  tableId: string | null;
  orderType: 'dine_in' | 'takeaway' | 'delivery' | null;
  partnerId: string | null;
  /** ADR-S113: the price list chosen for the sale and who approved it as it is saved; null for none. */
  pricelistId?: string | null;
  pricelistName?: string | null;
  saleApproval?: KeptApproval | null;
};

/** A manager's approval the server keeps with a sale on a chosen price list, for exactly that sale (ADR-S113). */
export interface KeptApproval {
  managerId: string;
  managerName: string;
  kinds: ApprovalKind[];
  reason?: string | null;
  approvedAt: string;
}

/** Keep a manager's approval with the saved sale, so that it can be parked and paid later without a second PIN. */
export function useApproveSale() {
  return useMutation({
    mutationFn: async ({ orderId, ...body }: {
      orderId: string; kinds: ApprovalKind[]; expectedVersion: number; reason?: string;
      /** Without them it is approved by whoever is signed in at the till, if they may. */
      managerId?: string; pin?: string;
    }) => (await api.post<KeptApproval | null>(`/pos/orders/${orderId}/approval`, body, { silentForbidden: true } as object)).data,
  });
}

/** Live feed of every open order across all types + a count for the nav badge. */
export function useOrdersList(filter: { orderType?: string; search?: string } = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-orders', 'open', filter.orderType ?? '', filter.search ?? ''],
    enabled,
    refetchInterval: 10_000,
    queryFn: async () =>
      (await api.get<OpenOrdersFeed>('/pos/orders/open', {
        params: {
          ...(filter.orderType ? { orderType: filter.orderType } : {}),
          ...(filter.search ? { search: filter.search } : {}),
        },
      })).data,
  });
}

/** Rehydrate any open order (table-bound or tableless) so the terminal can resume it. */
export function useResumeOrder() {
  return useMutation({
    mutationFn: async (orderId: string) =>
      (await api.get<OrderResumeView>(`/pos/orders/${orderId}/resume`)).data,
  });
}

/** Settle any open order by id (tableless walk-in / retail, or a dine-in order
 *  chosen from the Orders panel). Mirrors useSettleTab. */
export function useSettleOrder() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, _idemKey, ...body }: {
      orderId: string;
      expectedTotal?: number; expectedVersion?: number;
      overrideById?: string;
      overridePin?: string;
      /** Why the sale goes below cost (with a manager's approval). */
      belowCostReason?: string;
      tenders?: CheckoutBody['tenders'];
      paymentMethod?: 'cash' | 'bank' | 'card' | 'mobile_money';
      amountTendered?: number;
      change?: ChangeLegInput[];
      tip?: TipInput;
      transactionDiscountPercent?: number;
      transactionDiscountType?: 'percentage' | 'fixed_amount';
      transactionDiscountAmount?: number;
      discountReason?: string;
      cashSessionId?: string;
      settleMode?: SettleMode;
      /** Customer picked at charge time; moved onto the order before billing. */
      partnerId?: string;
      _idemKey?: string;
      _approvedKind?: ApprovalKind;
    }) => submitSaleOperation(`/pos/orders/${orderId}/settle`, body, _idemKey ?? uuid()),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-orders', 'open'] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['pos-credit'] });
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'expected'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/**
 * Auto-save: replace the table's open order with the current item set. This is
 * the source-of-truth write for the "one open order per table" model — the cart
 * on screen always equals the server order. Empty `lines` frees the table.
 */
export function useSaveTab() {
  const qc = useQueryClient();
  return useMutation({
    // H2 — echo the last-read tab version so the server rejects a stale
    // full-replace from another device (409). Callers may pass an explicit
    // `expectedVersion` (captured synchronously when leaving a table); otherwise
    // we read the currently-loaded tab's version from the cart store.
    mutationFn: async ({ tableId, expectedVersion, ...body }: {
      tableId: string; lines: CheckoutBody['lines']; partnerId?: string; guestCount?: number; expectedVersion?: number;
      /** Fix F-RESURRECT: true only when the client intends to START a new order
       *  on this table (cart not yet bound to a server order + the table was just
       *  re-read as empty). A plain auto-save never sets it — the server rejects a
       *  no-order save without it, so a stale persisted cart cannot resurrect a
       *  settled bill as a new order. */
      newRound?: boolean;
    }) => {
      const version = expectedVersion ?? useCartStore.getState().tabVersion;
      return (await api.post<TabDocument | null>(
        `/pos/tabs/${tableId}/save`,
        // partnerId null, not left out: a customer taken off the cart must come off the saved order too
        { ...draftPricing(useCartStore.getState()), cashSessionId: useCartStore.getState().cashSessionId, ...body, partnerId: body.partnerId ?? null, ...(version != null ? { expectedVersion: version } : {}) },
        // An order save on a till's own LAN answers in well under a second. The
        // 30s default meant a dead service froze the terminal for half a minute
        // per keystroke before it could fall back to the local cart.
        { timeout: 8000 },
      )).data;
    },
    onSuccess: (data, variables) => {
      // Absorb the server's new version so the NEXT save carries a fresh token —
      // but ONLY if we're still on the table this save was for. A fire-and-forget
      // flush for a table we just LEFT (handleTableClick) resolves after the cart
      // has already switched; without this guard it would stamp the old table's
      // version onto the now-current table's token and every next save would 409.
      if (
        data && typeof data.version === 'number' &&
        useCartStore.getState().tableId === variables.tableId
      ) {
        useCartStore.getState().setTabVersion(data.version);
      }
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-orders', 'open'] });
      // Note: we deliberately do NOT invalidate ['pos-tab', tableId] here — the
      // local cart is already the source of truth; refetching would fight typing.
    },
  });
}

/** Fire the table's current saved order to the kitchen display (KDS / KOT). */
export function useFireKitchen() {
  return useMutation({
    mutationFn: async (body: { tableId: string }) =>
      (await api.post<{ count: number }>(`/pos/tabs/${body.tableId}/fire-kitchen`, {})).data,
  });
}

/** Print a pre-payment bill for a table's draft order. The caller says so itself when the bill was printed before (403). */
export function usePrintBill() {
  return useMutation({
    mutationFn: async (body: { invoiceId: string }) =>
      (await api.post(`/pos/receipts/${body.invoiceId}/print-bill`, {}, { silentForbidden: true } as any)).data,
  });
}

/** A copy of a bill that was printed before: for a manager, and it leaves a trace. */
export function useReprintBill() {
  return useMutation({
    mutationFn: async (body: { invoiceId: string; reason: string }) =>
      (await api.post(`/pos/receipts/${body.invoiceId}/reprint-bill`, { reason: body.reason })).data,
  });
}

/** Print only the items not yet included on any previous bill print. */
export function usePrintAdditionalBill() {
  return useMutation({
    mutationFn: async (body: { invoiceId: string }) =>
      (await api.post(`/pos/receipts/${body.invoiceId}/print-additional-bill`, {})).data,
  });
}

/** Print the KOT (delta items only) to the thermal kitchen printer. */
export function usePrintKot() {
  return useMutation({
    mutationFn: async (body: { invoiceId: string }) =>
      (await api.post(`/pos/receipts/${body.invoiceId}/print-kot`, {})).data,
  });
}

/** Reprint a receipt (admin-only, requires reason for reprint). */
export function useReprintReceipt() {
  return useMutation({
    mutationFn: async (body: { invoiceId: string; reason?: string }) =>
      (await api.post(`/pos/receipts/${body.invoiceId}/reprint`, { reason: body.reason })).data,
  });
}

export interface ReceiptListParams {
  page?: number;
  pageSize?: number;
  search?: string;
  /** Without it the server lists the sales only. */
  kind?: 'all' | 'payment';
  paymentMode?: string;
  settlementStatus?: string;
  dateFrom?: string;
  dateTo?: string;
}

export function useReceipts(params: ReceiptListParams) {
  return useQuery({
    queryKey: ['receipts', params],
    queryFn: async () => (await api.get<PaginatedResult<Receipt>>('/pos/receipts', { params })).data,
  });
}

export function useReceipt(id: string | undefined) {
  return useQuery({
    queryKey: ['receipt', id],
    queryFn: async () => (await api.get<Receipt & { lines: ReceiptLine[] }>(`/pos/receipts/${id}`)).data,
    enabled: !!id,
  });
}

export function useRefundSale() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ _idemKey, invoiceId, ...body }: { invoiceId: string; reason: string; cashSessionId?: string; overrideById: string; overridePin?: string; stockDisposition: 'restock' | 'waste' | 'no_return'; lines?: Array<{ lineId: string; quantity: number }>; refundTo?: 'original' | 'store_credit'; /** ADR-S106: how cash that came in another currency goes back. */ refundPolicy?: 'base_original' | 'tender_original' | 'tender_current'; _idemKey: string }) =>
      submitSaleOperation(`/pos/invoices/${invoiceId}/refund`, { ...body, cashSessionId: body.cashSessionId ?? useCartStore.getState().cashSessionId }, _idemKey),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['pos-store-credit'] });
      // W2b: a cash refund leaves the drawer, so the shift's expected cash and movements are read again.
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['session-reconciliation'] });
    },
  });
}
export const useVoidSale = useRefundSale;

/* ============== Store credit ============== */

/** The customer's redeemable store-credit balance (0 when none / no customer). */
export function useStoreCredit(partnerId?: string) {
  return useQuery({
    queryKey: ['pos-store-credit', partnerId],
    enabled: !!partnerId,
    queryFn: async () =>
      (await api.get<{ balance: number; expiresAt: string | null }>(`/pos/loyalty/credit/${partnerId}`)).data,
    staleTime: 15_000,
  });
}

/* ============== Manager override ============== */

/* ============== Send To Kitchen ============== */

export function useSendToKitchen() {
  return useMutation({
    mutationFn: async (body: {
      label: string;
      tableId?: string;
      items: Array<{ productId: string; productName: string; notes?: string }>;
    }) => (await api.post('/pos/kds/send-to-kitchen', body)).data,
  });
}

export function useVerifyOverride() {
  return useMutation({
    mutationFn: async (body: { email?: string; pin?: string; password?: string; overrideKind: OverrideKind }) =>
      (await api.post('/pos/override/verify', body)).data,
  });
}

export function useSetManagerPin() {
  return useMutation({
    mutationFn: async (pin: string) => (await api.post('/pos/override/pin', { pin })).data,
  });
}

export function useVerifyPin() {
  return useMutation({
    mutationFn: async (pin: string) => (await api.post('/pos/override/verify-pin', { pin })).data,
  });
}

/* ============== Reports ============== */

export function useXReport(cashSessionId?: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'x', cashSessionId ?? 'auto'],
    queryFn: async () => (await api.get('/pos/reports/x-report', { params: { cashSessionId } })).data,
    enabled,
    refetchInterval: enabled ? 15_000 : false,
    retry: false,
  });
}

export function useZReport(cashSessionId?: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'z', cashSessionId ?? 'auto'],
    queryFn: async () => (await api.get('/pos/reports/z-report', { params: { cashSessionId } })).data,
    enabled,
    retry: false,
  });
}

/**
 * Filters shared by every range report. The API rejects unknown values rather
 * than ignoring them, so the UI must send exactly what `filter-options` offered.
 */
export interface ReportFilters {
  waiterId?: string;
  paymentMethod?: string;
  orderType?: string;
  search?: string;
  categoryId?: string;
  status?: string;
  itemSearch?: string;
  registerId?: string;
}

/** Blank strings mean "no filter" — never send them as a value. */
const clean = (f: ReportFilters = {}): Record<string, string | undefined> => {
  const out: Record<string, string | undefined> = {};
  for (const [k, v] of Object.entries(f)) {
    const trimmed = typeof v === 'string' ? v.trim() : v;
    if (trimmed) out[k] = trimmed as string;
  }
  return out;
};

/** Stable cache key for a filter set (object identity would thrash the cache). */
const filterKey = (f: ReportFilters = {}) =>
  Object.entries(clean(f)).sort(([a], [b]) => a.localeCompare(b)).map(([k, v]) => `${k}:${v}`).join('|') || 'none';

/**
 * Dropdown values for the report filter bar, scoped to the visible date range —
 * so a manager can only pick a waiter/category that actually rang up a sale in
 * the range, and an empty table always means "no sales", never "bad filter".
 */
export function useReportFilterOptions(fromDate: string, toDate: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'filter-options', fromDate, toDate],
    queryFn: async () => (await api.get('/pos/reports/filter-options', { params: { fromDate, toDate } })).data,
    enabled: !!fromDate && !!toDate && enabled,
    staleTime: 60_000,
  });
}

export function useSalesByHour(fromDate: string, toDate: string, hours?: string, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'hourly', fromDate, toDate, hours ?? 'all', filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/sales-by-hour', { params: { fromDate, toDate, hours: hours || undefined, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useSalesSummary(fromDate: string, toDate: string, groupBy: 'day' | 'week' | 'month', filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'sales-summary', fromDate, toDate, groupBy, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/sales-summary', { params: { fromDate, toDate, groupBy, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** What the tills earned: sales, what the goods cost, and the company's expenses of the same days. */
export function useTillProfit(fromDate: string, toDate: string, groupBy: 'day' | 'week' | 'month', enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'profit-loss', fromDate, toDate, groupBy],
    queryFn: async () => (await api.get<TillProfitReport>('/pos/reports/profit-loss', { params: { fromDate, toDate, groupBy } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** The currencies the reports can be read in, with the rate of `toDate`, the report's last day. */
export function useReportCurrencies(toDate: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'currencies', toDate],
    queryFn: async () => (await api.get<ReportCurrencies>('/pos/reports/currencies', { params: { toDate } })).data,
    enabled: !!toDate && enabled,
  });
}

export function useTopItems(fromDate: string, toDate: string, limit = 20, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'top-items', fromDate, toDate, limit, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/top-items', { params: { fromDate, toDate, limit, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useSalesReport(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'sales-report', fromDate, toDate, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/sales-report', { params: { fromDate, toDate, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useWaiterReport(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'waiter-report', fromDate, toDate, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/waiter-report', { params: { fromDate, toDate, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** The lines sold below cost in these days, with their reasons and approvals. */
export function useBelowCostSales(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  const { waiterId, search } = filters;
  return useQuery({
    queryKey: ['pos-reports', 'below-cost-sales', fromDate, toDate, filterKey({ waiterId, search })],
    queryFn: async () => (await api.get<BelowCostRow[]>('/pos/reports/below-cost-sales', {
      params: { fromDate, toDate, ...clean({ search }), cashierId: waiterId?.trim() || undefined },
    })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** The sales made with a price list in these days, by list and one by one, with who approved the list (ADR-S113). */
export function usePriceListSales(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  const { waiterId, registerId, search } = filters;
  return useQuery({
    queryKey: ['pos-reports', 'price-list-sales', fromDate, toDate, filterKey({ waiterId, registerId, search })],
    queryFn: async () => (await api.get<PriceListSalesReport>('/pos/reports/price-list-sales', {
      params: { fromDate, toDate, ...clean({ registerId, search }), cashierId: waiterId?.trim() || undefined },
    })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** The shifts handed over in these days: who to whom, approved by whom, and the cash. */
export function useShiftHandovers(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  const { registerId } = filters;
  return useQuery({
    queryKey: ['pos-reports', 'shift-handovers', fromDate, toDate, filterKey({ registerId })],
    queryFn: async () => (await api.get<ShiftHandoverRow[]>('/pos/reports/shift-handovers', {
      params: { fromDate, toDate, ...clean({ registerId }) },
    })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** ADR-S106: the money the tills took in other currencies on these days, and what their drawers hold now. */
export function useCurrencyTakings(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  const { registerId } = filters;
  return useQuery({
    queryKey: ['pos-reports', 'currency-takings', fromDate, toDate, filterKey({ registerId })],
    queryFn: async () => (await api.get<CurrencyTakingsReport>('/pos/reports/currency-takings', {
      params: { fromDate, toDate, ...clean({ registerId }) },
    })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/** Whether that money agrees with the ledger: every drawer, shift, payment and refund, with a sentence per difference. */
export function useCurrencyCheck(registerId?: string) {
  return useQuery({
    queryKey: ['pos-reports', 'currency-reconciliation', registerId ?? 'all'],
    queryFn: async () => (await api.get<{ ok: boolean; issues: string[] }>('/pos/reports/currency-reconciliation', {
      params: { cashRegisterId: registerId || undefined },
    })).data,
  });
}

export function useCashierShiftSummary(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  const { waiterId, registerId, status } = filters;
  return useQuery({
    queryKey: ['pos-reports', 'cashier-shift-summary', fromDate, toDate, filterKey({ waiterId, registerId, status })],
    queryFn: async () =>
      (await api.get('/pos/reports/cashier-shift-summary', {
        // The endpoint keys the cashier as `cashierId`; the bar calls it waiterId.
        params: { fromDate, toDate, ...clean({ registerId, status }), cashierId: waiterId?.trim() || undefined },
      })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useCashierReport(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'cashier-report', fromDate, toDate, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/cashier-report', { params: { fromDate, toDate, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useOrderReport(fromDate: string, toDate: string, filters: ReportFilters = {}, includeCancelled = false, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'order-report', fromDate, toDate, filterKey(filters), includeCancelled],
    queryFn: async () =>
      (await api.get('/pos/reports/order-report', {
        params: { fromDate, toDate, ...clean(filters), includeCancelled: includeCancelled ? 'true' : undefined },
      })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useSoldItems(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'sold-items', fromDate, toDate, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/sold-items', { params: { fromDate, toDate, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useItemSales(fromDate: string, toDate: string, itemKey: string | undefined, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'item-sales', fromDate, toDate, itemKey ?? 'all', filterKey(filters)],
    queryFn: async () =>
      (await api.get('/pos/reports/item-sales', { params: { fromDate, toDate, itemKey: itemKey || undefined, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/**
 * Per-ITEM server attribution, grouped by day or shift. Answers "who sold this
 * item", which the order-level waiter reports cannot: one order is frequently
 * rung up by more than one waiter.
 */
export function useItemsByServer(
  fromDate: string,
  toDate: string,
  groupBy: 'day' | 'shift' | 'none',
  filters: ReportFilters = {},
  enabled = true,
) {
  return useQuery({
    queryKey: ['pos-reports', 'items-by-server', fromDate, toDate, groupBy, filterKey(filters)],
    queryFn: async () =>
      (await api.get('/pos/reports/items-by-server', { params: { fromDate, toDate, groupBy, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

export function useItemsByGroup(fromDate: string, toDate: string, filters: ReportFilters = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-reports', 'items-by-group', fromDate, toDate, filterKey(filters)],
    queryFn: async () => (await api.get('/pos/reports/items-by-group', { params: { fromDate, toDate, ...clean(filters) } })).data,
    enabled: !!fromDate && !!toDate && enabled,
  });
}

/* ============================================================================
 * Orders → Invoices → Receipts (DDD split).
 *
 * The operational Order is created up-front and edited freely (no GL/stock).
 * "Generate Bill" mints the Invoice (deducts stock, posts AR); payment settles
 * it and emits a typed Receipt. IDs travel in the URL (never the body — the API
 * uses forbidNonWhitelisted), matching the existing tab hooks.
 * ==========================================================================*/

export interface OrderLineBody {
  productId?: string;
  menuItemId?: string;
  sku?: string;
  description: string;
  quantity: number;
  unitPrice: number;
  taxId?: string;
  discountPercent?: number;
  discountType?: 'percentage' | 'fixed_amount';
  discountAmount?: number;
  discountReason?: string;
  note?: string;
  modifiers?: Array<{ modifierId: string; name: string; priceDelta: number }>;
  variantId?: string;
  variantName?: string;
  variantPrice?: number;
  accompanimentOptionIds?: string[];
  accompanimentNames?: string[];
  accompanimentPriceImpact?: number;
  comboId?: string;
  taxInclusive?: boolean;
  /** P5 course grouping for fire/hold. */
  course?: number;
}

/** Fetch a single order with its (non-cancelled) items. */
export function useOrder(orderId?: string) {
  return useQuery({
    queryKey: ['pos-order', orderId],
    enabled: !!orderId,
    queryFn: async () => (await api.get<Order>(`/pos/orders/${orderId}`)).data,
  });
}

/** The current open (un-billed) order on a table, or null. */
export function useOrderByTable(tableId?: string) {
  return useQuery({
    queryKey: ['pos-order', 'by-table', tableId],
    enabled: !!tableId,
    queryFn: async () => (await api.get<Order | null>(`/pos/orders/by-table/${tableId}`)).data,
  });
}

export function useCreateOrder() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: {
      orderType?: 'dine_in' | 'takeaway' | 'delivery';
      tableId?: string; partnerId?: string; waiterId?: string; branchId?: string;
      cashSessionId?: string; guestCount?: number; notes?: string; lines?: OrderLineBody[];
    }) => {
      // POS remediation W6: a create whose response was lost is resent under the same key and the server returns the
      // order it already made instead of opening a second one. #113 review: the key is the cart's sale key, not the
      // payload's — the next attempt usually carries more lines, and must still find the first order.
      const cart = useCartStore.getState();
      return (await api.post<Order>('/pos/orders', { ...draftPricing(cart), ...chosenPricelist(cart), ...body },
        { headers: { 'Idempotency-Key': `order-create-${cart.idempotencyKey}` } })).data;
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-orders'] });
    },
  });
}

/** Auto-save: replace the order's whole item set (optimistic-lock via expectedVersion). */
export function useSaveOrderItems() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, ...body }: {
      orderId: string; lines: OrderLineBody[]; expectedVersion?: number;
      guestCount?: number; transactionDiscountPercent?: number;
      /** The manager who agreed that items leave the sale, where the company asks for one. */
      removalApprovedById?: string; removalPin?: string;
    }) => (await api.put<Order>(
      `/pos/orders/${orderId}/items`,
      // null, not left out: a customer taken off the cart must come off the saved order too (name and prices)
      {
        ...draftPricing(useCartStore.getState()), ...chosenPricelist(useCartStore.getState()),
        partnerId: useCartStore.getState().customer?.id ?? null, ...body,
      },
      { timeout: 8000 },
    )).data,
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-order', v.orderId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
    },
  });
}

/** Append a round of items (optionally fire to kitchen). */
export function useAddOrderItems() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, ...body }: {
      orderId: string; lines: OrderLineBody[]; sendToKitchen?: boolean;
      guestCount?: number; overrideById?: string; transactionDiscountPercent?: number;
    }) => (await api.post<Order>(`/pos/orders/${orderId}/items`, body)).data,
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-order', v.orderId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
    },
  });
}

export function useFireOrderKitchen() {
  const qc = useQueryClient();
  return useMutation({
    // P5 — optional `course` fires only that course's items (fire/hold).
    mutationFn: async (body: { orderId: string; course?: number }) =>
      (await api.post<{ count: number; message?: string }>(
        `/pos/orders/${body.orderId}/fire-kitchen`,
        body.course != null ? { course: body.course } : {},
      )).data,
    onSuccess: (_d, v) => qc.invalidateQueries({ queryKey: ['pos-order', v.orderId] }),
  });
}

export function useMoveOrderTable() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, targetTableId }: { orderId: string; targetTableId: string }) =>
      (await api.post(`/pos/orders/${orderId}/move`, { targetTableId })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-tables'] }),
  });
}

export function useMergeOrders() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, sourceOrderId }: { orderId: string; sourceOrderId: string }) =>
      (await api.post(`/pos/orders/${orderId}/merge`, { sourceOrderId })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-tables'] }),
  });
}

/**
 * A-016 — void one line off an open order. The server records who, why, how
 * much and (for an item the kitchen already has) which manager approved it, and
 * pulls the line off the KDS. Omit `quantity` to void the whole line.
 *
 * The server answers 403 when the line was already fired and no approval was
 * supplied; the caller collects a manager PIN and retries.
 */
export function useVoidOrderItem() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, itemId, ...body }: {
      orderId: string; itemId: string; reason: string; quantity?: number;
      overrideById?: string; overridePin?: string;
    }) => (await api.delete(`/pos/orders/${orderId}/items/${itemId}`, { data: body })).data,
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-order', v.orderId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-kds'] });
    },
  });
}

export function useCancelOrder() {
  const qc = useQueryClient();
  return useMutation({
    /* `overrideById` / `overridePin` carry a manager's approval — the server
     * demands one once the kitchen already holds food on this order. */
    mutationFn: async ({ orderId, reason, overrideById, overridePin }: {
      orderId: string; reason?: string; overrideById?: string; overridePin?: string;
    }) =>
      (await api.post(`/pos/orders/${orderId}/cancel`, { reason, overrideById, overridePin })).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-orders', 'open'] });
    },
  });
}

export function useReopenOrder() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { orderId: string }) =>
      (await api.post(`/pos/orders/${body.orderId}/reopen`, {})).data,
    onSuccess: (_d, v) => qc.invalidateQueries({ queryKey: ['pos-order', v.orderId] }),
  });
}

/** Generate the bill/invoice from an order (deducts stock, posts AR). */
export function useGenerateInvoice() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ orderId, ...body }: {
      orderId: string;
      paymentMode?: 'cash' | 'card' | 'mobile_money' | 'mixed' | 'credit';
      transactionDiscountPercent?: number;
      transactionDiscountType?: 'percentage' | 'fixed_amount';
      transactionDiscountAmount?: number;
      discountReason?: string;
      branchId?: string;
    }) => idempotentPost<InvoiceResult>(`/pos/orders/${orderId}/invoice`, body),
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-order', v.orderId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
    },
  });
}

/** Receive one or more payments and settle the invoice. */
export function useReceivePayment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ invoiceId, own, ...body }: {
      invoiceId: string;
      /** The key of this very payment when it is tried again; null for a new one (`submitEntitySaleOperation`). */
      own: string | null;
      tenders?: PaymentTender[];
      paymentMethod?: 'cash' | 'bank' | 'card' | 'mobile_money';
      amountTendered?: number; cashSessionId?: string;
      /** ADR-S106: how the change of a payment in another currency is given. */
      change?: ChangeLegInput[];
      // When true, tenders summing to LESS than the balance leave the invoice
      // partially settled (table stays held). Default false = settle in full.
      allowPartial?: boolean;
    }) => submitEntitySaleOperation(`/pos/invoices/${invoiceId}/payments`, body, own),
    onSuccess: () => refreshAfterPayment(qc),
  });
}

/** Everything on screen that a payment on a bill changes; also after one whose answer was lost has been recovered. */
export function refreshAfterPayment(qc: QueryClient) {
  for (const key of ['pos-tables', 'pos-reports', 'pos-credit', 'customer-statement', 'invoice', 'cash-session', 'receipts', 'receipt']) {
    qc.invalidateQueries({ queryKey: [key] });
  }
}

/** Settle an invoice on credit (postpaid house account). */
export function useSettleCredit() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ invoiceId, ...body }: { invoiceId: string; partnerId?: string; notes?: string }) =>
      (await api.post<PaymentResult>(`/pos/invoices/${invoiceId}/credit`, body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-tables'] }),
  });
}

/* ============== Credit / receivables ============== */

/** A customer's credit standing — drives the Charge dialog's credit panel. `orderId` is the saved sale being charged:
 *  the dialog adds its amount, so the server leaves it out. */
export function useCreditInfo(partnerId?: string, orderId?: string | null) {
  const qc = useQueryClient();
  return useQuery({
    queryKey: creditStatusKey(partnerId, orderId),
    enabled: !!partnerId,
    placeholderData: () => lastKnownCredit<CreditStatus>(qc, partnerId),
    queryFn: async () => (await api.get<CreditStatus>(`/pos/customers/${partnerId}/credit`, { params: orderId ? { orderId } : {} })).data,
  });
}

export interface OpenCreditInvoice {
  invoiceId: string;
  invoiceNumber: string;
  issueDate: string;
  partnerId: string;
  partnerName: string;
  totalAmount: number;
  amountPaid: number;
  amountResidual: number;
  daysOutstanding: number;
}

export interface OpenCreditFeed {
  rows: OpenCreditInvoice[];
  total: number;
  page: number;
  pageSize: number;
  totalOutstanding: number;
  customersOwing: number;
  oldestDebtDays: number;
}

/** The receivables worklist: every open credit invoice, oldest first. */
export function useOpenCreditInvoices(params: { partnerId?: string; search?: string; page?: number; pageSize?: number } = {}, enabled = true) {
  return useQuery({
    queryKey: ['pos-credit', 'open', params],
    queryFn: async () => (await api.get<OpenCreditFeed>('/pos/credit/open', { params })).data,
    enabled,
  });
}

/** Write off an invoice's outstanding balance (admin/manager). */
export function useWriteOffInvoice() {
  const qc = useQueryClient();
  return useMutation({
    // F-04: a write-off moves money, so it carries a durable operation key like
    // every other money route — a lost response replays instead of writing off
    // the same balance twice.
    mutationFn: async ({ invoiceId, reason }: { invoiceId: string; reason: string }) =>
      submitEntitySaleOperation(`/pos/invoices/${invoiceId}/write-off`, { reason }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-reports'] }),
  });
}

/* ============================================================================
 * Split bills — divide one table's open tab into independently-payable bills.
 * Item/bill ids travel in the URL (never the body — forbidNonWhitelisted). Every
 * mutation returns the full refreshed SplitState so the dialog stays in sync.
 * ==========================================================================*/

export interface SplitLine {
  id: string;
  description: string;
  quantity: number;
  unitPrice: number;
  discountPercent: number;
  lineTotal: number;
  assignedQty: number;
  unassignedQty: number;
  modifiers: string[];
}

export interface SplitBillItem {
  sourceItemId: string;
  description: string;
  quantity: number;
  lineTotal: number;
}

export interface SplitBill {
  id: string;
  label: string;
  status: 'open' | 'settled' | 'void';
  splitType: 'item' | 'even' | 'percent';
  partnerId: string | null;
  invoiceId: string | null;
  totalAmount: number;
  amountPaid: number;
  items: SplitBillItem[];
  /** How cash is rounded and what the bill comes to in cash; on an open bill, where the company rounds cash. */
  rounding?: QuoteRounding | null;
}

export interface SplitState {
  tableId: string;
  sourceOrderId: string | null;
  lines: SplitLine[];
  bills: SplitBill[];
  summary: {
    tableTotal: number;
    assignedTotal: number;
    unassignedTotal: number;
    paidTotal: number;
    outstandingTotal: number;
    fullyAssigned: boolean;
    openBills: number;
  };
  splitActive: boolean;
}

export interface SettleSplitResult {
  billId: string;
  invoiceId: string;
  invoiceNumber?: string;
  settlementStatus: string;
  change: number;
  tableClosed: boolean;
  alreadySettled?: boolean;
  receiptHtml?: string;
}

type AssignItem = { sourceItemId: string; quantity: number };

/** The split workspace for a table (lines + bills + running balance). */
export function useSplitState(tableId?: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-split', tableId],
    enabled: !!tableId && enabled,
    queryFn: async () => (await api.get<SplitState>(`/pos/tabs/${tableId}/split`)).data,
  });
}

export function useAddSplitBills() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ tableId, count }: { tableId: string; count?: number }) =>
      (await api.post<SplitState>(`/pos/tabs/${tableId}/split/bills`, { count })).data,
    onSuccess: (_d, v) => qc.invalidateQueries({ queryKey: ['pos-split', v.tableId] }),
  });
}

export function useSplitEqually() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ tableId, count = 2 }: { tableId: string; count?: number }) =>
      (await api.post<SplitState>(`/pos/tabs/${tableId}/split/equal`, { count })).data,
    onSuccess: (data) => qc.setQueryData(['pos-split', data.tableId], data),
  });
}

export function useCancelSplit() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ tableId }: { tableId: string }) =>
      (await api.post<SplitState>(`/pos/tabs/${tableId}/split/cancel`, {})).data,
    onSuccess: (_d, v) => {
      qc.invalidateQueries({ queryKey: ['pos-split', v.tableId] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
    },
  });
}

export function useAssignSplitItems() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ billId, items }: { billId: string; tableId?: string; items: AssignItem[] }) =>
      (await api.post<SplitState>(`/pos/split-bills/${billId}/assign`, { items })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-split'] }),
  });
}

export function useUnassignSplitItems() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ billId, items }: { billId: string; tableId?: string; items: AssignItem[] }) =>
      (await api.post<SplitState>(`/pos/split-bills/${billId}/unassign`, { items })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-split'] }),
  });
}

export function useMoveSplitItems() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ billId, targetBillId, items }: { billId: string; targetBillId: string; items: AssignItem[] }) =>
      (await api.post<SplitState>(`/pos/split-bills/${billId}/move/${targetBillId}`, { items })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-split'] }),
  });
}

export function useMergeSplitBills() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ billId, targetBillId }: { billId: string; targetBillId: string }) =>
      (await api.post<SplitState>(`/pos/split-bills/${billId}/merge/${targetBillId}`, {})).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-split'] }),
  });
}

export function useDeleteSplitBill() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ billId }: { billId: string }) =>
      (await api.delete<SplitState>(`/pos/split-bills/${billId}`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-split'] }),
  });
}

export function useSettleSplitBill() {
  const qc = useQueryClient();
  return useMutation({
    // `billId` is in the URL and `tableId` is client-only (invalidation) — send
    // ONLY whitelisted fields in the body (the DTO is forbidNonWhitelisted).
    mutationFn: async (vars: {
      billId: string;
      tableId?: string;
      tenders?: PaymentTender[];
      paymentMethod?: 'cash' | 'bank' | 'card' | 'mobile_money';
      amountTendered?: number;
      change?: ChangeLegInput[];
      cashSessionId?: string;
      expectedTotal?: number;
      tip?: TipInput;
      /** A manager's approval of this bill (a line below cost, a discount over the limit). */
      overrideById?: string;
      overridePin?: string;
      belowCostReason?: string;
      _idemKey?: string;
      _approvedKind?: ApprovalKind;
    }) => {
      const body = {
        overrideById: vars.overrideById, overridePin: vars.overridePin, belowCostReason: vars.belowCostReason, _approvedKind: vars._approvedKind,
        tenders: vars.tenders,
        paymentMethod: vars.paymentMethod,
        amountTendered: vars.amountTendered,
        change: vars.change,
        tip: vars.tip,
        cashSessionId: vars.cashSessionId, expectedTotal: vars.expectedTotal,
      };
      return submitEntitySaleOperation(`/pos/split-bills/${vars.billId}/settle`, body);
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-split'] });
      qc.invalidateQueries({ queryKey: ['pos-tables'] });
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['cash-session'] });
    },
  });
}
