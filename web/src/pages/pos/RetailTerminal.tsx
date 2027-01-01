import { PendingSaleRecovery } from './PendingSaleRecovery';
import DeviceSyncBadge from './DeviceSyncBadge';
import { useSaleQuote, type QuotePriceList, type SaleQuote } from '@/features/pos/use-sale-quote';
import { approvalKey, cartLinePayload, cartSignature, draftPricing, draftRestore, orderIsCart, serverLineToCart } from '@/features/pos/cart-payload';
import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useAuthStore } from '@/stores/auth.store';
import { useNavigate } from 'react-router';
import { toast } from 'sonner';
import { ShoppingBag, Lock as LockIcon, Undo2, Banknote, Ticket, Plus, Minus, MonitorSmartphone } from 'lucide-react';

import { Topbar } from './Topbar';
import { OfflineIndicator } from './OfflineIndicator';
import { PosLogoffButton } from './PosLogoffButton';
import { CategoryStrip } from './CategoryStrip';
import { MenuGrid } from './MenuGrid';
import { OrderPanel } from './OrderPanel';
import type { MoreAction } from './MoreActions';
import { noReceiptRefundOptions } from '@/features/pos/retail-extras';
import { PaymentDialog } from './PaymentDialog';
import { DiscountDialog } from './DiscountDialog';
import { LineDiscountDialog } from './LineDiscountDialog';
import { CustomerDialog } from './CustomerDialog';
import { OverrideDialog, type OverrideKind, type OverrideResult } from './OverrideDialog';
import { PinConfirmDialog } from './PinConfirmDialog';
import { DiscountReasonDialog } from './DiscountReasonDialog';
import { ShiftOpenDialog } from './ShiftOpenDialog';
import { ShiftCloseDialog } from './ShiftCloseDialog';
import { ReceiptPreview, type ReceiptLine } from './ReceiptPreview';
import { billPaid, offlineReceiptInfo, onAccount, type BillPaid } from './bill-text';
import { ReceiptPreviewDialog } from './ReceiptPreviewDialog';
import { VoidItemDialog } from './VoidItemDialog';
import { CancelOrderDialog } from './CancelOrderDialog';
import { ReprintDialog } from './ReprintDialog';
import { OrdersListPanel } from './OrdersListPanel';
import { PriceListNote, PriceListSwitch } from './PriceListSwitch';
import { HandoverDialog } from './HandoverDialog';
import { CustomerProfileDialog } from './CustomerProfileDialog';
import { ProductVariantDialog } from './ProductVariantDialog';
import { UnitChoiceDialog } from './UnitChoiceDialog';
import { choicePrice, inUnits, unitChoices, type UnitChoice } from '@/features/pos/unit-choice';
import { ccyAmount, notesCovering, takesCurrency, tillCurrenciesOn } from '@/features/pos/till-currency';
import { useTillCurrencies } from '@/features/pos/till-currency-api';
import { CameraScanPanel } from './CameraScanPanel';
import { ScannerMenu, type LastScan } from './ScannerMenu';
import { useSerialScanner } from './use-serial-scanner';
import { loadScannerSettings, saveScannerSettings, type ScanSource, type ScannerSettings } from '@/features/pos/hw-scanner';
import { NoSaleButton, CashInOutButton } from './cash/CashRegistersPage';
import { useTillCashActions } from './cash/TillCashDialogs';
import { tillUserCan, useTillStockLevels } from './api';
import { JoinOpenTill } from './JoinOpenTill';
import { productStockIndex, shortLines } from '@/features/pos/stock-badge';
import { LineNoteDialog, SerialCaptureDialog, PriceOverrideDialog } from './RetailLineDialogs';
import { GiftCardButton, NoReceiptReturnButton } from './RetailExtrasDialogs';
import { TillReturnsDialog } from './TillReturnsDialog';

import {
  useCustomerPriceLists, useTillCategories, useTillPriceLists, useTillProducts, type TillVariantOption,
} from '@/features/pos/api';
import { withoutSaleBlocked } from '@/features/pos/sale-blocked';
import {
  joinTill, useOpenTills, useOpenSession, useCheckout, useStoreCredit, useReprintReceipt, useCreateOrder, useCreditInfo,
  useOrdersList, useResumeOrder, useSettleOrder, useSaveOrderItems, useCancelOrder, useVoidOrderItem, useApproveSale,
  type OrderLineBody,
} from './api';
import { useCombos } from './pos-features-api';
import { usePosSettings, useTillStaff } from '@/features/pos/api';
import { useCartStore, selectItemCount, selectTotal } from '@/features/pos/cart.store';
import { isRecordedOffline } from '@/features/pos/pos-ops';
import { keptOnDevice, stillConfirming } from '@/features/pos/refusal';
import { useFreshTillRates } from '@/features/pos/till-currency-api';
import { isClosedOrderError, isPriceMovedError, isStaleOrderError, resolveCapabilities } from '@/features/pos/capabilities';
import {
  WedgeBuffer, codeInBox, createScanLookup, createScanQueue, errorBeep, expiryVerdict, lookupRowToHit, matchOffline, pickLookupRow,
  resolveBarcodeToHit, scanTargetBlocked, cameraScanAvailability, keyTime, type ScanHit,
} from '@/features/pos/retail-scan';
import { isProductCode, matchNames, rankByName } from '@/features/pos/name-search';
import { usePricedCart } from '@/features/pos/use-priced-cart';
import { offlineCredit, catalogueTill, offlineQuote } from '@/features/pos/offline-quote';
import { useOfflineTill } from '@/features/pos/use-offline-till';
import { orgCur } from '@/features/pos/currency';
import { creditProblem } from '@/features/pos/payment-rules';
import { useOnline } from '@/lib/offline/reachability';
import { chargedPrices, pricesMoved } from '@/features/pos/priced-cart';
import { asCopy, finishPrint, isAlreadyPrinted, type PrintAnswer } from '@/features/pos/print-ticket';
import {
  approvalAsked, approvalFor, approvalsAfterRefusal, approvalsNeeded, approved, givenReason, keptApproval, lowLines, lowPrice, lowPriceRow,
  lowPriceTitle, namedIn, reasonMissing, tillApprovalFor, type ApprovalKind, type SaleApproval,
} from '@/features/pos/sale-approval';
import {
  canPriceOn, chosenList, listChoices, listForNextCustomer, listInForce, listNeedsManager, listPricer, listRefused, listsOfSale,
  type TillPriceList,
} from '@/features/pos/till-price-lists';
import { cashRuleFor, cashTotalFor, dueFor } from '@/features/pos/retail-money';
import { QtyDropTracker, checkoutLine, lineVoidLine, putBack, removalRefused, serialsNeeded, shouldFallbackToCheckout } from '@/features/pos/retail-sale';
import { useIdleLock } from '@/features/pos/idle-lock';
import { recordLineVoid } from '@/features/pos/line-voids';
import { removePending } from '@/features/pos/offline-queue';
import { posEngine } from '@/features/pos/pos-sync';
import type { CartLine, DiscountType, PaymentTender } from '@/features/pos/types';
import { cartReadyToCommit } from '@/features/pos/cart-guard';
import type { ChangeLegInput, Customer, SettleMode } from './types';
import { changeText } from '@/features/pos/till-currency';

import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import PosLoginScreen from './PosLoginScreen';
import { api, resolveAssetUrl, serverUnreachable } from '@/lib/api';
import { currencyDecimals, dateAs } from '@/lib/format';
import { localDay, tillDay } from '@/lib/dates';
import './pos-pro.css';
import { tx } from '@/lib/i18n/tx';

/** What the manager's window is told besides what is approved. */
type OverrideMore = Pick<React.ComponentProps<typeof OverrideDialog>, 'alsoKinds' | 'low' | 'initialReason' | 'tillChecks'>;

/** The buttons of the notice that the open shift is somebody else's. */
const othersShiftBtn = 'min-h-[36px] rounded-md bg-amber-600 px-3 text-xs font-bold text-white hover:bg-amber-700';

/** The open windows other than the Scanner menu (payment, variant pick, serials…): scans must not land behind them. */
const openWindows = (): Element[] => Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"]'))
  .filter((el) => !el.closest('[data-scanner-menu]'));
const blockingDialogOpen = (): boolean => openWindows().length > 0;

/** Only the receipt of the sale just finished is open: a scan then belongs to the next customer. */
const onlyReceiptOpen = (): boolean => {
  const open = openWindows();
  return open.length > 0 && open.every((el) => el.hasAttribute('data-sale-receipt'));
};

/** Text goes into this element: the keys of a scan are its own. */
const isField = (el: Element | null): boolean => !!el
  && (['INPUT', 'TEXTAREA', 'SELECT'].includes(el.tagName) || (el as HTMLElement).isContentEditable);

/** How long Pay waits for the server's price before it gives up and says so. */
const PRICE_WAIT_MS = 10_000;

/** Tiles rendered at once: a 5,000-product catalog stays fast; the cashier searches or scans for the rest. */
const GRID_CAP = 120;

const NO_LISTS: TillPriceList[] = [];

/** A refusal raised by this terminal itself (never "the server could not be reached"). */
const localRefusal = (message: string) => Object.assign(new Error(message), { response: { status: 400, data: { message } } });

const newKey = () => (typeof crypto !== 'undefined' && 'randomUUID' in crypto
  ? crypto.randomUUID() : Math.random().toString(36).slice(2) + Date.now().toString(36));

const fmt = (n: number | string) => {
  const code = useAuthStore.getState().organization?.currencyCode ?? '';
  return `${code} ${Number(n || 0).toLocaleString(undefined, { maximumFractionDigits: currencyDecimals(code) })}`;
};

function cartToReceiptLines(ls: CartLine[]): ReceiptLine[] {
  return ls.map((l) => ({
    name: l.name,
    quantity: l.quantity,
    unitPrice: l.unitPrice,
    discountPercent: l.discountType === 'fixed_amount' ? 0 : l.discountPercent,
    discountAmount: l.discountType === 'fixed_amount' ? l.discountAmount : undefined,
    note: l.note,
  }));
}

/** A catalogue product as its tile. */
const gridItem = (p: any) => ({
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
});

/** Cheap change-detector for the order autosave (dedupes identical saves). */
const orderSig = (lines: CartLine[]) => cartSignature(lines) + JSON.stringify(draftPricing(useCartStore.getState())) + (useCartStore.getState().customer?.id ?? "")
  + '|' + (useCartStore.getState().pricelistId ?? '');
type AskedForRemovals = <T>(id: string, send: (by?: OverrideResult) => Promise<T>) => Promise<{ saved: T } | null>;
/** The manager who agreed that items leave the saved sale, as the server wants it. */
const removalBy = (by?: OverrideResult) => (by ? { removalApprovedById: by.managerId, removalPin: by.pin } : {});
function toOrderLines(ls: CartLine[]): OrderLineBody[] { return ls.map(cartLinePayload) as OrderLineBody[]; }

/** Print the receipt as soon as the sale is paid (retail.autoPrintReceipt), the way the receipt window prints it. */
async function autoPrint(invoiceId: string, html?: string) {
  try {
    // `silentForbidden`: "already printed" is no error here, the shop's printer had it with the payment.
    await finishPrint((await api.post<PrintAnswer>(`/pos/receipts/${invoiceId}/print`, undefined, { silentForbidden: true } as any)).data, html);
  } catch (e: any) {
    if (!isAlreadyPrinted(e)) toast.error(e?.response?.data?.message || tx('Print failed'));
  }
}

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
    // Names that begin with what was typed come first ("gin" listed a beer before any gin).
    if (searchHits && !searchFailed && !serverUnreachable()) return rankByName(withoutSaleBlocked(searchHits) as any[], nameQuery);
    const term = nameQuery.toLowerCase();
    const named = new Set(matchNames(scoped as any[], nameQuery));
    return rankByName((scoped as any[]).filter((p: any) => named.has(p) || (p.sku ?? '').toLowerCase().includes(term)
      || (p.barcode ?? '') === nameQuery), nameQuery);
  }, [tileProducts, activeCategory, nameQuery, searchHits, searchFailed]);
  const { data: productCategories = [] } = useTillCategories();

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
  // A category with nothing to sell is not offered.
  const categories = useMemo(
    () => productCategories.map((c: any) => ({ id: c.id, name: c.name })).filter((c) => (categoryStats.counts[c.id] ?? 0) > 0),
    [productCategories, categoryStats],
  );

  const catalogItems = useMemo(() => products.map(gridItem), [products]);
  /** Every product the till knows, with those a name search found on the server. */
  const catalogue = useMemo(() => new Map([...(products as any[]), ...(allProducts as any[])].map((p) => [p.id, p])), [products, allProducts]);
  const catalogueRef = useRef(catalogue);
  catalogueRef.current = catalogue;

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
  useFreshTillRates(session?.cashRegisterId, session?.id);
  // W3: safe drop and bank deposit in the More dialog; stock badges on the tiles.
  const tillCash = useTillCashActions(session?.id, { onDone: () => { refetchSession(); }, offline: serverUnreachable() });
  const stockLevels = useTillStockLevels(session?.id, !!session);
  const productStock = useMemo(() => productStockIndex(stockLevels.data), [stockLevels.data]);
  const cartLines = useCartStore((s) => s.lines);
  const shortOf = useMemo(() => shortLines(cartLines, stockLevels.data), [cartLines, stockLevels.data]);
  const [showOpenShift, setShowOpenShift] = useState(false);
  const [showCloseShift, setShowCloseShift] = useState(false);

  /* ============== Customer ============== */
  const customer: Customer | null = useCartStore((s) => s.customer);
  const setCustomer = useCartStore((s) => s.setCustomer);
  const [showCustomer, setShowCustomer] = useState(false);
  const { data: storeCredit } = useStoreCredit(customer?.id);
  /* House-account standing — drives the Charge dialog's credit panel. */
  const { data: serverCredit } = useCreditInfo(customer?.id, useCartStore((s) => s.orderId));
  /* ADR-S083: without a connection a registered till prices the cart and checks the credit from what it has synced. */
  const connected = useOnline();
  const offlineTill = useOfflineTill();
  const creditInfo = !connected && offlineTill && customer?.id ? offlineCredit(offlineTill, customer.id) : serverCredit;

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
  const [overrideKind, setOverrideKind] = useState<OverrideKind | null>(null);
  const [overrideTitle, setOverrideTitle] = useState<string | undefined>(undefined);
  const [overrideDetails, setOverrideDetails] = useState<string[] | undefined>(undefined);
  const [overrideMore, setOverrideMore] = useState<OverrideMore>({});
  const [overrideResolver, setOverrideResolver] = useState<((result: OverrideResult | null) => void) | null>(null);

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
    /** A sale made without the server: what the receipt the till prints itself says on top of its lines. */
    info?: string[]; paid?: BillPaid; tax?: number; rounding?: number;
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
  const [showReturns, setShowReturns] = useState(false);
  const [showCashIn, setShowCashIn] = useState(false);
  const [showCashOut, setShowCashOut] = useState(false);
  /** Gate the autosave while the first-item auto-create is in flight. */
  const pendingOrderCreate = useRef(false);
  /* The order being opened or saved right now. Payment and switching orders wait for it; they used to refuse
   * ("Saving the new order; try again shortly"), which a fast cashier met on every second sale. */
  const createInFlight = useRef<Promise<unknown> | null>(null);
  const saveInFlight = useRef<Promise<unknown> | null>(null);
  /** Last-saved line signature so identical autosaves are skipped. */
  const orderSaveSig = useRef('');
  /** The prices, by line, a sale was parked with, from calling it back until it is saved at today's. */
  const parkedPrices = useRef<Record<string, number> | null>(null);
  const [showCustomerProfile, setShowCustomerProfile] = useState(false);

  /* ============== Order type — retail is always takeaway ============== */
  /* ============== Fullscreen ============== */
  const [fullscreen, setFullscreen] = useState(() => !!document.fullscreenElement);

  const enterFullscreen = useCallback(() => {
    setFullscreen(true);
    document.documentElement.requestFullscreen?.().catch(() => {});
  }, []);

  useEffect(() => {
    const onFsChange = () => setFullscreen(!!document.fullscreenElement);
    document.addEventListener('fullscreenchange', onFsChange);
    return () => document.removeEventListener('fullscreenchange', onFsChange);
  }, []);

  /* ============== Cart (zustand) ============== */
  const lines = useCartStore((s) => s.lines);
  const itemsOnSale = useCartStore(selectItemCount);
  const transactionDiscountPercent = useCartStore((s) => s.transactionDiscountPercent);
  const transactionDiscountType = useCartStore((s) => s.transactionDiscountType);
  const transactionDiscountAmount = useCartStore((s) => s.transactionDiscountAmount);
  const transactionDiscountReason = useCartStore((s) => s.transactionDiscountReason);
  const estimatedTotal = useCartStore(selectTotal);
  const saleQuote = useSaleQuote(session?.id);
  const { data: posSettings } = usePosSettings();
  const caps = useMemo(() => resolveCapabilities(posSettings), [posSettings]);
  /* Audit#2 N-03 — the ONE discount-approval threshold, served by
   * GET /pos/settings. This terminal used to hardcode 10% / 50,000 and never
   * read the org's configured value at all. */
  const discountTier1 = Number(posSettings?.discountApproval?.tier1 ?? 10);
  const discountTier1Amount = Number(posSettings?.discountApproval?.tier1Amount ?? 0);
  const mayDiscount = tillUserCan('pos:discount');
  /** The price list the cashier chose for this sale (ADR-S113, below). */
  const chosenListId = useCartStore((s) => s.pricelistId);
  const deviceQuote = useMemo(() => (connected || !offlineTill || lines.length === 0 ? undefined : offlineQuote({
    lines, data: offlineTill, customerId: customer?.id, pricelists: caps.pricelists, chosenListId, today: localDay(),
    orderDiscount: { type: transactionDiscountType, percent: transactionDiscountPercent, amount: transactionDiscountAmount },
    limit: { percent: discountTier1, amount: discountTier1Amount, mayDiscount }, decimals: currencyDecimals(orgCur()),
  })), [connected, offlineTill, lines, customer?.id, caps.pricelists, chosenListId, transactionDiscountType, transactionDiscountPercent,
    transactionDiscountAmount, discountTier1, discountTier1Amount, mayDiscount]);
  /* A browser that is no registered till has only its product list: full packs have their price all the same. */
  const productsOnly = useMemo(() => (connected || offlineTill ? null : catalogueTill(allProducts as any[])), [connected, offlineTill, allProducts]);
  const packQuote = useMemo(() => (!productsOnly || lines.length === 0 ? undefined : offlineQuote({
    lines, data: productsOnly, pricelists: false, today: localDay(), decimals: currencyDecimals(orgCur()),
    orderDiscount: { type: transactionDiscountType, percent: transactionDiscountPercent, amount: transactionDiscountAmount },
  })), [productsOnly, lines, transactionDiscountType, transactionDiscountPercent, transactionDiscountAmount]);
  /** The server's price of this very cart, else the device's own while there is no connection. */
  const cartQuote = saleQuote.data ?? deviceQuote ?? packQuote;
  const total = cartQuote?.total ?? estimatedTotal;
  /** For the payment without a connection: what the till shows now, and what this device has synced (nothing, when it is no registered till). */
  const offlineRef = useRef({ total, till: offlineTill });
  offlineRef.current = { total, till: offlineTill };
  const quoteRef = useRef(saleQuote);
  quoteRef.current = saleQuote;
  /** The cart at the prices the server charges (price lists, quantity prices): what every window of the till shows. */
  const priced = usePricedCart(cartQuote);
  const pricedRef = useRef(priced);
  pricedRef.current = priced;
  const atChargedPrice = useCallback((l: CartLine): CartLine => ({ ...l, unitPrice: pricedRef.current.lines[l.lineId]?.unitPrice ?? l.unitPrice }), []);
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

  const retail = posSettings?.retail;
  /** Taking items off a sale needs a manager's PIN here (POS Settings → Retail till). */
  const removalsAsk = retail?.removalsRequireApproval === true;
  /** The manager's answer for items that left the cart; it goes with the next save of that order, and only with that one. */
  const removalApproval = useRef<{ orderId: string; by: OverrideResult } | null>(null);
  /**
   * Sends a save that may take items off the saved sale. When the server wants a manager for that, one is asked, and it is
   * sent again with the answer. Null: the manager said no, and the items are back in the cart. Set below, with its parts.
   */
  const askedForRemovals = useRef<AskedForRemovals>(async (_id, send) => ({ saved: await send() }));
  // A lowered quantity (numpad / minus) is recorded once the cashier stops editing; a voided or deleted line at once.
  const qtyTracker = useRef(new QtyDropTracker());
  /* Cash rounding (R-series): the server's cashTotal, or offline the same rounding from settings. */
  const cashTotal = cashTotalFor(total, saleQuote.data?.rounding, retail?.cashRounding, serverUnreachable());
  const cashRule = cashRuleFor(saleQuote.data?.rounding, retail?.cashRounding, serverUnreachable());

  /* ============== Price list of the sale (ADR-S113) ============== */
  const setPricelist = useCartStore((s) => s.setPricelist);
  const { data: offeredLists, refetch: refetchLists } = useTillPriceLists(session?.id, caps.pricelists,
    { registerId: session?.cashRegisterId, branchId: session?.cashRegister?.branchId });
  const tillLists = (caps.pricelists && offeredLists) || NO_LISTS;
  const { data: customerLists } = useCustomerPriceLists(customer?.id, tillLists.length > 0);
  /** What the server's price of this very cart says about its list. */
  const quotedList = saleQuote.data?.priceList;
  /** The lists the sale has without a choice. */
  const automatic = useMemo(() => listsOfSale(tillLists, customer?.id ? customerLists : undefined, quotedList),
    [customer?.id, customerLists, tillLists, quotedList]);
  const listButtons = useMemo(() => listChoices(tillLists, automatic, chosenListId), [tillLists, automatic, chosenListId]);
  /**
   * What the sale is judged by on the way to payment: what the server says about this very cart, else what the till makes
   * of it. A till without a connection does not know what the goods cost, so it cannot say that a price is too low.
   */
  const judged = useRef<Pick<SaleQuote, 'authority' | 'baseLines'> & { priceList?: Pick<QuotePriceList, 'name' | 'needsApproval'> }>({});
  judged.current = {
    authority: cartQuote?.authority, baseLines: cartQuote?.baseLines,
    priceList: quotedList ?? {
      name: listButtons.find((l) => l.current)?.name ?? null, needsApproval: listNeedsManager(automatic, chosenListId),
    },
  };

  const choosePriceList = (picked: string | null) => {
    const st = useCartStore.getState();
    const next = chosenList(picked, automatic);
    if ((st.pricelistId ?? null) === next) return;
    setPricelist(next);
    if (useCartStore.getState().pricelistId !== next) return; // a payment is on its way: the cart has said so
    const typed = st.lines.filter((l) => l.overridePrice != null).length;
    if (typed) {
      toast.info(typed === 1 ? tx('1 price changed by hand stays as it is.')
        : tx('{{n}} prices changed by hand stay as they are.', { n: typed }), { duration: 6000 });
    }
    focusSearch();
  };
  const pickCustomer = (next: Customer | null) => {
    setCustomer(next);
    const chosen = useCartStore.getState().pricelistId;
    if (chosen != null) setPricelist(listForNextCustomer(tillLists, chosen));
  };

  // A list was chosen, and then a customer was picked who has it anyway: nothing is chosen any more.
  const listsKnown = !customer?.id || !!customerLists || !!quotedList;
  useEffect(() => {
    if (listsKnown && chosenListId != null && chosenListId === automatic.id && !useCartStore.getState().operationPending) setPricelist(null);
  }, [listsKnown, chosenListId, automatic, setPricelist]);

  /** The office took the list back since (also while this sale was parked): the sale goes on at the normal prices. */
  const giveUpList = useCallback(() => {
    setPricelist(null);
    void refetchLists();
    toast.warning(tx('The price list of this sale is not offered at this till any more. The sale has its normal prices again: check the total.'), { duration: 8000 });
  }, [setPricelist, refetchLists]);
  const quoteError: any = saleQuote.error;
  useEffect(() => {
    if (!quoteError || chosenListId == null || useCartStore.getState().operationPending
      || !listRefused(quoteError.response?.status, apiErrorMessage(quoteError, ''))) return;
    giveUpList();
  }, [quoteError, chosenListId, giveUpList]);

  /** What a product costs on the list of the sale; null on the default list, whose prices the tiles show as ever. */
  const listId = listInForce(automatic, chosenListId);
  const onList = useMemo(() => listPricer({ lists: tillLists, inForce: listId, customerId: customer?.id, today: localDay() }),
    [tillLists, listId, customer?.id]);
  const tiles = useMemo(() => {
    if (!onList) return gridItems;
    const sold = new Map((products as any[]).map((p) => [p.id, p]));
    const listName = tillLists.find((l) => l.id === listId)?.name;
    return gridItems.map((tile) => {
      const product = 'isCombo' in tile ? undefined : sold.get(tile.id);
      const listPrice = product ? onList(product) : null;
      return listPrice == null ? tile : { ...tile, listPrice, listName };
    });
  }, [onList, gridItems, products, tillLists, listId]);

  /** What goods in the unit window cost: in the company's currency, then as cash in each other currency of the till. */
  const { data: tillMoney } = useTillCurrencies(session?.cashRegisterId, session?.id, !!session);
  const unitPrices = (product: any, quantity: number): string[] => {
    const cost = choicePrice({ product, quantity, priceLists: tillLists, inForce: listId, customerId: customer?.id, today: localDay() });
    const decimals = currencyDecimals(orgCur());
    const due = Number(cost.toFixed(decimals));
    return [fmt(due), ...(tillCurrenciesOn(tillMoney) ? tillMoney.currencies : []).filter((c) => takesCurrency(tillMoney, 'cash', c.currencyCode))
      .map((c) => ccyAmount(notesCovering(due, c, decimals), c.currencyCode, c.decimals))];
  };
  /** A line of such a product as it was handed over: "1 × Packet of 20 + 3 × Piece". */
  const unitsText = useCallback((l: CartLine) => {
    const product = l.productId && !l.variantId && !l.comboId ? catalogue.get(l.productId) : undefined;
    return product?.askUnitAtTill ? inUnits(product, l.quantity) : '';
  }, [catalogue]);

  /* ============== Mutations ============== */
  const checkout = useCheckout();
  const createOrderMut = useCreateOrder();
  const reprintReceipt = useReprintReceipt();
  const voidItemMut = useVoidOrderItem();
  const resumeOrderMut = useResumeOrder();
  const settleOrderMut = useSettleOrder();
  const saveOrderItems = useSaveOrderItems();
  const approveSale = useApproveSale();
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
  /** On a phone the products and the sale take turns on the screen; a wider screen shows both. */
  const [phonePane, setPhonePane] = useState<'products' | 'sale'>('products');
  useEffect(() => { if (search || showOrders || lines.length === 0) setPhonePane('products'); }, [search, showOrders, lines.length === 0]);
  /** The box at the top looks for items: typing there while the parked sales are open brings the items back. */
  const searchItems = useCallback((text: string) => {
    setSearch(text);
    if (text.trim()) setShowOrders(false);
  }, []);

  /* The shift open on this till is another cashier's, and this shop does not share a drawer: the server takes no payment
   * from anybody else on it. Said at once, not after the customer has handed over the money. */
  const othersShift = !!session?.userId && !!posUser && session.userId !== posUser.userId && posSettings?.sharedDrawer === false;
  const { data: tillStaff } = useTillStaff(othersShift);
  const shiftOwner = othersShift ? tillStaff?.find((s) => s.id === session?.userId) : undefined;
  const othersShiftText = tx('The shift on this till belongs to {{name}}. Only they can take payments on it.', {
    name: shiftOwner ? [shiftOwner.firstName, shiftOwner.lastName].filter(Boolean).join(' ') : tx('another cashier'),
  });
  /** The way out: the till this person already runs, or a shift of their own on another register. */
  const { data: openTills } = useOpenTills(othersShift);
  const myTill = othersShift ? openTills?.find((t) => t.userId === posUser?.userId) : undefined;
  /** Which till this is and who is signed in on it; a shift left open since another day stands out (not at midnight). */
  const shiftIsOld = !!session?.openedAt && tillDay(new Date(session.openedAt)) !== tillDay();
  const tillPill = session ? {
    name: session.cashRegister?.name ?? tx('Till'), person: posUser?.firstName, attention: shiftIsOld || othersShift,
    note: shiftIsOld
      ? tx('This shift is open since {{when}}. Close it and open a new one for today.', { when: dateAs(session.openedAt, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }) })
      : othersShift ? othersShiftText : undefined,
  } : undefined;

  /* ============== Multi-order (Odoo-style) ============== */
  // Auto-create: the moment the cart gets its first item and isn't backed by a
  // server order yet, open one so it lives in the Orders panel and is resumable.
  // Best-effort — if it fails (offline) we keep selling from the local cart and
  // settle via checkout, so a sale is never blocked.
  /** Cart signature the server refused to open an order for: not resent until the cart changes (no retry loop). */
  const refusedCreate = useRef<string | null>(null);
  /** The first cart sent for the sale (`key`): when that answer was lost, the next request gets the order made of it. */
  const firstCreate = useRef({ key: '', signature: '' });
  useEffect(() => {
    // Offline: no order is opened — the cart sells through the offline-capable checkout instead.
    if (locked || lines.length === 0 || orderId || pendingOrderCreate.current || serverUnreachable()) return;
    const sent = useCartStore.getState();
    const creatingSignature = orderSig(sent.lines);
    if (refusedCreate.current === creatingSignature) return;
    if (firstCreate.current.key !== sent.idempotencyKey) firstCreate.current = { key: sent.idempotencyKey, signature: creatingSignature };
    pendingOrderCreate.current = true;
    createInFlight.current = createOrderMut.mutateAsync({
      orderType: 'takeaway',
      partnerId: customer?.id,
      cashSessionId: session?.id,
      guestCount: 1,
      lines: toOrderLines(sent.lines),
    }).then((order: any) => {
      const st = useCartStore.getState();
      // Another sale is on the screen by now (somebody else signed in): the order is not for its cart, and stays in Orders.
      if (st.orderId || st.lines.length === 0 || st.idempotencyKey !== sent.idempotencyKey) return;
      st.setOrderId(order.id);
      st.setTabVersion(order.version);
      // #113 review: a repeated request is answered with the order first made. Unless that is this cart for certain, the
      // cart counts as not saved, and the auto-save writes it all: its lines, its customer and its price list.
      orderSaveSig.current = firstCreate.current.signature === creatingSignature && orderIsCart(order, sent) ? creatingSignature : '';
    }).catch((e: any) => {
      // No answer = offline: the local cart still sells via checkout. A server refusal (e.g. a product that can't be
      // sold here) is said once and not retried until the cart changes.
      if (!e?.response) return;
      refusedCreate.current = creatingSignature;
      toast.error(tx('The order could not be saved: {{m}}', { m: e.response.data?.message || e.message || '' }));
    }).finally(() => { pendingOrderCreate.current = false; createInFlight.current = null; });
  }, [lines, orderId, locked, customer?.id, chosenListId, session?.id, createOrderMut]);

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
    let bill: { invoiceNumber?: string; amountResidual?: number | string } | null = null;
    try {
      const { data } = await api.get(`/pos/orders/${id}`);
      status = String(data?.status ?? '');
      bill = data?.invoice ?? null;
    } catch { return false; }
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
      const owed = Number(bill?.amountResidual ?? 0);
      if (owed > 0) {
        toast.error(tx('Bill {{number}} is NOT paid: {{amount}} is still open. The items are on that bill; take its payment there, unless it was sold on credit.',
          { number: bill?.invoiceNumber ?? '', amount: fmt(owed) }), { duration: 20_000 });
      } else toast.warning(tx('That order was settled on another terminal. This cart was cleared.'));
      return true;
    }
    return false;
  }, []);

  useEffect(() => {
    if (!orderId || serverUnreachable()) return;
    const sig = orderSig(lines);
    // Called back after its prices moved: saved again now, so the payment is not refused with the money in hand. A cart
    // that was changed since has new prices from the cashier (a price by hand, the customer) and is saved for that.
    if (parkedPrices.current && pricesMoved(parkedPrices.current, chargedPrices(lines, saleQuote.data))) {
      parkedPrices.current = null;
      useCartStore.setState({ approval: undefined }); // it was given for the prices of then
      if (sig === orderSaveSig.current) {
        orderSaveSig.current = '';
        toast.info(tx('Prices changed while this sale was parked. The total shown is the new one.'), { duration: 8000 });
      }
    }
    if (sig === orderSaveSig.current) return;
    if (refusedSave.current === `${orderId}|${sig}`) return;
    // A cleared quantity is about to be typed again: a manager is not asked about the moment in between.
    if (removalsAsk && lines.some((l) => !(l.quantity > 0))) return;
    const save = async () => {
      const st = useCartStore.getState();
      if (st.lines.length === 0) {
        try {
          if (!await askedForRemovals.current(orderId, (by) => cancelOrderMut.mutateAsync({ orderId, reason: 'Order emptied', overrideById: by?.managerId, overridePin: by?.pin }))) return;
        } catch { toast.error(tx('Could not save the empty order')); return; }
        if (useCartStore.getState().orderId === orderId) { setOrderId(undefined); setTabVersion(undefined); }
        orderSaveSig.current = '';
        return;
      }
      try {
        const answer = await askedForRemovals.current(orderId, (by) => saveOrderItems.mutateAsync({
          orderId,
          lines: toOrderLines(st.lines),
          expectedVersion: st.tabVersion,
          ...removalBy(by),
        }));
        if (!answer) return; // the manager said no: the items are back in the cart
        const { saved } = answer;
        if (useCartStore.getState().orderId === orderId && typeof (saved as any)?.version === 'number') {
          setTabVersion((saved as any).version);
        }
        orderSaveSig.current = sig;
        parkedPrices.current = null; // the order holds today's prices now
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
    };
    const t = setTimeout(() => {
      const st = useCartStore.getState();
      if (st.orderId !== orderId || st.operationPending || saveInFlight.current) return;
      const running: Promise<unknown> = save().finally(() => { if (saveInFlight.current === running) saveInFlight.current = null; });
      saveInFlight.current = running;
    }, removalsAsk && qtyTracker.current.size > 0 ? 2000 : 700);
    return () => clearTimeout(t);
  }, [lines, orderId, saveOrderItems, cancelOrderMut, resumeOrderMut, recoverClosedOrder, setOrderId, setTabVersion, transactionDiscountPercent, transactionDiscountType, transactionDiscountAmount, transactionDiscountReason, customer?.id, chosenListId, saleQuote.data, removalsAsk]);

  /** Flush the current order's latest lines to the server before switching away. */
  const flushCurrentOrder = useCallback(async () => {
    if (useCartStore.getState().operationPending) throw localRefusal(tx('Resolve the pending payment before switching orders'));
    if (createInFlight.current) await createInFlight.current;
    while (saveInFlight.current) await saveInFlight.current;
    const st = useCartStore.getState();
    if (st.lines.length && !st.orderId) throw localRefusal(tx('This cart has not been saved. Keep it open until the server is available.'));
    const sig = orderSig(st.lines);
    if (st.orderId && sig !== orderSaveSig.current) {
      const id = st.orderId;
      const running: Promise<unknown> = (async () => {
        const answer = await askedForRemovals.current(id, (by) => saveOrderItems.mutateAsync({ orderId: id, lines: toOrderLines(st.lines), expectedVersion: st.tabVersion, ...removalBy(by) }));
        if (!answer) throw localRefusal(tx('Manager approval cancelled — the item is still on the order'));
        const saved: any = answer.saved;
        if (useCartStore.getState().orderId === id) { setTabVersion(saved.version); orderSaveSig.current = sig; }
      })();
      saveInFlight.current = running;
      try { await running; } finally { if (saveInFlight.current === running) saveInFlight.current = null; }
    }
    if (orderSig(useCartStore.getState().lines) !== sig) throw localRefusal(tx('The cart changed during save. Save the latest changes before continuing.'));
  }, [saveOrderItems, setTabVersion]);

  /**
   * ADR-S113: who may approve the chosen price list themselves does so with the sale they leave parked: a colleague then
   * takes its payment without asking for a PIN. When this does not get through, a manager is asked at the payment.
   */
  const approveParked = useCallback(() => {
    const st = useCartStore.getState();
    if (!st.orderId || st.tabVersion == null || !quoteRef.current.data?.priceList?.needsApproval
      || !tillUserCan('pos:price_override') || st.approval?.key === approvalKey(st)) return;
    const kinds: ApprovalKind[] = st.lines.some((l) => l.overridePrice != null) ? ['price_list', 'price_change'] : ['price_list'];
    void approveSale.mutateAsync({ orderId: st.orderId, expectedVersion: st.tabVersion, kinds }).catch(() => undefined);
  }, [approveSale]);

  /** Start a fresh order — the current one stays open in the Orders panel. */
  const newOrder = useCallback(async () => {
    try { await flushCurrentOrder(); } catch (e: any) { toast.error(e?.response?.data?.message || e?.message); return; }
    flushQtyDrops();
    const parked = useCartStore.getState().lines.length > 0;
    approveParked();
    clearCart();
    orderSaveSig.current = '';
    setShowOrders(false);
    if (parked) toast.success(tx('Sale parked. Call it back from Orders.'));
  }, [flushCurrentOrder, approveParked, clearCart]);

  /** Resume an order from the panel into the cart and continue selling. */
  const openOrder = useCallback(async (id: string) => {
    if (useCartStore.getState().orderId === id) { setShowOrders(false); return; }
    try {
      await flushCurrentOrder();
      const switchingSignature = orderSig(useCartStore.getState().lines);
      const view: any = await resumeOrderMut.mutateAsync(id);
      if (orderSig(useCartStore.getState().lines) !== switchingSignature) throw new Error(tx('The cart changed while opening the order. Your changes are preserved.'));
      const cartLines = (view.lines ?? []).map(serverLineToCart);
      flushQtyDrops();
      approveParked();
      clearCart();
      useCartStore.getState().load(cartLines, draftRestore(view));
      setOrderId(id);
      setTabVersion(view.version);
      orderSaveSig.current = orderSig(cartLines);
      useCartStore.setState({ approval: keptApproval(view.saleApproval, approvalKey(useCartStore.getState())) });
      parkedPrices.current = Object.fromEntries(cartLines.map((l: CartLine) => [l.lineId, Number(l.unitPrice)]));
      setShowOrders(false);
      setPhonePane('sale');
    } catch (e: any) {
      toast.error(e?.response?.data?.message || tx('Could not open order'));
    }
  }, [flushCurrentOrder, resumeOrderMut, approveParked, clearCart, setOrderId, setTabVersion]);

  /* ============== Removed lines: always recorded (R-series P0-5) ============== */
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

  const flushQtyDrops = useCallback((only?: string, approvedById?: string) => {
    const drops = qtyTracker.current.flush(useCartStore.getState().lines, only);
    if (drops.length) void sendLineVoid(drops.map((d) => ({ line: d.line, quantity: d.dropped })), 'Quantity reduced at the till', approvedById);
  }, [sendLineVoid]);

  const noteQtyEdit = useCallback((line: CartLine) => {
    qtyTracker.current.note(line);
    clearTimeout(qtyFlushTimer.current);
    // Where a manager is asked, it is recorded with the save they agreed to: they may still say no.
    if (removalsAsk && useCartStore.getState().orderId && !serverUnreachable()) return;
    qtyFlushTimer.current = setTimeout(() => flushQtyDrops(), 1500);
  }, [flushQtyDrops, removalsAsk]);

  /** The cart was sold or replaced: nothing pending was "removed". */
  const forgetQtyEdits = useCallback(() => {
    clearTimeout(qtyFlushTimer.current);
    qtyTracker.current.forget();
  }, []);
  useEffect(() => () => { clearTimeout(qtyFlushTimer.current); }, []);

  /* ============== Manager override helper ============== */
  const requestOverride = useCallback((kind: OverrideKind, title?: string, details?: string[],
    more: OverrideMore = {}): Promise<OverrideResult | null> => {
    return new Promise<OverrideResult | null>((resolve) => {
      setOverrideKind(kind);
      setOverrideTitle(title);
      setOverrideDetails(details);
      setOverrideMore(more);
      setOverrideResolver(() => resolve);
    });
  }, []);

  askedForRemovals.current = async (id, send) => {
    if (!removalsAsk) return { saved: await send() };
    let by = removalApproval.current?.orderId === id ? removalApproval.current.by : undefined;
    removalApproval.current = null;
    let saved: any;
    try {
      saved = await send(by);
    } catch (e) {
      if (!removalRefused(e)) throw e;
      by = await requestOverride('void', tx('Manager approval: items taken off this sale')) ?? undefined;
      if (!by) {
        const view: any = await resumeOrderMut.mutateAsync(id);
        qtyTracker.current.forget();
        if (useCartStore.getState().orderId === id) {
          useCartStore.setState((st) => ({ lines: putBack(st.lines, (view?.lines ?? []).map(serverLineToCart)) }));
          if (typeof view?.version === 'number') setTabVersion(view.version);
        }
        toast.info(tx('Manager approval cancelled — the item is still on the order'));
        return null;
      }
      saved = await send(by);
    }
    flushQtyDrops(undefined, by?.managerId);
    return { saved };
  };

  const onOverrideVerified = (result: OverrideResult | null) => {
    if (overrideResolver) overrideResolver(result);
    setOverrideKind(null);
    setOverrideTitle(undefined);
    setOverrideDetails(undefined);
    setOverrideMore({});
    setOverrideResolver(null);
  };

  /**
   * Take a line (or `quantity` of it) off the sale with the cashier's reason. A line the server order already holds
   * as an item goes through the audited order-item void route (manager approval when the server asks); anything else
   * — an unsaved line, or no connection — is recorded through POST /pos/line-voids (a sync op offline).
   */
  const removeWithAudit = useCallback(async (line: CartLine, reason: string, kind: 'void' | 'delete') => {
    if (!removalsAsk) flushQtyDrops(line.lineId);
    const st = useCartStore.getState();
    const current = st.lines.find((l) => l.lineId === line.lineId) ?? line;
    const serverItemId = st.serverLineIds[line.lineId];
    let approvedById: string | undefined;
    let approvedBy: OverrideResult | undefined;
    if (removalsAsk) {
      const approval = await requestOverride('void', undefined, [`${Number(current.quantity) || 0} × ${current.name}`], { tillChecks: ['void'] });
      if (!approval) { toast.error(tx('Manager approval cancelled — the item is still on the order')); return; }
      approvedById = approval.managerId;
      // Checked by the till itself there is no PIN to send: once connected, the save asks for it.
      if (approval.pin) approvedBy = approval;
      flushQtyDrops(line.lineId, approvedById);
    }
    const done = kind === 'void' ? tx('Item voided — {{reason}}', { reason }) : tx('Item deleted — {{reason}}', { reason });
    if (serverItemId && st.orderId && !serverUnreachable()) {
      const targetOrderId = st.orderId;
      const send = (o?: { managerId: string; pin: string }) => voidItemMut.mutateAsync({
        orderId: targetOrderId, itemId: serverItemId, reason, overrideById: o?.managerId, overridePin: o?.pin,
      });
      try {
        let view: any;
        try {
          view = await send(approvedBy);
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
    const savedAs = useCartStore.getState().orderId;
    if (approvedBy && savedAs) removalApproval.current = { orderId: savedAs, by: approvedBy };
    removeLine(line.lineId);
    void sendLineVoid([{ line: current, quantity: Number(current.quantity) || 0 }], reason, approvedById);
    toast.success(done);
  }, [flushQtyDrops, voidItemMut, requestOverride, removeLine, setTabVersion, sendLineVoid, removalsAsk]);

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

  /* A product marked "Ask at the till which unit is sold": the window answers with how many go on the sale. One question
   * at a time, and a scan waits for its answer: a second one would take the place of the first, and its item be lost. */
  const [unitAsk, setUnitAsk] = useState<{ product: any; name: string; choices: UnitChoice[] } | null>(null);
  const unitResolver = useRef<((quantity: number | null) => void) | null>(null);
  const unitTurn = useRef<Promise<unknown>>(Promise.resolve());
  const askUnit = useCallback((ask: { product: any; name: string; choices: UnitChoice[] }): Promise<number | null> => {
    const answer = unitTurn.current.then(() => new Promise<number | null>((resolve) => { unitResolver.current = resolve; setUnitAsk(ask); }));
    unitTurn.current = answer;
    return answer;
  }, []);
  const closeUnitAsk = (quantity: number | null) => {
    setUnitAsk(null);
    unitResolver.current?.(quantity);
    unitResolver.current = null;
  };

  /** Put a resolved product on the sale: unit and variant pick, expiry rule, serial capture, then the line. */
  const addHit = useCallback(async (picked: ScanHit) => {
    if (locked) return;
    let hit = picked;
    const product = hit.productId && !hit.variantId && !hit.saysHowMany ? catalogueRef.current.get(hit.productId) : undefined;
    const choices = product?.askUnitAtTill ? unitChoices(product) : [];
    if (choices.length > 1) {
      const quantity = await askUnit({ product, name: hit.name, choices });
      if (!quantity) return;
      hit = { ...hit, quantity };
    }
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
  }, [locked, retail?.expiredStock, retail?.serialCapture, requestSerials, askUnit, addLine]);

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

  const resolveOfflineRef = useRef(resolveOffline);
  resolveOfflineRef.current = resolveOffline;
  const lookUp = useMemo(() => createScanLookup(async (code) => {
    const res = await api.get('/pos/lookup', { params: { sku: code } });
    const row = pickLookupRow(Array.isArray(res.data) ? res.data : [res.data], code);
    if (row) return lookupRowToHit(row);
    // Pack / case and variant barcodes on a server whose lookup does not search them yet.
    const r2 = await api.get('/pos/catalog/resolve-barcode', { params: { code } });
    return resolveBarcodeToHit(r2.data);
  }, (code) => resolveOfflineRef.current(code)), []);
  /** The scan the till is still waiting for, shown once it takes longer than a moment. */
  const [lookingUp, setLookingUp] = useState('');

  const processScan = useCallback(async (code: string) => {
    if (!code || locked) return;
    const waiting = setTimeout(() => setLookingUp(code), 300);
    const { hit, offline } = await lookUp(code, serverUnreachable())
      .finally(() => { clearTimeout(waiting); setLookingUp(''); });
    if (!hit) { notFound(code, offline); return; }
    // A code typed by hand stays in the box until it is found, so that a slip can be corrected.
    setSearch((prev) => (prev.trim() === code ? '' : prev));
    await addHit(hit);
  }, [locked, lookUp, notFound, addHit]);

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
    if (source === 'serial' && onlyReceiptOpen()) setLastCompleted(null);
    else if (source === 'serial' && blockingDialogOpen()) {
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

  /** One reader for the box and the page: a scan may begin before the cursor is back in the box. */
  const wedge = useMemo(() => new WedgeBuffer(scannerSettings.keyGapMs), [scannerSettings.keyGapMs]);
  const partOfCode = useCallback(() => {
    errorBeep();
    toast.warning(tx('Only part of the code was read. Scan again.'));
  }, []);

  /**
   * Enter in the search box. A scanner's burst (or a number typed by hand) is a code; a name picks the product when
   * just one has it, and shows the matches otherwise. A name used to be looked up as a code: "No product matches",
   * and the text was gone.
   */
  const onSearchKeyDown = useCallback((e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.ctrlKey || e.metaKey || e.altKey) { wedge.reset(); return; }
    if (e.key === 'Escape') {
      wedge.reset();
      setSearch('');
      setNameQuery('');
      return;
    }
    const burst = wedge.key(e.key, keyTime(e));
    if (e.key !== 'Enter' && !(e.key === 'Tab' && burst)) return;
    const value = e.currentTarget.value;
    const dropText = () => {
      setSearch((prev) => (prev.startsWith(value) ? prev.slice(value.length) : prev));
      setNameQuery('');
    };
    if (wedge.takeCut()) { e.preventDefault(); dropText(); partOfCode(); return; }
    if (!value.trim() && !burst) return;
    e.preventDefault();
    if (burst) { dropText(); onDeviceScan(codeInBox(value, burst), 'keyboard'); return; }
    const text = value.trim();
    if (!/^\d+$/.test(text) && !isProductCode(allProducts as any[], text)) {
      const named = matchNames(tileProducts as any[], text);
      if (named.length === 1) { dropText(); onPickProduct(gridItem(named[0])); return; }
      if (named.length > 1) { setActiveCategory(null); setNameQuery(text); return; }
    }
    onDeviceScan(text, 'search');
  }, [wedge, onDeviceScan, partOfCode, allProducts, tileProducts, onPickProduct]);

  /**
   * Put the cursor back in the search box (scanner + typing target) unless a dialog or another field has it. Text left
   * from a name search is selected: the next scan or name replaces it instead of being added to it.
   */
  const focusSearch = useCallback(() => {
    setTimeout(() => {
      if (document.querySelector('[role="dialog"], [role="alertdialog"], [role="menu"]')) return;
      const a = document.activeElement;
      const box = searchRef.current;
      if (!box || a === box || (a && a !== document.body && isField(a))) return;
      box.focus({ preventScroll: true });
      box.select();
    }, 60);
  }, []);

  // Global keyboard-wedge capture + the "/" hotkey. Ignored while a dialog or another field has focus.
  useEffect(() => {
    if (locked) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.ctrlKey || e.metaKey || e.altKey) { wedge.reset(); return; }
      const target = e.target as Element | null;
      const box = searchRef.current;
      // Scanner menu open: a fast burst anywhere but a field of the menu is a test scan.
      if (scannerMenuOpenRef.current && !blockingDialogOpen()) {
        if (isField(target)) { wedge.reset(); return; }
        const code = wedge.key(e.key, keyTime(e));
        if (code) { e.preventDefault(); onDeviceScan(code, 'keyboard'); }
        return;
      }
      if (blockingDialogOpen()) return; // read below, before the window gets the key
      if (target === box) return; // the box handles its own keys
      if (scanTargetBlocked(target, box)) { wedge.reset(); return; }
      if (e.key === '/' && !wedge.collecting) { e.preventDefault(); box?.focus(); return; }
      const code = wedge.key(e.key, keyTime(e));
      if (code) { e.preventDefault(); onDeviceScan(code, 'keyboard'); return; }
      if (wedge.takeCut()) { e.preventDefault(); partOfCode(); }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [locked, onDeviceScan, wedge, partOfCode]);

  /* A scan while a window is open. A field of that window takes it (gift card, serial number). Otherwise the receipt of
   * the sale just finished gives way to the next customer's first item, and any other window says that the scan was not
   * taken. It is read before the window gets the key: the scanner's Enter pressed whatever button had the focus. */
  useEffect(() => {
    if (locked) return;
    const inFront = new WedgeBuffer(scannerSettings.keyGapMs);
    const onKey = (e: KeyboardEvent) => {
      if (e.ctrlKey || e.metaKey || e.altKey || !blockingDialogOpen()) { inFront.reset(); return; }
      const at = keyTime(e);
      wedge.skip(e.key, at);
      if (isField(e.target as Element | null)) { inFront.reset(); return; }
      const code = inFront.key(e.key, at);
      if (!code) return;
      e.preventDefault();
      e.stopPropagation();
      if (onlyReceiptOpen()) {
        setLastCompleted(null);
        onDeviceScan(code, 'keyboard');
        return;
      }
      errorBeep();
      toast.warning(tx('Scan ignored: close the open window first, then scan again.'));
    };
    window.addEventListener('keydown', onKey, true);
    return () => window.removeEventListener('keydown', onKey, true);
  }, [locked, onDeviceScan, wedge, scannerSettings.keyGapMs]);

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
  const onLineDiscount = (line: CartLine) => setLineForDiscount(atChargedPrice(line));
  const onLineDiscountApply = (lineId: string, amount: number, type?: DiscountType, reason?: string) => {
    setDiscount(lineId, amount, type, reason);
    toast.success(type === 'fixed_amount' ? tx('Line discount {{v1}} applied', { v1: fmt(amount) }) : tx('Line discount {{amount}}% applied', { amount }));
  };
  const [noteLine, setNoteLine] = useState<CartLine | null>(null);

  /* ============== Price override (capability priceOverride) ============== */
  const [priceLine, setPriceLine] = useState<CartLine | null>(null);
  const onPriceOverrideApply = (lineId: string, price: number, reason: string) => {
    useCartStore.getState().patchLine(lineId, { unitPrice: price, overridePrice: price, priceOverrideReason: reason });
    setPriceLine(null);
    toast.success(tx('Price changed to {{v1}}', { v1: fmt(price) }));
  };

  /* ============== Order-level discount ============== */
  /** The discount as it was before the one being entered: put back when no reason is given for the new one. */
  const discountBefore = useRef<Partial<ReturnType<typeof useCartStore.getState>> | null>(null);
  const onApplyOrderDiscount = (percent: number) => { onApplyOrderDiscountEx(percent, 'percentage'); };
  const onApplyOrderDiscountEx = (amount: number, type: DiscountType) => {
    const st = useCartStore.getState();
    discountBefore.current = {
      transactionDiscountPercent: st.transactionDiscountPercent, transactionDiscountType: st.transactionDiscountType,
      transactionDiscountAmount: st.transactionDiscountAmount, transactionDiscountReason: st.transactionDiscountReason,
    };
    setTransactionDiscount(amount, type);
    if (amount > 0) setShowDiscountReason(true);
  };
  /** The reason was asked for on the way to payment: go on to it once given. */
  const payAfterReason = useRef(false);
  const onDiscountReason = (reason: string) => {
    discountBefore.current = null;
    useCartStore.setState({ transactionDiscountReason: reason });
    if (payAfterReason.current) {
      payAfterReason.current = false;
      setTimeout(() => { void onChargeRef.current(); }, 50);
      return;
    }
    const st = useCartStore.getState();
    toast.success(st.transactionDiscountType === 'fixed_amount'
      ? tx('{{v1}} discount applied', { v1: fmt(st.transactionDiscountAmount) })
      : tx('{{amount}}% discount applied', { amount: st.transactionDiscountPercent }));
  };
  /** The reason window was closed: the server settles no discount without a reason, so it does not stay on the sale. */
  const onDiscountReasonClosed = () => {
    setShowDiscountReason(false);
    payAfterReason.current = false;
    const before = discountBefore.current;
    discountBefore.current = null;
    if (!before) return;
    useCartStore.setState(before);
    toast.info(tx('The discount was not applied: it needs a reason.'));
  };

  /* ============== Charge (payment) ============== */
  /** A manager's approval of this cart (price list, discounts, changed and low prices), asked once on the way to payment. */
  const approval = useCartStore((s) => s.approval);
  // Another person signs in on the till: what a manager approved for the one before does not carry over, unless the
  // server keeps it with the sale.
  useEffect(() => {
    const given = useCartStore.getState().approval;
    if (given && !given.kept) useCartStore.setState({ approval: undefined });
  }, [posUser?.userId]);
  const mayChangePrice = tillUserCan('pos:price_override');
  /** The chosen price list is one for a manager: said from the moment it is chosen, not only at the payment. */
  const listForManager = chosenListId != null && !mayChangePrice && judged.current.priceList?.needsApproval === true;
  const [payPending, setPayPending] = useState(false);

  /** Resolves true once every scan is in the cart and the server has priced it; false when that took too long. */
  const cartPriced = useCallback(async (): Promise<boolean> => {
    const until = Date.now() + PRICE_WAIT_MS;
    let asked = 0;
    for (;;) {
      // No connection: the device prices the cart, the sale is queued and the server prices it again on replay.
      if (serverUnreachable()) {
        if (scanQueue.size === 0 && offlineRef.current.till !== undefined) return true;
        if (Date.now() > until) return false;
        await new Promise((r) => setTimeout(r, 50));
        continue;
      }
      const q = quoteRef.current;
      if (scanQueue.size === 0 && !q.isFetching) {
        if (q.data) return true;
        if (q.isError && asked++ < 2) void q.refetch();
        else if (q.isError) return false;
      }
      if (Date.now() > until) return false;
      await new Promise((r) => setTimeout(r, 50));
    }
  }, [scanQueue]);

  /** What a manager has to approve about the cart as it was last priced. */
  const needed = (cart: readonly CartLine[]) => approvalsNeeded({
    lines: cart, authority: judged.current.authority, priceList: judged.current.priceList, mayChangePrice,
  });

  /**
   * ADR-S113: the server keeps the approval of a sale on a chosen price list, so that the sale can be parked, or paid by a
   * colleague, without a second PIN. From then on the till holds no PIN for it. When this does not get through, the PIN
   * goes with the payment as for any other sale.
   */
  const keepWithSale = async (given: SaleApproval) => {
    try {
      await flushCurrentOrder();
      const st = useCartStore.getState();
      if (!st.orderId || st.tabVersion == null || st.approval !== given || approvalKey(st) !== given.key) return;
      await approveSale.mutateAsync({
        orderId: st.orderId, expectedVersion: st.tabVersion, kinds: given.kinds, reason: given.belowCostReason, managerId: given.managerId, pin: given.pin,
      });
      if (useCartStore.getState().approval === given) useCartStore.setState({ approval: { ...given, pin: undefined, kept: true } });
    } catch { /* see above */ }
  };

  /**
   * One question for everything `kinds` names; a changed price is shown as it was and as it is now, a line that is too
   * cheap with what it brings in (never what it costs). `refusal`: what the server said to the payment, which names the
   * items when the quote did not. The approval that was given, or null.
   */
  const askApproval = async (kinds: ApprovalKind[], refusal = ''): Promise<SaleApproval | null> => {
    const { authority, priceList, baseLines: priced } = judged.current;
    const { lines: cart, transactionDiscountReason: saleReason } = useCartStore.getState();
    const given = {
      percent: Math.round(Number(authority?.maxDiscountPercent ?? 0) * 100) / 100, amount: fmt(authority?.discountAmount ?? 0),
    };
    const tooLow = kinds.includes('below_cost'), onChosenList = kinds.includes('price_list');
    const below = tooLow ? lowLines(authority) : lowLines();
    const low = tooLow ? lowPrice(authority, refusal) : undefined;
    const title = low ? lowPriceTitle(low)
      : onChosenList ? tx('Manager approval: price list')
      : !kinds.includes('discount') ? tx('Manager approval: changed price')
      : kinds.includes('price_change') ? tx('Manager approval: changed price and {{percent}}% discount, {{amount}} in all', given)
        : tx('Manager approval: {{percent}}% discount, {{amount}} in all', given);
    const key = approvalKey(useCartStore.getState());
    // A changed line holds the new price only; the one before it comes with the quote.
    const rows = cart.flatMap((l, i) => {
      const before = priced?.length === cart.length ? priced[i].originalUnitPrice : null;
      const changed = l.overridePrice == null ? [] : [`${l.name}: ${before == null ? '' : `${fmt(before)} → `}${fmt(l.overridePrice)}`];
      return below.has(i) ? [lowPriceRow(l, pricedRef.current, fmt, below.get(i)), ...changed] : changed;
    });
    if ((tooLow || onChosenList) && kinds.includes('discount')) rows.push(tx('{{percent}}% discount, {{amount}} in all', given));
    if (onChosenList) {
      rows.unshift(tx('{{list}} for {{customer}}: {{total}}', {
        list: priceList?.name ?? tx('Price list'), customer: customer?.name ?? tx('Walk-in'), total: fmt(pricedRef.current.total),
      }));
    }
    const named = tooLow && !below.size ? namedIn(refusal) : '';
    if (named) rows.unshift(named);
    const result = await requestOverride(kinds[0], title, rows, {
      alsoKinds: kinds.slice(1), low, tillChecks: kinds,
      initialReason: tooLow ? givenReason(cart, [...below.keys()], saleReason) : undefined,
    });
    if (!result) return null;
    const answer: SaleApproval = {
      key, managerId: result.managerId, managerName: result.managerName, pin: result.pin || undefined, kinds, belowCostReason: result.reason,
      approvedAt: new Date().toISOString(),
    };
    useCartStore.setState({ approval: answer });
    if (answer.pin && useCartStore.getState().pricelistId && !refusal) void keepWithSale(answer);
    return answer;
  };

  /**
   * Whether the sale may go to payment on its price list, with what a manager has to approve; asks for that. Null when it
   * may, else what to say. Asked again when a till without a connection keeps the sale: nobody can be asked after that,
   * and the customer may have been picked in the payment window.
   */
  const notPayable = async (): Promise<{ text: string; noList?: boolean } | null> => {
    const st = useCartStore.getState();
    const online = !serverUnreachable(), { till } = offlineRef.current;
    const kinds = needed(st.lines), ask = kinds.length > 0 && !approved(st.approval, approvalKey(st), kinds, online);
    // Without a connection the till prices the chosen list and checks the manager's PIN by itself, once it has synced
    // both. A browser that is not registered as a till has neither: there a changed price or a discount passes as ever.
    const priceable = !!quoteRef.current.data || canPriceOn({ priceLists: till?.priceLists ?? [], currency: orgCur(), today: localDay() }, st.pricelistId);
    if (!online && st.pricelistId && (!priceable || (!till && ask && kinds.includes('price_list')))) {
      return { text: tx('Without a connection this till cannot sell on the chosen price list. Choose the usual one, or wait for the connection.'), noList: true };
    }
    if (ask && (online || till) && !(await askApproval(kinds))) return { text: tx('This sale needs a manager\'s approval before payment.') };
    return null;
  };

  const charging = useRef(false);
  const onCharge = async () => {
    if (charging.current || locked) return;
    if (useCartStore.getState().operationPending) { toast.error(tx('Resolve the pending payment before charging again')); return; }
    if (othersShift) { toast.error(othersShiftText, { duration: 8000 }); return; }
    if (scanQueue.size === 0 && !cartReadyToCommit(useCartStore.getState().lines)) return;
    charging.current = true;
    try {
      const slow = setTimeout(() => setPayPending(true), 250);
      const ready = await cartPriced().finally(() => { clearTimeout(slow); setPayPending(false); });
      if (!ready) {
        const refusal = apiErrorMessage(quoteRef.current.error, '');
        toast.error(refusal || tx('The server has not answered with a price yet. Try again.'));
        return;
      }
      const cart = useCartStore.getState().lines;
      if (!cartReadyToCommit(cart)) return;
      const st = useCartStore.getState();
      if (reasonMissing({
        lines: cart, reason: st.transactionDiscountReason,
        orderDiscount: st.transactionDiscountType === 'fixed_amount' ? st.transactionDiscountAmount : st.transactionDiscountPercent,
      })) { payAfterReason.current = true; setShowDiscountReason(true); return; }
      const no = await notPayable();
      if (no) {
        if (no.noList) toast.error(no.text, { duration: 8000 });
        else toast.info(no.text);
        return;
      }
      setShowPayment(true);
    } finally {
      charging.current = false;
    }
  };

  /* Credit / charge-to-account sale: the same settle, in credit mode. Goes
   * through onSettle so it reuses whichever server path already owns this cart
   * instead of creating a second Order of its own. */
  const onCreditSale = async () => {
    if (!customer?.id) { toast.error(tx('Select a customer to charge on account')); return; }
    if (!cartReadyToCommit(lines)) return;
    const refused = serverUnreachable() ? creditProblem(creditInfo, total, fmt) : null;
    if (refused) { toast.error(refused); return; }
    await onSettle({ tenders: [], transactionDiscountPercent: 0, settleMode: 'credit' });
  };

  /* Customer display: show "paid / change" after a settle until the next sale starts. */
  const [displayPaid, setDisplayPaid] = useState<{ invoiceNumber?: string; total: number; tendered: number; change: number; changeText?: string } | null>(null);

  /** A business refusal of the first attempt (4xx, not "still in progress") committed nothing: release the cart and its key. */
  const releaseAfterRefusal = async (e: any) => {
    const status = Number(e?.response?.status ?? 0);
    // "Nothing was booked", said by the server itself, counts for a conflict too; without it a conflict leaves that open.
    if (e?.response?.data?.safeToRetry !== true && (status < 400 || status >= 500 || status === 409 || status === 408)) return;
    const key = useCartStore.getState().idempotencyKey;
    await removePending(key).catch(() => undefined);
    if (useCartStore.getState().idempotencyKey === key) useCartStore.setState({ operationPending: false, idempotencyKey: newKey() });
  };

  /**
   * POS readiness W2b — the settle was refused because the order or its price moved (another till edited it, a price
   * changed). Nothing was committed: free the payment, close the dialog, read the order again and let the cashier
   * check the new total and charge again. Before, the till showed the bare refusal and kept the old cart.
   * `priceMoved`: the saved order still has the old price; it is saved once more, which prices it as of now.
   */
  const recoverStaleSettle = async (id: string, priceMoved: boolean) => {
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
      orderSaveSig.current = priceMoved ? '' : orderSig(cartLines);
      useCartStore.setState({ approval: priceMoved ? undefined : keptApproval(view.saleApproval, approvalKey(useCartStore.getState())) });
      void saleQuote.refetch();
      toast.warning(tx('This order changed on another terminal or its price moved. It was reloaded — check the total and charge again.'));
    } catch {
      toast.error(tx('Could not re-read this order. Your cart is preserved — try again.'));
    }
  };

  /** The payment was refused because the chosen list is gone: the sale has its normal prices again, and is paid at the new total. */
  const listGone = (e: any): boolean => {
    if (useCartStore.getState().pricelistId == null || !listRefused(e?.response?.status, apiErrorMessage(e, ''))) return false;
    setShowPayment(false);
    giveUpList();
    return true;
  };

  const onSettle = async (input: { tenders: PaymentTender[]; transactionDiscountPercent: number; amountTendered?: number; change?: ChangeLegInput[]; changeValue?: number; changeGiven?: number; overrideById?: string; overridePin?: string; belowCostReason?: string; _approvedKind?: ApprovalKind; settleMode?: SettleMode }) => {
    if (useCartStore.getState().operationPending) throw stillConfirming(); // never paid twice
    if (!(await cartPriced())) throw new Error(tx('The server has not answered with a price yet. Try again.'));
    // The connection may have gone while the payment window was open: the total agreed with the customer stands or is said to have moved.
    if (Number(serverUnreachable() ? offlineRef.current.total : quoteRef.current.data?.total) !== Number(total)) {
      throw new Error(tx('The total changed. Check the amount and settle again.'));
    }
    // The order this cart is being opened as: the sale settles it, never a second one next to it.
    if (createInFlight.current) await createInFlight.current;
    /** The manager who approved this very cart, with their PIN. */
    const manager = () => (input.overrideById
      ? { overrideById: input.overrideById, overridePin: input.overridePin, belowCostReason: input.belowCostReason, _approvedKind: input._approvedKind }
      : approvalFor(useCartStore.getState().approval, approvalKey(useCartStore.getState())));
    /** The approval as this payment carries it. A sale the till keeps for later says who gave it, and never the PIN (ADR-S113). */
    const approvedBy = () => (serverUnreachable() && offlineRef.current.till
      ? { tillApproval: tillApprovalFor(useCartStore.getState().approval, approvalKey(useCartStore.getState())) }
      : { ...manager() });
    const isCredit = input.settleMode === 'credit';
    /** The amount this bill is invoiced at: its cash total once cash is among the tenders. */
    const billed = isCredit ? total : dueFor(input.tenders, total, cashTotal, cashRule);
    /* Credit collects nothing — say who owes what instead of announcing change. */
    const settledToast = () => tx('Charged {{v1}} to {{who}} — due later', { v1: fmt(total), who: customer?.name ?? tx('account') });
    const effectiveTxPct = transactionDiscountType === 'fixed_amount' && transactionDiscountAmount > 0
      ? (priced.subtotal > 0 ? Math.min(100, (transactionDiscountAmount / priced.subtotal) * 100) : 0)
      : transactionDiscountPercent;
    const saleLines = cartToReceiptLines(lines.map(atChargedPrice));
    /** What was handed over and given back, as this till knows it. */
    const paid = billPaid(input, billed);

    const finishSale = (res: any) => {
      toast.success(isCredit
        ? settledToast()
        : Number(res.change ?? 0) > 0 || res.changeLines?.length
          ? tx('Sale {{invoiceNumber}} settled — change {{v2}}', { invoiceNumber: res.invoiceNumber, v2: changeText(res, fmt) })
          : tx('Sale {{invoiceNumber}} settled', { invoiceNumber: res.invoiceNumber }));
      setLastCompleted({
        lines: saleLines, total: billed, invoiceNumber: res.invoiceNumber, invoiceId: res.invoiceId,
        receiptHtml: res.receiptHtml, discountPercent: transactionDiscountPercent, discountAmount: priced.discount,
        customerName: customer?.name, customerId: customer?.id,
        fiscal: res.fiscal ?? (res.fdn || res.qrCode ? { fdn: res.fdn, verificationCode: res.verificationCode, qrCode: res.qrCode } : null),
      });
      if (!isCredit) {
        setDisplayPaid({
          invoiceNumber: res.invoiceNumber, total: billed, tendered: paid.tendered, change: Number(res.change ?? 0),
          changeText: res.changeLines?.length ? changeText(res, fmt) : undefined,
        });
      }
      if (retail?.autoPrintReceipt && res.invoiceId) void autoPrint(res.invoiceId, res.receiptHtml);
      forgetQtyEdits();
      clearCart();
      setCustomer(null);
      setShowPayment(false);
      refetchSession();
    };
    /* The payment is on this device: recorded as a sync op while offline (ADR-S083 O2, with a provisional number the
     * final one replaces once it syncs), or sent without an answer: then it goes out again under the same key, never
     * charged twice. The sale is done at the till: print its receipt and serve the next customer. */
    const finishOfflineSale = (kept: unknown) => {
      const number = isRecordedOffline(kept) ? kept.op.provisionalNumber : undefined;
      useCartStore.setState({ operationPending: false });
      if (number) toast.warning(tx('Recorded offline as {{n}} — it posts as soon as the connection returns. Do not ring it again.', { n: number }));
      else toast.warning(tx('Saved offline — it is sent as soon as the connection returns. Do not ring it again.'));
      setLastCompleted({
        lines: saleLines, total: billed, invoiceNumber: number,
        discountPercent: transactionDiscountPercent, discountAmount: priced.discount, customerName: customer?.name,
        tax: priced.tax, rounding: billed - total, info: offlineReceiptInfo(number, posUser?.firstName),
        paid: isCredit ? onAccount(billed) : paid,
      });
      if (!isCredit) setDisplayPaid({ invoiceNumber: number, total: billed, tendered: paid.tendered, change: paid.change, changeText: paid.changeText });
      forgetQtyEdits();
      clearCart();
      setCustomer(null);
      setShowPayment(false);
    };
    const retryWithApproval = async (msg: string): Promise<boolean> => {
      const needs = needed(useCartStore.getState().lines);
      const kind = input.overrideById ? null : approvalAsked(msg, needs);
      if (!kind) return false;
      // The answer replaces the one given before, so it covers all the sale needs (a cost may have moved since it was priced).
      const given = await askApproval(approvalsAfterRefusal(kind, needs), msg);
      if (!given) return false;
      await onSettle({
        ...input, overrideById: given.managerId, overridePin: given.pin, belowCostReason: given.belowCostReason, _approvedKind: given.kinds[0],
      });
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
          ...manager(),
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
        if (keptOnDevice(e)) { finishOfflineSale(e); return; }
        if (saved && isStaleOrderError(e)) { await recoverStaleSettle(activeOrderId, isPriceMovedError(e)); return; }
        if (!shouldFallbackToCheckout(e)) {
          await releaseAfterRefusal(e);
          if (useCartStore.getState().operationPending) throw stillConfirming();
          if (isClosedOrderError(e) && await recoverClosedOrder(activeOrderId)) { setShowPayment(false); return; }
          if (listGone(e)) return;
          const msg = e?.response?.data?.message || e?.message || tx('Settle failed');
          if (await retryWithApproval(msg)) return;
          toast.error(msg);
          throw e;
        }
        // The order could not be saved, or has no offline form: this payment was not sent, the cart sells through checkout.
      }
    }

    const no = serverUnreachable() ? await notPayable() : null;
    if (no) throw new Error(no.text);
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
      ...approvedBy(),
      cashSessionId: session?.id,
      partnerId: customer?.id,
      ...(chosenListId ? { pricelistId: chosenListId } : {}),
      orderType: 'takeaway' as const,
      settleMode: input.settleMode,
      ...(activeOrderId ? { replacesOrderId: activeOrderId } : {}),
    };
    try {
      const res = await checkout.mutateAsync({ ...payload, _idemKey: useCartStore.getState().idempotencyKey } as any);
      finishSale(res);
    } catch (e: any) {
      if (keptOnDevice(e)) { finishOfflineSale(e); return; }
      await releaseAfterRefusal(e);
      if (useCartStore.getState().operationPending) throw stillConfirming();
      if (listGone(e)) return;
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
      ? {
          lines: [], transactionDiscountPercent: 0, total: displayPaid.total, tendered: displayPaid.tendered, change: displayPaid.change,
          changeText: displayPaid.changeText, lastInvoiceNumber: displayPaid.invoiceNumber, lastTotal: displayPaid.total, status: 'paid',
        }
      : { lines: lines.map(atChargedPrice), transactionDiscountPercent, total, tendered: 0, change: 0, status: lines.length === 0 ? 'idle' : 'building' };
    try { localStorage.setItem('pos-display-cart', JSON.stringify({ ...snap, shop: true })); } catch { /* noop */ }
  }, [lines, priced, atChargedPrice, transactionDiscountPercent, total, displayPaid]);

  /* Any dialog closing hands the keyboard back to the search box (scanner target). */
  const anyDialog = showPayment || showCustomer || showDiscount || !!lineForDiscount || !!voidLine || showCancelOrder
    || !!overrideKind || showPinConfirm || showDiscountReason || showOpenShift || showCloseShift || !!lastCompleted
    || !!showReprint || showHandover || !!variantProduct || showCustomerProfile || !!serialRequest || !!priceLine
    || !!noteLine || showReturns;
  useEffect(() => { if (!anyDialog) focusSearch(); }, [anyDialog, focusSearch]);

  /* ============== Keyboard shortcuts ==============
   * F2 = Pay, also while the cursor is in the search box, where it nearly always is; not behind an open window.
   * Escape belongs to the window in front (each closes itself) and to the search box (it empties it). */
  const onChargeRef = useRef(onCharge);
  onChargeRef.current = onCharge;
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'F2') return;
      e.preventDefault();
      if (openWindows().length === 0) void onChargeRef.current();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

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

  // The cart stays with its cashier and is there again after the next PIN; an order that was saved is under Orders too.
  const lockTill = () => {
    for (const close of [setShowCustomer, setShowDiscount, setShowOrders, setShowReturns, setShowPinConfirm, setShowCustomerProfile,
      setShowNoSale, setShowCashIn, setShowCashOut, setShowGiftCard, setShowNoReceiptReturn, setShowCancelOrder]) close(false);
    for (const close of [setLineForDiscount, setVoidLine, setNoteLine, setPriceLine, setVariantProduct, setShowReprint]) close(null);
    logoffPosSession();
    toast.info(tx('The till was locked because nobody used it. Enter your PIN: your sale is still here.'));
  };
  useIdleLock(retail?.idleLockMinutes, !posUser || payPending || showPayment || !!overrideKind || showCloseShift || showHandover, lockTill);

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
    { key: 'cash-in', row: 'cash', icon: Plus, label: tx('Cash In'), title: tx('Put cash into the drawer'), onClick: () => setShowCashIn(true) },
    { key: 'cash-out', row: 'cash', icon: Minus, label: tx('Cash Out'), title: tx('Take cash out of the drawer'), onClick: () => setShowCashOut(true) },
    { key: 'no-sale', row: 'cash', icon: Banknote, label: tx('No sale'), title: tx('No sale (open drawer)'), onClick: () => setShowNoSale(true) },
    ...tillCash.actions,
    ...(canCheckout ? [{ key: 'gift-card', row: 'sale' as const, icon: Ticket, label: tx('Gift card'), disabled: offlineNow,
      title: offlineNow ? tx('Gift cards need a connection to the server.') : tx('Gift card'),
      onClick: () => setShowGiftCard(true) }] : []),
    // Taking goods back needs the right to refund: a cashier without it is told whom to ask, not left to look for it.
    { key: 'returns', row: 'returns', icon: Undo2, label: tx('Return (with receipt)'), disabled: offlineNow,
      title: offlineNow ? tx('Returns need a connection to the server.') : tx('Return on a receipt'),
      onClick: () => {
        if (canRefund) setShowReturns(true);
        else toast.info(tx('Returns are taken by a supervisor. Ask one to sign in on this till with their PIN.'), { duration: 8000 });
      } },
    ...(canRefund && noReceiptRefundOptions(retail?.noReceiptReturns).length > 0
      ? [{ key: 'no-receipt-return', row: 'returns' as const, icon: Undo2, label: tx('Return (no receipt)'), disabled: offlineNow,
        title: offlineNow ? tx('Returns without a receipt need a connection to the server.') : tx('Return without a receipt'),
        onClick: () => setShowNoReceiptReturn(true) }] : []),
    { key: 'customer-screen', row: 'till', icon: MonitorSmartphone, label: tx('Customer screen'),
      title: tx('Opens in a window of its own: move it to the monitor that faces the customer.'),
      onClick: () => { window.open('/pos/display', 'pos-customer-screen', 'popup,width=1024,height=600'); } },
  ] : [];

  return (
    <div className={'pos-shell-pro pos-shell-retail' + (fullscreen ? ' dark-mode' : '')}>
      <PendingSaleRecovery onRecovered={(sale) => {
        // W2b: a payment confirmed after a reload opens its receipt (and prints it when auto-print is on).
        setShowPayment(false);
        setCustomer(null);
        setLastCompleted({ lines: [], total: 0, discountPercent: 0, discountAmount: 0, ...sale });
        if (retail?.autoPrintReceipt && sale.invoiceId) void autoPrint(sale.invoiceId, sale.receiptHtml);
        refetchSession();
      }} onSetAside={() => { setShowPayment(false); setCustomer(null); refetchSession(); }} />
      {showCamera && <CameraScanPanel onCode={onCameraCode} onClose={closeCamera} />}
      {showPosLogin && !posUser ? (
        <PosLoginScreen
          onLoggedIn={() => { setShowPosLogin(false); refetchSession(); }}
          onBeforeSubmit={enterFullscreen}
          onExit={() => {
            setFullscreen(false);
            document.exitFullscreen?.().catch(() => {});
            navigate('/');
          }}
        />
      ) : null}

      <Topbar
        search={search}
        onSearch={searchItems}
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
        shiftPending={sessionLoading || sessionFetching}
        fullscreen={fullscreen}
        onToggleFullscreen={() => {
          const next = !fullscreen;
          setFullscreen(next);
          try { if (next) document.documentElement.requestFullscreen?.(); else document.exitFullscreen?.(); } catch { /* noop */ }
        }}
        onLogout={logout}
        onUserChanged={handleUserChanged}
        onOpenOrders={() => setShowOrders(true)}
        ordersCount={ordersCount}
        till={tillPill}
        rightExtras={(
          <>
            <PosLogoffButton onLoggedOff={() => { setShowPosLogin(true); refetchSession(); }} />
            <OfflineIndicator />
            <DeviceSyncBadge />
          </>
        )}
      />

      {othersShift ? (
        <div className="flex flex-wrap items-center gap-3 border-b border-amber-300 bg-amber-50 px-4 py-2 text-sm font-semibold text-amber-900" role="status" data-testid="others-shift">
          <LockIcon className="h-4 w-4 shrink-0" />
          <span className="min-w-0 flex-1">{othersShiftText}</span>
          {myTill ? (
            <button type="button" className={othersShiftBtn} onClick={() => joinTill(myTill.cashRegisterId)}>
              {tx('Go to my shift on {{till}}', { till: myTill.cashRegister.name || myTill.cashRegister.code })}
            </button>
          ) : tillUserCan('cash_session:open') ? (
            <button type="button" className={othersShiftBtn} onClick={() => setShowOpenShift(true)}>{tx('Open my shift on another till')}</button>
          ) : null}
          {tillUserCan('pos:close_session') ? (
            <button type="button" className={othersShiftBtn} onClick={() => setShowHandover(true)}>{tx('Take over this till')}</button>
          ) : null}
        </div>
      ) : null}

      {locked || showOrders ? null : (
        <div className="pos-phone-tabs">
          <button type="button" aria-pressed={phonePane === 'products'} onClick={() => setPhonePane('products')}>{tx('Products')}</button>
          <button type="button" aria-pressed={phonePane === 'sale'} onClick={() => setPhonePane('sale')}>
            {itemsOnSale === 1 ? tx('1 item') : tx('{{n}} items', { n: itemsOnSale })} · {fmt(total)}
          </button>
        </div>
      )}

      <div className={'pos-body-pro' + (locked || phonePane === 'products' ? ' phone-products' : ' phone-sale')}>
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
              : tx('Or pick the till you are working with:')}
              usable={posSettings?.sharedDrawer === false && tillUserCan('cash_session:open')
                ? (t) => t.userId === posUser?.userId : undefined} />
          </div>
        ) : showOrders ? (
          <div className="pos-menus-pro">
            <OrdersListPanel
              retail
              sessionId={session?.id}
              open={showOrders}
              activeOrderId={orderId}
              onOpenOrder={openOrder}
              onNewOrder={newOrder}
              onDeletedActive={() => { forgetQtyEdits(); clearCart(); orderSaveSig.current = ''; setCustomer(null); }}
              onClose={() => setShowOrders(false)}
            />
          </div>
        ) : (
          <>
            <div className="pos-menus-pro pos-menus-retail">
              {listButtons.length ? (
                <div className="pos-phone-lists"><PriceListSwitch tone="light" choices={listButtons} onChoose={choosePriceList} /></div>
              ) : null}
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
                <MenuGrid variant="retail" products={tiles as any} locked={locked} onPick={onPickProduct}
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
            onNote={setNoteLine}
            onLineDiscount={onLineDiscount}
            onPrintBill={() => {}}
            quote={cartQuote}
            payPending={payPending}
            lookingUp={lookingUp}
            shortOf={shortOf}
            unitsText={unitsText}
            canOverridePrice={caps.priceOverride}
            onPriceOverride={caps.priceOverride ? (line) => setPriceLine(atChargedPrice(line)) : undefined}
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
            onHandover={tillUserCan('pos:close_session') ? () => setShowHandover(true) : undefined}
            onCustomerProfile={() => setShowCustomerProfile(true)}
            moreActions={tillActions}
            priceLists={listButtons.length ? <PriceListSwitch tone="head" choices={listButtons} onChoose={choosePriceList} /> : undefined}
            priceListNote={listForManager
              ? <PriceListNote approved={approved(approval, approvalKey(useCartStore.getState()), ['price_list'], connected)} managerName={approval?.managerName} /> : undefined}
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
              ? () => requestOverride('no_sale', tx('Manager approval: open the drawer (no sale)'))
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
          <TillReturnsDialog open={showReturns} sessionId={session.id} onClose={() => setShowReturns(false)}
            onDone={() => { refetchSession(); void refetchStockLevels(); }} />
        </>
      ) : null}
      <ShiftOpenDialog open={showOpenShift} onClose={() => setShowOpenShift(false)} onOpened={() => refetchSession()} />
      <ShiftCloseDialog open={showCloseShift} session={session ?? null} onClose={() => setShowCloseShift(false)}
        onClosed={() => {
          refetchSession();
          // The day's reports for those who may read them; anyone else is done, and the till asks for the next PIN.
          if (tillUserCan('pos:reports')) setTimeout(() => navigate('/pos/reports'), 600);
          else logoffPosSession();
        }} />
      <CustomerDialog open={showCustomer} onClose={() => setShowCustomer(false)} current={customer} onClear={() => pickCustomer(null)}
        onPick={(c) => { pickCustomer(c); toast.success(tx('Customer: {{name}}', { name: c.name })); }} />
      <DiscountDialog key={'discount-' + showDiscount} open={showDiscount} initialPercent={transactionDiscountPercent}
        thresholdPercent={discountTier1} thresholdAmount={discountTier1Amount} subtotal={priced.subtotal}
        onClose={() => setShowDiscount(false)} onApply={onApplyOrderDiscount} onApplyEx={onApplyOrderDiscountEx} />
      {lineForDiscount ? (
        <LineDiscountDialog open={!!lineForDiscount} line={lineForDiscount} thresholdPercent={discountTier1} thresholdAmount={discountTier1Amount} onClose={() => setLineForDiscount(null)}
          onApply={onLineDiscountApply} />
      ) : null}
      <DiscountReasonDialog open={showDiscountReason} onClose={onDiscountReasonClosed} onSelect={onDiscountReason} />
      <LineNoteDialog line={noteLine} onClose={() => setNoteLine(null)} onApply={setNote} />
      <PaymentDialog open={showPayment} total={total}
        effectiveDiscountPercent={0 /* approved on the way here, see onCharge */}
        storeCreditBalance={storeCredit?.balance ?? 0} onRequestOverride={requestOverride}
        onClose={() => setShowPayment(false)} onSettle={onSettle}
        creditEnabled={!!customer?.id} onCreditSale={onCreditSale}
        customerName={customer?.name} creditInfo={creditInfo ?? null}
        onPickCustomer={() => setShowCustomer(true)}
        cashTotal={cashTotal !== total ? cashTotal : undefined} cashRule={cashRule}
        giftCardsEnabled offline={serverUnreachable()} overrideThresholdPercent={discountTier1}
        cashRegisterId={session?.cashRegisterId} cashSessionId={session?.id} />
      <OverrideDialog open={!!overrideKind} kind={overrideKind ?? 'discount'} title={overrideTitle} details={overrideDetails} {...overrideMore} onClose={() => onOverrideVerified(null)}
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
      <ProductVariantDialog product={variantProduct} onClose={() => setVariantProduct(null)} onPick={onPickVariant}
        listPrice={onList ? (v) => {
          const product = (allProducts as any[]).find((p) => p.id === variantProduct?.id);
          return product ? onList(product, { id: v.id, price: Number(v.salesPrice ?? 0) }) : null;
        } : undefined} />
      <UnitChoiceDialog ask={unitAsk} priceOf={(quantity) => (unitAsk ? unitPrices(unitAsk.product, quantity) : [])}
        onPick={(quantity) => closeUnitAsk(quantity)} onClose={() => closeUnitAsk(null)} />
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
          subtitle={tx('Offline receipt. The final number follows.')}
          lines={lastCompleted.lines} total={lastCompleted.total}
          discountPercent={lastCompleted.discountPercent} discountAmount={lastCompleted.discountAmount}
          tax={lastCompleted.tax} rounding={lastCompleted.rounding} info={lastCompleted.info} paid={lastCompleted.paid}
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
                if (await finishPrint(r, lastCompleted?.receiptHtml && asCopy(lastCompleted.receiptHtml))) toast.success(tx('Receipt reprinted'));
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
