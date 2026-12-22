import { PendingSaleRecovery } from './PendingSaleRecovery';
import DeviceSyncBadge from './DeviceSyncBadge';
import { useSaleQuote } from '@/features/pos/use-sale-quote';
import { cartLinePayload, cartSignature, draftPricing, draftRestore, serverLineToCart } from '@/features/pos/cart-payload';
import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useAuthStore } from '@/stores/auth.store';
import { useNavigate } from 'react-router';
import { toast } from 'sonner';
import { ShoppingBag, Lock as LockIcon, Undo2, Banknote, Ticket, Plus, Minus } from 'lucide-react';

import { Topbar } from './Topbar';
import { OfflineIndicator } from './OfflineIndicator';
import { PosLogoffButton } from './PosLogoffButton';
import { CategoryStrip } from './CategoryStrip';
import { MenuGrid } from './MenuGrid';
import { OrderPanel, type MoreAction } from './OrderPanel';
import { noReceiptRefundOptions } from '@/features/pos/retail-extras';
import { PaymentDialog } from './PaymentDialog';
import { DiscountDialog } from './DiscountDialog';
import { LineDiscountDialog } from './LineDiscountDialog';
import { CustomerDialog } from './CustomerDialog';
import { OverrideDialog } from './OverrideDialog';
import { PinConfirmDialog } from './PinConfirmDialog';
import { DiscountReasonDialog } from './DiscountReasonDialog';
import { ShiftOpenDialog } from './ShiftOpenDialog';
import { ShiftCloseDialog } from './ShiftCloseDialog';
import { ReceiptPreview, type ReceiptLine } from './ReceiptPreview';
import { ReceiptPreviewDialog } from './ReceiptPreviewDialog';
import { VoidItemDialog } from './VoidItemDialog';
import { CancelOrderDialog } from './CancelOrderDialog';
import { ReprintDialog } from './ReprintDialog';
import { OrdersListPanel } from './OrdersListPanel';
import { HandoverDialog } from './HandoverDialog';
import { CustomerProfileDialog } from './CustomerProfileDialog';
import { ProductVariantDialog } from './ProductVariantDialog';
import { CameraScanPanel } from './CameraScanPanel';
import { ScannerMenu, type LastScan } from './ScannerMenu';
import { useSerialScanner } from './use-serial-scanner';
import { loadScannerSettings, saveScannerSettings, type ScanSource, type ScannerSettings } from '@/features/pos/hw-scanner';
import { PendingCashOperations } from './PendingCashOperations';
import { NoSaleButton, CashInOutButton } from './cash/CashRegistersPage';
import { useTillCashActions } from './cash/TillCashDialogs';
import { tillUserCan, useTillStockLevels } from './api';
import { JoinOpenTill } from './JoinOpenTill';
import { productStockIndex } from '@/features/pos/stock-badge';
import { SerialCaptureDialog, PriceOverrideDialog } from './RetailLineDialogs';
import { GiftCardButton, NoReceiptReturnButton } from './RetailExtrasDialogs';

import { useTillCategories, useTillProducts, type TillVariantOption } from '@/features/pos/api';
import { withoutSaleBlocked } from '@/features/pos/sale-blocked';
import {
  useOpenSession, useCheckout, useStoreCredit, useReprintReceipt, useCreateOrder, useCreditInfo,
  useOrdersList, useResumeOrder, useSettleOrder, useSaveOrderItems, useCancelOrder, useVoidOrderItem, type OrderLineBody,
} from './api';
import { useCombos } from './pos-features-api';
import { usePosSettings } from '@/features/pos/api';
import { useCartStore, selectSubtotal, selectTotal } from '@/features/pos/cart.store';
import { isRecordedOffline, type RecordedOfflineError } from '@/features/pos/pos-ops';
import { isStaleOrderError, resolveCapabilities } from '@/features/pos/capabilities';
import {
  WedgeBuffer, createScanQueue, errorBeep, expiryVerdict, lookupRowToHit, matchOffline, pickLookupRow,
  resolveBarcodeToHit, scanTargetBlocked, cameraScanAvailability, type ScanHit,
} from '@/features/pos/retail-scan';
import { cashTotalFor, dueFor } from '@/features/pos/retail-money';
import { QtyDropTracker, checkoutLine, lineVoidLine, serialsNeeded, shouldFallbackToCheckout } from '@/features/pos/retail-sale';
import { recordLineVoid } from '@/features/pos/line-voids';
import { removePending } from '@/features/pos/offline-queue';
import { posEngine } from '@/features/pos/pos-sync';
import type { CartLine, DiscountType, PaymentTender } from '@/features/pos/types';
import { cartReadyToCommit } from '@/features/pos/cart-guard';
import type { ChangeLegInput, Customer, SettleMode } from './types';
import { changeText } from '@/features/pos/till-currency';

import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import PosLoginScreen from './PosLoginScreen';
import { api, resolveAssetUrl, serverUnreachable } from '@/lib/api';
import './pos-pro.css';
import { tx } from '@/lib/i18n/tx';

/**
 * When the key was pressed (the event's own time), not when the till got to it: a busy page must not split one
 * scanner burst into two because the queued keys were handled late.
 */
function keyTime(e: { timeStamp?: number }): number {
  return typeof e.timeStamp === 'number' && e.timeStamp > 0 ? e.timeStamp : performance.now();
}

/** A window other than the Scanner menu is open (payment, variant pick, serials…): scans must not land behind it. */
function blockingDialogOpen(): boolean {
  return Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"]'))
    .some((el) => !el.closest('[data-scanner-menu]'));
}

/** Tiles rendered at once: a 5,000-product catalog stays fast; the cashier searches or scans for the rest. */
const GRID_CAP = 120;

/** A refusal raised by this terminal itself (never "the server could not be reached"). */
const localRefusal = (message: string) => Object.assign(new Error(message), { response: { status: 400, data: { message } } });

/** Server asked for a manager's approval (discount / price) — collect one and retry. */
const needsApproval = (msg: string) => /manager (override|approval)/i.test(msg);

const newKey = () => (typeof crypto !== 'undefined' && 'randomUUID' in crypto
  ? crypto.randomUUID() : Math.random().toString(36).slice(2) + Date.now().toString(36));

const fmt = (n: number | string) => `${useAuthStore.getState().organization?.currencyCode ?? ''} ${Number(n || 0).toLocaleString()}`;

function cartToReceiptLines(ls: CartLine[]): ReceiptLine[] {
  return ls.map((l) => ({
    name: l.name,
    quantity: l.quantity,
    unitPrice: l.unitPrice,
    discountPercent: l.discountPercent,
    note: l.note,
  }));
}

/** Cheap change-detector for the order autosave (dedupes identical saves). */
const orderSig = (lines: CartLine[]) => cartSignature(lines) + JSON.stringify(draftPricing(useCartStore.getState())) + (useCartStore.getState().customer?.id ?? "");
function toOrderLines(ls: CartLine[]): OrderLineBody[] { return ls.map(cartLinePayload) as OrderLineBody[]; }

/** Rehydrate a resumed server order line back into a cart line. */

const RetailTerminal: React.FC = () => {
  const navigate = useNavigate();
  const user = useAuthStore((s) => s.user);
  const posUser = usePosAuthStore((s) => s.user);
  const [showPosLogin, setShowPosLogin] = useState(!usePosAuthStore.getState().user);
  /* W3: the PIN screen comes back whenever the till has no PIN cashier. The cashier's sign-in can end while the till
   * is on screen (token expired, cashier taken off the tills, POS mode changed); the till then carried on as the
   * signed-in office user with no PIN screen. */
  useEffect(() => {
    if (!posUser) setShowPosLogin(true);
  }, [posUser]);

  /* ============== Catalog (product-based) ============== */
  const [search, setSearch] = useState('');
  const searchRef = useRef<HTMLInputElement>(null);
  const [activeCategory, setActiveCategory] = useState<string | null>(null);
  // R-series: the FULL catalog (every page, offline-cached) — scans and the grid never miss a product past row 200.
  const { data: allProducts = [] } = useTillProducts({});
  // What the grid, the search and the category counts show: not a product the lifecycle policy keeps off the till.
  // `allProducts` stays complete for scans, so a scanned blocked product still gets the server's own refusal.
  const tileProducts = useMemo(() => withoutSaleBlocked(allProducts), [allProducts]);
  // Name search: typing (no Enter) searches by name on the server, debounced; never a scan.
  const [nameQuery, setNameQuery] = useState('');
  useEffect(() => {
    const t = setTimeout(() => setNameQuery(search.trim().length >= 2 ? search.trim() : ''), 300);
    return () => clearTimeout(t);
  }, [search]);
  const { data: searchHits, isError: searchFailed } = useTillProducts({ search: nameQuery || undefined, categoryId: activeCategory });
  const products = useMemo(() => {
    const scoped = activeCategory ? tileProducts.filter((p: any) => p.categoryId === activeCategory) : tileProducts;
    if (!nameQuery) return scoped;
    if (searchHits && !searchFailed && !serverUnreachable()) return withoutSaleBlocked(searchHits);
    const term = nameQuery.toLowerCase();
    return scoped.filter((p: any) => p.name.toLowerCase().includes(term) || (p.sku ?? '').toLowerCase().includes(term)
      || (p.barcode ?? '') === nameQuery);
  }, [tileProducts, activeCategory, nameQuery, searchHits, searchFailed]);
  const { data: productCategories = [] } = useTillCategories();

  const categories = useMemo(
    () => productCategories.map((c: any) => ({ id: c.id, name: c.name })),
    [productCategories],
  );
  // Category pills: item count and one product photo per category (from the full offline catalog).
  const categoryStats = useMemo(() => {
    const counts: Record<string, number> = {};
    const thumbs: Record<string, string> = {};
    for (const p of tileProducts as any[]) {
      if (!p.categoryId) continue;
      counts[p.categoryId] = (counts[p.categoryId] ?? 0) + 1;
      if (!thumbs[p.categoryId] && p.image) thumbs[p.categoryId] = resolveAssetUrl(p.image) as string;
    }
    return { counts, thumbs };
  }, [tileProducts]);

  const catalogItems = useMemo(() => {
    return products
      .map((p: any) => ({
        id: p.id,
        name: p.name,
        sku: p.sku,
        salesPrice: p.salesPrice != null ? Number(p.salesPrice) : 0,
        categoryId: p.categoryId,
        category: p.category ? { name: p.category.name } : null,
        image: p.image ? resolveAssetUrl(p.image) : null,
        hasVariants: !!p.hasVariants,
        serialTracking: !!p.serialTracking,
        taxInclusive: p.taxInclusive ?? undefined,
      }));
  }, [products]);

  // Combo bundles (GET /pos/modifiers/combos) — span categories, so shown only
  // in the "All" view. The backend expands the `comboId` line at checkout.
  const { data: combos } = useCombos();
  const comboCards = useMemo(() => {
    const term = nameQuery.toLowerCase();
    return (combos ?? [])
      .filter(() => !activeCategory)
      .filter((c) => !term || c.name.toLowerCase().includes(term))
      .map((c) => ({
        id: c.id,
        name: c.name,
        sku: null,
        salesPrice: Number(c.price || 0),
        categoryId: null,
        category: null,
        image: resolveAssetUrl(c.imageUrl) ?? null,
        isCombo: true,
        comboSummary: c.items
          .map((it) => `${it.quantity > 1 ? `${it.quantity}× ` : ''}${it.productName}${it.variantName ? ` (${it.variantName})` : ''}`)
          .join(' + '),
      }));
  }, [combos, activeCategory, nameQuery]);

  const allGridItems = useMemo(() => [...comboCards, ...catalogItems], [comboCards, catalogItems]);
  const gridItems = useMemo(() => allGridItems.slice(0, GRID_CAP), [allGridItems]);

  /* ============== Shift ============== */
  const { data: session, isLoading: sessionLoading, isFetching: sessionFetching, refetch: refetchSession } = useOpenSession();
  // W3: safe drop and bank deposit in the More dialog; stock badges on the tiles.
  const tillCash = useTillCashActions(session?.id, { onDone: () => { refetchSession(); }, offline: serverUnreachable() });
  const stockLevels = useTillStockLevels(session?.id, !!session);
  const productStock = useMemo(() => productStockIndex(stockLevels.data), [stockLevels.data]);
  const [showOpenShift, setShowOpenShift] = useState(false);
  const [showCloseShift, setShowCloseShift] = useState(false);

  /* ============== Customer ============== */
  const customer: Customer | null = useCartStore((s) => s.customer);
  const setCustomer = useCartStore((s) => s.setCustomer);
  const [showCustomer, setShowCustomer] = useState(false);
  const { data: storeCredit } = useStoreCredit(customer?.id);
  /* House-account standing — drives the Charge dialog's credit panel. */
  const { data: creditInfo } = useCreditInfo(customer?.id);

  /* ============== Discounts ============== */
  const [showDiscount, setShowDiscount] = useState(false);
  const [lineForDiscount, setLineForDiscount] = useState<CartLine | null>(null);

  /* ============== Void item ============== */
  const [voidLine, setVoidLine] = useState<CartLine | null>(null);

  /* ============== Cancel order ============== */
  const [showCancelOrder, setShowCancelOrder] = useState(false);
  const [cancelInvoice, setCancelInvoice] = useState<{ id: string; number: string; hasCustomer?: boolean } | null>(null);

  /* ============== Payment ============== */
  const [showPayment, setShowPayment] = useState(false);

  /* ============== Manager override ============== */
  const [overrideKind, setOverrideKind] = useState<'discount' | 'void' | 'manual_refund' | 'price_change' | null>(null);
  const [overrideTitle, setOverrideTitle] = useState<string | undefined>(undefined);
  const [overrideResolver, setOverrideResolver] = useState<((result: {managerId: string; pin: string} | null) => void) | null>(null);

  /* ============== PIN confirm (item delete) ============== */
  const [showPinConfirm, setShowPinConfirm] = useState(false);
  const [pendingRemoveLine, setPendingRemoveLine] = useState<CartLine | null>(null);

  /* ============== Discount reason ============== */
  const [showDiscountReason, setShowDiscountReason] = useState(false);

  /* ============== Receipt preview ============== */
  const [lastCompleted, setLastCompleted] = useState<{
    lines: ReceiptLine[]; total: number; discountPercent: number; discountAmount: number;
    invoiceNumber?: string; invoiceId?: string; receiptHtml?: string;
    customerName?: string; customerId?: string;
    fiscal?: { fdn?: string | null; verificationCode?: string | null; qrCode?: string | null } | null;
  } | null>(null);
  // W3: a finished sale changes what is left on the shelf; refresh the tile badges.
  const refetchStockLevels = stockLevels.refetch;
  useEffect(() => { if (lastCompleted) void refetchStockLevels(); }, [lastCompleted, refetchStockLevels]);
  // The reprint route needs pos:override (PosReceiptsController @RequirePermissions(POS__OVERRIDE)).
  const canReprint = usePosAuthStore((s) => s.user?.permissions?.includes('pos:override') ?? false);
  const canRefund = usePosAuthStore((s) => s.user?.permissions?.includes('pos:refund') ?? false);
  const canCheckout = usePosAuthStore((s) => s.user?.permissions?.includes('pos:checkout') ?? false);
  const canDeleteItem = usePosAuthStore((s) => s.user?.permissions?.includes('pos:delete_item') ?? false);
  const canVoidItem = usePosAuthStore((s) => s.user?.permissions?.includes('pos:void') ?? false);
  const canDiscount = usePosAuthStore((s) => s.user?.permissions?.includes('pos:discount') ?? false);
  const [showReprint, setShowReprint] = useState<{ invoiceId: string; title: string } | null>(null);
  const [showOrders, setShowOrders] = useState(false);
  const [showHandover, setShowHandover] = useState(false);
  // Till actions live in the order panel's More dialog; their own dialogs stay mounted here.
  const [showNoSale, setShowNoSale] = useState(false);
  const [showGiftCard, setShowGiftCard] = useState(false);
  const [showNoReceiptReturn, setShowNoReceiptReturn] = useState(false);
  const [showCashIn, setShowCashIn] = useState(false);
  const [showCashOut, setShowCashOut] = useState(false);
  /** Gate the autosave while the first-item auto-create is in flight. */
  const pendingOrderCreate = useRef(false);
  /** Last-saved line signature so identical autosaves are skipped. */
  const orderSaveSig = useRef('');
  const [showCustomerProfile, setShowCustomerProfile] = useState(false);

  /* ============== Order type — retail is always takeaway ============== */
  /* ============== Fullscreen ============== */
  const [fullscreen, setFullscreen] = useState(false);

  const enterFullscreen = useCallback(() => {
    setFullscreen(true);
    document.body.classList.add('pos-terminal-fullscreen');
    document.documentElement.requestFullscreen?.().catch(() => {});
  }, []);

  useEffect(() => {
    const onFsChange = () => {
      const isFullscreen = !!document.fullscreenElement;
      setFullscreen(isFullscreen);
      document.body.classList.toggle('pos-terminal-fullscreen', isFullscreen);
    };
    document.addEventListener('fullscreenchange', onFsChange);
    return () => document.removeEventListener('fullscreenchange', onFsChange);
  }, []);

  /* ============== Cart (zustand) ============== */
  const lines = useCartStore((s) => s.lines);
  const transactionDiscountPercent = useCartStore((s) => s.transactionDiscountPercent);
  const transactionDiscountType = useCartStore((s) => s.transactionDiscountType);
  const transactionDiscountAmount = useCartStore((s) => s.transactionDiscountAmount);
  const transactionDiscountReason = useCartStore((s) => s.transactionDiscountReason);
  const estimatedTotal = useCartStore(selectTotal);
  const saleQuote = useSaleQuote();
  const total = saleQuote.data?.total ?? estimatedTotal;
  const addLine = useCartStore((s) => s.addLine);
  const setQuantity = useCartStore((s) => s.setQuantity);
  const setDiscount = useCartStore((s) => s.setDiscount);
  const setNote = useCartStore((s) => s.setNote);
  const removeLine = useCartStore((s) => s.removeLine);
  const setTransactionDiscount = useCartStore((s) => s.setTransactionDiscount);
  const setCashSession = useCartStore((s) => s.setCashSession);
  const clearCart = useCartStore((s) => s.clear);
  const orderId = useCartStore((s) => s.orderId);
  const setOrderId = useCartStore((s) => s.setOrderId);
  const setTabVersion = useCartStore((s) => s.setTabVersion);

  /* Audit#2 N-03 — the ONE discount-approval threshold, served by
   * GET /pos/settings. This terminal used to hardcode 10% / 50,000 and never
   * read the org's configured value at all. */
  const { data: posSettings } = usePosSettings();
  const discountTier1 = Number(posSettings?.discountApproval?.tier1 ?? 10);
  const discountTier1Amount = Number(posSettings?.discountApproval?.tier1Amount ?? 0);
  const caps = useMemo(() => resolveCapabilities(posSettings), [posSettings]);
  const retail = posSettings?.retail;
  /* Cash rounding (R-series): the server's cashTotal, or offline the same rounding from settings. */
  const cashTotal = cashTotalFor(total, saleQuote.data?.rounding, retail?.cashRounding, serverUnreachable());

  /* ============== Mutations ============== */
  const checkout = useCheckout();
  const createOrderMut = useCreateOrder();
  const reprintReceipt = useReprintReceipt();
  const voidItemMut = useVoidOrderItem();
  const resumeOrderMut = useResumeOrder();
  const settleOrderMut = useSettleOrder();
  const saveOrderItems = useSaveOrderItems();
  const cancelOrderMut = useCancelOrder();

  /* Live open-orders feed → nav badge count. Polls every 10s (see useOrdersList). */
  const { data: ordersFeed } = useOrdersList({}, !!session);
  const ordersCount = ordersFeed?.count ?? 0;

  /* Keep cart's cashSessionId in sync with the active shift. */
  useEffect(() => {
    setCashSession(session?.id ?? undefined);
  }, [session?.id, setCashSession]);

  /* Clear POS PIN session when leaving the terminal. */
  useEffect(() => {
    return () => { usePosAuthStore.getState().logout(); };
  }, []);

  const locked = !sessionLoading && !session && !sessionFetching;

  /* ============== Multi-order (Odoo-style) ============== */
  // Auto-create: the moment the cart gets its first item and isn't backed by a
  // server order yet, open one so it lives in the Orders panel and is resumable.
  // Best-effort — if it fails (offline) we keep selling from the local cart and
  // settle via checkout, so a sale is never blocked.
  /** Cart signature the server refused to open an order for: not resent until the cart changes (no retry loop). */
  const refusedCreate = useRef<string | null>(null);
  useEffect(() => {
    // Offline: no order is opened — the cart sells through the offline-capable checkout instead.
    if (locked || lines.length === 0 || orderId || pendingOrderCreate.current || serverUnreachable()) return;
    const creatingSignature = orderSig(useCartStore.getState().lines);
    if (refusedCreate.current === creatingSignature) return;
    pendingOrderCreate.current = true;
    createOrderMut.mutateAsync({
      orderType: 'takeaway',
      partnerId: customer?.id,
      cashSessionId: session?.id,
      guestCount: 1,
      lines: toOrderLines(useCartStore.getState().lines),
    }).then((order) => {
      const st = useCartStore.getState();
      if (!st.orderId && st.lines.length > 0) {
        st.setOrderId((order as any).id);
        st.setTabVersion((order as any).version);
        // #113 review: a replayed create holds the lines first saved; baseline on them so the auto-save adds the rest.
        const serverItems = (order as any)?.items;
        orderSaveSig.current = Array.isArray(serverItems) && serverItems.length !== st.lines.length
          ? orderSig(serverItems.map(serverLineToCart)) : creatingSignature;
      }
    }).catch((e: any) => {
      // No answer = offline: the local cart still sells via checkout. A server refusal (e.g. a product that can't be
      // sold here) is said once and not retried until the cart changes.
      if (!e?.response) return;
      refusedCreate.current = creatingSignature;
      toast.error(tx('The order could not be saved: {{m}}', { m: e.response.data?.message || e.message || '' }));
    }).finally(() => { pendingOrderCreate.current = false; });
  }, [lines, orderId, locked, customer?.id, session?.id, createOrderMut]);

  // Order-keyed autosave (debounced) — mirrors the dine-in tab autosave but for a
  // tableless order. Empty cart cancels the order; a 409 self-heals via resume.
  /** The order whose autosave failure was already shown (one toast per order, not one per retry). */
  const autosaveErrorShown = useRef<string | null>(null);
  /**
   * `orderId|cart signature` the server last refused. The effect re-runs whenever the mutation object changes
   * (every attempt), so without this a refused save retried every 700 ms forever; now it waits for a cart change.
   */
  const refusedSave = useRef<string | null>(null);

  /**
   * A 409 on save: if the order was cancelled, billed or closed elsewhere it will refuse every edit, so stop
   * saving to it. Cancelled → keep the items; they open a new order. Billed/closed → the sale already exists
   * on the server, so clear the cart (keeping it would charge the same items twice). True when handled.
   */
  const recoverClosedOrder = useCallback(async (id: string): Promise<boolean> => {
    let status = '';
    try { status = String((await api.get(`/pos/orders/${id}`)).data?.status ?? ''); } catch { return false; }
    const st = useCartStore.getState();
    if (st.orderId !== id) return true;
    if (status === 'cancelled') {
      st.setOrderId(undefined);
      st.setTabVersion(undefined);
      st.setServerLineIds({});
      orderSaveSig.current = '';
      toast.warning(tx('That order was cancelled elsewhere. Your items are kept and will start a new order.'));
      return true;
    }
    if (status === 'completed' || status === 'closed') {
      st.clear();
      orderSaveSig.current = '';
      toast.warning(tx('That order was settled on another terminal. This cart was cleared.'));
      return true;
    }
    return false;
  }, []);

  useEffect(() => {
    if (!orderId || serverUnreachable()) return;
    const sig = orderSig(lines);
    if (sig === orderSaveSig.current) return;
    if (refusedSave.current === `${orderId}|${sig}`) return;
    const t = setTimeout(async () => {
      const st = useCartStore.getState();
      if (st.orderId !== orderId || st.operationPending || saveOrderItems.isPending) return;
      if (st.lines.length === 0) {
        try { await cancelOrderMut.mutateAsync({ orderId, reason: 'Order emptied' }); } catch { toast.error(tx('Could not save the empty order')); return; }
        if (useCartStore.getState().orderId === orderId) { setOrderId(undefined); setTabVersion(undefined); }
        orderSaveSig.current = '';
        return;
      }
      try {
        const saved = await saveOrderItems.mutateAsync({
          orderId,
          lines: toOrderLines(st.lines),
          expectedVersion: st.tabVersion,
        });
        if (useCartStore.getState().orderId === orderId && typeof (saved as any)?.version === 'number') {
          setTabVersion((saved as any).version);
        }
        orderSaveSig.current = sig;
        autosaveErrorShown.current = null;
        refusedSave.current = null;
      } catch (e: any) {
        // A server refusal: don't resend this same cart (the next cart change retries).
        if (e?.response) refusedSave.current = `${orderId}|${sig}`;
        if (e?.response?.status === 409) {
          if (await recoverClosedOrder(orderId)) { refusedSave.current = null; return; }
          if (autosaveErrorShown.current !== orderId) {
            autosaveErrorShown.current = orderId;
            toast.error(tx('Order changed on another terminal. Your cart is preserved; resolve the difference before charging.'));
          }
        } else if (e?.response && autosaveErrorShown.current !== orderId) {
          // Any other refusal: say it once; the cart stays and the next change retries the save.
          autosaveErrorShown.current = orderId;
          toast.error(tx('The order could not be saved: {{m}}', { m: e?.response?.data?.message || e?.message || '' }));
        }
        // No answer at all = offline: silent, the sale goes through the offline checkout.
      }
    }, 700);
    return () => clearTimeout(t);
  }, [lines, orderId, saveOrderItems, cancelOrderMut, resumeOrderMut, recoverClosedOrder, setOrderId, setTabVersion, transactionDiscountPercent, transactionDiscountType, transactionDiscountAmount, transactionDiscountReason, customer?.id]);

  /** Flush the current order's latest lines to the server before switching away. */
  const flushCurrentOrder = useCallback(async () => {
    if (useCartStore.getState().operationPending) throw localRefusal(tx('Resolve the pending payment before switching orders'));
    if (saveOrderItems.isPending) throw localRefusal(tx('Wait for the order save to finish'));
    if (pendingOrderCreate.current) throw localRefusal(tx('Wait for the new order to finish saving'));
    const st = useCartStore.getState();
    if (st.lines.length && !st.orderId) throw localRefusal(tx('This cart has not been saved. Keep it open until the server is available.'));
    const sig = orderSig(st.lines);
    if (st.orderId && sig !== orderSaveSig.current) {
      const saved: any = await saveOrderItems.mutateAsync({ orderId: st.orderId, lines: toOrderLines(st.lines), expectedVersion: st.tabVersion });
      if (useCartStore.getState().orderId === st.orderId) { setTabVersion(saved.version); orderSaveSig.current = sig; }
    }
    if (orderSig(useCartStore.getState().lines) !== sig) throw localRefusal(tx('The cart changed during save. Save the latest changes before continuing.'));
  }, [saveOrderItems, setTabVersion]);

  /** Start a fresh order — the current one stays open in the Orders panel. */
  const newOrder = useCallback(async () => {
    try { await flushCurrentOrder(); } catch (e: any) { toast.error(e?.response?.data?.message || e?.message); return; }
    flushQtyDrops();
    clearCart();
    orderSaveSig.current = '';
    setShowOrders(false);
  }, [flushCurrentOrder, clearCart]);

  /** Resume an order from the panel into the cart and continue selling. */
  const openOrder = useCallback(async (id: string) => {
    if (useCartStore.getState().orderId === id) { setShowOrders(false); return; }
    try {
      await flushCurrentOrder();
      const switchingSignature = orderSig(useCartStore.getState().lines);
      const view: any = await resumeOrderMut.mutateAsync(id);
      if (orderSig(useCartStore.getState().lines) !== switchingSignature) throw new Error('The cart changed while opening the order. Your changes are preserved.');
      const cartLines = (view.lines ?? []).map(serverLineToCart);
      flushQtyDrops();
      clearCart();
      useCartStore.getState().load(cartLines, draftRestore(view));
      setOrderId(id);
      setTabVersion(view.version);
      orderSaveSig.current = orderSig(cartLines);
      setShowOrders(false);
    } catch (e: any) {
      toast.error(e?.response?.data?.message || tx('Could not open order'));
    }
  }, [flushCurrentOrder, resumeOrderMut, clearCart, setOrderId, setTabVersion]);

  /* ============== Removed lines: always recorded (R-series P0-5) ============== */
  // A lowered quantity (numpad / minus) is recorded once the cashier stops editing; a voided or deleted line at once.
  const qtyTracker = useRef(new QtyDropTracker());
  const qtyFlushTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  const sendLineVoid = useCallback(async (entries: Array<{ line: CartLine; quantity: number }>, reason: string, approvedById?: string) => {
    const st = useCartStore.getState();
    try {
      await recordLineVoid({
        orderId: st.orderId, cashSessionId: session?.id ?? st.cashSessionId, reason, approvedById,
        lines: entries.filter((e) => e.quantity > 0).map((e) => lineVoidLine(e.line, e.quantity)),
      });
    } catch (e: any) {
      toast.error(tx('The removed item could not be recorded: {{m}}', { m: e?.response?.data?.message || e?.message || '' }));
    }
  }, [session?.id]);

  const flushQtyDrops = useCallback((only?: string) => {
    const drops = qtyTracker.current.flush(useCartStore.getState().lines, only);
    if (drops.length) void sendLineVoid(drops.map((d) => ({ line: d.line, quantity: d.dropped })), 'Quantity reduced at the till');
  }, [sendLineVoid]);

  const noteQtyEdit = useCallback((line: CartLine) => {
    qtyTracker.current.note(line);
    clearTimeout(qtyFlushTimer.current);
    qtyFlushTimer.current = setTimeout(() => flushQtyDrops(), 1500);
  }, [flushQtyDrops]);

  /** The cart was sold or replaced: nothing pending was "removed". */
  const forgetQtyEdits = useCallback(() => {
    clearTimeout(qtyFlushTimer.current);
    qtyTracker.current.forget();
  }, []);
  useEffect(() => () => { clearTimeout(qtyFlushTimer.current); }, []);

  /* ============== Manager override helper ============== */
  const requestOverride = useCallback((kind: 'discount' | 'void' | 'manual_refund' | 'price_change', title?: string): Promise<{managerId: string; pin: string} | null> => {
    return new Promise<{managerId: string; pin: string} | null>((resolve) => {
      setOverrideKind(kind);
      setOverrideTitle(title);
      setOverrideResolver(() => resolve);
    });
  }, []);

  const onOverrideVerified = (result: {managerId: string; pin: string} | null) => {
    if (overrideResolver) overrideResolver(result);
    setOverrideKind(null);
    setOverrideTitle(undefined);
    setOverrideResolver(null);
  };

  /**
   * Take a line (or `quantity` of it) off the sale with the cashier's reason. A line the server order already holds
   * as an item goes through the audited order-item void route (manager approval when the server asks); anything else
   * — an unsaved line, or no connection — is recorded through POST /pos/line-voids (a sync op offline).
   */
  const removeWithAudit = useCallback(async (line: CartLine, reason: string, kind: 'void' | 'delete') => {
    flushQtyDrops(line.lineId);
    const st = useCartStore.getState();
    const current = st.lines.find((l) => l.lineId === line.lineId) ?? line;
    const serverItemId = st.serverLineIds[line.lineId];
    const done = kind === 'void' ? tx('Item voided — {{reason}}', { reason }) : tx('Item deleted — {{reason}}', { reason });
    if (serverItemId && st.orderId && !serverUnreachable()) {
      const targetOrderId = st.orderId;
      const send = (o?: { managerId: string; pin: string }) => voidItemMut.mutateAsync({
        orderId: targetOrderId, itemId: serverItemId, reason, overrideById: o?.managerId, overridePin: o?.pin,
      });
      try {
        let view: any;
        try {
          view = await send();
        } catch (e: any) {
          if (e?.response?.status !== 403 || !/manager approval/i.test(e?.response?.data?.message || '')) throw e;
          const approval = await requestOverride('void');
          if (!approval) { toast.error(tx('Manager approval cancelled — the item is still on the order')); return; }
          view = await send(approval);
        }
        removeLine(line.lineId);
        if (typeof view?.version === 'number') setTabVersion(view.version);
        orderSaveSig.current = orderSig(useCartStore.getState().lines);
        toast.success(done);
        return;
      } catch (e: any) {
        if (e?.response) { toast.error(e?.response?.data?.message || tx('Could not void the item')); return; }
        // No answer: drop it locally and record it as a line void (queued offline).
      }
    }
    removeLine(line.lineId);
    void sendLineVoid([{ line: current, quantity: Number(current.quantity) || 0 }], reason);
    toast.success(done);
  }, [flushQtyDrops, voidItemMut, requestOverride, removeLine, setTabVersion, sendLineVoid]);

  /* ============== Adding items (tiles, scans, variants) ============== */
  const [variantProduct, setVariantProduct] = useState<{ id: string; name: string; sku?: string; quantity?: number; serialTracking?: boolean } | null>(null);
  const [serialRequest, setSerialRequest] = useState<{ name: string; count: number; required: boolean; existing?: string[] } | null>(null);
  const serialResolver = useRef<((serials: string[] | null) => void) | null>(null);
  const requestSerials = useCallback((req: { name: string; count: number; required: boolean; existing?: string[] }) =>
    new Promise<string[] | null>((resolve) => { serialResolver.current = resolve; setSerialRequest(req); }), []);
  const closeSerials = (serials: string[] | null) => {
    serialResolver.current?.(serials);
    serialResolver.current = null;
    setSerialRequest(null);
  };

  /** Put a resolved product on the sale: variant pick, expiry rule, serial capture, then the line. */
  const addHit = useCallback(async (hit: ScanHit) => {
    if (locked) return;
    if (hit.needsVariant && hit.productId) {
      setVariantProduct({ id: hit.productId, name: hit.name, sku: hit.sku, quantity: hit.quantity, serialTracking: hit.serialTracking });
      return;
    }
    const verdict = expiryVerdict(hit.expiry, hit.quantity, retail?.expiredStock);
    if (verdict === 'block') {
      errorBeep();
      toast.error(tx('{{name}}: not enough unexpired stock to sell {{qty}}', { name: hit.name, qty: hit.quantity }));
      return;
    }
    if (verdict === 'warn') toast.warning(tx('{{name}}: expired stock on hand — check the expiry date before selling', { name: hit.name }));
    const capture = retail?.serialCapture;
    let serials: string[] | null = null;
    if (hit.serialTracking && hit.productId && (capture === 'prompt' || capture === 'required')) {
      const existing = useCartStore.getState().lines.flatMap((l) => l.serialNumbers ?? []);
      serials = await requestSerials({
        name: hit.name, count: serialsNeeded({ quantity: hit.quantity }), required: capture === 'required', existing,
      });
      if (capture === 'required' && (!serials || serials.length < serialsNeeded({ quantity: hit.quantity }))) {
        toast.error(tx('{{name}} was not added: a serial number is required for each unit', { name: hit.name }));
        return;
      }
    }
    addLine({
      productId: hit.productId, menuItemId: hit.menuItemId, sku: hit.sku, name: hit.name,
      quantity: hit.quantity, unitPrice: hit.unitPrice, variantId: hit.variantId, variantName: hit.variantName,
      variantPrice: hit.variantId ? hit.unitPrice : undefined, taxInclusive: hit.taxInclusive,
      serialTracking: hit.serialTracking || undefined,
    });
    if (serials?.length) {
      const st = useCartStore.getState();
      const target = [...st.lines].reverse().find((l) => l.productId === hit.productId && (l.variantId ?? undefined) === hit.variantId);
      if (target) st.patchLine(target.lineId, { serialNumbers: [...(target.serialNumbers ?? []), ...serials] });
    }
  }, [locked, retail?.expiredStock, retail?.serialCapture, requestSerials, addLine]);

  const onPickVariant = useCallback((v: TillVariantOption) => {
    const product = variantProduct;
    setVariantProduct(null);
    if (!product) return;
    const price = Number(v.salesPrice ?? 0);
    void addHit({
      productId: product.id, name: v.displayName || `${product.name} (${v.name})`, sku: (v as any).sku ?? product.sku,
      unitPrice: price, quantity: product.quantity ?? 1, variantId: v.id, variantName: v.name,
      serialTracking: product.serialTracking,
    });
  }, [variantProduct, addHit]);

  /* ============== Catalog actions ============== */
  const onPickProduct = useCallback(
    (p: any) => {
      if (locked) return;
      if (p.isCombo) {
        addLine({
          productId: p.id,
          name: p.name,
          quantity: 1,
          unitPrice: Number(p.salesPrice || 0),
          comboId: p.id,
        });
        return;
      }
      void addHit({
        productId: p.id, sku: p.sku ?? undefined, name: p.name, quantity: 1, unitPrice: Number(p.salesPrice || 0),
        needsVariant: !!p.hasVariants, serialTracking: !!p.serialTracking, taxInclusive: p.taxInclusive,
      });
    },
    [locked, addLine, addHit],
  );

  /* ============== Scanning (R-series P0-2) ==============
   * One pipeline for every scan: the keyboard wedge (anywhere on the till, no focus needed) and Enter in the search
   * box. Scans queue FIFO and each lookup finishes before the next starts, so a second scan during a lookup is never
   * lost, merged or wiped. Typing without Enter is a name search, never a scan. */
  const notFound = useCallback((code: string, offline: boolean) => {
    errorBeep();
    toast.error(offline
      ? tx('Not found (offline): "{{v1}}"', { v1: code.slice(0, 24) })
      : tx('No product matches "{{v1}}"', { v1: code.slice(0, 24) }));
  }, []);

  const resolveOffline = useCallback(async (code: string): Promise<ScanHit | null> => {
    const engine = await posEngine();
    const [scopeProducts, variants, packagings] = engine
      ? await Promise.all([
        engine.store.getRows('products'), engine.store.getRows('productVariants'), engine.store.getRows('productPackagings'),
      ]).catch(() => [[], [], []] as any[][])
      : [[], [], []];
    return matchOffline(code, { products: [...(allProducts as any[]), ...scopeProducts], variants, packagings });
  }, [allProducts]);

  const processScan = useCallback(async (code: string) => {
    if (!code || locked) return;
    let hit: ScanHit | null = null;
    let offline = serverUnreachable();
    if (!offline) {
      try {
        const res = await api.get('/pos/lookup', { params: { sku: code } });
        const row = pickLookupRow(Array.isArray(res.data) ? res.data : [res.data], code);
        if (row) hit = lookupRowToHit(row);
        else {
          // Pack / case and variant barcodes on a server whose lookup does not search them yet.
          const r2 = await api.get('/pos/catalog/resolve-barcode', { params: { code } });
          hit = resolveBarcodeToHit(r2.data);
        }
      } catch (e: any) {
        if (!e?.response) offline = true;
      }
    }
    if (!hit && offline) hit = await resolveOffline(code);
    if (!hit) { notFound(code, offline); return; }
    await addHit(hit);
  }, [locked, resolveOffline, notFound, addHit]);

  const processScanRef = useRef(processScan);
  processScanRef.current = processScan;
  const scanQueue = useMemo(() => createScanQueue((code) => processScanRef.current(code)), []);
  const enqueueScan = useCallback((code: string) => {
    const c = code.trim();
    if (c) void scanQueue.push(c);
  }, [scanQueue]);

  /* ============== Scanner devices ==============
   * Keyboard-mode (USB / Bluetooth HID), serial-mode (COM port, Web Serial) and the camera all end in `onDeviceScan`.
   * While the Scanner menu is open a scan is a test: shown in the menu, not added. A serial scan that arrives while
   * another window (payment, variant pick…) is open is refused, as the keyboard wedge does. */
  const [scannerSettings, setScannerSettingsState] = useState<ScannerSettings>(() => loadScannerSettings());
  const setScannerSettings = useCallback((next: ScannerSettings) => {
    setScannerSettingsState(next);
    saveScannerSettings(next);
  }, []);
  const [scannerMenuOpen, setScannerMenuOpen] = useState(false);
  const scannerMenuOpenRef = useRef(false);
  scannerMenuOpenRef.current = scannerMenuOpen;
  const [lastScan, setLastScan] = useState<LastScan | null>(null);
  const [scanFlash, setScanFlash] = useState(false);
  const onDeviceScan = useCallback((code: string, source: ScanSource) => {
    const c = code.trim();
    if (!c) return;
    const test = scannerMenuOpenRef.current;
    setLastScan({ code: c, source, test, at: Date.now() });
    setScanFlash(true);
    setTimeout(() => setScanFlash(false), 400);
    if (test) return;
    if (source === 'serial' && blockingDialogOpen()) {
      errorBeep();
      toast.warning(tx('Scan ignored: close the open window first, then scan again.'));
      return;
    }
    enqueueScan(c);
  }, [enqueueScan]);
  const onSerialCode = useCallback((code: string) => onDeviceScan(code, 'serial'), [onDeviceScan]);
  const onCameraCode = useCallback((code: string) => onDeviceScan(code, 'camera'), [onDeviceScan]);
  const serialScanner = useSerialScanner(onSerialCode, scannerSettings.baudRate);

  /** Camera scanning (phones, tablets, laptops): the same queue as the keyboard wedge. */
  const cameraScan = useMemo(() => cameraScanAvailability(), []);
  const [showCamera, setShowCamera] = useState(false);
  const toggleCamera = useCallback(() => {
    if (cameraScan === 'insecure') {
      toast.error(tx('Camera scanning needs a secure (HTTPS) connection to the POS.'));
      return;
    }
    setShowCamera((v) => !v);
  }, [cameraScan]);
  const closeCamera = useCallback(() => setShowCamera(false), []);
  useEffect(() => { if (locked) setShowCamera(false); }, [locked]);

  /** Enter (or a scanner's Tab suffix) in the search box: the box text is a scan; only that text is cleared. */
  const boxWedge = useMemo(() => new WedgeBuffer(scannerSettings.keyGapMs), [scannerSettings.keyGapMs]);
  const onSearchKeyDown = useCallback((e: React.KeyboardEvent<HTMLInputElement>) => {
    const viaWedge = boxWedge.key(e.key, keyTime(e));
    if (e.key !== 'Enter' && !(e.key === 'Tab' && viaWedge)) return;
    const value = e.currentTarget.value;
    if (!value.trim()) return;
    e.preventDefault();
    setSearch((prev) => (prev.startsWith(value) ? prev.slice(value.length) : prev));
    setNameQuery('');
    onDeviceScan(value, viaWedge ? 'keyboard' : 'search');
  }, [onDeviceScan, boxWedge]);

  /** Put the cursor back in the search box (scanner + typing target) unless a dialog or another field has it. */
  const focusSearch = useCallback(() => {
    setTimeout(() => {
      if (document.querySelector('[role="dialog"], [role="alertdialog"], [role="menu"]')) return;
      const a = document.activeElement as HTMLElement | null;
      if (a && a !== document.body && a !== searchRef.current
        && (a.tagName === 'INPUT' || a.tagName === 'TEXTAREA' || a.tagName === 'SELECT' || a.isContentEditable)) return;
      searchRef.current?.focus({ preventScroll: true });
    }, 60);
  }, []);

  // Global keyboard-wedge capture + the "/" hotkey. Ignored while a dialog or another field has focus.
  useEffect(() => {
    if (locked) return;
    const wedge = new WedgeBuffer(scannerSettings.keyGapMs);
    const onKey = (e: KeyboardEvent) => {
      if (e.ctrlKey || e.metaKey || e.altKey) { wedge.reset(); return; }
      const target = e.target as Element | null;
      const box = searchRef.current;
      // Scanner menu open: a fast burst anywhere but a field of the menu is a test scan.
      if (scannerMenuOpenRef.current && !blockingDialogOpen()) {
        const tag = target?.tagName;
        if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') { wedge.reset(); return; }
        const code = wedge.key(e.key, keyTime(e));
        if (code) { e.preventDefault(); onDeviceScan(code, 'keyboard'); }
        return;
      }
      if (document.querySelector('[role="dialog"], [role="alertdialog"]') || scanTargetBlocked(target, box)) { wedge.reset(); return; }
      if (target === box) return; // the box handles its own Enter
      if (e.key === '/' && !wedge.collecting) { e.preventDefault(); box?.focus(); return; }
      const code = wedge.key(e.key, keyTime(e));
      if (code) { e.preventDefault(); onDeviceScan(code, 'keyboard'); }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [locked, onDeviceScan, scannerSettings.keyGapMs]);

  // After a tile / numpad / button click, the scanner target is the search box again.
  useEffect(() => {
    const onClick = (e: MouseEvent) => {
      const t = e.target as HTMLElement | null;
      if (t?.closest?.('input, textarea, select, [contenteditable="true"]')) return;
      focusSearch();
    };
    document.addEventListener('click', onClick);
    return () => document.removeEventListener('click', onClick);
  }, [focusSearch]);

  const onInc = (line: CartLine) => setQuantity(line.lineId, line.quantity + 1);
  const onDec = (line: CartLine) => {
    if (line.quantity <= 1) {
      // Taking the last unit off is a removal: it needs the reason (and rights) of a delete / void.
      if (canDeleteItem) onRemove(line);
      else if (canVoidItem) setVoidLine(line);
      else toast.error(tx('You need delete or void rights to take this item off the sale'));
      return;
    }
    noteQtyEdit(line);
    setQuantity(line.lineId, line.quantity - 1);
  };
  const onRemove = (line: CartLine) => {
    setPendingRemoveLine(line);
    setShowPinConfirm(true);
  };
  const onPinVerified = (reason: string) => {
    const line = pendingRemoveLine;
    setShowPinConfirm(false);
    setPendingRemoveLine(null);
    if (!line) return;
    void removeWithAudit(line, reason, 'delete');
  };
  const onLineDiscount = (line: CartLine) => setLineForDiscount(line);
  const onLineDiscountApply = (lineId: string, amount: number, type?: DiscountType, reason?: string) => {
    setDiscount(lineId, amount, type, reason);
    toast.success(type === 'fixed_amount' ? tx('Line discount {{v1}} applied', { v1: fmt(amount) }) : tx('Line discount {{amount}}% applied', { amount }));
  };
  const onLineNote = (line: CartLine) => {
    const next = window.prompt(`Note for "${line.name}"`, line.note ?? '');
    if (next !== null) setNote(line.lineId, next);
  };

  /* ============== Price override (capability priceOverride) ============== */
  const [priceLine, setPriceLine] = useState<CartLine | null>(null);
  const onPriceOverrideApply = (lineId: string, price: number, reason: string) => {
    useCartStore.getState().patchLine(lineId, { unitPrice: price, overridePrice: price, priceOverrideReason: reason });
    setPriceLine(null);
    toast.success(tx('Price changed to {{v1}}', { v1: fmt(price) }));
  };

  /* ============== Order-level discount ============== */
  const onApplyOrderDiscount = (percent: number) => { onApplyOrderDiscountEx(percent, 'percentage'); };
  const onApplyOrderDiscountEx = (amount: number, type: DiscountType) => {
    // Audit#2 N-03 — this was the live F-03 defect: the retail terminal never
    // read the org's threshold at all, so tightening discountApproval.tier1 left
    // the cashier unprompted and the sale 403'ing at the payment screen. Same
    // rule and same comparison as evaluatePricingAuthority now.
    const sub = selectSubtotal(useCartStore.getState());
    const asPercent = type === 'fixed_amount' ? (sub > 0 ? (amount / sub) * 100 : 0) : amount;
    const givenAway = type === 'fixed_amount' ? amount : (sub * amount) / 100;
    const needsOverride = amount > 0 && (
      asPercent > discountTier1 || (discountTier1Amount > 0 && givenAway > discountTier1Amount)
    );
    if (needsOverride) {
      requestOverride('discount').then((result) => {
        if (!result) { toast.error(tx('Manager override cancelled')); return; }
        setTransactionDiscount(amount, type);
        useCartStore.setState({ overrideById: result.managerId, overridePin: result.pin });
        if (amount > 0) setShowDiscountReason(true);
        toast.success(type === 'fixed_amount' ? tx('{{v1}} discount applied with override', { v1: fmt(amount) }) : tx('{{amount}}% discount applied with override', { amount }));
      });
    } else {
      setTransactionDiscount(amount, type);
      if (amount > 0) setShowDiscountReason(true);
      toast.success(type === 'fixed_amount' ? tx('{{v1}} discount applied', { v1: fmt(amount) }) : tx('{{amount}}% discount applied', { amount }));
    }
  };

  /* ============== Charge (payment) ============== */
  const onCharge = () => {
    // With no connection the quote cannot be had: the cart total stands in, the
    // sale is queued and the server re-prices it on replay (same rule as the
    // cafe terminal). Demanding it offline left the till unable to take money.
    if (!serverUnreachable() && (!saleQuote.data || saleQuote.isFetching || saleQuote.isError)) { toast.error(tx('Wait for the server price quote before charging')); return; }
    if (useCartStore.getState().operationPending) { toast.error(tx('Resolve the pending payment before charging again')); return; }
    if (saveOrderItems.isPending && !serverUnreachable()) { toast.info(tx('Wait for the order save to finish')); return; }
    if (pendingOrderCreate.current && !serverUnreachable()) { toast.info(tx('Saving the new order; try again shortly')); return; }
    if (!cartReadyToCommit(lines)) return;
    setShowPayment(true);
  };

  /* Credit / charge-to-account sale: the same settle, in credit mode. Goes
   * through onSettle so it reuses whichever server path already owns this cart
   * instead of creating a second Order of its own. */
  const onCreditSale = async () => {
    if (!customer?.id) { toast.error(tx('Select a customer to charge on account')); return; }
    if (!cartReadyToCommit(lines)) return;
    await onSettle({ tenders: [], transactionDiscountPercent: 0, settleMode: 'credit' });
  };

  /* Customer display: show "paid / change" after a settle until the next sale starts. */
  const [displayPaid, setDisplayPaid] = useState<{ total: number; tendered: number; change: number; changeText?: string } | null>(null);

  /** A business refusal (4xx, not "still in progress") committed nothing: release the cart and its key. */
  const releaseAfterRefusal = async (e: any) => {
    const status = Number(e?.response?.status ?? 0);
    if (!e?.response || status < 400 || status >= 500 || status === 409) return;
    const key = useCartStore.getState().idempotencyKey;
    await removePending(key).catch(() => undefined);
    if (useCartStore.getState().idempotencyKey === key) useCartStore.setState({ operationPending: false, idempotencyKey: newKey() });
  };

  /**
   * POS readiness W2b — the settle was refused because the order or its price moved (another till edited it, a price
   * changed). Nothing was committed: free the payment, close the dialog, read the order again and let the cashier
   * check the new total and charge again. Before, the till showed the bare refusal and kept the old cart.
   */
  const recoverStaleSettle = async (id: string) => {
    const key = useCartStore.getState().idempotencyKey;
    await removePending(key).catch(() => undefined);
    if (useCartStore.getState().idempotencyKey === key) useCartStore.setState({ operationPending: false, idempotencyKey: newKey() });
    setShowPayment(false);
    if (await recoverClosedOrder(id)) return;
    try {
      const view: any = await resumeOrderMut.mutateAsync(id);
      if (useCartStore.getState().orderId !== id || !view?.id) return;
      const cartLines = (view.lines ?? []).map(serverLineToCart);
      flushQtyDrops();
      useCartStore.getState().load(cartLines, draftRestore(view));
      setOrderId(id);
      setTabVersion(view.version);
      orderSaveSig.current = orderSig(cartLines);
      void saleQuote.refetch();
      toast.warning(tx('This order changed on another terminal or its price moved. It was reloaded — check the total and charge again.'));
    } catch {
      toast.error(tx('Could not re-read this order. Your cart is preserved — try again.'));
    }
  };

  const onSettle = async (input: { tenders: PaymentTender[]; transactionDiscountPercent: number; amountTendered?: number; change?: ChangeLegInput[]; changeValue?: number; overrideById?: string; overridePin?: string; settleMode?: SettleMode }) => {
    if (!serverUnreachable() && (!saleQuote.data || saleQuote.isError || saleQuote.isFetching)) throw new Error(tx('A current server price quote is required before payment'));
    const isCredit = input.settleMode === 'credit';
    /** The amount this bill is invoiced at: its cash total once cash is among the tenders. */
    const billed = isCredit ? total : dueFor(input.tenders, total, cashTotal);
    /* Credit collects nothing — say who owes what instead of announcing change. */
    const settledToast = () => tx('Charged {{v1}} to {{who}} — due later', { v1: fmt(total), who: customer?.name ?? tx('account') });
    const effectiveTxPct = transactionDiscountType === 'fixed_amount' && transactionDiscountAmount > 0
      ? (() => { const sub = selectSubtotal(useCartStore.getState()); return sub > 0 ? Math.min(100, (transactionDiscountAmount / sub) * 100) : 0; })()
      : transactionDiscountPercent;
    const saleLines = cartToReceiptLines(lines);
    // ADR-S106: with another currency in the sale the cash handed over is on its tenders; its value is what was
    // paid plus the change.
    const handedOver = input.amountTendered ?? input.tenders.reduce((s, t) => s + (t.amount || 0), 0) + (input.changeValue ?? 0);

    const finishSale = (res: any) => {
      toast.success(isCredit
        ? settledToast()
        : tx('Sale {{invoiceNumber}} settled — change {{v2}}', { invoiceNumber: res.invoiceNumber, v2: changeText(res, fmt) }));
      setLastCompleted({
        lines: saleLines, total: billed, invoiceNumber: res.invoiceNumber, invoiceId: res.invoiceId,
        receiptHtml: res.receiptHtml, discountPercent: effectiveTxPct, discountAmount: 0,
        customerName: customer?.name, customerId: customer?.id,
        fiscal: res.fiscal ?? (res.fdn || res.qrCode ? { fdn: res.fdn, verificationCode: res.verificationCode, qrCode: res.qrCode } : null),
      });
      if (!isCredit) {
        setDisplayPaid({
          total: billed, tendered: handedOver, change: Number(res.change ?? 0),
          changeText: res.changeLines?.length ? changeText(res, fmt) : undefined,
        });
      }
      // Auto-print (retail.autoPrintReceipt) through the same print route the receipt dialog uses.
      if (retail?.autoPrintReceipt && res.invoiceId) {
        api.post<{ ok: boolean; message?: string }>(`/pos/receipts/${res.invoiceId}/print`)
          .then((r) => { if (r.data?.ok === false) toast.warning(r.data.message ?? tx('Printer error')); })
          .catch((e: any) => toast.error(e?.response?.data?.message || tx('Print failed')));
      }
      forgetQtyEdits();
      clearCart();
      setCustomer(null);
      setShowPayment(false);
      refetchSession();
    };
    /* ADR-S083 O2: recorded as a sync op while offline — the sale is done at the till; print its provisional
     * number and serve the next customer (the final number replaces it once it syncs). */
    const finishOfflineSale = (e: RecordedOfflineError | null) => {
      useCartStore.setState({ operationPending: false });
      if (e) toast.warning(tx('Recorded offline as {{n}} — it posts as soon as the connection returns. Do not ring it again.', { n: e.op.provisionalNumber ?? '' }));
      else toast.warning(tx('Saved offline — it is sent as soon as the connection returns. Do not ring it again.'));
      setLastCompleted({
        lines: saleLines, total: billed, invoiceNumber: e?.op.provisionalNumber,
        discountPercent: effectiveTxPct, discountAmount: 0, customerName: customer?.name,
      });
      if (!isCredit) setDisplayPaid({ total: billed, tendered: handedOver, change: Math.max(0, handedOver - billed) });
      forgetQtyEdits();
      clearCart();
      setCustomer(null);
      setShowPayment(false);
    };
    const retryWithApproval = async (msg: string): Promise<boolean> => {
      if (input.overrideById || !needsApproval(msg)) return false;
      const result = await requestOverride(/price/i.test(msg) ? 'price_change' : 'discount');
      if (!result) return false;
      await onSettle({ ...input, overrideById: result.managerId, overridePin: result.pin });
      return true;
    };

    // Order-backed settle (Odoo path): the cart is already a live open order, so
    // flush its lines and settle it by id — no second order is created. When the
    // server cannot be reached the same cart is sold through the offline-capable
    // checkout below, replacing that order (`replacesOrderId`), so the till keeps selling.
    const activeOrderId = useCartStore.getState().orderId;
    if (activeOrderId && !serverUnreachable()) {
      /** True once the cart's latest lines are on the server: only then is a reload safe (nothing local to lose). */
      let saved = false;
      try {
        await flushCurrentOrder();
        saved = true;
        const res: any = await settleOrderMut.mutateAsync({
          orderId: activeOrderId,
          tenders: input.tenders,
          amountTendered: input.amountTendered,
          change: input.change,
          transactionDiscountPercent: effectiveTxPct,
          transactionDiscountType: transactionDiscountType !== 'percentage' ? transactionDiscountType : undefined,
          transactionDiscountAmount: transactionDiscountType === 'fixed_amount' ? transactionDiscountAmount : undefined,
          discountReason: transactionDiscountReason,
          overrideById: input.overrideById,
          overridePin: input.overridePin,
          cashSessionId: session?.id,
          settleMode: input.settleMode,
          partnerId: customer?.id,
          _idemKey: useCartStore.getState().idempotencyKey,
          expectedTotal: billed,
          expectedVersion: useCartStore.getState().tabVersion,
        });
        finishSale(res);
        return;
      } catch (e: any) {
        if (isRecordedOffline(e)) { finishOfflineSale(e); return; }
        if (saved && isStaleOrderError(e)) { await recoverStaleSettle(activeOrderId); return; }
        if (!shouldFallbackToCheckout(e)) {
          await releaseAfterRefusal(e);
          const msg = e?.response?.data?.message || e?.message || tx('Settle failed');
          if (await retryWithApproval(msg)) return;
          toast.error(msg);
          throw e;
        }
        // Unreachable mid-sale: the settle attempt is dropped (if it did reach the server, the replacing checkout is
        // refused there and lands in Sync dead letters — never a second sale) and the cart sells through checkout.
        const key = useCartStore.getState().idempotencyKey;
        await removePending(key).catch(() => undefined);
        useCartStore.setState({ operationPending: false, idempotencyKey: newKey() });
      }
    }

    const payload = {
      lines: lines.map(checkoutLine),
      expectedTotal: billed,
      tenders: input.tenders,
      amountTendered: input.amountTendered,
      change: input.change,
      transactionDiscountPercent: effectiveTxPct,
      transactionDiscountType: transactionDiscountType !== 'percentage' ? transactionDiscountType : undefined,
      transactionDiscountAmount: transactionDiscountType === 'fixed_amount' ? transactionDiscountAmount : undefined,
      discountReason: transactionDiscountReason,
      overrideById: input.overrideById,
      overridePin: input.overridePin,
      cashSessionId: session?.id,
      partnerId: customer?.id,
      orderType: 'takeaway' as const,
      settleMode: input.settleMode,
      ...(activeOrderId ? { replacesOrderId: activeOrderId } : {}),
    };
    try {
      const res = await checkout.mutateAsync({ ...payload, _idemKey: useCartStore.getState().idempotencyKey } as any);
      finishSale(res);
    } catch (e: any) {
      if (isRecordedOffline(e)) { finishOfflineSale(e); return; }
      if (!e?.response && !(e as any)?.needsConnection) {
        // No answer and no sync device: the write-ahead copy stays in the offline queue and is replayed when the
        // connection returns (same key — never charged twice). The till moves on to the next customer.
        useCartStore.setState({ operationPending: false, idempotencyKey: newKey() });
        finishOfflineSale(null);
        return;
      }
      await releaseAfterRefusal(e);
      const msg = e?.response?.data?.message || e?.message || tx('Checkout failed');
      if (await retryWithApproval(msg)) return;
      toast.error(msg);
      throw e;
    }
  };

  /* ============== P6: mirror cart to localStorage for pole display ============== */
  // A new sale clears the "paid" screen; otherwise it stays up for 20 s.
  useEffect(() => {
    if (!displayPaid) return;
    if (lines.length > 0) { setDisplayPaid(null); return; }
    const t = setTimeout(() => setDisplayPaid(null), 20_000);
    return () => clearTimeout(t);
  }, [displayPaid, lines.length]);
  useEffect(() => {
    const snap = displayPaid && lines.length === 0
      ? { lines: [], transactionDiscountPercent: 0, total: displayPaid.total, tendered: displayPaid.tendered, change: displayPaid.change, changeText: displayPaid.changeText, status: 'paid' }
      : { lines, transactionDiscountPercent, total, tendered: 0, change: 0, status: lines.length === 0 ? 'idle' : 'building' };
    try { localStorage.setItem('pos-display-cart', JSON.stringify(snap)); } catch { /* noop */ }
  }, [lines, transactionDiscountPercent, total, displayPaid]);

  /* Any dialog closing hands the keyboard back to the search box (scanner target). */
  const anyDialog = showPayment || showCustomer || showDiscount || !!lineForDiscount || !!voidLine || showCancelOrder
    || !!overrideKind || showPinConfirm || showDiscountReason || showOpenShift || showCloseShift || !!lastCompleted
    || !!showReprint || showHandover || !!variantProduct || showCustomerProfile || !!serialRequest || !!priceLine;
  useEffect(() => { if (!anyDialog) focusSearch(); }, [anyDialog, focusSearch]);

  /* ============== Keyboard shortcuts ============== */
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement)?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA') return;
      if (e.key === 'F2') { e.preventDefault(); onCharge(); }
      else if (e.key === 'Escape') {
        setShowPayment(false); setShowCustomer(false);
        setShowDiscount(false); setShowOpenShift(false); setShowCloseShift(false);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onCharge]);

  const logout = () => {
    useAuthStore.getState().clear();
    navigate('/login', { replace: true });
  };

  /* Log off the POS session only — drops the POS PIN user (shift stays open,
   * app login untouched) and returns to the terminal PIN login screen. */
  const logoffPosSession = () => {
    setLastCompleted(null);
    usePosAuthStore.getState().logout();
    setShowPosLogin(true);
    refetchSession();
  };

  const handleUserChanged = () => {
    setShowPosLogin(!usePosAuthStore.getState().user);
    refetchSession();
  };

  const onChangeOrderType = useCallback((_t: any) => {
    /* retail is always takeaway — no-op */
  }, []);

  // Till actions shown in the order panel's More dialog (moved off the top bar).
  const offlineNow = serverUnreachable();
  const tillActions: MoreAction[] = session ? [
    { key: 'cash-in', icon: Plus, label: tx('Cash In'), title: tx('Put cash into the drawer'), onClick: () => setShowCashIn(true) },
    { key: 'cash-out', icon: Minus, label: tx('Cash Out'), title: tx('Take cash out of the drawer'), onClick: () => setShowCashOut(true) },
    { key: 'no-sale', icon: Banknote, label: tx('No sale'), title: tx('No sale (open drawer)'), onClick: () => setShowNoSale(true) },
    ...tillCash.actions,
    ...(canCheckout ? [{ key: 'gift-card', icon: Ticket, label: tx('Gift card'), disabled: offlineNow,
      title: offlineNow ? tx('Gift cards need a connection to the server.') : tx('Gift card'),
      onClick: () => setShowGiftCard(true) }] : []),
    ...(canRefund && noReceiptRefundOptions(retail?.noReceiptReturns).length > 0
      ? [{ key: 'no-receipt-return', icon: Undo2, label: tx('Return (no receipt)'), disabled: offlineNow,
        title: offlineNow ? tx('Returns without a receipt need a connection to the server.') : tx('Return without a receipt'),
        onClick: () => setShowNoReceiptReturn(true) }] : []),
    ...(canRefund ? [{ key: 'returns', icon: Undo2, label: tx('Returns'),
      onClick: () => { window.open('/returns/new', '_blank', 'noopener'); } }] : []),
  ] : [];

  return (
    <div className={'pos-shell-pro' + (fullscreen ? ' dark-mode' : '')}>
      <PendingSaleRecovery onRecovered={(sale) => {
        // W2b: a payment confirmed after a reload opens its receipt (and prints it when auto-print is on).
        setShowPayment(false);
        setCustomer(null);
        setLastCompleted({ lines: [], total: 0, discountPercent: 0, discountAmount: 0, ...sale });
        if (retail?.autoPrintReceipt && sale.invoiceId) {
          api.post<{ ok: boolean; message?: string }>(`/pos/receipts/${sale.invoiceId}/print`)
            .then((r) => { if (r.data?.ok === false) toast.warning(r.data.message ?? tx('Printer error')); })
            .catch((e: any) => toast.error(e?.response?.data?.message || tx('Print failed')));
        }
        refetchSession();
      }} />
      {showCamera && <CameraScanPanel onCode={onCameraCode} onClose={closeCamera} />}
      <PendingCashOperations />
      {showPosLogin && !posUser ? (
        <PosLoginScreen
          onLoggedIn={() => { setShowPosLogin(false); refetchSession(); }}
          onBeforeSubmit={enterFullscreen}
          onExit={() => {
            setFullscreen(false);
            document.body.classList.remove('pos-terminal-fullscreen');
            document.exitFullscreen?.().catch(() => {});
            navigate('/');
          }}
        />
      ) : null}

      <Topbar
        search={search}
        onSearch={setSearch}
        searchRef={searchRef}
        onSearchKeyDown={onSearchKeyDown}
        searchPlaceholder={tx('Scan a barcode, or type a name…')}
        onCameraScan={cameraScan === 'unsupported' || locked ? undefined : toggleCamera}
        cameraScanActive={showCamera}
        scannerSlot={(
          <ScannerMenu
            open={scannerMenuOpen}
            onOpenChange={setScannerMenuOpen}
            settings={scannerSettings}
            onSettings={setScannerSettings}
            serial={serialScanner}
            lastScan={lastScan}
            flash={scanFlash}
          />
        )}
        onOpenShift={() => setShowOpenShift(true)}
        onCloseShift={() => setShowCloseShift(true)}
        staffName={user?.firstName}
        staffRole={(user as any)?.roles?.[0]}
        user={user}
        session={session ?? null}
        fullscreen={fullscreen}
        onToggleFullscreen={() => {
          const next = !fullscreen;
          setFullscreen(next);
          document.body.classList.toggle('pos-terminal-fullscreen', next);
          try { if (next) document.documentElement.requestFullscreen?.(); else document.exitFullscreen?.(); } catch { /* noop */ }
        }}
        onLogout={logout}
        onUserChanged={handleUserChanged}
        onOpenOrders={() => setShowOrders(true)}
        ordersCount={ordersCount}
        rightExtras={(
          <>
            <PosLogoffButton onLoggedOff={() => { setShowPosLogin(true); refetchSession(); }} />
            <OfflineIndicator />
            <DeviceSyncBadge />
          </>
        )}
      />

      <div className="pos-body-pro">
        {locked ? (
          <div className="pos-lock-overlay-pro">
            <div className="pos-lock-icon"><LockIcon className="h-10 w-10" /></div>
            {/* W4: staff who cannot open a shift (a waiter) are told to fetch a cashier instead of being offered the form. */}
            {tillUserCan('cash_session:open') ? (
              <>
                <div className="pos-lock-title">{tx('Open your shift to start selling')}</div>
                <div className="pos-lock-sub">{tx('Pick a cash register, count your opening float, then tap "Open shift".')}</div>
                <button type="button" onClick={() => setShowOpenShift(true)} className="pos-action-btn-pro bg-emerald h-12 px-6"
                  style={{ width: 'auto', paddingLeft: 24, paddingRight: 24, minHeight: 48 }}>
                  <ShoppingBag className="pos-action-icon" /> {tx('Open shift')}
                </button>
              </>
            ) : (
              <>
                <div className="pos-lock-title">{tx('No shift is open on this till')}</div>
                <div className="pos-lock-sub">{tx('Ask a cashier to open the shift on this till, then sign in again.')}</div>
              </>
            )}
            {/* W5: a device that knows no register (a waiter's own tablet) joins a till whose shift is open. */}
            <JoinOpenTill label={tillUserCan('cash_session:open')
              ? tx('Or work on a till whose shift is already open:')
              : tx('Or pick the till you are working with:')} />
          </div>
        ) : showOrders ? (
          <div className="pos-menus-pro">
            <OrdersListPanel
              open={showOrders}
              activeOrderId={orderId}
              onOpenOrder={openOrder}
              onNewOrder={newOrder}
              onClose={() => setShowOrders(false)}
            />
          </div>
        ) : (
          <>
            <div className="pos-menus-pro pos-menus-retail">
              <CategoryStrip
                variant="retail"
                categories={categories as any}
                activeId={activeCategory}
                onSelect={setActiveCategory}
                counts={categoryStats.counts}
                thumbs={categoryStats.thumbs}
                totalCount={tileProducts.length}
              />
              <div className="relative flex-1 flex flex-col min-h-0">
                <MenuGrid variant="retail" products={gridItems as any} locked={locked} onPick={onPickProduct}
                  stockOf={(p) => productStock.get(p.id)} />
                {allGridItems.length > gridItems.length ? (
                  <p className="px-3 py-2 text-center text-xs text-slate-500" data-testid="grid-cap-hint">
                    {tx('Showing {{n}} of {{total}} products — type a name or scan to find the rest.', { n: gridItems.length, total: allGridItems.length })}
                  </p>
                ) : null}
              </div>
            </div>
          </>
        )}

        {!locked && (
          <OrderPanel
            customerName={customer?.name}
            orderTypeLabel={tx('Takeaway')}
            orderType="takeaway"
            onChangeOrderType={onChangeOrderType}
            onInc={onInc}
            onDec={onDec}
            onRemove={canDeleteItem ? onRemove : undefined}
            canDiscount={canDiscount}
            onNote={onLineNote}
            onLineDiscount={onLineDiscount}
            onPrintBill={() => {}}
            quotedTotal={saleQuote.data?.total}
            canOverridePrice={caps.priceOverride}
            onPriceOverride={caps.priceOverride ? (line) => setPriceLine(line) : undefined}
            onQuantityEdit={noteQtyEdit}
            onCharge={onCharge}
            onSplit={() => {}}
            onAddCustomer={() => setShowCustomer(true)}
            onAddDiscount={() => setShowDiscount(true)}
            onPrintKot={() => {}}
            onVoidItem={canVoidItem ? (line) => setVoidLine(line) : undefined}
            hideCafeFeatures
            onHold={newOrder}
            onHeldOrders={() => setShowOrders(true)}
            onHandover={() => setShowHandover(true)}
            onCustomerProfile={() => setShowCustomerProfile(true)}
            moreActions={tillActions}
          />
        )}
      </div>

      {session ? (
        <>
          <CashInOutButton sessionId={session.id} direction="pay_in" open={showCashIn} onOpenChange={setShowCashIn}
            onDone={() => refetchSession()} />
          <CashInOutButton sessionId={session.id} direction="pay_out" open={showCashOut} onOpenChange={setShowCashOut}
            onDone={() => refetchSession()} />
          {tillCash.dialogs}
          <NoSaleButton sessionId={session.id} open={showNoSale} onOpenChange={setShowNoSale}
            requestApproval={retail?.noSaleRequiresApproval
              ? () => requestOverride('void', tx('Manager approval: open the drawer (no sale)'))
              : undefined} />
          {canCheckout ? (
            <GiftCardButton sessionId={session.id} partnerId={customer?.id} open={showGiftCard} onOpenChange={setShowGiftCard} />
          ) : null}
          {canRefund ? (
            <NoReceiptReturnButton sessionId={session.id} policy={retail?.noReceiptReturns}
              open={showNoReceiptReturn} onOpenChange={setShowNoReceiptReturn}
              requestApproval={() => requestOverride('manual_refund', tx('Manager approval: return without a receipt'))}
              onDone={() => refetchSession()} />
          ) : null}
        </>
      ) : null}
      <ShiftOpenDialog open={showOpenShift} onClose={() => setShowOpenShift(false)} onOpened={() => refetchSession()} />
      <ShiftCloseDialog open={showCloseShift} session={session ?? null} onClose={() => setShowCloseShift(false)}
        onClosed={() => { refetchSession(); setTimeout(() => navigate('/pos/reports'), 600); }} />
      <CustomerDialog open={showCustomer} onClose={() => setShowCustomer(false)}
        onPick={(c) => { setCustomer(c); toast.success(tx('Customer: {{name}}', { name: c.name })); }} />
      <DiscountDialog key={'discount-' + showDiscount} open={showDiscount} initialPercent={transactionDiscountPercent}
        thresholdPercent={discountTier1} thresholdAmount={discountTier1Amount} subtotal={selectSubtotal(useCartStore.getState())}
        onClose={() => setShowDiscount(false)} onApply={onApplyOrderDiscount} onApplyEx={onApplyOrderDiscountEx} />
      {lineForDiscount ? (
        <LineDiscountDialog open={!!lineForDiscount} line={lineForDiscount} thresholdPercent={discountTier1} thresholdAmount={discountTier1Amount} onClose={() => setLineForDiscount(null)}
          onApply={onLineDiscountApply} />
      ) : null}
      <DiscountReasonDialog open={showDiscountReason} onClose={() => setShowDiscountReason(false)}
        onSelect={(reason) => { useCartStore.setState({ transactionDiscountReason: reason }); setShowDiscountReason(false); }} />
      <PaymentDialog open={showPayment} total={total}
        effectiveDiscountPercent={Math.max(transactionDiscountPercent, ...lines.map((l) => l.discountPercent))}
        storeCreditBalance={storeCredit?.balance ?? 0} onRequestOverride={requestOverride}
        onClose={() => setShowPayment(false)} onSettle={onSettle}
        creditEnabled={!!customer?.id} onCreditSale={onCreditSale}
        customerName={customer?.name} creditInfo={creditInfo ?? null}
        onPickCustomer={() => setShowCustomer(true)}
        cashTotal={cashTotal !== total ? cashTotal : undefined}
        giftCardsEnabled offline={serverUnreachable()} overrideThresholdPercent={discountTier1}
        cashRegisterId={session?.cashRegisterId} cashSessionId={session?.id} />
      <OverrideDialog open={!!overrideKind} kind={overrideKind ?? 'discount'} title={overrideTitle} onClose={() => onOverrideVerified(null)}
        onVerified={onOverrideVerified} />
      <SerialCaptureDialog request={serialRequest} onDone={(serials) => closeSerials(serials)} onCancel={() => closeSerials(null)} />
      <PriceOverrideDialog line={priceLine} onClose={() => setPriceLine(null)} onApply={onPriceOverrideApply} />
      <PinConfirmDialog open={showPinConfirm} title={tx('Delete item')}
        description={pendingRemoveLine
          ? tx('Give a reason and your PIN to take "{{name}}" off this order.', { name: pendingRemoveLine.name })
          : tx('Give a reason and your PIN to take this item off the order.')}
        reasonLabel={tx('Reason for deleting')}
        onClose={() => { setShowPinConfirm(false); setPendingRemoveLine(null); }} onVerified={onPinVerified} />
      <VoidItemDialog open={!!voidLine} line={voidLine} onClose={() => setVoidLine(null)}
        onConfirm={(lineId, reason) => {
          const line = useCartStore.getState().lines.find((l) => l.lineId === lineId) ?? voidLine;
          if (line) void removeWithAudit(line, reason, 'void');
        }} />
      <CancelOrderDialog open={showCancelOrder} invoiceId={cancelInvoice?.id ?? null} invoiceNumber={cancelInvoice?.number ?? null}
        hasCustomer={!!cancelInvoice?.hasCustomer}
        onClose={() => { setShowCancelOrder(false); setCancelInvoice(null); }} onDone={() => { clearCart(); setCustomer(null); }} />

      <HandoverDialog open={showHandover} session={session ?? null} currentUserId={posUser?.userId} onClose={() => setShowHandover(false)}
        onDone={() => { setShowHandover(false); refetchSession(); }} />
      <ProductVariantDialog product={variantProduct} onClose={() => setVariantProduct(null)} onPick={onPickVariant} />
      <CustomerProfileDialog open={showCustomerProfile} partnerId={customer?.id ?? null} partnerName={customer?.name} onClose={() => setShowCustomerProfile(false)} />

      {lastCompleted?.invoiceId ? (
        <ReceiptPreviewDialog open invoiceId={lastCompleted.invoiceId} invoiceNumber={lastCompleted.invoiceNumber}
          receiptHtml={lastCompleted.receiptHtml} canReprint={false}
          canEmail={!!lastCompleted.customerId} fiscal={lastCompleted.fiscal ?? null} canOverrideFiscal={canReprint}
          onVoid={(id, num) => { setCancelInvoice({ id, number: num, hasCustomer: !!lastCompleted.customerId }); setLastCompleted(null); setShowCancelOrder(true); }}
          onLogoff={logoffPosSession}
          onClose={() => setLastCompleted(null)} />
      ) : lastCompleted ? (
        <ReceiptPreview open onClose={() => setLastCompleted(null)} type="bill"
          title={tx('Receipt {{v1}}', { v1: lastCompleted.invoiceNumber ?? '' })}
          subtitle={tx('Offline — sync pending')}
          lines={lastCompleted.lines} total={lastCompleted.total}
          discountPercent={lastCompleted.discountPercent} discountAmount={lastCompleted.discountAmount}
          customerName={lastCompleted.customerName} />
      ) : null}

      {canReprint && lastCompleted?.invoiceId && (
        <>
          <button type="button" className="fixed bottom-4 right-4 z-50 bg-sky-700 text-white px-4 py-2 rounded-lg shadow-lg text-sm font-semibold hover:bg-sky-800"
            onClick={() => setShowReprint({ invoiceId: lastCompleted.invoiceId!, title: tx('Receipt') })}>
            {tx('Reprint')}
          </button>
          <ReprintDialog open={!!showReprint} title={showReprint?.title ?? ''} onClose={() => setShowReprint(null)}
            onConfirm={async (reason) => {
              if (!showReprint) return;
              try {
                const r: any = await reprintReceipt.mutateAsync({ invoiceId: showReprint.invoiceId, reason });
                if (r?.ok === false) toast.warning(r.message ?? tx('Printer error'));
                else toast.success(r?.message && r?.backend !== 'escpos' ? r.message : tx('Receipt reprinted'));
              } catch (e: any) {
                toast.error(e?.response?.data?.message || tx('Reprint failed'));
              }
            }} />
        </>
      )}
    </div>
  );
};

export default RetailTerminal;
