import { Fragment, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { Link, useLocation, useNavigate, useParams, useSearchParams } from 'react-router';
import { OrderTimeline } from './OrderRecoveryPanels';
import { RecordChatter } from '@/features/communication/record-chatter';
import { toast } from 'sonner';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { CheckCircle2, ChevronDown, Copy, FileDown, FileMinus, FileSpreadsheet, MessageCircle, FileSignature, FileText, FolderKanban, History, Pause, Play, Receipt, Scissors, Trash2, Truck, Undo2, UserPlus, XCircle } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { PartnerCreateDialog } from '@/pages/partners/PartnerCreateDialog';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { Skeleton } from '@/components/ui/skeleton';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { VariantSelect } from '@/features/products/variant-select';
import { EMPTY_SIZE, LineSizeFields, hasSize, sizeOf, sizePayload, useProductSizing, type LineSize } from '@/features/products/sizing';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuSeparator, DropdownMenuTrigger } from '@/components/ui/dropdown-menu';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { OptionalSelect } from '@/pages/fleet/fleet-ui';
import { useAuthStore } from '@/stores/auth.store';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { date, money } from '@/lib/format';
import { useAsk } from '@/components/ask-dialog';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { crmApi, useCrmUsers, useProductOptions, useTaxOptions } from '@/features/crm/suite-api';
import { UnitSelect } from '@/components/unit-select';
import { LineColumnsPicker, useLineColumns, type LineColumn } from '@/components/line-columns';
import { defaultUnitId, unitPrice as priceForUnit, unitPriceUnknown, withVariantPrices } from '@/features/products/units';
import { cachedVariantOption, type VariantOption } from '@/features/products/variants-api';
import {
  salesApi, waitsForDecision, useChangeRequests, useOrderRevisions, useSalesMutation, useSalesOrder, useSalesSettings, type ChangeRequest, type SalesOrder, type SalesOrderAction,
  type SalesOrderLine,
} from '@/features/sales/api';
import { Field } from '@/pages/crm/crm-ui';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { InlineField, OrderStatusPill, PaymentPill, SmartButton } from './sales-ui';
import { CustomerSummary, OrderFinancialSummary, OrderProgressStrip } from './OrderOverview';
import { OrderApprovalsTab, OrderInvoicesTab, OrderPaymentsTab } from './OrderDocumentsTabs';
import { useUnsavedGuard } from './use-unsaved-guard';
import { AvailabilityCell } from './line-availability';
import { useOrderPreview } from './use-order-preview';
import { useLinesAvailability } from './use-lines-availability';
import { FleetDeliveryButton, FulfilmentPanel } from './FulfilmentPanel';
import { useFeatureAvailable } from '@/lib/use-feature-available';
import { emptyHandover, handoverDraftBody, handoverFromSaved, saveHandoverDraft, type HandoverForm } from './handover-draft';
import { BillingPanel } from './BillingPanel';
import { useBaseCurrency } from '@/features/sales/deposits';
import { NewReturnDialog } from './ReturnsPages';
import { AttachmentPanel } from '@/components/dms/AttachmentPanel';
import { FromSalesOrderDialog } from '@/features/projects/from-sales-order-dialog';
import { MilestonesPanel } from './DeliveriesPages';
import { openWhatsapp, whatsappNumber } from '@/lib/whatsapp';
import { localDayOf } from '@/lib/dates';
import { OrderDeliveryTab } from './delivery/OrderDeliveryTab';
import { DeliveryPlanPanel } from './delivery/DeliveryPlanPanel';
import { blankHeader, OrderHeaderFields, useHeaderOptions, type OrderHeader } from './OrderHeaderFields';
import { FiscalPanel } from './SaleFiscalPanel';
import { useSalePaymentModes } from '@/features/sales/sale-fiscal-api';
import { DirectSaleConfirmDialog } from './DirectSaleConfirmDialog';
import { checkTenders, keptTenders, startTenders, tenderBody, type DirectSaleResult, type DraftTender } from './direct-sale';
import { useDirectOutcome } from './use-direct-outcome';

/** A draft line with its typed size (ADR-S066: sold by length / area / volume). */
/** `priceUnknown` (screen only): the unit's conversion is unknown here, so the price was cleared and must be typed. */
/** `key` (screen only): stable React key for lines not saved yet; `taxTouched`: the tax was picked by hand. */
type DraftOrderLine = SalesOrderLine & { size: LineSize; priceUnknown?: boolean; key: string; taxTouched?: boolean; discTouched?: boolean };
const newKey = () => (typeof crypto !== 'undefined' && 'randomUUID' in crypto ? crypto.randomUUID() : `k${Date.now()}${Math.random()}`);
const blankLine = (): DraftOrderLine => ({ productId: null, description: '', quantity: 1, unitPrice: 0, discountPercent: 0, taxId: null, size: EMPTY_SIZE, key: newKey() });
/** A row nobody typed in (the empty starter row): ignored on save, never an error. */
const untouched = (l: DraftOrderLine) => !l.productId && !l.description?.trim() && !n(l.unitPrice) && !n(l.discountPercent);
/** Field problems of a line (SO entry validation); empty when the line can be saved. */
function lineProblems(l: DraftOrderLine, needsVariant = false): string[] {
  if (untouched(l)) return [];
  const out: string[] = [];
  if (!l.productId && !l.description?.trim()) out.push(tx('Choose a product or type a description'));
  // the server refuses a product with variants without one (ProductVariantService.resolve); the preview would 400
  if (needsVariant) out.push(tx('Choose a variant'));
  if (!(n(l.quantity) > 0)) out.push(tx('Quantity must be more than 0'));
  if (n(l.unitPrice) < 0) out.push(tx('Price cannot be negative'));
  if (n(l.discountPercent) < 0 || n(l.discountPercent) > 100) out.push(tx('Discount must be between 0 and 100'));
  return out;
}
/** Fields whose change makes the server's stored line subtotal stale. */
const SOURCE_LABEL: Record<string, string> = {
  list: tx('List price'), rule: tx('Price rule'), customer: tx('Customer discount'), manual: tx('Manual'),
  pricelist: tx('Price list'), agreement: tx('Agreement'), promotion: tx('Promotion'), quotation: tx('Quotation'),
};
const PRICED_FIELDS = ['productId', 'variantId', 'quantity', 'unitPrice', 'discountPercent', 'uomId', 'size'] as const;

/** Quantity input; derived (read-only) while the product is sold by size and the size is typed. */
function OrderQtyInput({ productId, size, disabled, value, onChange }: {
  productId: string | null; size: LineSize; disabled: boolean; value: number; onChange: (q: number) => void;
}) {
  const { data: sizing } = useProductSizing(productId);
  const derived = !!sizing?.sizingMode && hasSize(size);
  return <Input disabled={disabled} readOnly={derived} title={derived ? tx('Computed from the size') : undefined} type="number" min={0}
    className={cn('text-right', derived && 'bg-muted/50')} value={value} onChange={(e) => onChange(Number(e.target.value))} />;
}
function n(v: unknown) { return Number(v ?? 0); }

/** Optional columns of the order lines table (Odoo-style column picker); labels translated at render time. */
type LineCol = 'sku' | 'description' | 'available' | 'uom' | 'discount' | 'taxes';
const LINE_COL_KEYS: LineCol[] = ['sku', 'description', 'available', 'uom', 'discount', 'taxes'];
const lineCols = (): Array<LineColumn<LineCol>> => [
  ['sku', tx('SKU')], ['description', tx('Description')], ['available', tx('Available')], ['uom', tx('UoM')], ['discount', tx('Disc.%')], ['taxes', tx('Taxes')],
];
const TAB_TRIGGER = '-mb-px rounded-none rounded-t-md border border-transparent px-4 py-2 data-[state=active]:border-border data-[state=active]:border-b-card data-[state=active]:bg-card data-[state=active]:shadow-none';

/**
 * Create / edit (draft) / process a sale (ADR-S011, ADR-S094). Confirmed orders change through change requests.
 */
export function SalesOrderPage() {
  const { id } = useParams();
  const isNew = !id || id === 'new';
  const navigate = useNavigate();
  const { data: o, isLoading } = useSalesOrder(isNew ? undefined : id);
  // V852: a direct sale (Sales → Direct Sales) is a sales order registered in one step: confirmed, invoiced, paid, delivered
  const { pathname } = useLocation();
  const direct = o ? o.saleType === 'direct' : pathname.startsWith('/sales/direct');
  const base = direct ? '/sales/direct' : '/sales/orders';
  const [tenders, setTenders] = useState<DraftTender[]>([]);
  const [deliverLater, setDeliverLater] = useState(false);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const products = useProductOptions();
  const taxes = useTaxOptions();
  const has = useAuthStore((s) => s.hasPermission);
  const P = PERMISSIONS.sales;

  const [partnerId, setPartnerId] = useState('');
  const [partnerName, setPartnerName] = useState<string | null>(null);
  const [newCustomerOpen, setNewCustomerOpen] = useState(false);
  const [customerRef, setCustomerRef] = useState('');
  const [agreementId, setAgreementId] = useState('');
  const [requestedDate, setRequestedDate] = useState('');
  const [commitmentDate, setCommitmentDate] = useState('');
  const [ownerId, setOwnerId] = useState('');
  const [showErrors, setShowErrors] = useState(false);
  const [notes, setNotes] = useState('');
  const [header, setHeader] = useState<OrderHeader>(blankHeader);
  const [orderDiscount, setOrderDiscount] = useState(0);
  const [handover, setHandover] = useState<HandoverForm>(() => emptyHandover('delivery'));
  const [lines, setLines] = useState<DraftOrderLine[]>([blankLine()]);
  const [dirty, setDirty] = useState(false);
  const [dialog, setDialog] = useState<'hold' | 'cancel' | 'change' | 'close' | 'revisions' | 'return' | 'project' | null>(null);
  const [reason, setReason] = useState('');
  const [closeLine, setCloseLine] = useState<string | null>(null);
  const [tab, setTab] = useState('lines');
  const LINE_COLS = lineCols();
  const { cols, show, toggle } = useLineColumns<LineCol>('sales-order-lines.columns.v2', LINE_COLS, LINE_COL_KEYS);
  const users = useCrmUsers(has(PERMISSIONS.user.read));
  const baseCurrency = useBaseCurrency();

  // SF-34: a background refetch (window focus, an invalidation) reset the form and silently dropped unsaved edits. The
  // form loads an order once, and again only when it was saved or there is nothing unsaved.
  const loaded = useRef<{ id: string; version: unknown } | null>(null);
  // Sales Order settings (V833): the guard, the fleet button and the "No tax" choice are switched in Sales → Settings
  const salesSettings = useSalesSettings().data;
  const fleetAvailable = useFeatureAvailable('fleet');
  const showFleetButton = salesSettings?.orderFleetDeliveryButton === true && fleetAvailable;
  const exemptTaxId = salesSettings?.orderLineNoTaxOption === true ? (salesSettings.exemptTaxId as string | undefined) : undefined;
  // unsaved edits are protected on reload / close, in-app links, Back / Forward and the buttons that navigate
  const confirmLeave = useUnsavedGuard(dirty && salesSettings?.orderUnsavedGuard !== false);
  // a processed order opens on its overview; a draft on its lines
  const opened = useRef<string | null>(null);
  useEffect(() => {
    if (o && opened.current !== o.id) { opened.current = o.id; setTab(o.status === 'draft' ? 'lines' : 'overview'); }
  }, [o]);

  useEffect(() => {
    if (o) {
      const version = (o as { version?: unknown; updatedAt?: unknown }).version ?? (o as { updatedAt?: unknown }).updatedAt;
      if (dirty && loaded.current?.id === o.id) return;
      if (loaded.current?.id === o.id && loaded.current.version === version && version !== undefined) return;
      loaded.current = { id: o.id, version };
      setPartnerId(o.partnerId); setPartnerName(o.partnerName); setCustomerRef(o.customerRef ?? ''); setAgreementId(o.agreementId ?? '');
      setRequestedDate(o.requestedDate?.slice(0, 10) ?? '');
      setCommitmentDate(o.commitmentDate?.slice(0, 10) ?? '');
      setOwnerId(o.ownerId ?? '');
      setOrderDiscount(Number(o.orderDiscountPercent ?? 0));
      setHeader({ branchId: o.branchId ?? '', locationId: o.locationId ?? '', paymentTermId: o.paymentTermId ?? '', currencyCode: o.currencyCode ?? '', exchangeRate: Number(o.exchangeRate ?? 1), priority: Number(o.priority ?? 0), paymentMode: o.paymentMode ?? 'credit' });
      setNotes(o.notes ?? ''); setLines(o.lines?.length ? o.lines.map((l) => ({ ...l, key: l.id ?? newKey(), size: sizeOf(l as Parameters<typeof sizeOf>[0]) })) : [blankLine()]); setDirty(false); setShowErrors(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- reloads on a new order payload only; `dirty` is read, not watched
  }, [o]);

  // ADR-S094 §4.2: a draft waiting for approval keeps its content until it is withdrawn
  const editable = isNew || (o?.status === 'draft' && o.approvalStatus !== 'pending' && has(P.orderWrite));

  // Owner decision 2026-12-08: the walk-in customer (the POS WALKIN partner, created on first use) is listed first and
  // preselected on a new order; nobody in particular can owe money, so a walk-in order is sold for cash only.
  const walkIn = useQuery({
    queryKey: ['sales', 'walk-in-customer'],
    queryFn: async () => (await api.post<{ id: string; code: string; name: string }>('/sales/orders/walk-in-customer')).data,
    enabled: editable && has(P.orderWrite), staleTime: Infinity, retry: false,
  });
  const walkInId = walkIn.data?.id;
  const isWalkIn = !!walkInId && partnerId === walkInId;
  const walkInDefaulted = useRef(false);
  useEffect(() => {
    if (!isNew || walkInDefaulted.current || !walkIn.data) return;
    walkInDefaulted.current = true;
    // a default, not an edit: leaving an untouched new order does not ask to discard changes
    if (!partnerId) { setPartnerId(walkIn.data.id); setPartnerName(walkIn.data.name); setHeader((h) => ({ ...h, paymentMode: 'cash' })); }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- runs once, when the walk-in customer arrives
  }, [isNew, walkIn.data]);
  // stock of the lines being typed, at the header warehouse (POST /sales/atp)
  const availability = useLinesAvailability(lines, header.locationId, editable && show('available') && has(P.orderRead));
  const timezone = useAuthStore((s) => s.organization?.timezone);
  const orgName = useAuthStore((s) => s.organization?.name);
  const headerOptions = useHeaderOptions();
  const partnerPhone = useQuery({
    queryKey: ['sales', 'order-partner-phone', o?.partnerId],
    enabled: !!o?.partnerId && has(PERMISSIONS.partner.read),
    queryFn: async () => (await api.get<{ phone: string | null; mobile?: string | null }>(`/partners/${o!.partnerId}`)).data.phone ?? null,
    staleTime: 300_000,
  });
  const agreements = useQuery({
    queryKey: ['sales', 'agreements', 'active', partnerId],
    queryFn: async () => (await api.get<Array<{ id: string; number: string; name: string }>>('/sales/agreements', { params: { partnerId, status: 'active' } })).data,
    enabled: !!partnerId && editable && has(P.agreementRead), retry: false,
  });
  const productOpts = useMemo(() => (products.data ?? []).map((p) => ({ value: p.id, label: p.name, code: p.code ?? undefined })), [products.data]);
  const patchLine = (i: number, p: Partial<DraftOrderLine>) => {
    // a changed quantity, price, discount, unit or product makes the saved subtotal stale: show the estimate instead
    const stale = PRICED_FIELDS.some((f) => f in p);
    setLines((ls) => ls.map((l, j) => (j === i ? { ...l, ...p, ...(stale ? { lineSubtotal: undefined } : {}) } : l))); setDirty(true);
  };
  /**
   * Audit 2026-12-01 (enhancement): the price engine's price and discount for a picked product (customer, branch,
   * currency, agreement), shown at once instead of 0 until Save. Best effort: the server prices the line on save anyway.
   */
  const livePrice = (i: number, productId: string, quantity: number, uomId?: string | null, variantId?: string | null) => {
    if (!has(PERMISSIONS.sales.quotationWrite)) return;
    crmApi.resolveQuotePrices({ partnerId: partnerId || undefined, branchId: header.branchId || undefined, currencyCode: header.currencyCode || undefined,
      agreementId: agreementId || undefined, lines: [{ productId, quantity: quantity || 1, uomId: uomId || undefined, variantId: variantId || undefined }] })
      .then((r) => {
        const p = r.lines?.[0] as ({ unitPrice: number; discountPercent: number; taxId?: string | null; source?: string } | undefined);
        if (!p) return;
        setLines((ls) => ls.map((l, j) => (j === i && l.productId === productId && l.priceSource !== 'manual'
          // a discount typed while the price was on its way stays
          ? { ...l, unitPrice: Number(p.unitPrice), ...(l.discTouched ? {} : { discountPercent: Number(p.discountPercent) }), priceUnknown: false, lineSubtotal: undefined,
              // the engine's tax (the product's) shows at once; a tax picked by hand stays
              ...(l.taxTouched ? {} : { taxId: p.taxId ?? l.taxId ?? null }) } : l)));
      })
      .catch(() => undefined);
  };
  const qc = useQueryClient();
  /**
   * D1 on-screen estimate (the server prices the line on save): the variant's effective price when one is set, else the
   * product's sales price, then the unit rule of units.ts. A unit that cannot be converted here clears the price.
   */
  const estimatePatch = (productId: string | null, variant: VariantOption | null | undefined, uomId: string | null | undefined): Partial<DraftOrderLine> => {
    const priced = withVariantPrices(products.data?.find((p) => p.id === productId), variant);
    const price = priceForUnit(priced, uomId ?? undefined, 'sales');
    if (price !== null) return { unitPrice: Number(price.toFixed(6)), priceUnknown: false };
    return unitPriceUnknown(priced, uomId ?? undefined, 'sales') ? { unitPrice: 0, priceUnknown: true } : {};
  };

  const sentLines = lines.filter((l) => !untouched(l));
  /** The create / update body; the server preview gets exactly the same one. */
  const orderBody = (): Record<string, unknown> => {
    const lineBody = sentLines.map((l) => ({
      productId: l.productId || undefined, variantId: l.variantId || undefined, description: l.description || undefined, quantity: n(l.quantity),
      // the size (when typed) decides the quantity server-side; the size fields only render for sized products
      ...(l.productId ? sizePayload(l.size, 'volume') : {}),
      uomId: l.productId ? l.uomId || undefined : undefined,
      // Review M-12: a unit this screen cannot convert is priced by the server (it knows every conversion).
      unitPrice: l.productId && l.priceUnknown ? undefined
        : (l.id && l.priceSource !== undefined) || l.priceSource === 'manual' || !l.productId ? n(l.unitPrice) : undefined,
      // SF-12: a line the server prices keeps the engine's discount (customer, pricelist, promotion, agreement) unless
      // a discount was typed; sending 0 overrode it and saved the line at list price as "manual".
      discountPercent: l.productId && l.priceUnknown ? (n(l.discountPercent) ? n(l.discountPercent) : undefined)
        : (l.id && l.priceSource !== undefined) || l.priceSource === 'manual' || !l.productId || n(l.discountPercent) ? n(l.discountPercent) : undefined,
      taxId: l.taxId || null, promisedDate: l.promisedDate || undefined,
    }));
    const body = {
      partnerId, customerRef, requestedDate: requestedDate || undefined, commitmentDate: commitmentDate || undefined, notes,
      ...(ownerId ? { ownerId } : {}),
      branchId: header.branchId || null, locationId: header.locationId || null, paymentTermId: header.paymentTermId || null,
      orderDiscountPercent: orderDiscount || null, paymentMode: header.paymentMode,
      ...(header.currencyCode ? { currencyCode: header.currencyCode, ...(header.exchangeRate > 0 ? { exchangeRate: header.exchangeRate } : {}) } : {}), priority: header.priority,
      ...(isNew ? { deliveryMethod: handover.method === 'pickup' ? 'collect' : 'delivery', deliveryAddress: handover.method === 'delivery' || handover.method === 'courier' ? handover.address : undefined } : {}),
      agreementId: agreementId || (isNew ? undefined : null),
      lines: lineBody,
    };
    return body;
  };
  // One Idempotency-Key per new-order form, kept across retries and timeouts so a retried save never makes a
  // second order; a definite refusal (4xx) frees it, since the next attempt is a different request.
  const createKey = useRef<string | null>(null);
  const save = useSalesMutation(async () => {
    const body = orderBody();
    if (isNew) {
      createKey.current ??= newKey();
      return salesApi.createOrder(body, createKey.current);
    }
    return salesApi.updateOrder({ id: o!.id, ...body, version: o!.version });
  });
  // Server preview (same code as the save, rolled back) while a new or edited draft is complete enough to price.
  const problemsOf = (l: DraftOrderLine) =>
    lineProblems(l, !!l.productId && !l.variantId && !!products.data?.find((p) => p.id === l.productId)?.hasVariants);
  const firstProblem = sentLines.map(problemsOf).find((p) => p.length > 0)?.[0];
  const previewable = editable && (isNew || dirty) && !!partnerId && sentLines.length > 0 && sentLines.every((l) => problemsOf(l).length === 0);
  const preview = useOrderPreview(previewable ? { ...orderBody(), ...(isNew && direct ? { saleType: 'direct' } : {}), ...(isNew || !o ? {} : { version: o.version }) } : null, isNew ? undefined : o?.id);
  const previewLine = (key: string) => {
    const k = sentLines.findIndex((x) => x.key === key);
    return k < 0 ? undefined : preview.data?.lines?.[k];
  };
  /** Empty tax = the product's tax (mapped by the fiscal position); the preview names the one that will apply. */
  // "No tax (exempt)" first when Sales → Settings offers it: the organization's EXEMPT 0 % tax (an empty tax means the
  // product's tax, so "no tax" has to be a real tax)
  const taxOptions = [
    ...(exemptTaxId ? [{ value: exemptTaxId, label: tx('No tax (exempt)') }] : []),
    ...(taxes.data ?? []).filter((t) => t.id !== exemptTaxId).map((t) => ({ value: t.id, label: `${t.name} (${Number(t.rate)}%)` })),
  ];
  const taxHint = (l: DraftOrderLine, pl: { taxId?: string | null } | undefined) => {
    if (l.taxId || !pl) return tx("Product's tax");
    const t = (taxes.data ?? []).find((x) => x.id === pl.taxId);
    return t ? `${tx("Product's tax")}: ${t.name} (${Number(t.rate)}%)` : tx('No tax');
  };
  // engine-priced lines show the server's price and discount (the body does not send them, so nothing loops)
  useEffect(() => {
    const d = preview.data;
    if (!d || !previewable) return;
    const sent = (orderBody().lines as Array<Record<string, unknown>>);
    const keys = sentLines.map((l) => l.key);
    setLines((ls) => {
      let changed = false;
      const next = ls.map((l) => {
        const k = keys.indexOf(l.key);
        const pl = k < 0 ? undefined : d.lines?.[k];
        if (!pl || !sent[k]) return l;
        const patch: Partial<DraftOrderLine> = {};
        if (sent[k].unitPrice === undefined && Number(pl.unitPrice) !== n(l.unitPrice)) { patch.unitPrice = Number(pl.unitPrice); patch.priceUnknown = false; }
        const disc = Number(pl.lineDiscountPercent ?? pl.discountPercent);
        if (sent[k].discountPercent === undefined && disc !== n(l.discountPercent)) patch.discountPercent = disc;
        if (!Object.keys(patch).length) return l;
        changed = true;
        return { ...l, ...patch };
      });
      return changed ? next : ls;
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [preview.data]);
  const action = useSalesMutation(salesApi.orderAction);
  const close = useSalesMutation(salesApi.closeShort);
  const keep = useSalesMutation(salesApi.keepCredit);
  const creditRest = useSalesMutation(salesApi.creditUndelivered);
  const del = useSalesMutation(salesApi.deleteOrder);

  const doSave = (then?: () => void) => {
    if (!partnerId) return toast.error(tx('Choose a customer'));
    const bad = lines.map((l, i) => [i, problemsOf(l)] as const).filter(([, p]) => p.length);
    if (bad.length) {
      setShowErrors(true); setTab('lines');
      return toast.error(tx('Fix line {{n}}: {{problem}}', { n: bad[0][0] + 1, problem: bad[0][1][0] }));
    }
    save.mutate(undefined, {
      onSuccess: async (s) => {
        setDirty(false);
        if (isNew) {
          try { await saveHandoverDraft(`/sales/orders/${s.id}/handover`, handover); } catch (e) { toast.error(apiErrorMessage(e, tx('Order saved, but the delivery details could not be saved'))); }
          navigate(`${base}/${s.id}`, { replace: true });
        } else toast.success(tx('Saved'));
        then?.();
      },
      onError: (e) => {
        const r = (e as { response?: { status?: number; data?: { code?: string } } }).response;
        if (r?.status && r.status >= 400 && r.status < 500 && r.data?.code !== 'OPERATION_PENDING') createKey.current = null;
        toast.error(apiErrorMessage(e, tx('Could not save')));
      },
    });
  };
  const { ask, dialog: askDialog } = useAsk();
  const run = (a: 'confirm' | 'hold' | 'release' | 'cancel' | 'duplicate' | 'approve' | 'reject' | 'submit-approval' | 'withdraw-approval', body?: Record<string, unknown>) =>
    action.mutate({ id: o!.id, action: a, body }, {
      onSuccess: (r) => {
        if (a === 'duplicate') { navigate(`${base}/${r.id}`); return; }
        const res = r as SalesOrder & { creditRequest?: unknown };
        // X-8: a confirm over the credit limit opens a credit request and leaves the order a draft; say so.
        if ((a === 'confirm' || a === 'approve') && res.creditRequest) toast.info(tx('Over the credit limit: a credit request was sent for approval. The order stays a draft until it is approved.'));
        else if (a === 'submit-approval') toast.success(tx('Sent for approval'));
        else if (a === 'withdraw-approval') toast.success(tx('Approval request withdrawn'));
        else if (a === 'approve' && res.confirmError) toast.warning(tx('Approved, but not confirmed:') + ' ' + res.confirmError, { duration: 10000 });
        else if ((a === 'confirm' || a === 'approve') && res.status === 'confirmed' && res.onHold) toast.warning(tx('Confirmed — on hold: ') + (res.holdReason ?? ''));
        else if (a === 'approve' && res.status === 'confirmed') toast.success(tx('Order approved and confirmed'));
        else toast.success(a === 'confirm' ? tx('Order confirmed') : a === 'approve' ? tx('Order approved') : a === 'reject' ? tx('Order rejected') : a === 'release' ? tx('Order released') : tx('Done'));
        const warn = a === 'confirm' || (a === 'approve' && res.status === 'confirmed') ? res.stockWarnings ?? [] : [];
        if (warn.length) {
          const name = (lineId: string) => res.lines?.find((l) => l.id === lineId)?.description ?? lineId;
          toast.warning(tx('Not enough stock today for:') + ' ' + warn.map((w) => `${name(w.lineId)} (${tx('short')} ${w.shortage})`).join(', '), { duration: 10000 });
        }
      },
      onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))),
    });

  // ---- direct sale: register in one call, or complete one confirmed after its approval -------------------------
  const paymentModes = useSalePaymentModes(direct && has(PERMISSIONS.payment.create));
  const saleMode: 'cash' | 'credit' = (o && !dirty ? o.paymentMode : header.paymentMode) === 'credit' ? 'credit' : 'cash';
  // a sale confirmed after its approval waits for its payment; a draft (converted from a quotation) is confirmed here
  const canComplete = !!o && direct && o.status === 'confirmed' && !o.onHold && (o.relations?.invoices.length ?? 0) === 0
    && has(P.orderConfirm) && has(P.invoiceCreate);
  const canConfirmDraft = !!o && direct && o.status === 'draft' && ['not_required', 'approved', 'required'].includes(o.approvalStatus ?? 'not_required')
    && has(P.orderWrite) && has(P.orderConfirm) && has(P.invoiceCreate);
  const confirmable = direct && (isNew || canConfirmDraft || canComplete);
  const saleCurrency = header.currencyCode || o?.currencyCode || baseCurrency || undefined;
  const takesTenders = confirmable && has(PERMISSIONS.payment.create) && (!baseCurrency || saleCurrency === baseCurrency);
  const saleTotal = preview.data ? Number(preview.data.total) : o && !dirty ? Number(o.total) : null;
  const modeOf = (mid: string) => paymentModes.data?.find((m) => m.id === mid);
  const tenderCheck = checkTenders(saleMode, saleTotal ?? 0, tenders, (mid) => modeOf(mid)?.kind === 'cash',
    (mid) => (modeOf(mid)?.requiresReference ? modeOf(mid)!.label : null));
  // a sale that waited for an approval starts from the payment kept with it
  const keptFrom = useRef<string | null>(null);
  useEffect(() => {
    if (!confirmOpen || !takesTenders || !o?.plannedTenders || keptFrom.current === o.plannedTenders.takenAt) return;
    keptFrom.current = o.plannedTenders.takenAt;
    setTenders((ts) => (ts.length ? ts : keptTenders(o.plannedTenders)));
  }, [confirmOpen, takesTenders, o]);
  // what confirming would do now; a sale already approved and confirmed has nothing left to ask
  const outcome = useDirectOutcome(confirmOpen && confirmable && !canComplete && has(P.orderWrite) && saleTotal != null
    ? { ...(isNew || dirty ? orderBody() : {}), ...(o ? { orderId: o.id, ...(dirty ? { version: o.version } : {}) } : {}), tenders: takesTenders ? tenderBody(tenders) : [] }
    : null);
  // the confirm form offers the exact total on one line until the user types a payment
  const offered = useRef<number | null>(null);
  useEffect(() => {
    if (!confirmOpen || !takesTenders || !paymentModes.data || saleTotal == null) return;
    const before = offered.current;
    offered.current = saleTotal;
    setTenders((ts) => startTenders(ts, saleMode, saleTotal, paymentModes.data, before));
  }, [confirmOpen, takesTenders, saleMode, saleTotal, paymentModes.data]);
  // a saved sale: the delivery details given before (registration, quotation) come back into the form
  const planQuery = useQuery({
    queryKey: ['handover', `/sales/orders/${o?.id}/handover`], enabled: confirmOpen && !!o,
    queryFn: async () => (await api.get<Record<string, unknown>>(`/sales/orders/${o!.id}/handover`)).data,
  });
  const savedPlan = planQuery.data;
  const planLoaded = useRef<string | null>(null);
  useEffect(() => {
    if (!o || !savedPlan || planLoaded.current === o.id) return;
    planLoaded.current = o.id;
    setHandover(handoverFromSaved(savedPlan));
    setDeliverLater(o.deliverLater === true);
  }, [o, savedPlan]);
  const registerKey = useRef<string | null>(null);
  const directCall = useSalesMutation(async (v: { url: string; body: Record<string, unknown>; key: string }) =>
    (await api.post<SalesOrder & { directSale?: DirectSaleResult; completeError?: string }>(v.url, v.body, { headers: { 'Idempotency-Key': v.key } })).data);
  const registering = directCall.isPending;
  const announce = (r: SalesOrder & { directSale?: DirectSaleResult; completeError?: string }) => {
    const d = r.directSale;
    const cur = r.currencyCode || currency;
    if (!d) toast.success(tx('Done'));
    else if (d.stage === 'awaiting_approval') toast.info(tx('Sent for approval: the sale is completed once it is approved.'));
    else if (d.stage === 'awaiting_credit_approval') toast.info(tx('Over the credit limit: a credit request was sent for approval.'));
    else if (d.stage === 'ready_to_complete') toast.info(tx('Approved: take the payment to complete the sale.'));
    else {
      toast.success(tx('Sale registered') + (d.invoiceNumber ? ` · ${tx('invoice')} ${d.invoiceNumber}` : '')
        + (d.stage === 'to_deliver' ? ` · ${tx('to deliver')}` : ''));
      if (Number(d.change) > 0) toast.info(`${tx('Change')}: ${money(d.change, cur)}`, { duration: 15000 });
    }
  };
  const freeKeyOn = (e: unknown) => {
    const r = (e as { response?: { status?: number; data?: { code?: string } } }).response;
    if (r?.status && r.status >= 400 && r.status < 500 && r.data?.code !== 'OPERATION_PENDING') registerKey.current = null;
  };
  /** Open the confirm form (payment + delivery) once the sale itself is complete. */
  const openConfirm = () => {
    if (editable) {
      if (!partnerId) return toast.error(tx('Choose a customer'));
      const bad = lines.map((l, i) => [i, problemsOf(l)] as const).filter(([, p]) => p.length);
      if (bad.length || sentLines.length === 0) {
        setShowErrors(true); setTab('lines');
        return toast.error(bad.length ? tx('Fix line {{n}}: {{problem}}', { n: bad[0][0] + 1, problem: bad[0][1][0] }) : tx('Add a line'));
      }
      if (preview.error) return toast.error(preview.error);
    }
    setConfirmOpen(true);
  };
  // /sales/direct/:id?confirm=1 (a quotation just converted) opens the confirm form by itself
  const [search, setSearch] = useSearchParams();
  const askedConfirm = search.get('confirm') === '1';
  useEffect(() => {
    if (!askedConfirm || !o) return;
    setSearch((p) => { const x = new URLSearchParams(p); x.delete('confirm'); return x; }, { replace: true });
    if (canConfirmDraft || canComplete) setConfirmOpen(true);
  }, [askedConfirm, o, canConfirmDraft, canComplete, setSearch]);
  /** Payment and delivery of the confirm form, as the register / complete calls take them. */
  const confirmBody = () => ({
    // without the right to take payments, the payment kept with the sale stays as it is
    ...(takesTenders ? { tenders: tenderBody(tenders) } : {}),
    // changing the delivery of a sale takes the write permission; a cashier completing an approved sale keeps its plan
    ...(has(P.orderWrite) ? {
      deliverLater,
      handover: handoverDraftBody(deliverLater ? handover : { ...emptyHandover('pickup'), receivedBy: handover.receivedBy, notes: handover.notes }),
    } : {}),
  });
  const confirmed = () => { registerKey.current = null; offered.current = null; setTenders([]); setConfirmOpen(false); };
  const doRegister = () => {
    registerKey.current ??= newKey();
    const body = { ...orderBody(), deliveryMethod: 'collect', deliveryAddress: undefined, ...confirmBody() };
    directCall.mutate({ url: '/sales/direct-sales', body, key: registerKey.current }, {
      onSuccess: (r) => { setDirty(false); confirmed(); announce(r); navigate(`/sales/direct/${r.id}`, { replace: true }); },
      onError: (e) => { freeKeyOn(e); toast.error(apiErrorMessage(e, tx('Could not register the sale'))); },
    });
  };
  const doComplete = () => {
    if (!o) return;
    registerKey.current ??= newKey();
    directCall.mutate({ url: `/sales/direct-sales/${o.id}/complete`, body: confirmBody(), key: registerKey.current }, {
      onSuccess: (r) => { confirmed(); announce(r); },
      onError: (e) => { freeKeyOn(e); toast.error(apiErrorMessage(e, tx('Could not complete the sale'))); },
    });
  };
  const doConfirmSale = () => {
    if (takesTenders && tenderCheck.problem) return toast.error(tenderCheck.problem);
    if (isNew) doRegister();
    else if (dirty) doSave(doComplete); // a changed draft is saved first; its total is the previewed one
    else doComplete();
  };

  if (!isNew && isLoading) return <Skeleton className="h-96 w-full" />;
  if (!isNew && !o) return <p className="text-sm text-muted-foreground">{tx('Sales order not found.')}</p>;
  const status = o?.status ?? 'draft';
  const stage = o?.stage ?? status;
  const open = status === 'confirmed';
  // ADR-S094 §4.2: the API lists the approval and confirm steps this user may take on the draft
  const allowed = (a: SalesOrderAction) => !!o && o.status === 'draft' && (o.actions ? o.actions.includes(a) : a === 'confirm' && has(P.orderConfirm));
  const submitForApproval = async () => {
    if (!o) return;
    // SF-34: edits made after a rejection were dropped (the justification path skipped the save); save them first —
    // changed content is a new request and needs no justification.
    if (o.approvalStatus === 'rejected' && dirty) { doSave(() => run('submit-approval')); return; }
    if (o.approvalStatus === 'rejected') {
      const justification = await ask({ title: tx('Submit again for approval'), description: tx('This order was rejected and has not changed since. Say why it should be approved now.'), label: tx('Justification'), input: 'textarea', confirmLabel: tx('Submit for approval') });
      if (justification) run('submit-approval', { justification });
      return;
    }
    if (dirty) doSave(() => run('submit-approval'));
    else run('submit-approval');
  };
  // ADR-S094 §4.4: excess credit of a settled sale stays on the customer's account, on purpose and audited
  const keepCredit = async () => {
    if (!o) return;
    const reason = await ask({ title: tx('Keep as customer credit'), description: tx('The open credit of this sale stays on the customer\'s account for later invoices, and the sale is settled.'), label: tx('Reason'), confirmLabel: tx('Keep credit') });
    if (reason) keep.mutate({ id: o.id, reason }, { onSuccess: () => toast.success(tx('Credit kept on the customer\'s account')), onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))) });
  };
  // ADR-S094 C2b: goods invoiced but not delivered are owed to the customer: credited (quantity credit notes against the
  // invoices that billed them) before the line closes short
  const creditUndelivered = async (lineId: string, qty: number) => {
    if (!o) return;
    const reason = await ask({ title: tx('Credit undelivered'), description: tx('Credit notes are posted for the {{qty}} invoiced but not delivered, against the invoices that billed them, and the line is closed short.', { qty }), label: tx('Reason'), confirmLabel: tx('Credit and close') });
    if (reason) creditRest.mutate({ id: o.id, lineId, reason }, { onSuccess: () => toast.success(tx('Undelivered quantity credited; line closed short')), onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))) });
  };
  // the currency being typed (a new or edited order), else the saved one, else the company's
  const currency = header.currencyCode || o?.currencyCode || baseCurrency || undefined;
  const est = lines.reduce((s, l) => s + n(l.quantity) * n(l.unitPrice) * (1 - n(l.discountPercent) / 100), 0);
  const busy = save.isPending || action.isPending;
  const rel = o?.relations;
  const fulfilling = !!o && ['confirmed', 'done'].includes(o.status);
  const ico = 'mr-2 h-4 w-4';
  // Actions menu: customer copies (PDF / Excel), WhatsApp, change, return, project, proforma, repeat, cancel
  const download = async (kind: 'pdf' | 'xlsx') => {
    if (!o) return;
    try {
      const r = await api.get(`/sales/orders/${o.id}/${kind}`, { responseType: 'blob' });
      const url = URL.createObjectURL(r.data as Blob);
      const a = document.createElement('a'); a.href = url; a.download = `${o.number}.${kind}`; a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) { toast.error(apiErrorMessage(e, kind === 'pdf' ? tx('Could not download the PDF') : tx('Could not download the Excel file'))); }
  };
  // Same layout as the sales order Excel form (company, SALES ORDER FORM, date, A. customer details, C. order items, totals)
  const sendWhatsapp = () => {
    if (!o) return;
    const fmt = (v: unknown) => Number(v ?? 0).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
    const qtyFmt = (v: unknown) => Number(v ?? 0).toLocaleString('en-US', { maximumFractionDigits: 3 });
    const day = localDayOf(o.confirmedAt ?? o.createdAt).split('-').reverse().join('/');
    const branchName = headerOptions.branches.find((b) => b.id === o.branchId)?.name ?? '';
    const items = (o.lines ?? []).map((l, i) => {
      const spec = l.variantName || (l.description && l.description !== l.productName ? l.description : '');
      const name = `${l.productName || l.description || ''}${spec ? ' — ' + spec : ''}`;
      return `${i + 1}. ${name}\n    ${qtyFmt(l.quantity)}${l.uomCode ? ' ' + l.uomCode : ''} × ${fmt(l.unitPrice)} = ${fmt(l.lineSubtotal ?? Number(l.quantity) * Number(l.unitPrice))}`;
    });
    const cur = currency ? ` ${currency}` : '';
    const text = [
      `*${(orgName ?? '').toUpperCase()}*`, '*SALES ORDER FORM*', `*DATE:* ${day}`, '',
      '*A. CUSTOMER DETAILS*', `Customer Name: ${o.partnerName ?? ''}`, ...(branchName ? [`Sales Branch: ${branchName.toUpperCase()}`] : []), `Order Number: ${o.number}`, '',
      '*C. ORDER ITEMS*', ...items, '',
      `*ORDER TOTAL:* ${fmt(o.subtotal)}${cur}`, ...(Number(o.taxAmount) ? [`TAX: ${fmt(o.taxAmount)}${cur}`] : []), `*TOTAL:* ${fmt(o.total)}${cur}`,
    ].join('\n');
    openWhatsapp(text, whatsappNumber(partnerPhone.data, timezone));
  };
  type MenuItem = { key: string; label: string; icon: ReactNode; onSelect: () => void; danger?: boolean };
  const menu: MenuItem[] = [];
  if (o) {
    if (open && !o.onHold && has(P.orderHoldRelease)) menu.push({ key: 'hold', label: tx('Hold'), icon: <Pause className={ico} />, onSelect: () => { setReason(''); setDialog('hold'); } });
    if ((status === 'draft' || (o.onHold && o.holdKind !== 'manual')) && has(P.orderWrite)) menu.push({ key: 'credit', label: tx('Ask for credit approval'), icon: <FileSignature className={ico} />, onSelect: async () => { const reason = await ask({ title: tx('Ask for credit approval'), label: tx('Why should this order be allowed over the limit?'), confirmLabel: tx('Send request') }); if (reason) api.post(`/sales/orders/${o.id}/credit-request`, { reason }).then(() => toast.success(tx('Credit request sent'))).catch((err) => toast.error(apiErrorMessage(err, tx('Action failed')))); } });
    menu.push({ key: 'pdf', label: tx('Download PDF'), icon: <FileDown className={ico} />, onSelect: () => void download('pdf') });
    menu.push({ key: 'xlsx', label: tx('Download Excel'), icon: <FileSpreadsheet className={ico} />, onSelect: () => void download('xlsx') });
    menu.push({ key: 'whatsapp', label: tx('Send to WhatsApp'), icon: <MessageCircle className={ico} />, onSelect: sendWhatsapp });
    if (open && has(P.orderAmend)) menu.push({ key: 'change', label: tx('Request change'), icon: <FileSignature className={ico} />, onSelect: () => setDialog('change') });
    if (['in_fulfilment', 'done'].includes(stage) && has(P.returnWrite)) menu.push({ key: 'return', label: tx('Return / claim'), icon: <Undo2 className={ico} />, onSelect: () => setDialog('return') });
    if (status !== 'cancelled' && has(PERMISSIONS.project.manage)) menu.push({ key: 'project', label: tx('Create project'), icon: <FolderKanban className={ico} />, onSelect: () => setDialog('project') });
    if (status !== 'cancelled' && has(P.orderWrite)) menu.push({ key: 'proforma', label: tx('Create proforma'), icon: <FileText className={ico} />, onSelect: () => { if (!confirmLeave()) return; api.post(`/sales/orders/${o.id}/proforma`, {}, { headers: { 'Idempotency-Key': crypto.randomUUID() } }).then((r) => navigate(`/sales/proformas/${r.data.id}`)).catch((err) => toast.error(apiErrorMessage(err, tx('Could not create the proforma')))); } });
    if (status !== 'cancelled' && has(P.orderWrite)) menu.push({ key: 'recurring', label: tx('Repeat this order'), icon: <History className={ico} />, onSelect: async () => { const frequency = await ask({ title: tx('Repeat this order'), label: tx('How often?'), input: 'select', defaultValue: 'monthly', options: [['weekly', tx('Weekly')], ['monthly', tx('Monthly')], ['quarterly', tx('Quarterly')], ['yearly', tx('Yearly')]], confirmLabel: tx('Repeat') }); if (frequency) api.post(`/sales/orders/${o.id}/recurring`, { frequency }).then(() => toast.success(tx('A draft copy will be created when due'))).catch((err) => toast.error(apiErrorMessage(err, tx('Action failed')))); } });
    if (has(P.orderWrite)) menu.push({ key: 'duplicate', label: tx('Duplicate'), icon: <Copy className={ico} />, onSelect: () => { if (confirmLeave()) run('duplicate'); } });
    if (!['cancelled', 'done'].includes(status) && has(P.orderCancel)) menu.push({ key: 'cancel', label: tx('Cancel order'), icon: <XCircle className={ico} />, danger: true, onSelect: () => { setReason(''); setDialog('cancel'); } });
    if (status === 'draft' && has(P.orderWrite)) menu.push({ key: 'delete', label: tx('Delete draft'), icon: <Trash2 className={ico} />, danger: true, onSelect: async () => { if (await ask({ title: tx('Delete this draft?'), description: tx('The draft order and its lines are removed. This cannot be undone.'), confirmLabel: tx('Delete'), destructive: true }) !== null) del.mutate(o.id, { onSuccess: () => navigate(base), onError: (e) => toast.error(apiErrorMessage(e, tx('Could not delete'))) }); } });
  }
  type Primary = { label: string; icon: ReactNode; onClick: () => void };
  let primary: Primary | null = null;
  if (o && fulfilling && !o.onHold && !canComplete) {
    if (o.status === 'confirmed' && o.deliveryStatus !== 'full' && has(P.deliveryWrite)) primary = { label: tx('Create delivery'), icon: <Truck className="mr-1.5 h-4 w-4" />, onClick: () => setTab('delivery') };
    else if (['to_invoice', 'partial'].includes(o.invoiceStatus) && has(P.invoiceCreate)) primary = { label: tx('Create invoice'), icon: <Receipt className="mr-1.5 h-4 w-4" />, onClick: () => setTab('invoices') };
    else if ((rel?.invoices.length ?? 0) > 0) primary = { label: tx('View invoices'), icon: <Receipt className="mr-1.5 h-4 w-4" />, onClick: () => setTab('invoices') };
  }
  const pickPartner = (pid: string, name: string | null) => {
    setPartnerId(pid); setPartnerName(name || null); setDirty(true);
    if (walkInId && pid === walkInId) setHeader((h) => ({ ...h, paymentMode: 'cash' }));
    // a named customer on a new direct sale starts on the default of Sales → Settings
    else if (direct && isNew) setHeader((h) => ({ ...h, paymentMode: salesSettings?.directSaleDefaultMode === 'credit' ? 'credit' : 'cash' }));
  };
  const customerField = (
    <InlineField label={tx('Customer')}>
      {editable ? (
        <div className="flex items-center gap-2">
          <div className="min-w-0 flex-1">
            <PartnerPicker type="customer" value={partnerId} label={partnerName} pinned={walkIn.data ? [walkIn.data] : undefined} onPick={(i, nm) => pickPartner(i, nm)} />
          </div>
          {has(PERMISSIONS.partners.create) && (
            <Button type="button" variant="outline" size="icon" className="shrink-0" title={tx('New customer')} aria-label={tx('New customer')} onClick={() => setNewCustomerOpen(true)}>
              <UserPlus className="h-4 w-4" />
            </Button>
          )}
        </div>
      ) : <span className="font-medium">{o?.partnerName}</span>}
    </InlineField>
  );
  const totals = (
    <>
      <h2 className="mb-2 font-semibold">{tx('Totals')}
        {previewable && preview.loading && <span className="ml-2 text-xs font-normal text-muted-foreground" role="status">{tx('calculating…')}</span>}
        {!previewable && (dirty || isNew) && <span className="ml-2 text-xs font-normal text-amber-600">{firstProblem ? tx('(estimate — {{problem}})', { problem: firstProblem }) : tx('(estimate — save to recalculate)')}</span>}
      </h2>
      <div className="mb-1 flex items-center justify-between gap-2"><span className="text-muted-foreground">{tx('Order discount %')}</span><Input aria-label={tx('Order discount %')} disabled={!editable} type="number" min={0} max={100} className="h-8 w-24 text-right" value={orderDiscount} onChange={(e) => { setOrderDiscount(Number(e.target.value)); setDirty(true); }} /></div>
      {previewable ? (
        preview.error ? (
          <div className="rounded-md border border-amber-300 bg-amber-50/60 p-2 text-xs text-amber-800 dark:bg-transparent" role="alert">
            <p>{tx('Preview unavailable')}: {preview.error}</p>
            <Button type="button" size="sm" variant="outline" className="mt-1 h-7" onClick={preview.retry}>{tx('Retry')}</Button>
          </div>
        ) : (
          <>
            <Row label={tx('Untaxed amount')} value={preview.data ? money(preview.data.subtotal, currency) : '—'} />
            <Row label={tx('Taxes')} value={preview.data ? money(preview.data.taxAmount, currency) : '—'} />
            <div className="mt-2 border-t pt-2"><Row label={tx('Total')} value={<strong className="text-lg">{preview.data ? money(preview.data.total, currency) : '—'}</strong>} /></div>
            {(preview.data?.approvalReasons?.length ?? 0) > 0 && (
              <div className="mt-2 rounded-md border border-amber-300 bg-amber-50/60 p-2 text-xs text-amber-900 dark:bg-transparent" data-testid="approval-hint">
                <p className="font-medium">{tx('Approval will be required')}:</p>
                <ul className="ml-4 list-disc">{preview.data!.approvalReasons.map((r) => <li key={r}>{r}</li>)}</ul>
              </div>
            )}
          </>
        )
      ) : (
        <>
          <Row label={tx('Untaxed amount')} value={money(dirty || !o ? est * (1 - orderDiscount / 100) : o.subtotal, currency)} />
          {o && !dirty && <Row label={tx('Taxes')} value={money(o.taxAmount, currency)} />}
          {o && !dirty && <div className="mt-2 border-t pt-2"><Row label={tx('Total')} value={<strong className="text-lg">{money(o.total, currency)}</strong>} /></div>}
        </>
      )}
    </>
  );

  const headerProps = {
    value: header, customerRef, disabled: !editable, cashOnly: isWalkIn, partnerId,
    onChange: (h: OrderHeader) => {
      if (h.locationId !== header.locationId && (!handover.locationId || handover.locationId === header.locationId)) setHandover({ ...handover, locationId: h.locationId });
      setHeader(h); setDirty(true);
    },
    onCustomerRef: (v: string) => { setCustomerRef(v); setDirty(true); },
  };
  const dateField = (key: string, label: string, value: string, set: (v: string) => void, saved?: string | null): [string, ReactNode] => [key, (
    <InlineField key={key} label={label}>
      {editable
        ? <Input type="date" aria-label={label} value={value} onChange={(e) => { set(e.target.value); setDirty(true); }} />
        : <span>{saved ? date(saved) : <span className="text-muted-foreground">-</span>}</span>}
    </InlineField>
  )];
  const salesperson: [string, ReactNode] = ['owner', (
    <InlineField key="owner" label={tx('Salesperson')}>
      {editable && (users.data?.length ?? 0) > 0
        ? (
          <select aria-label={tx('Salesperson')} className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={ownerId} onChange={(e) => { setOwnerId(e.target.value); setDirty(true); }}>
            <option value="">{tx('Me')}</option>
            {(users.data ?? []).map((u) => <option key={u.id} value={u.id}>{u.name}</option>)}
          </select>
        )
        : <span>{o?.ownerName ?? <span className="text-muted-foreground">-</span>}</span>}
    </InlineField>
  )];
  const headerFields: Array<[string, ReactNode]> = [
    // the credit line goes below the row, not beside the label: it needs the whole width of the column to stay one line
    ['customer', <>{customerField}{editable && partnerId && <CustomerSummary partnerId={partnerId} compact />}</>],
    ['customerRef', <OrderHeaderFields key="customerRef" only={['customerRef']} {...headerProps} />],
    salesperson,
    ['payment', <OrderHeaderFields key="payment" only={['payment']} {...headerProps} />],
    ...(o ? [['source', (
      <InlineField key="source" label={tx('Source Doc')}>
        {o.quotationId && o.quotationNumber
          ? <Link to={`/sales/quotations/${o.quotationId}`} className="text-primary hover:underline">{o.quotationNumber}</Link>
          : <span className="text-muted-foreground">-</span>}
      </InlineField>
    )] as [string, ReactNode]] : []),
    ['branch', <OrderHeaderFields key="branch" only={['branch']} {...headerProps} />],
    ['warehouse', <OrderHeaderFields key="warehouse" only={['warehouse']} {...headerProps} />],
    ['terms', <OrderHeaderFields key="terms" only={['terms']} {...headerProps} />],
    // SF-14: foreign-currency orders work end to end (invoice in the order currency, receipt in it, rate from the table)
    ['currency', <OrderHeaderFields key="currency" only={['currency']} {...headerProps} />],
    ...(!direct && (agreementId || (agreements.data?.length ?? 0) > 0) ? [['agreement', (
      <InlineField key="agreement" label={tx('Agreement')}>
        <select disabled={!editable} className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={agreementId} onChange={(e) => { setAgreementId(e.target.value); setDirty(true); }}>
          <option value="">{tx('None')}</option>
          {agreementId && !agreements.data?.some((a) => a.id === agreementId) && <option value={agreementId}>{o?.relations?.agreement?.number ?? agreementId}</option>}
          {(agreements.data ?? []).map((a) => <option key={a.id} value={a.id}>{a.number} · {a.name}</option>)}
        </select>
      </InlineField>
    )] as [string, ReactNode]] : []),
    ...(direct ? [] : [dateField('requestedDate', tx('Requested date'), requestedDate, setRequestedDate, o?.requestedDate),
      dateField('commitmentDate', tx('Commitment date'), commitmentDate, setCommitmentDate, o?.commitmentDate)]),
    ['priority', <OrderHeaderFields key="priority" only={['priority']} {...headerProps} />],
    ...(o ? [['orderDate', <InlineField key="orderDate" label={tx('Order Date')}>{date(o.createdAt)}{o.confirmedAt && <span className="ml-2 text-xs text-muted-foreground">{tx('confirmed')} {date(o.confirmedAt)}</span>}</InlineField>] as [string, ReactNode]] : []),
    ...(o?.cancelledAt ? [['cancelled', <InlineField key="cancelled" label={tx('Cancelled')}>{date(o.cancelledAt)} — {o.cancelReason}</InlineField>] as [string, ReactNode]] : []),
  ];

  // These header fields live in the Other Info tab, beside Order lines and Delivery plan / Deliveries.
  const otherInfoKeys = ['customerRef', 'owner', 'commitmentDate', 'priority', 'warehouse'];
  const otherInfoFields = otherInfoKeys.flatMap((k) => headerFields.filter(([key]) => key === k));
  // Two fixed columns, so Branch stays right under Currency whatever optional field shows (owner 2026-12-14).
  const headerColumns = [['customer', 'payment', 'source', 'terms'], ['currency', 'branch', 'agreement', 'requestedDate', 'orderDate', 'cancelled']]
    .map((keys) => keys.flatMap((k) => headerFields.filter(([key]) => key === k)));

  // New: lines + delivery plan + other info. Saved: the order's operational view (docs/spec/sales-order-flow.md §Detail).
  const tabs: Array<[string, string]> = !o
    ? direct ? [['lines', tx('Sale lines')], ['other', tx('Other Info')]] : [['lines', tx('Order lines')], ['delivery', tx('Delivery plan')], ['other', tx('Other Info')]]
    : [['overview', tx('Overview')], ['lines', tx('Order lines')], ['delivery', tx('Deliveries')], ['other', tx('Other Info')], ['invoices', tx('Invoices')],
      ['payments', tx('Payments')], ['approvals', tx('Approvals')], ['activity', tx('Activity & audit')]];
  const productById = (pid: string | null | undefined) => (pid ? products.data?.find((p) => p.id === pid) : undefined);
  const pickProduct = async (i: number, v: string) => {
    const l = lines[i];
    const prod = productById(v);
    const uomId = defaultUnitId(prod, 'sales') ?? null;
    const other = v ? lines.findIndex((x, j) => j !== i && x.productId === v && !x.variantId) : -1;
    if (other >= 0 && !hasSize(l.size)) {
      const merge = await ask({ title: tx('Same product already on line {{n}}', { n: other + 1 }), description: tx('Add this quantity to line {{n}} instead of a second line?', { n: other + 1 }), confirmLabel: tx('Merge quantities') });
      if (merge !== null) {
        setLines((ls) => ls.map((x, j) => (j === other ? { ...x, quantity: n(x.quantity) + n(l.quantity || 1), lineSubtotal: undefined } : x)).filter((_, j) => j !== i));
        setDirty(true);
        return;
      }
    }
    patchLine(i, { discTouched: false, productId: v || null, variantId: null, size: EMPTY_SIZE, uomId, description: l.description || productOpts.find((p) => p.value === v)?.label || '', priceSource: undefined, priceUnknown: false, discountPercent: 0,
      ...(l.taxTouched ? {} : { taxId: prod?.taxId ?? null }), ...(v ? estimatePatch(v, null, uomId) : {}) });
    if (v) livePrice(i, v, n(l.quantity), uomId);
  };
  const addLine = () => { setLines((ls) => [...ls, blankLine()]); setDirty(true); };
  const duplicateLine = (i: number) => { setLines((ls) => [...ls.slice(0, i + 1), { ...ls[i], id: undefined, key: newKey(), lineSubtotal: undefined, qty: undefined }, ...ls.slice(i + 1)]); setDirty(true); };
  const enterAddsLine = (i: number) => (e: React.KeyboardEvent) => {
    // a picker's search box (rendered in a portal, but its events bubble through React) handles its own Enter
    if (e.key === 'Enter' && !e.defaultPrevented && i === lines.length - 1 && (e.target as HTMLElement).tagName === 'INPUT'
      && e.currentTarget.contains(e.target as Node)) { e.preventDefault(); addLine(); }
  };

  return (
    <div className="space-y-4">
      {askDialog}
      {confirmable && (
        <DirectSaleConfirmDialog open={confirmOpen} onOpenChange={setConfirmOpen} customer={partnerName ?? o?.partnerName ?? null}
          total={saleTotal} currency={currency} baseCurrency={baseCurrency || undefined} calculating={preview.loading}
          mode={saleMode} onMode={editable ? (m) => { setHeader((h) => ({ ...h, paymentMode: m })); setDirty(true); } : undefined} creditAllowed={!isWalkIn}
          canTakePayment={has(PERMISSIONS.payment.create)} modes={paymentModes.data ?? []} tenders={tenders} onTenders={setTenders} check={tenderCheck}
          canDeliverLater={salesSettings?.directSaleDeliverLater !== false} deliverLater={deliverLater} onDeliverLater={setDeliverLater}
          handover={handover} onHandover={setHandover} outcome={outcome.outcome} checking={outcome.checking} busy={registering || save.isPending || (!!o && planQuery.isLoading)} onConfirm={doConfirmSale} />
      )}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="text-sm">
          <Link to={base} className="font-medium text-primary hover:underline">{direct ? tx('Direct Sales') : tx('Sales Orders')}</Link>
          <span className="mx-1.5 text-muted-foreground">/</span>
          <span className="font-semibold">{o ? o.number : tx('New')}</span>
          {o && o.revision > 0 && <span className="ml-1 text-xs text-muted-foreground">r{o.revision}</span>}
          {o && <span className="ml-3"><OrderStatusPill status={stage} approval={o.approvalStatus} onHold={o.onHold} creditPending={o.creditRequestPending} /></span>}
          {o && o.status !== 'draft' && <span className="ml-1"><PaymentPill status={o.paymentStatus} /></span>}
        </div>
      </div>

      <div className="flex flex-wrap items-start justify-between gap-3">
        <div data-tour="sales.order.actions" className="flex flex-wrap items-center gap-2">
          {confirmable && <Button variant={o?.creditRequestPending ? 'outline' : 'default'} onClick={openConfirm} disabled={busy || registering}><CheckCircle2 className="mr-1.5 h-4 w-4" />{tx('Confirm sale')}</Button>}
          {editable && !(isNew && direct) && <Button variant={canConfirmDraft ? 'outline' : 'default'} onClick={() => doSave()} disabled={busy}>{save.isPending ? tx('Saving…') : isNew ? tx('Save as draft') : tx('Save')}</Button>}
          {allowed('confirm') && !canConfirmDraft && <Button data-tour="sales.order.confirm" variant="secondary" disabled={busy} onClick={() => dirty ? doSave(() => run('confirm')) : run('confirm')}>{action.isPending ? tx('Working…') : direct ? tx('Confirm sale') : tx('Confirm order')}</Button>}
          {allowed('submit_approval') && !canConfirmDraft && <Button variant="secondary" disabled={busy} onClick={submitForApproval}>{tx('Submit for approval')}</Button>}
          {allowed('withdraw_approval') && <Button variant="outline" disabled={busy} onClick={() => run('withdraw-approval', {})}>{tx('Withdraw from approval')}</Button>}
          {allowed('approve') && <Button disabled={busy} onClick={() => run('approve', {})}>{tx('Approve')}</Button>}
          {allowed('reject') && o && <Button variant="destructive" disabled={busy} onClick={async () => { const r = await ask({ title: `${tx('Reject')} ${o.number}?`, label: tx('Reason'), confirmLabel: tx('Reject'), destructive: true }); if (r) run('reject', { reason: r }); }}>{tx('Reject')}</Button>}
          {o?.status === 'draft' && o.approvalStatus === 'pending' && !allowed('approve') && !allowed('withdraw_approval') && <span className="text-sm text-amber-700">{tx('Awaiting approval')}</span>}
          {o?.onHold && has(P.orderHoldRelease) && <Button disabled={busy} onClick={() => run('release')}><Play className="mr-1.5 h-4 w-4" />{tx('Release')}</Button>}
          {primary && !o?.onHold && <Button onClick={primary.onClick}>{primary.icon}{primary.label}</Button>}
          {menu.length > 0 && (
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="outline">{tx('Actions')}<ChevronDown className="ml-1.5 h-4 w-4" /></Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="start" className="min-w-[200px]">
                {menu.map((m, i) => (
                  <Fragment key={m.key}>
                    {m.danger && i > 0 && !menu[i - 1].danger && <DropdownMenuSeparator />}
                    <DropdownMenuItem onSelect={m.onSelect} className={cn(m.danger && 'text-destructive focus:text-destructive')}>{m.icon}{m.label}</DropdownMenuItem>
                  </Fragment>
                ))}
              </DropdownMenuContent>
            </DropdownMenu>
          )}
        </div>
        <div data-tour="sales.order.links" className="flex flex-wrap gap-2">
          <SmartButton icon={<FileText className="h-4 w-4" />} count={rel?.quotation ? 1 : 0} label={tx('Quotation')} disabled={!rel?.quotation} onClick={() => rel?.quotation && confirmLeave() && navigate(`/sales/quotations/${rel.quotation.id}`)} />
          <SmartButton icon={<Truck className="h-4 w-4" />} count={rel?.deliveries.length ?? 0} label={tx('Deliveries')} disabled={!rel?.deliveries.length} onClick={() => rel?.deliveries.length && navigate(`/sales/deliveries?orderId=${o?.id}`)} />
          <SmartButton icon={<Receipt className="h-4 w-4" />} count={rel?.invoices.length ?? 0} label={tx('Invoices')} disabled={!rel?.invoices.length} onClick={() => { if (rel?.invoices.length === 1) navigate(`/invoices/${rel.invoices[0].id}`); else if (rel?.invoices.length) setTab('invoices'); }} />
          <SmartButton icon={<FileSignature className="h-4 w-4" />} count={rel?.changeRequests ?? 0} label={tx('Change requests')} disabled={!rel?.changeRequests} onClick={() => setTab('activity')} />
          <SmartButton icon={<History className="h-4 w-4" />} count={rel?.revisions ?? 0} label={tx('Revisions')} disabled={!rel?.revisions} onClick={() => setDialog('revisions')} />
        </div>
      </div>

      {o?.status === 'draft' && o.approvalStatus === 'pending' && <div className="rounded-xl border border-amber-200 bg-amber-50 p-3 text-sm text-amber-900 dark:bg-transparent"><p className="font-semibold">{tx('Waiting for approval')}</p><ul className="ml-4 list-disc">{o.approvalReasons.map((r) => <li key={r}>{r}</li>)}</ul><p className="mt-1 text-xs">{tx('Withdraw it from approval to change its lines, prices or terms.')}</p></div>}
      {o?.status === 'draft' && o.approvalStatus === 'required' && o.approvalReasons?.length > 0 && <div className="rounded-xl border border-amber-200 bg-amber-50 p-3 text-sm text-amber-900 dark:bg-transparent"><p className="font-semibold">{tx('This order needs approval before it can be confirmed')}</p><ul className="ml-4 list-disc">{o.approvalReasons.map((r) => <li key={r}>{r}</li>)}</ul></div>}
      {o?.status === 'draft' && o.approvalStatus === 'rejected' && <div className="rounded-xl border border-rose-200 bg-rose-50 p-3 text-sm text-rose-900 dark:bg-transparent"><p>{o.approvalReasons?.join(' · ')}</p><p className="mt-1 text-xs">{tx('Change the order, or submit it again with a justification.')}</p></div>}
      {o?.status === 'draft' && o.creditRequest?.status === 'pending' && <div className="rounded-xl border border-amber-200 bg-amber-50 p-3 text-sm text-amber-900 dark:bg-transparent"><p className="font-semibold">{tx('Waiting for credit approval')}</p><p>{o.creditRequest.reason} · {money(o.creditRequest.amount, o.currencyCode)}</p>{has(PERMISSIONS.credit.read) && <Link to="/sales/credit-requests" className="mt-1 inline-block text-xs font-medium underline">{tx('Open credit requests')}</Link>}</div>}
      {o?.status === 'draft' && o.creditRequest?.status === 'rejected' && <div className="rounded-xl border border-rose-200 bg-rose-50 p-3 text-sm text-rose-900 dark:bg-transparent"><p className="font-semibold">{tx('Credit request rejected')}</p>{o.creditRequest.decisionComment && <p>{o.creditRequest.decisionComment}</p>}</div>}
      {o && !!o.plannedTenders?.tenders.length && (o.status === 'draft' || canComplete) && <div data-testid="kept-payment" className="rounded-xl border border-sky-200 bg-sky-50 p-3 text-sm text-sky-900 dark:bg-transparent dark:text-sky-300"><p className="font-semibold">{tx('Payment kept with this sale, not recorded yet')}</p><p>{o.plannedTenders.tenders.map((t) => `${t.label} ${money(t.amount, o.currencyCode)}${t.reference ? ` (${t.reference})` : ''}`).join(' · ')}</p><p className="mt-1 text-xs">{waitsForDecision(o) && o.paymentMode === 'credit' ? tx('It is recorded when the sale is approved. Give it back if the sale does not go ahead.') : tx('It is recorded when you confirm the sale. Give it back if the sale does not go ahead.')}</p></div>}
      {o?.status === 'cancelled' && <div className="rounded-xl border border-rose-200 bg-rose-50 p-3 text-sm text-rose-900 dark:bg-transparent"><p className="font-semibold">{tx('Cancelled')}{o.cancelledAt && ` · ${date(o.cancelledAt)}`}</p>{o.cancelReason && <p className="text-xs">{o.cancelReason}</p>}</div>}
      {o?.onHold && <div className="rounded-xl border border-rose-200 bg-rose-50 p-3 text-sm text-rose-900 dark:bg-transparent">{o.holdKind === 'credit' ? tx('Credit hold') : o.holdKind === 'customer' ? tx('Customer blocked') : tx('On hold')}: {o.holdReason}{o.holdKind === 'credit' && <span className="block text-xs">{tx('Release needs the credit override permission.')}</span>}</div>}

      <section className="rounded-xl border bg-card shadow-sm">
        <div className="px-5 pt-5">
          <h1 className="flex items-baseline gap-1.5 text-2xl font-bold">
            <span>{o ? o.number : tx('New')}</span>
            <span className="text-sm font-medium text-muted-foreground">{direct ? tx('Sale') : tx('Sales Order')}</span>
          </h1>
        </div>
        <div className="grid grid-cols-1 gap-x-12 px-5 pb-5 pt-4 md:grid-cols-2">
          <PartnerCreateDialog open={newCustomerOpen} onOpenChange={setNewCustomerOpen} onCreated={(c) => {
            // Use the new customer at once (credit / billing panel and agreements follow the selection).
            pickPartner(c.id, c.name);
          }} />
          {headerColumns.map((col, i) => (
            <div key={i}>{col.map(([k, node]) => <Fragment key={k}>{node}</Fragment>)}</div>
          ))}
        </div>

        {o && o.status !== 'cancelled' && o.status !== 'draft' && <div className="px-5 pb-4" data-tour="sales.order.progress"><OrderProgressStrip order={o} /></div>}

        <Tabs value={tabs.some(([v]) => v === tab) ? tab : 'lines'} onValueChange={setTab}>
          <TabsList className="h-auto w-full justify-start gap-1 overflow-x-auto rounded-none border-b bg-transparent p-0 px-5 pt-1.5">
            {tabs.map(([v, label]) => (
              <TabsTrigger key={v} value={v} data-tour={`sales.order.tab.${v}`} className={TAB_TRIGGER}>{label}</TabsTrigger>
            ))}
          </TabsList>

          <TabsContent value="lines" className="mt-0 space-y-4 p-5">
          <div className="overflow-x-auto">
            <table className="w-full min-w-[960px] text-sm">
              <thead className="border-b text-left text-xs font-semibold uppercase tracking-wide text-muted-foreground">
                <tr><th className="py-2 pr-2">{tx('Product')}</th>{show('sku') && <th className="py-2 pr-2">{tx('SKU')}</th>}<th className="py-2 pr-2">{tx('Variant')}</th>{show('description') && <th className="py-2 pr-2">{tx('Description')}</th>}
                  {editable && show('available') && <th className="w-24 py-2 pr-2 text-right">{tx('Available')}</th>}<th className="w-20 py-2 pr-2 text-right">{tx('Quantity')}</th>
                  {show('uom') && <th className="w-24 py-2 pr-2">{tx('UoM')}</th>}
                  <th className="w-28 py-2 pr-2 text-right">{tx('Unit price')}</th>{show('discount') && <th className="w-16 py-2 pr-2 text-right">{tx('Disc.%')}</th>}{show('taxes') && <th className="w-32 py-2 pr-2">{tx('Taxes')}</th>}
                  {!editable && <><th className="py-2 pr-2 text-right">{tx('Delivered')}</th><th className="py-2 pr-2 text-right">{tx('Invoiced')}</th><th className="py-2 pr-2 text-right">{tx('Remaining')}</th></>}
                  <th className="w-28 py-2 pr-2 text-right">{tx('Subtotal')}</th><th className="w-10 py-2 text-right"><LineColumnsPicker columns={LINE_COLS} cols={cols} toggle={toggle} /></th></tr>
              </thead>
              <tbody>
                {lines.map((l, i) => {
                  const problems = showErrors ? problemsOf(l) : [];
                  const pl = previewLine(l.key);
                  const source = pl?.priceSource ?? (l.id ? l.priceSource : undefined);
                  return (
                  <tr key={l.key} onKeyDown={editable ? enterAddsLine(i) : undefined} className={cn('border-b align-top', l.closedShort && 'text-muted-foreground', problems.length > 0 && 'bg-rose-50/70 dark:bg-rose-950/20')}>
                    <td className="py-1.5 pr-2">
                      {editable
                        ? <SearchableSelect value={l.productId ?? ''} onValueChange={(v) => void pickProduct(i, v)} options={productOpts} placeholder={tx('Product…')} className="w-72" contentClassName={PRODUCT_PICKER_PANEL} wrap />
                        : <span className="font-medium">{l.productName ?? '—'}</span>}
                      {problems.length > 0 && <p role="alert" className="mt-1 text-xs text-rose-700">{problems.join(' · ')}</p>}
                      <LineSizeFields productId={l.productId} variantId={l.variantId} value={l.size} disabled={!editable}
                        onChange={(size, q) => patchLine(i, { size, ...(q !== null ? { quantity: q } : {}) })} />
                      {l.closedShort && <span className="mt-1 block text-[11px]">{tx('Closed short')}: {l.closeShortReason}</span>}
                      {!editable && n(l.qtyDeferred) > 0 && <span className="mt-1 block text-[11px] text-amber-700">{tx('Invoiced, not delivered')}: {n(l.qtyDeferred)}</span>}
                    </td>
                    {show('sku') && <td className="py-1.5 pr-2 pt-3 text-xs text-muted-foreground">{productById(l.productId)?.code ?? '—'}</td>}
                    <td className="py-1.5 pr-2">
                      <VariantSelect productId={l.productId} value={l.variantId} disabled={!editable} label={l.variantName} className="w-44"
                        onChange={(v, opt) => { patchLine(i, { variantId: v, priceSource: undefined, ...(opt ? estimatePatch(l.productId, opt, l.uomId) : {}), ...(opt && (!l.description || l.description === (productOpts.find((p) => p.value === l.productId)?.label ?? '') || l.description.startsWith(`${opt.productName} (`)) ? { description: opt.description || opt.displayName } : {}) }); if (l.productId) livePrice(i, l.productId, n(l.quantity), l.uomId, v); }} />
                    </td>
                    {show('description') && <td className="py-1.5 pr-2"><Input disabled={!editable} value={l.description} onChange={(e) => patchLine(i, { description: e.target.value })} /></td>}
                    {editable && show('available') && <td className="py-1.5 pr-2 pt-2.5 text-sm"><AvailabilityCell atp={availability.rows[i]} unit={l.uomCode} /></td>}
                    <td className="py-1.5 pr-2" onBlur={() => { if (editable && l.productId && l.priceSource !== 'manual') livePrice(i, l.productId, n(l.quantity), l.uomId, l.variantId); }}><OrderQtyInput productId={l.productId} size={l.size} disabled={!editable} value={l.quantity} onChange={(q) => patchLine(i, { quantity: q })} /></td>
                    {show('uom') && (
                      <td className="py-1.5 pr-2 pt-2.5">
                        {editable && l.productId
                          ? <UnitSelect product={products.data?.find((p) => p.id === l.productId)} role="sales" value={l.uomId ?? undefined}
                              className="h-9 w-full rounded-md border bg-background px-2 text-sm"
                              onChange={(uomId) => { patchLine(i, { uomId, priceSource: undefined, ...estimatePatch(l.productId, cachedVariantOption(qc, l.productId, l.variantId), uomId) }); if (l.productId) livePrice(i, l.productId, n(l.quantity), uomId, l.variantId); }} />
                          : <span className="text-muted-foreground">{l.uomCode ?? '—'}</span>}
                      </td>
                    )}
                    <td className="py-1.5 pr-2"><Input disabled={!editable} type="number" min={0} className={cn('text-right', l.priceUnknown && 'border-amber-500')} value={l.priceUnknown ? '' : l.unitPrice} onChange={(e) => patchLine(i, { unitPrice: Number(e.target.value), priceSource: 'manual', priceUnknown: false })} />
                      {l.priceUnknown && <p className="mt-0.5 text-xs text-amber-700">{tx('Priced on save in this unit, or enter the price')}</p>}
                      {source && l.productId && <span className="mt-0.5 inline-block rounded bg-muted px-1.5 text-[11px] text-muted-foreground" title={tx('Price source')}>{SOURCE_LABEL[source] ?? source}</span>}</td>
                    {show('discount') && <td className="py-1.5 pr-2"><Input aria-label={tx('Discount %')} disabled={!editable} type="number" min={0} max={100} className={cn('text-right', (n(l.discountPercent) < 0 || n(l.discountPercent) > 100) && 'border-rose-500')} value={l.discountPercent} onChange={(e) => patchLine(i, { discountPercent: Number(e.target.value), discTouched: true })} /></td>}
                    {show('taxes') && <td className="py-1.5 pr-2"><OptionalSelect disabled={!editable} value={l.taxId ?? ''} onChange={(v) => patchLine(i, { taxId: v || null, taxTouched: true })} options={taxOptions} placeholder={taxHint(l, pl)} noneLabel={tx("Product's tax")} /></td>}
                    {!editable && <>
                      <td className="py-1.5 pr-2 pt-3 text-right tabular-nums">{n(l.qty?.delivered)}</td>
                      <td className="py-1.5 pr-2 pt-3 text-right tabular-nums">{n(l.qty?.netInvoiced)}</td>
                      <td className="py-1.5 pr-2 pt-3 text-right tabular-nums">{n(l.qty?.remaining)}</td>
                    </>}
                    <td className={cn('py-1.5 pr-2 pt-3 text-right tabular-nums', previewable && !pl && 'text-muted-foreground')}>{money(pl ? Number(pl.lineSubtotal) : l.lineSubtotal ?? n(l.quantity) * n(l.unitPrice) * (1 - n(l.discountPercent) / 100), currency)}</td>
                    <td className="py-1.5 pt-2">
                      {editable && <button type="button" title={tx('Duplicate line')} aria-label={tx('Duplicate line')} className="rounded p-1 text-muted-foreground hover:bg-muted" onClick={() => duplicateLine(i)}><Copy className="h-4 w-4" /></button>}
                      {editable && <button type="button" title={tx('Delete line')} aria-label={tx('Delete line')} className="rounded p-1 text-muted-foreground hover:bg-muted" onClick={() => { setLines((ls) => ls.filter((_, j) => j !== i)); setDirty(true); }}><Trash2 className="h-4 w-4" /></button>}
                      {!editable && open && !l.closedShort && n(l.qty?.remaining) > 0 && n(l.qtyDeferred) <= 0 && has(P.orderCloseShort) && (
                        <button title={tx('Close short')} className="rounded p-1 text-muted-foreground hover:bg-muted" onClick={() => { setCloseLine(l.id!); setReason(''); setDialog('close'); }}><Scissors className="h-4 w-4" /></button>
                      )}
                      {!editable && open && !l.closedShort && n(l.qtyDeferred) > 0 && has(P.orderCloseShort) && has(P.creditNoteWrite) && (
                        <button title={tx('Credit undelivered')} disabled={creditRest.isPending} className="rounded p-1 text-muted-foreground hover:bg-muted" onClick={() => creditUndelivered(l.id!, n(l.qtyDeferred))}><FileMinus className="h-4 w-4" /></button>
                      )}
                    </td>
                  </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {editable && <div className="flex items-center gap-3"><Button variant="outline" size="sm" onClick={addLine}><AddIcon className="mr-1 h-4 w-4" />{tx('Add a line')}</Button><span className="text-xs text-muted-foreground">{tx('Enter in the last row adds a line')}</span></div>}
          <div className="grid gap-4 border-t pt-4 md:grid-cols-[minmax(0,1fr)_320px]">
            <Field label={tx('Notes')}><Textarea disabled={!editable} rows={3} value={notes} onChange={(e) => { setNotes(e.target.value); setDirty(true); }} /></Field>
            <div className="space-y-4 text-sm">
              {totals}
              {confirmable && (
                <div className="space-y-2 border-t pt-3">
                  <Button className="w-full" onClick={openConfirm} disabled={busy || registering}><CheckCircle2 className="mr-1.5 h-4 w-4" />{tx('Confirm sale')}</Button>
                  <p className="text-center text-xs text-muted-foreground">{tx('Enter the payment and delivery details, then confirm.')}</p>
                </div>
              )}
            </div>
          </div>
          </TabsContent>

          <TabsContent value="delivery" className="mt-0 p-5">
            {isNew || !o ? (
              <div className="space-y-3">
                <p className="text-xs text-muted-foreground">{tx('Plan how the goods reach the customer. Saved with the order; deliveries are scheduled once it is confirmed.')}</p>
                <DeliveryPlanPanel value={handover} locked={!editable} trackedPerDelivery onChange={(v) => { setHandover(v); setDirty(true); }} />
                <Field label={tx('Delivery notes / instructions')}>
                  <Textarea rows={2} maxLength={500} disabled={!editable} value={handover.notes} onChange={(e) => { setHandover({ ...handover, notes: e.target.value }); setDirty(true); }} />
                </Field>
              </div>
            ) : <OrderDeliveryTab order={o} actions={showFleetButton && <FleetDeliveryButton order={o} />} />}
          </TabsContent>

          <TabsContent value="other" className="mt-0 p-5">
            <div className="grid grid-cols-1 gap-x-12 md:grid-cols-2">
              {[otherInfoFields.slice(0, Math.ceil(otherInfoFields.length / 2)), otherInfoFields.slice(Math.ceil(otherInfoFields.length / 2))].map((col, i) => (
                <div key={i}>{col.map(([k, node]) => <Fragment key={k}>{node}</Fragment>)}</div>
              ))}
            </div>
          </TabsContent>

          {o && (
            <TabsContent value="overview" className="mt-0 space-y-4 p-5">
              <div className="grid items-start gap-4 lg:grid-cols-2">
                <div className="space-y-4">
                  <div className="rounded-xl border bg-card p-4 text-sm shadow-sm">
                    <h2 className="mb-2 font-semibold">{tx('Customer')}: {o.partnerName}</h2>
                    <CustomerSummary partnerId={o.partnerId} />
                  </div>
                  {o.status !== 'draft' && o.paymentStatus && o.actions?.includes('keep_credit') && <OutcomeSection order={o} currency={currency} onKeepCredit={keepCredit} busy={keep.isPending} />}
                </div>
                <OrderFinancialSummary order={o} />
              </div>
            </TabsContent>
          )}

          {o && (
            <TabsContent value="invoices" className="mt-0 space-y-4 p-5">
              <OrderInvoicesTab order={o} actions={(
                <div className="grid items-start gap-4 lg:grid-cols-2">
                  {fulfilling && <BillingPanel order={o} />}
                  {fulfilling && <FulfilmentPanel order={o} showCreate={false} />}
                  {fulfilling && <MilestonesPanel orderId={o.id} total={Number(o.total)} />}
                  {/* ADR-S094 C4b: each invoice and credit note of an order is registered with the tax authority */}
                  {o.status !== 'draft' && <FiscalPanel order={o} hideEmpty />}
                </div>
              )} />
            </TabsContent>
          )}

          {o && <TabsContent value="payments" className="mt-0 space-y-4 p-5"><OrderPaymentsTab order={o} /></TabsContent>}
          {o && <TabsContent value="approvals" className="mt-0 space-y-4 p-5"><OrderApprovalsTab order={o} /></TabsContent>}

          {o && (
            <TabsContent value="activity" className="mt-0 space-y-4 p-5">
              <div className="grid items-start gap-4 lg:grid-cols-2">
                <ChangeRequestsPanel orderId={o.id} /><AmendmentHistory orderId={o.id} />
                <AttachmentPanel resType="sales_order" resId={o.id} />
                <OrderTimeline orderId={o.id} />
              </div>
            </TabsContent>
          )}
        </Tabs>
      </section>

      {o && <RecordChatter contextType="SalesOrder" contextId={o.id} />}

      <Dialog open={dialog === 'hold' || dialog === 'cancel' || dialog === 'close'} onOpenChange={(v) => !v && setDialog(null)}>
        <DialogContent className="max-w-md">
          <DialogHeader><DialogTitle>{dialog === 'hold' ? tx('Put order on hold') : dialog === 'cancel' ? tx('Cancel order') : tx('Close line short')}</DialogTitle></DialogHeader>
          <Field label={tx('Reason')}><Textarea rows={3} value={reason} onChange={(e) => setReason(e.target.value)} /></Field>
          <DialogFooter>
            <Button variant="outline" onClick={() => setDialog(null)}>{tx('Back')}</Button>
            <Button variant="destructive" disabled={!reason.trim()} onClick={() => {
              if (dialog === 'close' && closeLine) close.mutate({ id: o!.id, lineId: closeLine, reason }, { onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))) });
              else run(dialog === 'hold' ? 'hold' : 'cancel', { reason });
              setDialog(null);
            }}>{tx('Confirm')}</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {o && dialog === 'change' && <ChangeDialog order={o} onClose={() => setDialog(null)} />}
      {o && <FromSalesOrderDialog open={dialog === 'project'} onClose={() => setDialog(null)} salesOrder={{ id: o.id, number: o.number, partnerName: o.partnerName }} />}
      {o && dialog === 'revisions' && <RevisionsDialog orderId={o.id} onClose={() => setDialog(null)} />}
      {o && dialog === 'return' && <NewReturnDialog order={o} onClose={() => setDialog(null)} />}
    </div>
  );
}

/** ADR-S094 §4.4: what the sale invoiced, credited, received and still owes (or is owed), from its posted documents. */
function OutcomeSection({ order: o, currency, onKeepCredit, busy }: { order: SalesOrder; currency?: string; onKeepCredit?: () => void; busy: boolean }) {
  const amt = (v?: number) => money(Number(v ?? 0), currency);
  const base = useBaseCurrency();
  const outstanding = Number(o.amountOutstanding ?? 0);
  return (
    <TabSection title={tx('Payment')}>
      <Field label={tx('Payment status')}><p className="flex items-center gap-2 py-2 text-sm"><PaymentPill status={o.paymentStatus} />
        <span className="text-xs text-muted-foreground">{o.settlementStatus === 'settled' ? tx('Settled') : tx('Open')}</span></p></Field>
      <div className="space-y-1 text-sm sm:col-span-2">
        <Row label={tx('Invoiced')} value={amt(o.amountInvoiced)} />
        {Number(o.amountCredited ?? 0) !== 0 && <Row label={tx('Credited')} value={amt(o.amountCredited)} />}
        {Number(o.amountWrittenOff ?? 0) !== 0 && <Row label={tx('Written off')} value={amt(o.amountWrittenOff)} />}
        <Row label={tx('Received')} value={amt(o.amountReceived)} />
        {Number(o.amountRefunded ?? 0) !== 0 && <Row label={tx('Refunded')} value={amt(o.amountRefunded)} />}
        {Number(o.amountRetainedAsCredit ?? 0) !== 0 && <Row label={tx('Kept as customer credit')} value={amt(o.amountRetainedAsCredit)} />}
        {Number(o.advanceHeld ?? 0) !== 0 && <Row label={tx('Advance held')} value={amt(o.advanceHeld)} />}
        {/* ADR-S094 C2b: revenue of goods invoiced but not dispatched yet, in the functional currency */}
        {Number(o.revenueDeferred ?? 0) !== 0 && <Row label={tx('Revenue deferred until delivery')} value={money(Number(o.revenueDeferred), base || undefined)} />}
        <div className="border-t pt-1"><Row label={outstanding < 0 ? tx('Owed to the customer') : tx('Outstanding')} value={<strong>{amt(Math.abs(outstanding))}</strong>} /></div>
        {onKeepCredit && <Button size="sm" variant="outline" className="mt-2" disabled={busy} onClick={onKeepCredit}>{tx('Keep as customer credit')}</Button>}
      </div>
    </TabSection>
  );
}

function TabSection({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div>
      <h3 className="mb-3 border-b pb-1 text-xs font-semibold uppercase tracking-wide text-muted-foreground">{title}</h3>
      <div className="grid gap-3 sm:grid-cols-2 lg:max-w-3xl">{children}</div>
    </div>
  );
}

function Row({ label, value }: { label: string; value: ReactNode }) {
  return <div className="flex items-center justify-between py-0.5"><span className="text-muted-foreground">{label}</span><span className="tabular-nums">{value}</span></div>;
}

/** Request a change to a confirmed order: quantities, prices, promised dates, requested date. */
function ChangeDialog({ order, onClose }: { order: NonNullable<ReturnType<typeof useSalesOrder>['data']>; onClose: () => void }) {
  const [reason, setReason] = useState('');
  const [requestedDate, setRequestedDate] = useState(order.requestedDate?.slice(0, 10) ?? '');
  const [edits, setEdits] = useState<Record<string, { quantity?: number; unitPrice?: number; promisedDate?: string }>>({});
  const req = useSalesMutation(salesApi.requestChange);
  const lines = (order.lines ?? []).filter((l) => !l.closedShort);
  const submit = () => {
    const changes: Record<string, unknown> = {};
    if (requestedDate !== (order.requestedDate?.slice(0, 10) ?? '')) changes.header = { requestedDate };
    const ls = Object.entries(edits).map(([lineId, e]) => ({ lineId, ...e })).filter((e) => Object.keys(e).length > 1);
    if (ls.length) changes.lines = ls;
    req.mutate({ id: order.id, reason, changes }, {
      onSuccess: (cr) => { toast.success(tx('Change request') + ' ' + cr.number + ' ' + tx('sent for approval')); onClose(); },
      onError: (e) => toast.error(apiErrorMessage(e, tx('Could not request the change'))),
    });
  };
  const set = (id: string, p: Record<string, unknown>) => setEdits((e) => ({ ...e, [id]: { ...e[id], ...p } }));
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-w-3xl">
        <DialogHeader><DialogTitle>{tx('Request a change')} — {order.number}</DialogTitle></DialogHeader>
        <p className="text-xs text-muted-foreground">{tx('Quantities cannot go below what is already delivered or invoiced. A price change on a line that already moved splits the line.')}</p>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label={tx('Requested date')}><Input type="date" value={requestedDate} onChange={(e) => setRequestedDate(e.target.value)} /></Field>
        </div>
        <table className="w-full text-sm">
          <thead className="text-left text-xs text-muted-foreground"><tr><th>{tx('Line')}</th><th className="text-right">{tx('Delivered')}</th><th className="w-24">{tx('Quantity')}</th><th className="w-28">{tx('Unit price')}</th><th className="w-36">{tx('Promised date')}</th></tr></thead>
          <tbody>
            {lines.map((l) => (
              <tr key={l.id} className="border-t">
                <td className="py-1.5">{l.description}</td>
                <td className="py-1.5 text-right tabular-nums">{n(l.qty?.delivered)}</td>
                <td className="py-1.5 pl-2"><Input type="number" defaultValue={l.quantity} onChange={(e) => set(l.id!, { quantity: Number(e.target.value) })} /></td>
                <td className="py-1.5 pl-2"><Input type="number" defaultValue={l.unitPrice} onChange={(e) => set(l.id!, { unitPrice: Number(e.target.value) })} /></td>
                <td className="py-1.5 pl-2"><Input type="date" defaultValue={l.promisedDate?.slice(0, 10) ?? ''} onChange={(e) => set(l.id!, { promisedDate: e.target.value })} /></td>
              </tr>
            ))}
          </tbody>
        </table>
        <Field label={tx('Reason')}><Textarea rows={2} value={reason} onChange={(e) => setReason(e.target.value)} /></Field>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!reason.trim() || req.isPending} onClick={submit}>{tx('Send for approval')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function ChangeRequestsPanel({ orderId }: { orderId: string }) {
  const { data } = useChangeRequests(orderId);
  const canApprove = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.orderAmendApprove));
  const decide = useSalesMutation(salesApi.decideChange);
  if (!data?.length) return null;
  const go = (cr: ChangeRequest, a: 'approve' | 'reject') => decide.mutate({ id: cr.id, action: a }, {
    onSuccess: () => toast.success(a === 'approve' ? tx('Change applied') : tx('Change rejected')),
    onError: (e) => toast.error(apiErrorMessage(e, tx('Action failed'))),
  });
  return (
    <div className="rounded-xl border bg-card p-4 text-sm shadow-sm">
      <h2 className="mb-2 font-semibold">{tx('Change requests')}</h2>
      <ul className="space-y-2">
        {data.map((cr) => (
          <li key={cr.id} className="rounded-lg border p-2">
            <div className="flex items-center justify-between"><span className="font-medium">{cr.number}</span><span className="text-xs text-muted-foreground">{cr.status.replace('_', ' ')}</span></div>
            <p className="text-xs text-muted-foreground">{cr.reason}</p>
            {cr.impact && <p className="text-xs">{tx('Value change')}: {money(Number((cr.impact as { valueDelta?: number }).valueDelta ?? 0))}</p>}
            {cr.status === 'pending_approval' && canApprove && (
              <div className="mt-1 flex gap-2"><Button size="sm" onClick={() => go(cr, 'approve')}>{tx('Approve & apply')}</Button><Button size="sm" variant="outline" onClick={() => go(cr, 'reject')}>{tx('Reject')}</Button></div>
            )}
          </li>
        ))}
      </ul>
    </div>
  );
}

/** Every applied amendment of this order, newest first, with what changed. */
function AmendmentHistory({ orderId }: { orderId: string }) {
  const { data } = useOrderRevisions(orderId, true);
  if (!data?.length) return null;
  return (
    <div className="rounded-xl border bg-card p-4 text-sm shadow-sm">
      <h2 className="mb-2 font-semibold">{tx('Amendment history')}</h2>
      <ul className="space-y-2">
        {data.map((r) => (
          <li key={r.id} className="rounded-lg border p-2">
            <div className="flex justify-between"><span className="font-medium">r{r.revision} · {r.reason}</span><span className="text-xs text-muted-foreground">{date(r.createdAt)} · {money(r.total)}</span></div>
            {r.diff != null && <pre className="mt-1 max-h-32 overflow-auto whitespace-pre-wrap break-words text-[11px] text-muted-foreground">{JSON.stringify(r.diff, null, 1)}</pre>}
          </li>
        ))}
      </ul>
    </div>
  );
}

function RevisionsDialog({ orderId, onClose }: { orderId: string; onClose: () => void }) {
  const { data } = useOrderRevisions(orderId, true);
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-w-lg">
        <DialogHeader><DialogTitle>{tx('Revisions')}</DialogTitle></DialogHeader>
        <ul className="space-y-2 text-sm">
          {(data ?? []).map((r) => (
            <li key={r.id} className="flex justify-between rounded-lg border p-2"><span>r{r.revision} · {r.reason}</span><span className="text-muted-foreground">{date(r.createdAt)} · {money(r.total)}</span></li>
          ))}
        </ul>
      </DialogContent>
    </Dialog>
  );
}
