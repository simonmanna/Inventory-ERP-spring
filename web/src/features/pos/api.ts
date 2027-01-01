import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { idempotentPost } from '@/lib/idempotent-request';
import { customerListsFromScopes, offlineRead, tillListsFromScopes, variantsFromScopes, type TillPlace } from './offline-reads';
import { fetchAllPages } from './paging';
import { submitSaleOperation } from '@/features/pos/offline-queue';
/**
 * POS API hooks + mutations.
 *
 * Conventions:
 *   - `useTillProducts()` returns the active saleable products for a till (`pos:read`);
 *     `useProductsForPos()` is the same list for back-office pickers (`product:read`).
 *   - `usePosHolds()`, `useLookupSku()` are polling-on-focus queries so the
 *     cashier UI is always fresh.
 *   - `useCheckout()` is a mutation; the Idempotency-Key header is generated
 *     client-side and sent so a retry won't double-charge.
 *   - `useManagerOverride()` is called before any privileged request; the
 *     server still re-verifies on the privileged write.
 */
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { useCartStore } from './cart.store';
import type { RefundPolicy } from './till-currency-api';
import type { AutomaticLists, TillPriceList } from './till-price-lists';
import { withSyncedUnits } from './unit-choice';
import type {
  CartLine,
  CheckoutResult,
  HourlyBucket,
  PaymentMethod,
  PaymentTender,
  PosHold,
  PosProduct,
  TopItemRow,
  XReport,
} from './types';

export interface PosProductsParams {
  search?: string;
  categoryId?: string | null;
}

/** The pulled `products` scope as the catalog (offline, registered device). */
async function productsFromScopes(engine: import('@/lib/offline/engine').SyncEngine): Promise<PosProduct[] | undefined> {
  const [rows, units] = await Promise.all([engine.store.getRows('products'), engine.store.getRows('uomConversions')]);
  const live = withSyncedUnits(rows.filter((r) => !r.deletedAt && r.isActive !== false), units);
  return live.length ? (live as unknown as PosProduct[]) : undefined;
}

/** Where a catalogue read comes from: the back-office product list, or the till's own route (W4). */
const CATALOG_SOURCES = {
  office: { url: '/products', key: 'pos-products', lastGood: 'pos-products-all' },
  till: { url: '/pos/catalog/products', key: 'pos-till-products', lastGood: 'pos-till-products-all' },
} as const;

function useCatalog(params: PosProductsParams, source: keyof typeof CATALOG_SOURCES) {
  const { url, key, lastGood } = CATALOG_SOURCES[source];
  const search = params.search?.trim() || undefined;
  return useQuery({
    queryKey: search ? [key, 'search', search, params.categoryId ?? null] : [key, 'all'],
    networkMode: search ? 'online' : 'always', // offlineRead serves the last good answer (ADR-S083 O2)
    queryFn: async () => {
      if (search) {
        const res = await api.get<{ data: PosProduct[] }>(url, {
          params: { page: 1, pageSize: 200, search, categoryId: params.categoryId || undefined },
        });
        return (res.data.data ?? []).filter((p) => p.isActive !== false);
      }
      const all = await offlineRead(lastGood, () => fetchAllPages<PosProduct>(async (page, pageSize) =>
        (await api.get<{ data: PosProduct[]; meta?: { totalPages?: number } }>(url, { params: { page, pageSize } })).data),
      productsFromScopes);
      return all.filter((p) => p.isActive !== false);
    },
    select: (items: PosProduct[]) => (params.categoryId && !search
      ? items.filter((p) => p.categoryId === params.categoryId) : items),
    staleTime: 60_000,
  });
}

/**
 * The POS catalog for back-office pickers (needs `product:read`). Without a search term: the FULL active catalog
 * (every page), kept as the read's last good answer and served from the pulled `products` scope when the server is
 * unreachable; the category filter applies to that complete list. With a search term: the server's name/SKU search
 * (one page), scoped to the category on the server.
 */
export function useProductsForPos(params: PosProductsParams = {}) {
  return useCatalog(params, 'office');
}

/**
 * W4: the same catalog as a till reads it, through `GET /pos/catalog/products` (`pos:read`). A cashier or waiter
 * has no back-office product permission; the rows carry what a sale needs and no cost price.
 */
export function useTillProducts(params: PosProductsParams = {}) {
  return useCatalog(params, 'till');
}

/** W4: the till's category strip (`GET /pos/catalog/categories`, `pos:read`). */
export function useTillCategories() {
  return useQuery({
    queryKey: ['pos-till-categories'],
    networkMode: 'always',
    queryFn: () => offlineRead('pos-till-categories', async () =>
      (await api.get<Array<{ id: string; name: string; parentId?: string | null }>>('/pos/catalog/categories')).data ?? []),
    staleTime: 5 * 60_000,
  });
}

/** One variant of a product as the till's picker offers it (no cost price). */
export interface TillVariantOption {
  id: string;
  productId: string;
  productCode: string;
  productName: string;
  name: string;
  displayName: string;
  sku: string | null;
  barcode: string | null;
  salesPrice: string | number;
  length?: string | number | null;
  width?: string | number | null;
  height?: string | number | null;
  description?: string | null;
}

/** W4: the active variants of a product for the till's variant picker (`GET /pos/catalog/variants`, `pos:read`). */
export function useTillVariantOptions(productId: string | undefined, enabled = true) {
  return useQuery({
    queryKey: ['pos-till-variants', productId],
    enabled: !!productId && enabled,
    staleTime: 30_000,
    networkMode: 'always', // offlineRead serves the synced sizes (ADR-S083 O2): "No variants" stopped the sale
    queryFn: () => offlineRead(`pos-till-variants:${productId}`,
      async () => (await api.get<TillVariantOption[]>('/pos/catalog/variants', { params: { productId } })).data ?? [],
      (engine) => variantsFromScopes<TillVariantOption[]>(engine, productId!)),
  });
}

/**
 * ADR-S113: the price lists a cashier may choose from at the till of this shift, with the rules the tiles show their
 * prices by (`GET /pos/catalog/price-lists`, `pos:read`). Empty when there is nothing to choose. Read again now and then:
 * a till is not loaded anew when the office offers another list. Without a connection they come from what the till has
 * synced, for its `place`.
 */
export function useTillPriceLists(cashSessionId: string | undefined, enabled: boolean, place: TillPlace) {
  return useQuery({
    queryKey: ['pos-till-price-lists', cashSessionId],
    enabled: enabled && !!cashSessionId,
    networkMode: 'always',
    staleTime: 60_000,
    refetchInterval: 5 * 60_000,
    // Kept on the device by register, not by shift: there would be one more copy of every list with each shift.
    queryFn: () => offlineRead(`pos-till-price-lists:${place.registerId ?? ''}`, async () =>
      (await api.get<TillPriceList[]>('/pos/catalog/price-lists', { params: { cashSessionId } })).data ?? [],
      (engine) => tillListsFromScopes(engine, place)),
  });
}

/** ADR-S113: the price lists a customer has without anybody choosing one (`GET /pos/customers/:id/price-list`). */
export function useCustomerPriceLists(partnerId: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['pos-customer-price-lists', partnerId],
    enabled: enabled && !!partnerId,
    networkMode: 'always',
    staleTime: 60_000,
    queryFn: () => offlineRead(`pos-customer-price-lists:${partnerId}`, async () =>
      (await api.get<AutomaticLists>(`/pos/customers/${partnerId}/price-list`)).data,
      (engine) => customerListsFromScopes(engine, partnerId!)),
  });
}

/** One member of staff who may work a till, as `GET /pos/auth/staff` lists them. */
export interface TillStaff {
  id: string;
  firstName: string;
  lastName: string | null;
  email: string;
  hasPin: boolean;
  roles: string[];
  /** May take payments; may approve a shift handover or close. Absent from an older API: then nobody is left out. */
  canSell?: boolean;
  canApproveShift?: boolean;
}

/** W4: the till's staff names (`GET /pos/auth/staff`, `pos:read`), for pickers such as the shift handover. */
export function useTillStaff(enabled = true) {
  return useQuery({
    queryKey: ['pos-till-staff'],
    enabled,
    staleTime: 5 * 60_000,
    queryFn: async () => (await api.get<TillStaff[]>('/pos/auth/staff')).data ?? [],
  });
}

export function usePosHolds(status: 'open' | 'recalled' | 'cancelled' = 'open') {
  return useQuery({
    queryKey: ['pos-holds', status],
    queryFn: async () => (await api.get<PosHold[]>('/pos/holds', { params: { status } })).data,
    refetchInterval: 10_000,
  });
}

export function useLookupSku(sku: string | null) {
  return useQuery({
    queryKey: ['pos-lookup', sku],
    queryFn: async () => {
      if (!sku) return [];
      const res = await api.get<PosProduct[]>('/pos/lookup', { params: { sku } });
      return res.data;
    },
    enabled: !!sku,
    staleTime: 60_000,
  });
}

export interface CheckoutBody {
  lines: CartLine[];
  tenders?: PaymentTender[];
  paymentMethod?: PaymentMethod;
  amountTendered?: number;
  transactionDiscountPercent?: number;
  overrideById?: string;
  cashSessionId?: string;
  branchId?: string;
  reference?: string;
  notes?: string;
  partnerId?: string;
}

export function useCheckout() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: CheckoutBody) => {
      return idempotentPost<CheckoutResult>('/pos/checkout', body);
    },
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-holds'] });
      qc.invalidateQueries({ queryKey: ['pos-reports'] });
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'expected'] });
      qc.invalidateQueries({ queryKey: ['cash-session', 'movements'] });
    },
  });
}

/**
 * Void / refund a settled sale. Targets the new Order→Invoice→Receipt pipeline
 * (`POST /pos/invoices/:id/refund`) — the id is the Invoice id returned at
 * checkout. `invoiceId` travels in the URL only; the body carries just the
 * whitelisted fields (forbidNonWhitelisted would 400 on extras). The cashier's
 * current open cash session is attached so the refund cash-out reconciles.
 */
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

export function useCreateHold() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { name: string; notes?: string; lines: CartLine[]; partnerId?: string; branchId?: string; cashSessionId?: string }) => {
      const res = await api.post<PosHold>('/pos/holds', body);
      return res.data;
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-holds'] }),
  });
}

export function useRecallHold() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.post<PosHold>(`/pos/holds/${id}/recall`)).data,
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

export interface OverrideVerifyBody {
  email?: string;
  pin?: string;
  password?: string;
  overrideKind: 'discount' | 'void' | 'manual_refund' | 'price_change';
}
export interface OverrideVerifyResult {
  managerId: string;
  managerName: string;
  managerEmail: string;
  overrideKind: string;
}

export function useVerifyOverride() {
  return useMutation({
    mutationFn: async (body: OverrideVerifyBody) =>
      (await api.post<OverrideVerifyResult>('/pos/override/verify', body)).data,
  });
}

export function useSetManagerPin() {
  return useMutation({
    mutationFn: async (pin: string) => (await api.post('/pos/override/pin', { pin })).data,
  });
}

export function useXReport(cashSessionId?: string) {
  return useQuery({
    queryKey: ['pos-reports', 'x', cashSessionId ?? 'open'],
    queryFn: async () =>
      (await api.get<XReport>('/pos/reports/x-report', { params: { cashSessionId } })).data,
    refetchInterval: 15_000,
    retry: false,
  });
}

export function useZReport(cashSessionId?: string) {
  return useQuery({
    queryKey: ['pos-reports', 'z', cashSessionId ?? 'open'],
    queryFn: async () =>
      (await api.get<XReport>('/pos/reports/z-report', { params: { cashSessionId } })).data,
    retry: false,
  });
}

export function useSalesByHour(date: string) {
  return useQuery({
    queryKey: ['pos-reports', 'hourly', date],
    queryFn: async () => (await api.get<{ date: string; buckets: HourlyBucket[] }>('/pos/reports/sales-by-hour', { params: { date } })).data,
    enabled: !!date,
  });
}

export function useTopItems(fromDate: string, toDate: string, limit = 20) {
  return useQuery({
    queryKey: ['pos-reports', 'top-items', fromDate, toDate, limit],
    queryFn: async () =>
      (await api.get<TopItemRow[]>('/pos/reports/top-items', { params: { fromDate, toDate, limit } })).data,
    enabled: !!fromDate && !!toDate,
  });
}

// ---- POS self-service auth ----

// ---- POS Settings ----

/** `GET /pos/settings` → `retail` (R-series contract). Every field optional: an older API answers none. */
export interface RetailSettings {
  cashRounding?: { increment?: number; mode?: 'nearest' | 'down' | 'up'; appliesTo?: 'cash' | 'all' };
  serialCapture?: 'off' | 'prompt' | 'required';
  lotCapture?: 'auto' | 'prompt';
  expiredStock?: 'allow' | 'warn' | 'block';
  scaleBarcode?: { enabled?: boolean; prefixes?: string[]; itemDigits?: number; valueDigits?: number; valueType?: 'weight' | 'price' | string; valueDecimals?: number };
  returnWindowDays?: number | null;
  refundToStoreCredit?: boolean;
  noSaleRequiresApproval?: boolean;
  /** A line below what it costs needs a manager's approval and a reason; the sale keeps both. */
  belowCostRequiresApproval?: boolean;
  /** So does a line that earns less than the smallest margin set for it (Sales → Margin Floors). */
  minimumMarginRequiresApproval?: boolean;
  autoPrintReceipt?: boolean;
  taxExemptCustomers?: boolean;
  /** Returns without a receipt: off | refunded to store credit only | cash or store credit. */
  noReceiptReturns?: 'off' | 'store_credit' | 'any';
  /** Taking items off a sale, or giving up a parked one, needs a manager's PIN. */
  removalsRequireApproval?: boolean;
  /** The till asks for the PIN again after this many minutes without a touch; null = never. */
  idleLockMinutes?: number | null;
  /** Only a device registered under Point of Sale → Devices takes payments. */
  registeredTillsOnly?: boolean;
}

/** `multiCurrency` of the POS settings (ADR-S106). */
export interface MultiCurrencySettings {
  /** How a refund of a sale paid in another currency may be paid out, and the way offered first. */
  refundPolicies?: RefundPolicy[];
  defaultRefundPolicy?: RefundPolicy;
  /** From this age on the till shows a rate as an old one (hours; 0 = never). Absent on an older server: 24. */
  rateOldAfterHours?: number;
}

/** Sidebar visibility of optional Point of Sale pages. Absent = shown. */
export interface PosNavVisibility {
  showDashboard?: boolean;
  showKitchenDisplay?: boolean;
  showKitchenReports?: boolean;
}

export function usePosSettings() {
  // The sidebar asks on every page: without this, a user outside the POS got a "Missing permission" toast each time.
  const canRead = useAuthStore((st) => st.hasPermission(PERMISSIONS.pos.read));
  return useQuery({
    queryKey: ['pos-settings'],
    enabled: canRead,
    networkMode: 'always', // offlineRead serves the last good answer (ADR-S083 O2)
    queryFn: () => offlineRead('pos-settings', async () => (await api.get<{
      posMode?: string;
      sharedDrawer?: boolean;
      /** False: the cash of the tills never goes to a bank, so no till screen offers one (absent on an older API: true). */
      tillBanking?: boolean;
      /** A manager approves a shift handover with a PIN (absent on an older API: true). */
      handoverNeedsManager?: boolean;
      /** That manager may be the one who hands over or takes over the till (absent: no). */
      handoverCashierMayApprove?: boolean;
      /** offline = local-only install, no connectivity checks; online = monitor the server link. */
      connectionMode?: 'offline' | 'online';
      /** Show expected closing amounts while closing/handing over a shift.
       *  Default true; false = blind close (count first, figures after). */
      showClosingAmounts?: boolean;
      /** F-03: the ONE discount-approval threshold. Never hardcode it again. */
      discountApproval?: { tier1: number; tier1Amount?: number };
      /** ADR-S098: the resolved capability profile (absent on an older API). */
      capabilities?: Partial<import('./capabilities').PosCapabilities>;
      /** R-series retail settings (docs/spec/pos-retail.md); absent on an older API. */
      retail?: RetailSettings;
      /** The head and foot of the shop's receipts, for what the till prints by itself. */
      receipt?: { businessName?: string | null; contact?: string[]; taxId?: string | null; footer?: string | null;
        /** The company's second currency on receipts with today's rate; null when none is chosen or it has no rate. */
        equivalent?: { currency: string; rate: number | string; decimals: number } | null };
      /** ADR-S106: tills that take other currencies; absent on an older API. */
      multiCurrency?: MultiCurrencySettings;
    } & PosNavVisibility>('/pos/settings')).data),
    staleTime: 60_000,
  });
}

/**
 * Whether the cash of the tills goes to a bank (POS Settings). Not known until the settings are read: a screen offers
 * no bank yet, so none flashes up in a company that keeps none. True for a user who may not read them.
 */
export function useTillBanking(): boolean | undefined {
  const { data, isLoading } = usePosSettings();
  return data ? data.tillBanking !== false : isLoading ? undefined : true;
}

export function useUpdatePosSettings() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (data: { posMode?: string; sharedDrawer?: boolean; tillBanking?: boolean; handoverNeedsManager?: boolean; handoverCashierMayApprove?: boolean; connectionMode?: 'offline' | 'online'; showClosingAmounts?: boolean } & PosNavVisibility) =>
      (await api.patch('/pos/settings', data)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-settings'] }),
  });
}

// ---- POS self-service auth ----

export function usePosChangePin() {
  return useMutation({
    mutationFn: async (input: { currentPin: string; newPin: string }) =>
      (await api.post('/pos/auth/change-pin', input)).data,
  });
}

export function usePosChangePassword() {
  return useMutation({
    mutationFn: async (input: { currentPassword: string; newPassword: string }) =>
      (await api.post('/pos/auth/change-password', input)).data,
  });
}