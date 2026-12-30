import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { idempotentPost } from '@/lib/idempotent-request';
import { api } from '@/lib/api';
import { unlessRefused } from './report-center-api';

// ---- Types (Sales / order-to-cash, ADR-S011) ----

/** ADR-S094 §4.1: the commercial status. Approval, delivery and invoicing are separate dimensions. */
export type SalesOrderStatus = 'draft' | 'confirmed' | 'done' | 'cancelled';
/** The legacy combined value (pending_approval / in_fulfilment), derived by the API for one release (ADR-S094 §4.6). */
export type SalesOrderStage = 'draft' | 'pending_approval' | 'confirmed' | 'in_fulfilment' | 'done' | 'cancelled';
/** ADR-S094 §4.2: approval of a draft sale, bound to its content. */
export type SalesApprovalStatus = 'not_required' | 'required' | 'pending' | 'approved' | 'rejected';
/** Steps the signed-in user may take now: approval and confirm on a draft; keeping open credit after confirm. */
export type SalesOrderAction = 'submit_approval' | 'withdraw_approval' | 'approve' | 'reject' | 'confirm' | 'keep_credit';
/** ADR-S094 §4.4: where the money of a sale stands, from its posted documents. */
export type SalesPaymentStatus = 'no_charge' | 'not_invoiced' | 'unpaid' | 'partially_paid' | 'paid' | 'credit_balance'
  | 'refunded' | 'credited' | 'written_off';
export type SalesCreditStatus = 'none' | 'partial' | 'full';
export type SalesSettlementStatus = 'open' | 'settled';
export type DeliveryStatus = 'none' | 'partial' | 'full';
export type InvoiceStatus = 'nothing' | 'to_invoice' | 'partial' | 'invoiced';
export type ChangeRequestStatus = 'draft' | 'pending_approval' | 'applied' | 'rejected';

export interface LineQuantities {
  ordered: number;
  cancelled: number;
  reserved: number;
  delivered: number;
  billable: number;
  grossInvoiced: number;
  credited: number;
  netInvoiced: number;
  returned: number;
  remaining: number;
  outstandingBillable: number;
}

export interface SalesOrderLine {
  id?: string;
  sortOrder?: number;
  productId: string | null;
  productName?: string | null;
  productCode?: string | null;
  /** ADR-S058: product variant (required for a product with variants). */
  variantId?: string | null;
  variantName?: string | null;
  description: string;
  quantity: number;
  uomId?: string | null;
  uomCode?: string | null;
  uomFactor?: number;
  unitPrice: number;
  listPrice?: number;
  discountPercent: number;
  priceSource?: string;
  taxId: string | null;
  taxInclusive?: boolean;
  lineSubtotal?: number;
  lineTax?: number;
  lineTotal?: number;
  promisedDate?: string | null;
  sourceLocationId?: string | null;
  closedShort?: boolean;
  closeShortReason?: string | null;
  qty?: LineQuantities;
  /** ADR-S094 C2b: invoiced but not dispatched yet; its revenue waits in the contract liability until the goods leave. */
  qtyDeferred?: number;
  /** Revenue of {@link qtyDeferred}, in the company's functional currency. */
  amountDeferred?: number;
  qtyCancelled?: number;
  trackInventory?: boolean;
  /** Serial-tracked product: deliveries and returns name one serial number per unit. */
  serialTracking?: boolean;
}

/** A payment mode of the organization (`GET /sales/orders/payment-modes`): cash, mobile money or bank. */
export interface SalePaymentMode {
  id: string; code: string; label: string; kind: 'cash' | 'mobile_money' | 'bank' | 'card'; provider: string | null;
  accountId: string | null; accountName: string | null; accountCode: string | null; requiresReference: boolean;
}

export type FiscalOperationStatus = 'pending' | 'sent' | 'unknown' | 'review' | 'succeeded' | 'failed';
/** One operation on the fiscal outbox (ADR-S094 §5.5, C4b): one invoice or credit note of a sale. */
export interface FiscalOperation {
  id: string;
  ownerKind: 'document';
  salesOrderId: string | null;
  invoiceId: string | null;
  provider: string;
  operation: 'issue' | 'cancel' | 'correct' | 'credit_note';
  requestRef: string;
  status: FiscalOperationStatus;
  attempts: number;
  submissions?: number;
  lastError: string | null;
  externalRef: string | null;
  fiscalNumber: string | null;
  requestPayload?: Record<string, unknown> | null;
  reason: string | null;
  resolution: string | null;
  resolvedAt: string | null;
  createdAt: string;
  updatedAt: string;
}

/** Sales Order settings (V833): the order's Delivery %, counted by lines or by value (one server formula). */
export interface OrderDeliveryProgress { basis: 'lines' | 'value'; ratio: number | null; linesComplete: number; linesTotal: number }

export interface SalesOrder {
  id: string;
  deliveryProgress?: OrderDeliveryProgress;
  /** D1: the discount limit of the person who last saved the lines (null = the company-wide limit). */
  discountLimitPercent?: number | string | null;
  number: string;
  revision: number;
  /** Optimistic-lock counter: sent back on save so a stale copy cannot overwrite a newer edit (SO-11). */
  version?: number;
  status: SalesOrderStatus;
  stage?: SalesOrderStage;
  approvalStatus?: SalesApprovalStatus;
  approvalJustification?: string | null;
  approvalSubmittedAt?: string | null;
  approvedAt?: string | null;
  /** Steps the signed-in user may take now (drafts only). */
  actions?: SalesOrderAction[];
  /** An approval whose automatic confirm was refused: the order stays an approved draft. */
  confirmError?: string;
  onHold: boolean;
  holdReason: string | null;
  holdKind: 'manual' | 'credit' | 'customer' | null;
  approvalReasons: string[];
  deliveryStatus: DeliveryStatus;
  invoiceStatus: InvoiceStatus;
  /** ADR-S094 §4.4 financial outcome (stored; the detail recomputes it live). */
  paymentStatus?: SalesPaymentStatus;
  creditStatus?: SalesCreditStatus;
  settlementStatus?: SalesSettlementStatus;
  amountInvoiced?: number;
  amountCredited?: number;
  amountWrittenOff?: number;
  amountReceived?: number;
  amountRefunded?: number;
  amountRetainedAsCredit?: number;
  /** Negative when the customer is owed money on this sale. */
  amountOutstanding?: number;
  advanceHeld?: number;
  /** Credit of this sale the customer may still use, be refunded or keep on account (detail only). */
  openCredit?: number;
  /** ADR-S094 C2b: revenue invoiced before the goods left, held as a contract liability (functional currency, detail only). */
  revenueDeferred?: number;
  partnerId: string;
  partnerName: string | null;
  quotationId: string | null;
  quotationNumber: string | null;
  branchId: string | null;
  locationId: string | null;
  siteId: string | null;
  deliveryAddress: string | null;
  deliveryMethod: 'delivery' | 'collect';
  paymentTermId: string | null;
  currencyCode: string;
  exchangeRate: number;
  customerRef: string | null;
  priority?: number;
  paymentMode?: 'credit' | 'cash';
  /** V852: `direct` = a direct sale (registered in one step, docs/spec/sales-direct.md). */
  saleType?: 'order' | 'direct';
  deliverLater?: boolean;
  /** V855: the payment given with a direct sale that still waits for an approval; received when the sale is completed. */
  plannedTenders?: { tenders: Array<{ paymentModeId: string; label: string; amount: string; reference: string | null }>; takenById: string | null; takenAt: string } | null;
  /** A draft waiting for a credit decision (list and detail). */
  creditRequestPending?: boolean;
  /** The latest credit request of a draft while it waits or after it was rejected (detail only). */
  creditRequest?: { id: string; status: 'pending' | 'rejected'; reason: string; amount: number; createdAt: string; decisionComment: string | null; requestedByName: string | null } | null;
  orderDiscountPercent?: number | null;
  stockWarnings?: Array<{ lineId: string; productId: string; shortage: number; available: number; fullFillLocation: string | null; earliestDate: string | null }>;
  agreementId?: string | null;
  requestedDate: string | null;
  commitmentDate: string | null;
  ownerId: string | null;
  ownerName: string | null;
  notes: string | null;
  subtotal: number;
  discountTotal: number;
  taxAmount: number;
  total: number;
  confirmedAt: string | null;
  cancelledAt: string | null;
  cancelReason: string | null;
  createdAt: string;
  lines?: SalesOrderLine[];
  relations?: { quotation: { id: string; number: string } | null; agreement?: { id: string; number: string; name: string; status: string } | null; deliveries: Array<{ id: string; number: string; status: string }>; invoices: OrderInvoiceRef[]; changeRequests: number; revisions: number };
}

/** A document of the order (`relations.invoices`): invoice, down-payment invoice, credit note or proforma; amounts in its currency. */
export interface OrderInvoiceRef {
  id: string; number: string; status: string; type?: string; total?: number | string;
  issueDate?: string | null; dueDate?: string | null; paid?: number | string | null; residual?: number | string | null;
}

/** `GET /sales/orders/:id/payments`: receipts allocated to the order's documents and the order's deposits. */
export interface OrderPayments {
  receipts: Array<{ id: string; number: string; date: string; method: string; status: string; reference: string | null; amount: number; refunded: number; documentId: string; documentNumber: string; documentType: string }>;
  deposits: Array<{ id: string; number: string; source: string; method: string | null; amount: number; applied: number; refunded: number; held: number; status: string; date: string; reference: string | null; documentId: string | null }>;
}

export function useOrderPayments(orderId: string | undefined) {
  return useQuery({
    queryKey: ['sales', 'order-payments', orderId],
    queryFn: async () => (await api.get<OrderPayments>(`/sales/orders/${orderId}/payments`)).data,
    enabled: !!orderId,
  });
}

/** One product line of `POST /sales/atp`, in the line's unit. */
export interface AtpLine {
  productId: string; quantity: number; uomId: string | null; availableNow: number; canPromiseToday: boolean;
  earliestDate: string | null; shortage: number;
  locations: Array<{ locationId: string; name: string; onHand: number; reserved: number; available: number }>;
  supply: Array<{ type: string; id: string; number: string; expectedDate: string | null; available: number }>;
}

export interface ChangeRequest {
  id: string;
  orderId: string;
  number: string;
  status: ChangeRequestStatus;
  reason: string;
  changes: Record<string, unknown>;
  impact: Record<string, unknown> | null;
  requestedById: string | null;
  decidedById: string | null;
  decisionComment: string | null;
  appliedRevision: number | null;
  createdAt: string;
}

export interface Paged<T, Totals = unknown> {
  data: T[];
  meta: { page: number; pageSize: number; total: number; totalPages: number };
  totals?: Totals;
}

export interface SalesSummary {
  quotations: Record<string, { count: number; total: number }>;
  pendingApprovals: number;
  openOrders: { count: number; total: number };
  toFulfil: { count: number; total: number };
  onHold: number;
  conversion: { quotes: number; converted: number; rate: number };
  monthly: Array<{ month: string; orders: number; total: number }>;
}

const clean = (p: Record<string, unknown>) => Object.fromEntries(Object.entries(p).filter(([, v]) => v !== undefined && v !== ''));

export const salesApi = {
  /** `key`: the form's Idempotency-Key, kept across retries (the server replays the first create). */
  createOrder: async (body: Record<string, unknown>, key?: string) => (await api.post<SalesOrder>('/sales/orders', body, key ? { headers: { 'Idempotency-Key': key } } : undefined)).data,
  updateOrder: async ({ id, ...body }: { id: string } & Record<string, unknown>) => (await api.put<SalesOrder>(`/sales/orders/${id}`, body)).data,
  deleteOrder: async (id: string) => (await api.delete(`/sales/orders/${id}`)).data,
  orderAction: async ({ id, action, body }: { id: string; action: 'confirm' | 'hold' | 'release' | 'cancel' | 'duplicate' | 'approve' | 'reject' | 'submit-approval' | 'withdraw-approval'; body?: Record<string, unknown> }) =>
    idempotentPost<SalesOrder>(`/sales/orders/${id}/${action}`, body ?? {}),
  keepCredit: async ({ id, reason }: { id: string; reason: string }) =>
    (await api.post<SalesOrder>(`/sales/orders/${id}/keep-credit`, { reason })).data,
  closeShort: async ({ id, lineId, reason }: { id: string; lineId: string; reason: string }) =>
    (await api.post<SalesOrder>(`/sales/orders/${id}/lines/${lineId}/close-short`, { reason })).data,
  /** ADR-S094 C2b: credit what the line invoiced but did not deliver (posted credit notes), then close it short. */
  creditUndelivered: async ({ id, lineId, reason }: { id: string; lineId: string; reason: string }) =>
    idempotentPost<SalesOrder>(`/sales/orders/${id}/lines/${lineId}/credit-undelivered`, { reason }),
  requestChange: async ({ id, ...body }: { id: string; reason: string; changes: Record<string, unknown> }) =>
    (await api.post<ChangeRequest>(`/sales/orders/${id}/change-requests`, body)).data,
  decideChange: async ({ id, action, comment }: { id: string; action: 'approve' | 'reject'; comment?: string }) =>
    idempotentPost<ChangeRequest>(`/sales/change-requests/${id}/${action}`, { comment }),
  updateSettings: async (body: Record<string, unknown>) => (await api.put('/sales/settings', body)).data,
};

export function useSalesMutation<TVars, TOut = unknown>(fn: (v: TVars) => Promise<TOut>) {
  const qc = useQueryClient();
  return useMutation({ mutationFn: fn, onSuccess: () => qc.invalidateQueries({ queryKey: ['sales'] }) });
}

export function useSalesOrders(params: Record<string, string | number | undefined>) {
  return useQuery({
    queryKey: ['sales', 'orders', params],
    queryFn: async () => (await api.get<Paged<SalesOrder, { count: number; total: number; byCurrency?: Array<{ currencyCode: string | null; count: number; total: number }> }>>('/sales/orders', { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

/** A draft that somebody else has to decide on: a commercial approval or a credit request. */
export const waitsForDecision = (o: Pick<SalesOrder, 'status' | 'approvalStatus' | 'creditRequestPending'> | undefined) =>
  o?.status === 'draft' && (o.approvalStatus === 'pending' || o.creditRequestPending === true);

/**
 * One sale. Opening it always asks the server (a kept copy only bridges the wait), and while it waits for a decision it
 * is asked again every 10 seconds, so the seller sees the approval without reloading the page.
 */
export function useSalesOrder(id: string | undefined) {
  return useQuery({
    queryKey: ['sales', 'order', id],
    queryFn: async () => (await api.get<SalesOrder>(`/sales/orders/${id}`)).data,
    enabled: !!id,
    refetchOnMount: 'always',
    refetchInterval: (q) => (waitsForDecision(q.state.data) ? 10_000 : false),
    refetchOnWindowFocus: (q) => waitsForDecision(q.state.data) && 'always',
  });
}

export function useChangeRequests(orderId: string | undefined) {
  return useQuery({
    queryKey: ['sales', 'changes', orderId],
    queryFn: async () => (await api.get<ChangeRequest[]>(`/sales/orders/${orderId}/change-requests`)).data,
    enabled: !!orderId,
  });
}

export function useOrderRevisions(orderId: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['sales', 'revisions', orderId],
    queryFn: async () => (await api.get<Array<{ id: string; revision: number; reason: string | null; createdAt: string; total: number; diff?: unknown }>>(`/sales/orders/${orderId}/revisions`)).data,
    enabled: !!orderId && enabled,
  });
}

export function useSalesSummary() {
  return useQuery({
    queryKey: ['sales', 'summary'],
    retry: unlessRefused,
    // whole-company counts beside a page that has its own: for a user limited to some branches they are simply not there
    queryFn: async () => (await api.get<SalesSummary>('/sales/reports/summary', { silentForbidden: true } as object)).data,
  });
}

export function useSalesSettings() {
  return useQuery({
    queryKey: ['sales', 'settings'],
    queryFn: async () => (await api.get<Record<string, unknown>>('/sales/settings')).data,
  });
}

// ---- Pricing (phase S2) ----

export type PricelistType = 'retail' | 'wholesale' | 'contractor' | 'distributor' | 'contract' | 'other';
export type PriceCompute = 'fixed' | 'discount' | 'surcharge' | 'cost_plus';

export interface PricelistItem {
  id?: string;
  scope: 'product' | 'category' | 'all';
  productId: string | null;
  productName?: string | null;
  /** P-1: a product rule may price one variant only (null = every variant). */
  variantId?: string | null;
  variantName?: string | null;
  productCategoryId: string | null;
  partnerId: string | null;
  partnerName?: string | null;
  partnerCategoryId: string | null;
  /** Unit the price and the minimum quantity are for (null = stock unit). */
  uomId: string | null;
  uomCode?: string | null;
  minQuantity: number;
  siteZone: string | null;
  branchId: string | null;
  validFrom: string | null;
  validTo: string | null;
  compute: PriceCompute;
  value: number;
  priority: number;
  notes?: string | null;
}

export interface Pricelist {
  id: string;
  code: string;
  name: string;
  type: PricelistType;
  currencyCode: string | null;
  branchId: string | null;
  basePricelistId: string | null;
  validFrom: string | null;
  validTo: string | null;
  isDefault: boolean;
  isActive: boolean;
  /** For the orders of one site of a customer only; no till uses it. */
  customerSiteId?: string | null;
  /** A cashier may choose it for a sale at a till (ADR-S113). */
  tillSelectable?: boolean;
  notes: string | null;
  itemCount?: number;
  customerCount?: number;
  items?: PricelistItem[];
  customers?: Array<{ id: string; name: string }>;
  categories?: Array<{ id: string; name: string }>;
}

export interface MarginFloor {
  id?: string;
  productId: string | null;
  productName?: string | null;
  productCategoryId: string | null;
  branchId: string | null;
  partnerCategoryId: string | null;
  minMarginPercent: number;
  validFrom: string | null;
  validTo: string | null;
  isActive: boolean;
}

export interface ResolvedPrice {
  productId: string;
  quantity: number;
  listPrice: number;
  unitPrice: number;
  discountPercent: number;
  net: number;
  source: string;
  pricelistId: string | null;
  pricelistName: string | null;
  itemId: string | null;
  floorPrice: number | null;
  minMarginPercent: number | null;
  cost: number | null;
  marginPercent: number | null;
  description: string;
  /** ADR-S115: the full packs and single ones the price was put together from; empty for one price for all. */
  madeOf?: Array<{ quantity: number; uomId: string | null; unitPrice: number }>;
}

export const pricingApi = {
  savePricelist: async ({ id, ...body }: Partial<Pricelist> & { id?: string }) =>
    (id ? await api.put<Pricelist>(`/sales/pricelists/${id}`, body) : await api.post<Pricelist>('/sales/pricelists', body)).data,
  deletePricelist: async (id: string) => (await api.delete(`/sales/pricelists/${id}`)).data,
  saveItem: async ({ pricelistId, id, ...body }: PricelistItem & { pricelistId: string }) =>
    (id ? await api.put<PricelistItem>(`/sales/pricelists/${pricelistId}/items/${id}`, body) : await api.post<PricelistItem>(`/sales/pricelists/${pricelistId}/items`, body)).data,
  deleteItem: async ({ pricelistId, id }: { pricelistId: string; id: string }) => (await api.delete(`/sales/pricelists/${pricelistId}/items/${id}`)).data,
  assign: async ({ pricelistId, partnerIds, partnerCategoryIds }: { pricelistId: string; partnerIds?: string[]; partnerCategoryIds?: string[] }) =>
    (await api.post<Pricelist>(`/sales/pricelists/${pricelistId}/assign`, { partnerIds, partnerCategoryIds })).data,
  saveFloor: async ({ id, ...body }: MarginFloor) =>
    (id ? await api.put<MarginFloor>(`/sales/margin-floors/${id}`, body) : await api.post<MarginFloor>('/sales/margin-floors', body)).data,
  deleteFloor: async (id: string) => (await api.delete(`/sales/margin-floors/${id}`)).data,
  resolve: async (body: { partnerId?: string; pricelistId?: string; branchId?: string; siteId?: string; date?: string; lines: Array<{ productId: string; variantId?: string; quantity: number; uomId?: string }> }) =>
    (await api.post<{ lines: ResolvedPrice[] }>('/sales/pricing/resolve', body)).data,
};

export function usePricelists() {
  return useQuery({ queryKey: ['sales', 'pricelists'], queryFn: async () => (await api.get<Pricelist[]>('/sales/pricelists')).data });
}

export function usePricelist(id: string | undefined) {
  return useQuery({ queryKey: ['sales', 'pricelist', id], queryFn: async () => (await api.get<Pricelist>(`/sales/pricelists/${id}`)).data, enabled: !!id });
}

export function useMarginFloors() {
  return useQuery({ queryKey: ['sales', 'floors'], queryFn: async () => (await api.get<MarginFloor[]>('/sales/margin-floors')).data });
}

// ---- Credit (phase S3) ----

export interface CreditExposure {
  partnerId: string;
  currencyCode: string;
  limit: number;
  limitSource: 'credit_limit' | 'partner' | 'group' | 'profile' | 'sub_limit' | 'none';
  effectiveLimit?: number;
  components: { undelivered: number; deliveredUninvoiced: number; receivables: number; other: number; deposits: number; credits: number };
  exposure: number;
  headroom: number | null;
  overdue: { amount: number; maxDays: number };
  /** Owed from before the company moved to this ERP and in no other figure until that move is finished; absent without any. */
  oldDebts?: { amount: number; overdue: number; maxDays: number };
  creditHold: boolean;
  riskCategory: string | null;
  group: { parentId: string; limit: number; exposure: number } | null;
}

export interface CreditDecision {
  id: string;
  partnerId: string;
  partnerName?: string;
  checkpoint: string;
  documentType: string | null;
  documentNumber: string | null;
  amount: number;
  limitAmount: number;
  result: 'pass' | 'hold' | 'blocked' | 'override';
  reasons: string[];
  exposure: CreditExposure;
  decidedByName?: string | null;
  createdAt: string;
}

export interface CreditLimit {
  id?: string;
  partnerId: string;
  partnerName?: string;
  branchId: string | null;
  currencyCode: string | null;
  amount: number;
  riskCategory: string | null;
  reviewDate: string | null;
  periodDays: number | null;
  validFrom: string | null;
  validTo: string | null;
  notes: string | null;
}

export const creditApi = {
  saveLimit: async ({ id, ...body }: CreditLimit) =>
    (id ? await api.put<CreditLimit>(`/credit/limits/${id}`, body) : await api.post<CreditLimit>('/credit/limits', body)).data,
  deleteLimit: async (id: string) => (await api.delete(`/credit/limits/${id}`)).data,
  setHold: async ({ partnerId, hold, reason }: { partnerId: string; hold: boolean; reason: string }) =>
    (await api.post(`/credit/partners/${partnerId}/hold`, { hold, reason })).data,
  updatePolicy: async (body: Record<string, unknown>) => (await api.put('/credit/policy', body)).data,
};

export function useCreditExposure(partnerId: string | undefined) {
  return useQuery({
    queryKey: ['sales', 'credit', partnerId],
    queryFn: async () => (await api.get<CreditExposure>(`/credit/partners/${partnerId}/exposure`)).data,
    enabled: !!partnerId,
  });
}

export function useCreditReview() {
  return useQuery({
    queryKey: ['sales', 'credit-review'],
    queryFn: async () => (await api.get<Array<CreditExposure & { partnerName: string }>>('/credit/review-queue')).data,
  });
}

export function useCreditDecisions(params: Record<string, string | undefined>) {
  return useQuery({
    queryKey: ['sales', 'credit-decisions', params],
    queryFn: async () => (await api.get<CreditDecision[]>('/credit/decisions', { params: clean(params) })).data,
  });
}

export function useCreditLimits() {
  return useQuery({ queryKey: ['sales', 'credit-limits'], queryFn: async () => (await api.get<CreditLimit[]>('/credit/limits')).data });
}

export function useCreditPolicy() {
  return useQuery({ queryKey: ['sales', 'credit-policy'], queryFn: async () => (await api.get<Record<string, unknown>>('/credit/policy')).data });
}

// ---- ATP / reservations (phase S4) ----

export interface LineAtp {
  lineId?: string;
  productId: string;
  quantity: number;
  availableNow: number;
  canPromiseToday: boolean;
  fullFillLocation: string | null;
  bestLocation: string | null;
  earliestDate: string | null;
  shortage: number;
  reserved?: number;
  promisedDate?: string | null;
  promiseAtRisk?: boolean;
  locations: Array<{ locationId: string; name: string; onHand: number; reserved: number; available: number }>;
  supply: Array<{ type: string; number: string; expectedDate: string | null; available: number }>;
  split: Array<{ locationId: string; name: string; quantity: number }>;
  pegs?: Array<{ supplyType: string; supplyNumber: string; quantity: number; expectedDate: string | null }>;
}

export interface BackorderRow {
  orderId: string; number: string; priority: number; partnerName: string; lineId: string; description: string;
  open: number; reserved: number; backorder: number; promisedDate: string | null; promiseAtRisk: boolean; nextSupply: string | null;
}

export function useOrderAtp(orderId: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['sales', 'atp', orderId],
    queryFn: async () => (await api.get<{ lines: LineAtp[]; production: { connected: boolean } }>(`/sales/orders/${orderId}/atp`)).data,
    enabled: !!orderId && enabled,
  });
}

export function useBackorders() {
  return useQuery({ queryKey: ['sales', 'backorders'], queryFn: async () => (await api.get<BackorderRow[]>('/sales/reports/backorders')).data });
}

export const atpApi = {
  reserve: async (orderId: string) => (await api.post<{ reserved: number; backorder: number }>(`/sales/orders/${orderId}/reserve`, {})).data,
};
