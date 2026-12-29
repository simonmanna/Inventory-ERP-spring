import { toast } from 'sonner';
import { useAuthStore } from '@/stores/auth.store';
import { usePosAuthStore } from './pos-auth.store';
/**
 * POS cart store — zustand.
 *
 * Single source of truth for the active cart. Persisted to sessionStorage so
 * a page reload (or accidental F5) doesn't lose the cashier's work. Cleared
 * explicitly after a successful checkout or when the cashier taps "New sale".
 */
import { create } from 'zustand';
import { persist, createJSONStorage } from 'zustand/middleware';
import type { CartLine, DiscountType } from './types';
import type { SaleApproval } from './sale-approval';
import { tx } from '@/lib/i18n/tx';

export type OrderType = 'dine-in' | 'takeaway' | 'delivery';

interface CartState {
  customer: { id: string; code: string; name: string } | null;
  setCustomer: (customer: CartState['customer']) => void;
  /**
   * ADR-S113: the price list the cashier chose for this sale. Null after going back to the one the sale has without a
   * choice, which a saved order has to be told; undefined while nothing was ever chosen, and then nothing is sent.
   */
  pricelistId?: string | null;
  setPricelist: (id: string | null) => void;
  /** What a manager approved for this cart (retail till). Written to this device only once the server keeps it, without the PIN. */
  approval?: SaleApproval;
  operationPending: boolean;
  lines: CartLine[];
  transactionDiscountPercent: number;
  transactionDiscountType: DiscountType;
  transactionDiscountAmount: number;
  transactionDiscountReason?: string;
  overrideById?: string;
  /** P3: manager PIN for F-OVR re-verify at checkout time. Never persisted to local storage. */
  overridePin?: string;
  cashSessionId?: string;
  /**
   * H2 — optimistic-lock token of the table's open order as last read from the
   * server. Echoed back on every tab save so a stale full-replace from another
   * device is rejected (409) instead of silently clobbering. Set on load; bumped
   * from each save response. Undefined for walk-in carts (no table).
   */
  tabVersion?: number;
  /**
   * Odoo-style multi-order: the id of the open server Order this cart is backed
   * by (table-bound OR tableless walk-in/retail). Set when an order is auto-created
   * on the first item or resumed from the Orders panel; cleared by clear()/New
   * Order. `tabVersion` is its optimistic-lock token whether or not there's a table.
   */
  orderId?: string;
  /** Workflow state */
  orderType?: OrderType;
  tableId?: string;
  tableNumber?: number;
  tableName?: string;
  sentToKitchen: boolean;
  /**
   * Idempotency-Key for THIS cart's checkout/settle. Generated once when the
   * cart is created and reused across every settle attempt (online retries AND
   * offline replay) so a lost response can never double-charge. A fresh key is
   * minted on clear()/load() — i.e. once the previous sale is done.
   */
  idempotencyKey: string;
  /** The line the last `addLine` created or raised; `seq` moves on every add. Not kept over a reload. */
  lastAdded?: { lineId: string; seq: number };
  /** Add a product line, merging by (productId or sku) + taxInclusive flag. */
  addLine: (line: Omit<CartLine, 'lineId' | 'discountPercent'> & { discountPercent?: number }) => void;
  /**
   * Set a line's quantity.
   *
   * By default a quantity of 0 drops the line — that is what the +/- steppers
   * mean by stepping past 1. The numpad means something different: clearing the
   * digits leaves a line the cashier is still editing, sitting at 0, which must
   * stay visible and must block Bill/KOT/Pay until it is given a real quantity.
   * That caller passes `allowZero`.
   */
  setQuantity: (lineId: string, qty: number, opts?: { allowZero?: boolean }) => void;
  /** Stamp server-resolved per-line attribution without disturbing the cart. */
  stampPunchedBy: (byLineId: Record<string, { punchedById?: string; punchedByName?: string }>) => void;
  /** Set line discount. amount is percent or fixed amount based on type. */
  setDiscount: (lineId: string, amount: number, type?: DiscountType, reason?: string) => void;
  /** Odoo-numpad "Price" mode — override a line's unit price directly. */
  setUnitPrice: (lineId: string, price: number) => void;
  /** Merge fields into one line (serials, price override, …). */
  patchLine: (lineId: string, patch: Partial<Omit<CartLine, 'lineId'>>) => void;
  /** P5 — assign a course to a line for fire/hold (undefined = uncoursed). */
  setCourse: (lineId: string, course: number | undefined) => void;
  setNote: (lineId: string, note: string) => void;
  removeLine: (lineId: string) => void;
  /** Order-level discount. type=percentage → amount is percent; type=fixed → amount in minor units. */
  setTransactionDiscount: (amount: number, type?: DiscountType) => void;
  setOverrideById: (id: string | undefined) => void;
  setCashSession: (id: string | undefined) => void;
  /**
   * A-016 — cart lineId -> server OrderItem id, refreshed on every load/save.
   * Kept OUT of `lines` so adopting server ids never changes a React key, the
   * numpad selection, or the cart signature. Voiding a line needs the server id;
   * a line with no entry here has never been saved and is removed locally.
   */
  serverLineIds: Record<string, string>;
  setServerLineIds: (map: Record<string, string>) => void;
  /** H2 — record the tab's server version (from a load or a save response). */
  setTabVersion: (v: number | undefined) => void;
  /** Multi-order — bind/unbind the cart to its open server Order. */
  setOrderId: (id: string | undefined) => void;
  setOrderType: (type: OrderType | undefined) => void;
  setTable: (id: string | undefined, number?: number, name?: string) => void;
  markSentToKitchen: (v: boolean) => void;
  /**
   * Replace cart wholesale (used when recalling a hold or loading a server tab).
   * `opts` restores the transaction-level discount + override; when omitted every
   * transaction-discount field resets to its neutral value so a stale discount
   * from the previous cart can never leak onto the freshly-loaded order.
   */
  load: (
    lines: CartLine[],
    opts?: {
      transactionDiscountPercent?: number;
      transactionDiscountType?: DiscountType;
      transactionDiscountAmount?: number;
      transactionDiscountReason?: string;
      customer?: CartState['customer'];
      pricelistId?: string | null;
      overrideById?: string;
      overridePin?: string;
    },
  ) => void;
  clear: () => void;
}

const newLineId = () =>
  typeof crypto !== 'undefined' && 'randomUUID' in crypto
    ? (crypto as any).randomUUID()
    : Math.random().toString(36).slice(2);

/** The lines that are left. An empty cart is the end of its sale: the same goods rung up again are another one, to approve anew. */
const left = (lines: CartLine[]): Partial<CartState> => (lines.length ? { lines } : { lines, approval: undefined });

export const useCartStore = create<CartState>()(
  persist(
    (persistedSet, get) => {
      const set: typeof persistedSet = (update: any) => {
        if (get().operationPending) { toast.error(tx('Payment pending. Retry the original payment before editing or leaving this cart.')); return; }
        persistedSet(update);
      };
      return ({
      operationPending: false,
      customer: null,
      setCustomer: (customer) => set({ customer }),
      pricelistId: undefined,
      setPricelist: (id) => set({ pricelistId: id }),
      lines: [],
      transactionDiscountPercent: 0,
      transactionDiscountType: 'percentage' as DiscountType,
      transactionDiscountAmount: 0,
      transactionDiscountReason: undefined,
      overrideById: undefined,
      overridePin: undefined,
      cashSessionId: undefined,
      tabVersion: undefined,
      serverLineIds: {},
      orderId: undefined,
      orderType: undefined,
      tableId: undefined,
      tableNumber: undefined,
      tableName: undefined,
      sentToKitchen: false,
      idempotencyKey: newLineId(),
      addLine: (line) => {
        set((state) => {
          // Key on (product|sku) + taxInclusive + selected modifiers + note so a
          // differently-customized item lands on its OWN cart line (e.g. "Large
          // + Extra milk" vs "Small + No ice"), while an identical pick merges
          // (qty +1). P10: taxInclusive keeps the same product addable twice.
          const keyOf = (l: {
            productId?: string;
            menuItemId?: string;
            sku?: string;
            taxInclusive?: boolean;
            modifiers?: Array<{ modifierId: string }>;
            note?: string;
            variantId?: string;
            accompanimentOptionIds?: string[];
          }) =>
            (l.menuItemId ?? l.productId ?? l.sku?.toLowerCase() ?? '') +
            (l.taxInclusive ? '|incl' : '') +
            '|m:' + (l.modifiers ?? []).map((m) => m.modifierId).sort().join(',') +
            '|v:' + (l.variantId ?? '') +
            '|a:' + (l.accompanimentOptionIds ?? []).sort().join(',') +
            '|n:' + (l.note ?? '');
          const key = keyOf(line);
          const existing = state.lines.find((l) => keyOf(l) === key);
          const seq = (state.lastAdded?.seq ?? 0) + 1;
          if (existing) {
            return {
              lastAdded: { lineId: existing.lineId, seq },
              lines: state.lines.map((l) =>
                l.lineId === existing.lineId ? { ...l, quantity: l.quantity + (line.quantity || 1) } : l,
              ),
            };
          }
          // Optimistic per-line attribution: stamp the cashier who is signed
          // into THIS terminal, so the order panel names a server the moment the
          // item lands rather than one auto-save later. The server re-stamps
          // authoritatively on create and wins on the next load.
          const actor = usePosAuthStore.getState().user;
          const lineId = newLineId();
          return {
            lastAdded: { lineId, seq },
            lines: [
              ...state.lines,
              {
                ...line,
                lineId,
                discountPercent: line.discountPercent ?? 0,
                punchedById: line.punchedById ?? actor?.userId,
                punchedByName: line.punchedByName
                  ?? (actor ? `${actor.firstName}${actor.lastName ? ' ' + actor.lastName : ''}`.trim() : undefined),
              },
            ],
          };
        });
      },
      setQuantity: (lineId, qty, opts) =>
        set((state) => {
          const lines = state.lines.map((l) =>
            l.lineId === lineId ? { ...l, quantity: Math.max(0, qty) } : l,
          );
          return left(opts?.allowZero ? lines : lines.filter((l) => l.quantity > 0));
        }),
      stampPunchedBy: (byLineId) =>
        set((state) => ({
          lines: state.lines.map((l) => {
            const stamp = byLineId[l.lineId];
            if (!stamp) return l;
            // The server owns this value: the first puncher keeps the line even
            // when someone else edits it later, so never let the local optimistic
            // guess win over what came back.
            return { ...l, punchedById: stamp.punchedById ?? l.punchedById, punchedByName: stamp.punchedByName ?? l.punchedByName };
          }),
        })),
      setDiscount: (lineId, amount, type, reason) =>
        set((state) => ({
          lines: state.lines.map((l) =>
            l.lineId === lineId
              ? {
                  ...l,
                  discountPercent: type === 'fixed_amount' ? 0 : Math.max(0, Math.min(100, amount)),
                  discountType: type ?? 'percentage',
                  discountAmount: type === 'fixed_amount' ? Math.max(0, amount) : undefined,
                  // A-002: line reasons are mandatory server-side; persist what
                  // the dialog collected (clear when the discount is removed).
                  discountReason: amount > 0 ? (reason ?? l.discountReason) : undefined,
                }
              : l,
          ),
        })),
      setUnitPrice: (lineId, price) =>
        set((state) => ({
          lines: state.lines.map((l) =>
            l.lineId === lineId ? { ...l, unitPrice: Math.max(0, price) } : l,
          ),
        })),
      patchLine: (lineId, patch) =>
        set((state) => ({
          lines: state.lines.map((l) => (l.lineId === lineId ? { ...l, ...patch } : l)),
        })),
      setCourse: (lineId, course) =>
        set((state) => ({
          lines: state.lines.map((l) =>
            l.lineId === lineId ? { ...l, course } : l,
          ),
        })),
      setNote: (lineId, note) =>
        set((state) => ({
          lines: state.lines.map((l) => (l.lineId === lineId ? { ...l, note } : l)),
        })),
      removeLine: (lineId) =>
        set((state) => left(state.lines.filter((l) => l.lineId !== lineId))),
      setTransactionDiscount: (amount, type) =>
        set((state) => ({
          transactionDiscountPercent: type === 'fixed_amount' ? 0 : Math.max(0, Math.min(100, amount)),
          transactionDiscountType: type ?? 'percentage',
          transactionDiscountAmount: type === 'fixed_amount' ? Math.max(0, amount) : 0,
          transactionDiscountReason: amount > 0 ? state.transactionDiscountReason : undefined,
        })),
      setOverrideById: (id) => set({ overrideById: id, overridePin: undefined }),
      setCashSession: (id) => set({ cashSessionId: id }),
      setServerLineIds: (map) => set({ serverLineIds: map }),
      setTabVersion: (v) => set({ tabVersion: v }),
      // #113 review: detaching the cart from its order (closed elsewhere, emptied and cancelled) makes the next create a
      // new sale, so it gets a new key — the old one would replay the old order. Never while a payment is in flight.
      // A manager's approval was for that sale as well, and is not carried over to the next one.
      setOrderId: (id) => set((s) => (id === undefined && s.orderId !== undefined && !s.operationPending
        ? { orderId: id, idempotencyKey: newLineId(), approval: undefined } : { orderId: id })),
      setOrderType: (type) => set({ orderType: type }),
      setTable: (id, number, name) => set({ tableId: id, tableNumber: number, tableName: name }),
      markSentToKitchen: (v) => set({ sentToKitchen: v }),
      load: (lines, opts) =>
        set({
          lines,
          customer: opts?.customer ?? null,
          pricelistId: opts?.pricelistId ?? undefined,
          approval: undefined,
          transactionDiscountPercent: opts?.transactionDiscountPercent ?? 0,
          transactionDiscountType: opts?.transactionDiscountType ?? 'percentage',
          transactionDiscountAmount: opts?.transactionDiscountAmount ?? 0,
          transactionDiscountReason: opts?.transactionDiscountReason,
          overrideById: opts?.overrideById,
          overridePin: opts?.overridePin,
          // Ids are re-adopted by the caller from the server payload it just read.
          serverLineIds: {},
          // New order loaded → new sale → fresh idempotency key.
          idempotencyKey: newLineId(),
        }),
      clear: () => set({
        customer: null, pricelistId: undefined, approval: undefined,
        operationPending: false, lines: [], transactionDiscountPercent: 0, transactionDiscountType: 'percentage',
        transactionDiscountAmount: 0, transactionDiscountReason: undefined,
        overrideById: undefined, overridePin: undefined,
        orderId: undefined, tabVersion: undefined, serverLineIds: {}, cashSessionId: undefined,
        orderType: undefined, tableId: undefined, tableNumber: undefined, tableName: undefined,
        sentToKitchen: false,
        // Previous sale finished → mint a key for the next cart.
        idempotencyKey: newLineId(),
      }),
    }); },
    {
      name: 'pos-cart',
      storage: createJSONStorage(() => ({
        getItem: () => localStorage.getItem(cartStorageKey()),
        setItem: (_name, value) => localStorage.setItem(cartStorageKey(), value),
        removeItem: () => localStorage.removeItem(cartStorageKey()),
      })),
      partialize: ({ overridePin: _pin, lastAdded: _added, approval, ...state }) => ({
        ...state, approval: approval?.kept ? { ...approval, pin: undefined } : undefined,
      }),
    },
  ),
);

/** Derived selectors (kept outside the store so they're tree-shake friendly). */
export const selectSubtotal = (state: CartState): number =>
  state.lines.reduce((sum, l) => {
    const lineTotal = l.quantity * l.unitPrice;
    const discount = l.discountType === 'fixed_amount'
      ? (l.discountAmount ?? 0)
      : lineTotal * (l.discountPercent / 100);
    return sum + Math.max(0, lineTotal - discount);
  }, 0);

export const selectTxDiscountAmount = (state: CartState): number => {
  const sub = selectSubtotal(state);
  if (state.transactionDiscountType === 'fixed_amount') {
    return Math.min(state.transactionDiscountAmount, sub);
  }
  return sub * (state.transactionDiscountPercent / 100);
};

export const selectTotal = (state: CartState): number =>
  Math.max(0, selectSubtotal(state) - selectTxDiscountAmount(state));

export const selectItemCount = (state: CartState): number =>
  state.lines.reduce((s, l) => s + l.quantity, 0);
function cartStorageKey() {
  const auth = useAuthStore.getState();
  const operator = usePosAuthStore.getState().user?.userId ?? auth.user?.id ?? 'signed-out';
  return cartOf(auth.organization?.id ?? 'signed-out', operator);
}
const cartOf = (organizationId: string, operatorId: string) => `pos-cart:${organizationId}:${operatorId}`;
/**
 * A cashier was signed out while their payment was on its way, and the server booked nothing of it: the cart that was put
 * away with them is free when they come back. True when there was one.
 */
export function releaseSavedCart({ organizationId, operatorId }: { organizationId: string; operatorId: string }, key: string): boolean {
  const name = cartOf(organizationId, operatorId), saved = JSON.parse(localStorage.getItem(name) ?? 'null');
  if (saved?.state?.idempotencyKey !== key) return false;
  localStorage.setItem(name, JSON.stringify({ ...saved, state: { ...saved.state, idempotencyKey: newLineId(), operationPending: false } }));
  return true;
}
let activeCartOwner = cartStorageKey();
const restoreOwnerCart = () => {
  const owner = cartStorageKey();
  if (owner === activeCartOwner) return;
  activeCartOwner = owner;
  const saved = localStorage.getItem(owner);
  // Snapshot before clear: persist middleware writes under the new identity.
  useCartStore.setState({ operationPending: false });
  useCartStore.getState().clear();
  if (saved) { localStorage.setItem(owner, saved); void useCartStore.persist.rehydrate(); }
};
useAuthStore.subscribe(restoreOwnerCart);
usePosAuthStore.subscribe(restoreOwnerCart);
