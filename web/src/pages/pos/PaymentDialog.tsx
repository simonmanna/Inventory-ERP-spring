import { changeDue, tenderLeg } from './tender-math';
import { dueFor, leftFor, quickCashAmounts, type CashRule } from '@/features/pos/retail-money';
import {
  methodsByKind, usePosPaymentMethods, TENDER_KIND_COLOR, TENDER_KIND_LABEL, TENDER_KIND_ORDER,
  type PosPaymentMethod as PosMethod,
} from '@/features/pos/payment-accounts';
import { orgCur } from '@/features/pos/currency';
import {
  amountCovering, amountWithin, canGiveChangeIn, ccyAmount, changeFromAmounts, changeGiven, changePayload, changeShortIn,
  faces, quickTenderAmounts, rateIsOld,
  rateText, suggestChange, tillCurrenciesOn, valueAt, type ChangeLeg, type TillCurrency,
} from '@/features/pos/till-currency';
import { useTillCurrencies } from '@/features/pos/till-currency-api';
// Multi-tender payment dialog. Maps directly to POST /pos/checkout with `tenders`.
// Quick-amount buttons, change calculation, manager override for high discounts.
import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Banknote, Smartphone, CreditCard, Building2, Wallet, Check, X, Plus, Gift, UserPlus, AlertTriangle,
  Settings2, Ticket,
} from 'lucide-react';
import { Link } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import type { ChangeLegInput, PaymentMethod, PaymentTender } from './types';
import { tx } from '@/lib/i18n/tx';
import { settleWithTip, tipMethodsFor, tipPayload, type TipInput, type TipMethod } from '@/features/pos/tips';
import { giftCardCodeValid, giftCardTenderDefault, giftCardUsed, type GiftCard } from '@/features/pos/retail-extras';
import { fetchGiftCard } from '@/features/pos/retail-extras-api';
import { apiErrorMessage } from '@/lib/api-error';
import { localDayOf } from '@/lib/dates';
import {
  creditProblem, overrideOffered, paymentErrorMessage, referenceMissing, type CreditStanding,
} from '@/features/pos/payment-rules';
import { ScanGuard, errorBeep, keyTime } from '@/features/pos/retail-scan';
import { currencyDecimals, dateAs, timeOfDay } from '@/lib/format';
import { usePosSettings } from '@/features/pos/api';
import { tillUserCan } from './api';
import type { OverrideResult } from './OverrideDialog';

/** The pay panel offers the tender kinds PLUS a non-tender "settle on account"
 *  mode (credit_settlement) that books the sale to the customer's AR instead of
 *  collecting money now. It is routed to onCreditSale, not added as a tender. */
type SettleMode = PaymentMethod | 'credit_settlement';
type MethodTile = {
  key: SettleMode;
  label: string;
  icon: React.ReactNode;
  color: string;
  /** Configured methods behind this tile. Empty = nothing configured for this kind. */
  methods: PosMethod[];
};

const KIND_ICON: Record<string, React.ReactNode> = {
  cash: <Banknote className="h-4 w-4" />,
  mobile_money: <Smartphone className="h-4 w-4" />,
  card: <CreditCard className="h-4 w-4" />,
  bank: <Building2 className="h-4 w-4" />,
  store_credit: <Gift className="h-4 w-4" />,
  gift_card: <Ticket className="h-4 w-4" />,
};

const fmt = (n: number | string) =>
  `${orgCur()} ${Number(n || 0).toLocaleString(undefined, { maximumFractionDigits: currencyDecimals(orgCur()) })}`;
/** The same amount for running text: it stays in one piece where the line wraps ("UGX -25"). */
const fmtWhole = (n: number | string) => fmt(n).replace(/\s/g, '\u00a0');

interface Props {
  open: boolean;
  total: number;
  /** Highest discount percentage currently applied (line + transaction). */
  effectiveDiscountPercent?: number;
  /** Selected customer's redeemable store-credit balance (0 / undefined hides it). */
  storeCreditBalance?: number;
  /** Called by parent when the cashier needs to verify a manager. */
  onRequestOverride: (kind: 'discount' | 'void' | 'manual_refund') => Promise<OverrideResult | null>;
  onClose: () => void;
  onSettle: (input: {
    tenders: PaymentTender[];
    transactionDiscountPercent: number;
    /** Cash physically handed over (may exceed total) so the backend can record the change. */
    amountTendered?: number;
    /**
     * ADR-S106: how the change is given when part of it is in another currency. With it, or with a tender in another
     * currency, the cash handed over is on its tender (`tenderAmount`) and `amountTendered` is not sent.
     */
    change?: ChangeLegInput[];
    /** The change due in the company's currency (0: none), for the caller's own screens (never sent). */
    changeValue?: number;
    /** What the change is worth as it is given: `changeValue`, its part in the company's cash rounded (never sent). */
    changeGiven?: number;
    overrideById?: string;
    overridePin?: string;
    /** Why the sale goes below cost, when the approval was asked for that too. */
    belowCostReason?: string;
    /** ADR-S100: a tip taken with this payment (not revenue, never on the invoice). */
    tip?: TipInput;
  }) => Promise<void>;
  /** ADR-S100: show the tip input (the `tips` capability). */
  tipsEnabled?: boolean;
  /** Enables the "Charge to account" (postpaid credit) action — true when a real customer is selected. */
  creditEnabled?: boolean;
  /** Runs the credit (postpaid AR) sale through the Order→Invoice→Receipt pipeline. */
  onCreditSale?: () => Promise<void>;
  /** Selected customer's display name, shown on the credit panel. */
  customerName?: string;
  /** Selected customer's credit standing (GET /pos/customers/:id/credit). */
  creditInfo?: (CreditStanding & { outstanding: number }) | null;
  /** Opens the customer picker — the credit tile is useless without a customer. */
  onPickCustomer?: () => void;
  /**
   * R-series: the bill's total when all of it is paid in cash (`rounding.cashTotal`); absent = the total itself.
   */
  cashTotal?: number;
  /** R-series: how the part paid in cash is rounded, next to other payments too; absent = no cash rounding. */
  cashRule?: CashRule;
  /** R-series: offer the gift-card tender (redeemed by code; online only). */
  giftCardsEnabled?: boolean;
  /** The server cannot be reached: tenders that need it (gift card) are disabled. */
  offline?: boolean;
  /** The organisation's discount approval tier (`discountApproval.tier1`); above it the override button shows. */
  overrideThresholdPercent?: number;
  /** ADR-S106: the till's register and shift. With them the dialog offers the other currencies the till takes. */
  cashRegisterId?: string | null;
  cashSessionId?: string | null;
}

const EPS = 0.000001;

/** Since when a rate holds: the time for one of today, else the day and the time. */
const rateSince = (at: string): string => (localDayOf(at) === localDayOf(new Date().toISOString()) ? timeOfDay(at)
  : dateAs(at, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }));

/** One payment as it is recorded, what was handed over for it, and what the cashier picked. */
interface Entered {
  tender: PaymentTender;
  raw: number;
  label: string;
}

export const PaymentDialog: React.FC<Props> = ({
  open, total, effectiveDiscountPercent = 0, storeCreditBalance = 0, onRequestOverride, onClose, onSettle,
  creditEnabled = false, onCreditSale, customerName, creditInfo, onPickCustomer, tipsEnabled = false, cashTotal, cashRule,
  giftCardsEnabled = false, offline = false, overrideThresholdPercent, cashRegisterId, cashSessionId,
}) => {
  const cashDue = cashTotal ?? total;
  const { data: paymentMethods = [] } = usePosPaymentMethods();
  // ADR-S106: the other currencies this till takes. Without any (the switch is off, no currency has a rate, an older
  // server) `till` is null and the dialog is the one it always was.
  // Other currencies are taken by a till with an open shift; a payment recorded elsewhere stays in the company's.
  const { data: tillData, refetch: refetchTill } = useTillCurrencies(cashRegisterId, cashSessionId, open && !!cashSessionId);
  const till = tillCurrenciesOn(tillData) ? tillData : null;
  const baseCode = till?.baseCurrency.currencyCode ?? orgCur();
  const baseDecimals = till?.baseCurrency.decimals ?? 2;
  const { data: posSettings } = usePosSettings();
  /** The currency of the cash being entered; '' is the company's own. */
  const [cashCcy, setCashCcy] = useState('');
  /** How the change is given: '' all in the company's currency, a currency code its suggestion, 'other' typed. */
  const [changeKey, setChangeKey] = useState('');
  const [changeAmounts, setChangeAmounts] = useState<Record<string, string>>({});
  /** Configured method chosen within the active kind (the "provider" step). */
  const [methodId, setMethodId] = useState('');
  const [tenders, setTenders] = useState<PaymentTender[]>([]);
  // Raw amount entered per tender, aligned index-wise with `tenders`. For cash this
  // may exceed the applied leg (over-tender → change); it is never sent as a tender.
  const [tenderRaw, setTenderRaw] = useState<number[]>([]);
  /** Method label per tender, index-aligned — what the cashier actually picked. */
  const [tenderLabels, setTenderLabels] = useState<string[]>([]);
  const [activeKind, setActiveKind] = useState<SettleMode>('cash');
  const [tendered, setTendered] = useState(() => String(cashTotal ?? total));
  /** The amount in the box was typed by the cashier, not filled in by the dialog. */
  const [typed, setTyped] = useState(false);
  const amountRef = useRef<HTMLInputElement>(null);
  /** Tells a barcode read into the amount box from an amount typed by hand. */
  const scanGuard = useMemo(() => new ScanGuard<{ tendered: string; typed: boolean }>(), []);
  /** Only a member of staff who may set up payment methods is sent there. */
  const maySetUp = tillUserCan(PERMISSIONS.account.update);
  const [reference, setReference] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [overrideId, setOverrideId] = useState<string | undefined>(undefined);
  const [overridePin, setOverridePin] = useState<string | undefined>(undefined);
  const [overrideReason, setOverrideReason] = useState<string | undefined>(undefined);
  const [tipAmount, setTipAmount] = useState('');
  const [tipMethod, setTipMethod] = useState<TipMethod>('cash');
  /** Gift-card tender: the code typed / scanned and the card it resolved to. */
  const [giftCode, setGiftCode] = useState('');
  const [giftCard, setGiftCard] = useState<GiftCard | null>(null);
  const [giftBusy, setGiftBusy] = useState(false);

  useEffect(() => {
    if (!open) return;
    setTenders([]);
    setTenderRaw([]);
    setTenderLabels([]);
    setTendered(String(cashDue));
    setTyped(false);
    setReference('');
    setError(null);
    setOverrideId(undefined);
    setOverridePin(undefined);
    setOverrideReason(undefined);
    setActiveKind('cash');
    setMethodId('');
    setTipAmount('');
    setTipMethod('cash');
    setGiftCode('');
    setGiftCard(null);
    setCashCcy('');
    setChangeKey('');
    setChangeAmounts({});
    // Reset only when the dialog opens: a total that moves while it is open (a fresh quote) re-validates the tenders
    // already entered instead of wiping them.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  // Store-credit tile only appears when the selected customer carries a balance.
  // Credit-settlement ("Credit") is ALWAYS offered: hiding it until a customer
  // was picked made the whole feature look missing. With no customer the tile
  // still shows and its panel explains what to do.
  const byKind = useMemo(() => methodsByKind(paymentMethods), [paymentMethods]);

  // One tile per tender kind, always shown so the layout is stable — a kind with
  // nothing configured renders disabled with instructions rather than vanishing.
  const methods = useMemo(() => {
    const base: MethodTile[] = TENDER_KIND_ORDER.map((kind) => ({
      key: kind as SettleMode,
      label: TENDER_KIND_LABEL[kind],
      icon: KIND_ICON[kind],
      color: TENDER_KIND_COLOR[kind],
      methods: byKind.get(kind) ?? [],
    }));
    if (storeCreditBalance > 0) {
      base.push({ key: 'store_credit', label: tx('Store Credit'), icon: KIND_ICON.store_credit, color: TENDER_KIND_COLOR.store_credit, methods: [] });
    }
    if (giftCardsEnabled) {
      base.push({ key: 'gift_card', label: tx('Gift card'), icon: KIND_ICON.gift_card, color: TENDER_KIND_COLOR.gift_card, methods: [] });
    }
    if (onCreditSale) {
      base.push({ key: 'credit_settlement', label: tx('Credit'), icon: <Wallet className="h-4 w-4" />, color: '#0284c7', methods: [] });
    }
    return base;
  }, [byKind, storeCreditBalance, onCreditSale, giftCardsEnabled]);

  const activeTile = methods.find((m) => m.key === activeKind);
  const kindMethods = activeTile?.methods ?? [];
  // Cash and store credit never need an account; every other kind does. A kind
  // with exactly one configured method skips the provider step entirely.
  const needsMethod = activeKind !== 'cash' && activeKind !== 'store_credit' && activeKind !== 'credit_settlement'
    && activeKind !== 'gift_card';
  const isGift = activeKind === 'gift_card';
  const selectedMethod = kindMethods.find((m) => m.id === methodId)
    ?? (kindMethods.length === 1 ? kindMethods[0] : undefined);
  const unconfigured = needsMethod && kindMethods.length === 0;
  /** What this payment is called: its account when there are several of the kind, else the kind as on its button. */
  const payName = (kindMethods.length > 1 ? selectedMethod?.label : undefined) ?? activeTile?.label ?? '';
  const isCredit = activeKind === 'credit_settlement';
  /** The currencies cash may be taken in: each one this register has a drawer for. */
  const cashCurrencies = useMemo(() => (till ? till.currencies.filter((c) => c.hasDrawer !== false && !!c.buy?.rateId) : []), [till]);
  /** A mobile-money or bank account is held in one currency: the tender is in it, the cashier does not choose. */
  const accountCcy = (activeKind === 'mobile_money' || activeKind === 'bank') ? selectedMethod?.accountCurrency || '' : '';
  /** The other currency this tender is in (undefined: the company's own). */
  const tenderCcy = activeKind === 'cash' ? cashCurrencies.find((c) => c.currencyCode === cashCcy)
    : accountCcy ? till?.currencies.find((c) => c.currencyCode === accountCcy && !!c.buy?.rateId) : undefined;
  /** The account is held in a currency this till does not take: the server would refuse the payment. */
  const accountCcyRefused = !!accountCcy && accountCcy !== baseCode && !tenderCcy;

  const added = useMemo(() => tenders.reduce((s, t) => s + (t.amount || 0), 0), [tenders]);
  /**
   * What is still to be entered: in cash of the company's currency the rounded amount, by any other method and in any
   * other currency exactly what is left (that money counts at its value).
   */
  const remaining = Math.max(0, leftFor('other', tenders, total, cashTotal, cashRule));
  const kindRemaining = Math.max(0, leftFor({ method: activeKind, tenderCurrency: tenderCcy?.currencyCode }, tenders, total, cashTotal, cashRule));

  /**
   * What a payment by `kind` (in the currency `ccy`) still has to cover after `list`, as the amount box shows it ('' when
   * nothing is left).
   */
  const restFor = (kind: SettleMode, list: PaymentTender[], ccy?: TillCurrency): string => {
    if (kind === 'gift_card' || kind === 'credit_settlement') return '';
    const sum = (rows: PaymentTender[]) => rows.reduce((s, t) => s + (t.amount || 0), 0);
    const left = leftFor({ method: kind, tenderCurrency: ccy?.currencyCode }, list, total, cashTotal, cashRule);
    if (ccy) {
      const most = (kind === 'cash' ? amountCovering : amountWithin)(left, ccy.buy!.rate, ccy.decimals, baseDecimals);
      return most > 0 ? String(most) : '';
    }
    const most = kind === 'store_credit' ? Math.min(left, storeCreditBalance - sum(list.filter((t) => t.method === 'store_credit'))) : left;
    return most > EPS ? String(Number(most.toFixed(baseDecimals))) : '';
  };

  // A new total with nothing entered yet: keep the amount box on the amount due.
  useEffect(() => {
    if (open && tenders.length === 0 && !typed) {
      setTendered(tenderCcy ? restFor(activeKind, [], tenderCcy) : String(activeKind === 'cash' ? cashDue : total));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [total, cashDue]);
  const creditUsed = useMemo(
    () => tenders.filter((t) => t.method === 'store_credit').reduce((s, t) => s + t.amount, 0),
    [tenders],
  );
  const availableCredit = Math.max(0, storeCreditBalance - creditUsed);
  /** What the looked-up gift card still covers after the tenders already drawing on it. */
  const giftLeft = giftCard ? Math.max(0, Number(giftCard.balance) - giftCardUsed(tenders, giftCard.code)) : 0;
  const tenderNum = Number(tendered);
  const tenderValid = Number.isFinite(tenderNum) && tenderNum > 0;
  /** What the amount typed is worth in the company's currency (the amount itself for the company's own). */
  const tenderValue = tenderCcy && tenderValid ? valueAt(tenderNum, tenderCcy.buy!.rate, tenderCcy.decimals, baseDecimals) : tenderNum;
  /** The most of another currency a payment that cannot give change may take. */
  const tenderCcyMax = tenderCcy && activeKind !== 'cash'
    ? amountWithin(kindRemaining, tenderCcy.buy!.rate, tenderCcy.decimals, baseDecimals) : 0;
  const creditBlocked = activeKind === 'store_credit' && availableCredit <= 0;
  // POS readiness W2b: a method set up with "reference required" needs its transaction id before the tender is
  // added (it was only a hint, so card and wallet payments could not be matched to the provider's statement).
  // The switch is per method and off by default: Money → POS payment methods.
  const referenceWanted = activeKind !== 'cash' && activeKind !== 'store_credit' && activeKind !== 'gift_card'
    && activeKind !== 'credit_settlement' && referenceMissing(selectedMethod, reference);

  // Why Add is unavailable, in the cashier's words. A disabled button that says
  // nothing reads as a broken terminal — this is what the till shows instead.
  const blockedReason = (() => {
    if (unconfigured) return tx('No account is set up yet for {{method}}.', { method: activeTile?.label ?? '' });
    if (needsMethod && !selectedMethod) {
      return activeKind === 'mobile_money'
        ? tx('Choose which wallet the customer paid into.')
        : tx('Choose the account this payment went to.');
    }
    if (kindRemaining <= 0) return tx('This bill is already fully covered.');
    if (creditBlocked) return tx('This customer has no store credit left.');
    if (isGift && offline) return tx('Gift cards need a connection to the server.');
    if (isGift && !giftCard) return tx('Enter the gift card code and check its balance.');
    if (isGift && giftLeft <= 0) return tx('This gift card has nothing left.');
    if (accountCcyRefused) return tx('This account is held in {{ccy}}, which this till does not take.', { ccy: accountCcy });
    if (!tenderValid) return tx('Enter the amount to charge.');
    if (tenderCcy && Number(tenderNum.toFixed(tenderCcy.decimals)) !== tenderNum) {
      return tx('{{ccy}} amounts take at most {{n}} decimals.', { ccy: tenderCcy.currencyCode, n: tenderCcy.decimals });
    }
    if (tenderCcy && !(tenderValue > 0)) return tx('Enter the amount to charge.');
    if (tenderCcy && activeKind !== 'cash' && tenderValue > kindRemaining + EPS) {
      return tx('{{v1}} is worth more than what is still owed. Enter at most {{v2}}.', {
        v1: ccyAmount(tenderNum, tenderCcy.currencyCode, tenderCcy.decimals),
        v2: ccyAmount(tenderCcyMax, tenderCcy.currencyCode, tenderCcy.decimals),
      });
    }
    if (referenceWanted) return tx('Enter the {{method}} transaction id.', { method: payName });
    return null;
  })();

  // Why an on-account sale can't go through right now (null = it can). The API
  // enforces all of this too; this only saves the cashier a round-trip.
  const balanceAfter = (creditInfo?.outstanding ?? 0) + total;
  const creditBlockReason = !creditEnabled ? tx('Select a customer to charge this sale to.') : creditProblem(creditInfo, total, fmt);

  /** The payment the amount box describes, null when it is not one yet. */
  const entry = ((): Entered | null => {
    // credit_settlement is not a tender — it's routed to onCreditSale instead.
    if (blockedReason || activeKind === 'credit_settlement') return null;
    if (tenderCcy) {
      // ADR-S106: the leg is what the money pays of the bill in the company's currency; cash worth more than is owed
      // gives change, any other method may not be worth more (blockedReason says so before Add is offered).
      const amount = Math.min(tenderValue, kindRemaining);
      if (!(amount > 0)) return null;
      return {
        tender: {
          method: activeKind, amount, accountId: activeKind === 'cash' ? undefined : selectedMethod?.accountId ?? undefined,
          reference: reference.trim() || undefined,
          tenderCurrency: tenderCcy.currencyCode, tenderAmount: tenderNum, rateId: tenderCcy.buy!.rateId,
        },
        raw: tenderValue,
        label: `${payName} · ${ccyAmount(tenderNum, tenderCcy.currencyCode, tenderCcy.decimals)}`,
      };
    }
    // Cash may exceed the bill (customer overpays → change). The tender LEG stays
    // clamped to `remaining` so tenders still sum to the total (backend guard),
    // while the raw amount handed over is remembered to compute the change.
    const leg = tenderLeg({ entered: tenderNum, remaining: kindRemaining, method: activeKind,
      availableCredit: isGift ? giftLeft : availableCredit });
    if (!leg) return null;
    if (isGift) {
      // The card's code is the tender reference; the server re-checks the balance at settle.
      return giftCard ? { tender: { method: 'gift_card', amount: leg.amount, reference: giftCard.code }, raw: leg.raw,
        label: `${TENDER_KIND_LABEL.gift_card} ${giftCard.code}` } : null;
    }
    // The tile decides the account. Cash carries none: the register's own drawer wins server-side.
    return {
      tender: { method: activeKind, amount: leg.amount, accountId: activeKind === 'cash' ? undefined : selectedMethod?.accountId ?? undefined,
        reference: reference.trim() || undefined },
      raw: leg.raw, label: payName,
    };
  })();

  /**
   * Put a payment on the list. The amount box is empty afterwards: what is left is filled in when the cashier picks the
   * next method, so Enter pressed once too often does not take the rest of a split bill by the same method.
   */
  const add = (e: Entered) => {
    setTenders((prev) => [...prev, e.tender]);
    setTenderRaw((prev) => [...prev, e.raw]);
    setTenderLabels((prev) => [...prev, e.label]);
    setTendered(''); setTyped(false); setReference(''); setError(null); setCashCcy('');
    // Enter settles from the amount box. Not on a touch screen, where it would bring up the keyboard.
    setTimeout(() => { if (window.matchMedia?.('(pointer: fine)').matches) amountRef.current?.focus(); }, 0);
  };
  const addTender = () => { if (entry && !busy) add(entry); };

  /** Pick how the next part is paid; an amount the cashier typed stays, else the box shows what is left. */
  const pickKind = (kind: SettleMode) => {
    setActiveKind(kind); setMethodId(''); setError(null); setCashCcy('');
    if (typed && !tenderCcy) return;
    setTendered(restFor(kind, tenders)); setTyped(false);
  };

  const removeTender = (i: number) => {
    const next = tenders.filter((_, idx) => idx !== i);
    setTenders(next);
    setTenderRaw((prev) => prev.filter((_, idx) => idx !== i));
    setTenderLabels((prev) => prev.filter((_, idx) => idx !== i));
    if (!typed) setTendered(restFor(activeKind, next, tenderCcy));
  };

  /* What the sale is settled with: the payments on the list and, when the cashier typed an amount that covers the rest,
   * that one too. The change then shows while the amount is typed, and Settle needs no "Add" first. */
  const covers = typed && !!entry
    && added + entry.tender.amount >= dueFor([...tenders, entry.tender], total, cashTotal, cashRule) - EPS;
  const list = useMemo(() => (covers && entry ? [...tenders, entry.tender] : tenders),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [tenders, covers, entry?.tender.amount, entry?.tender.method, entry?.tender.accountId, entry?.tender.reference, entry?.tender.tenderAmount, entry?.tender.tenderCurrency, entry?.tender.rateId]);
  const listRaw = useMemo(() => (covers && entry ? [...tenderRaw, entry.raw] : tenderRaw),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [tenderRaw, covers, entry?.raw]);
  const paid = useMemo(() => list.reduce((s, t) => s + (t.amount || 0), 0), [list]);
  /** What the bill is due at with these payments (the cash among them rounded). */
  const due = dueFor(list, total, cashTotal, cashRule);
  const settled = list.length > 0 && paid >= due - EPS;
  /**
   * The bill when what is still owed is paid in cash, and the cash of it: shown when the rounding changes them. Not while
   * money in another currency is being entered: that counts at its value.
   */
  const cashBill = settled || tenderCcy ? due : dueFor([...list, { method: 'cash' }], total, cashTotal, cashRule);
  const paidOtherwise = list.reduce((s, t) => s + (t.method === 'cash' && !t.tenderCurrency ? 0 : t.amount || 0), 0);
  const rounded = Math.abs(cashBill - total) > EPS;
  /** What the window calls the total due: while cash is chosen for what is left, the bill as it comes to in cash. */
  const shownDue = activeKind === 'cash' && !settled ? cashBill : due;
  const stillOwed = Math.max(0, shownDue - paid);
  /** The total moved under tenders already entered (a new quote): they now cover more than the bill. */
  const overTendered = list.length > 0 && paid > due + 0.000001;
  // Change = cash over-tender: each tender's raw entered amount minus the amount
  // actually applied to the bill (only cash is allowed to exceed the bill).
  const rawChange = useMemo(() => changeDue(list, listRaw), [list, listRaw]);
  const tipMethods = tipMethodsFor(list);
  const tip = tipsEnabled ? tipPayload(Number(tipAmount), tipMethods.includes(tipMethod) ? tipMethod : 'cash', list)
    : undefined;
  // A cash tip is kept out of the change (ADR-S100); the handed-over cash must cover it.
  const { amountTendered, change } = settleWithTip(paid, rawChange, tip);

  // ---- ADR-S106: the change, in the currencies the drawer can give
  /** Cash of each other currency this sale puts in the drawer: it can be given back as change. */
  const cashIn = useMemo(() => {
    const out: Record<string, number> = {};
    for (const t of list) {
      if (t.method === 'cash' && t.tenderCurrency) out[t.tenderCurrency] = (out[t.tenderCurrency] ?? 0) + (t.tenderAmount ?? 0);
    }
    return out;
  }, [list]);
  /** The same with the company's own cash of this sale, for what each drawer can give back. */
  const cashInAll = useMemo(() => {
    const out: Record<string, number> = { ...cashIn };
    list.forEach((t, i) => {
      if (t.method === 'cash' && !t.tenderCurrency) out[baseCode] = (out[baseCode] ?? 0) + (listRaw[i] ?? t.amount);
    });
    return out;
  }, [cashIn, list, listRaw, baseCode]);
  /** The tenders worth more than they pay. The server takes one, and it must be cash. */
  const overIndexes = list.map((t, i) => ((listRaw[i] ?? t.amount) > t.amount + EPS ? i : -1)).filter((i) => i >= 0);
  const overTender = overIndexes.length > 0 ? list[overIndexes[overIndexes.length - 1]] : undefined;
  const changeCurrencies = useMemo(() => (till ? till.currencies.filter(canGiveChangeIn) : []), [till]);
  /** Part of the sale is paid in another currency: its change in the company's own is given in round amounts. */
  const paidInOther = list.some((t) => !!t.tenderCurrency);
  const changeOptions = useMemo(
    () => (till && change > 0 && (changeCurrencies.length > 0 || paidInOther)
      ? suggestChange({ changeDue: change, till, overCurrency: overTender?.tenderCurrency, cashIn, rule: cashRule, paidInOther }) : []),
    [till, change, changeCurrencies, overTender?.tenderCurrency, cashIn, cashRule, paidInOther],
  );
  const typedChange = till && change > 0 && changeKey === 'other'
    ? changeFromAmounts({ changeDue: change, till, amounts: changeAmounts, cashIn, rule: cashRule, paidInOther }) : null;
  const pickedChange = changeOptions.find((o) => o.key === changeKey) ?? changeOptions[0];
  const changeLegs: ChangeLeg[] = typedChange ? typedChange.legs : pickedChange?.legs ?? [];
  /** What is handed over as change, and by how much that is more (or less) than the change due. */
  const given = changeOptions.length === 0 || typedChange?.error ? change : changeGiven(changeLegs, baseDecimals);
  const changeRounding = Number((given - change).toFixed(baseDecimals));
  /** The till knows a drawer cannot give this change: said before the server has to refuse the sale. */
  const changeShort = paidInOther || changeLegs.some((l) => l.currency !== baseCode)
    ? changeShortIn(changeLegs, till, cashInAll) : null;
  const changeError = !typedChange?.error
    ? (changeShort ? tx('The {{ccy}} drawer does not hold that much.', { ccy: changeShort }) : null)
    : typedChange.error.code === 'over' ? tx('This is worth more than the change due.')
      : typedChange.error.code === 'short' ? tx('The {{ccy}} drawer does not hold that much.', { ccy: typedChange.error.currency })
        : tx('{{ccy}} amounts take at most {{n}} decimals.', {
          ccy: typedChange.error.currency, n: till?.currencies.find((c) => c.currencyCode === typedChange.error!.currency)?.decimals ?? 0,
        });
  /** The change as the settle routes take it; undefined when the whole sale is in the company's currency. */
  const changeOut = change > 0 ? changePayload(changeLegs, baseCode, paidInOther) : undefined;
  /** A tender or part of the change is in another currency: the request names what was handed over on each tender. */
  const named = paidInOther || !!changeOut;
  const cashTip = tip?.method === 'cash' ? tip.amount : 0;
  /** The cash in the company's currency a cash tip (and the change) comes out of. */
  const baseCashIndex = (() => {
    const over = overIndexes.find((i) => list[i].method === 'cash' && !list[i].tenderCurrency);
    if (over !== undefined) return over;
    for (let i = list.length - 1; i >= 0; i--) if (list[i].method === 'cash' && !list[i].tenderCurrency) return i;
    return -1;
  })();
  // A cash tip is kept from cash in the company's currency (the server refuses it from other cash).
  const tipRefused = named && cashTip > 0 && (!!overTender?.tenderCurrency || baseCashIndex < 0);
  const tooManyOver = named && overIndexes.length > 1;

  // A-019: match the backend's ε (1e-6) — the old 0.01 slack let a 1-cent-short
  // tender through to the server, which then 400'd mid-payment.
  const canSettle = list.length > 0 && paid >= due - 0.000001 && !overTendered && !changeError && !tipRefused && !tooManyOver;

  /** Quick cash: add a cash tender of exactly this handed-over amount. */
  const addQuickCash = (amount: number) => {
    if (activeKind !== 'cash' || kindRemaining <= 0 || busy) return;
    const cash = TENDER_KIND_LABEL.cash ?? 'Cash';
    if (tenderCcy) {
      const value = valueAt(amount, tenderCcy.buy!.rate, tenderCcy.decimals, baseDecimals);
      const applied = Math.min(value, kindRemaining);
      if (!(applied > 0)) return;
      add({
        tender: { method: 'cash', amount: applied, tenderCurrency: tenderCcy.currencyCode, tenderAmount: amount, rateId: tenderCcy.buy!.rateId },
        raw: value, label: `${cash} · ${ccyAmount(amount, tenderCcy.currencyCode, tenderCcy.decimals)}`,
      });
      return;
    }
    const leg = tenderLeg({ entered: amount, remaining: kindRemaining, method: 'cash' });
    if (leg) add({ tender: { method: 'cash', amount: leg.amount }, raw: leg.raw, label: cash });
  };
  /** Quick amounts in the currency being entered. With till currencies the notes come from the server's list. */
  const quickCash = activeKind !== 'cash' || kindRemaining <= 0 ? []
    : tenderCcy
      ? quickTenderAmounts(amountCovering(kindRemaining, tenderCcy.buy!.rate, tenderCcy.decimals, baseDecimals), faces(tenderCcy), tenderCcy.decimals, 7)
      : till && faces(till.baseCurrency).length > 0
        ? quickTenderAmounts(kindRemaining, faces(till.baseCurrency), baseDecimals, 7)
        : quickCashAmounts(kindRemaining, orgCur(), 7);

  /** Pick the currency of the cash; the amount box moves to what is owed in it. */
  const pickCashCcy = (code: string) => {
    setCashCcy(code);
    setError(null);
    setTendered(restFor('cash', tenders, cashCurrencies.find((x) => x.currencyCode === code)));
    setTyped(false);
  };
  // A mobile-money or bank account held in another currency: the amount box moves to what it may take.
  useEffect(() => {
    if (!open || activeKind === 'cash') return;
    if (tenderCcy) { setTendered(tenderCcyMax > 0 ? String(tenderCcyMax) : ''); setTyped(false); }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tenderCcy?.currencyCode, activeKind, selectedMethod?.id]);

  const settle = async () => {
    if (!canSettle || busy) return;
    try {
      setBusy(true); setError(null);
      // ADR-S106: with another currency in the sale the cash handed over goes on its own tender: the one that was too
      // much, or (for a cash tip without change) the last cash in the company's currency.
      const tendersOut = !named ? list : list.map((t, i) => {
        if (i !== baseCashIndex) return t;
        const extra = Math.max((listRaw[i] ?? t.amount) - t.amount, cashTip);
        return extra > EPS ? { ...t, tenderAmount: t.amount + extra } : t;
      });
      await onSettle({
        tenders: tendersOut,
        transactionDiscountPercent: 0,
        // Only sent when the customer overpaid in cash (or left a cash tip); exact payments omit it.
        amountTendered: named ? undefined : amountTendered,
        change: named ? changeOut : undefined,
        changeValue: change,
        changeGiven: given,
        overrideById: overrideId,
        overridePin: overridePin,
        belowCostReason: overrideReason,
        tip,
      });
    } catch (e: any) {
      const refusal = e?.response?.data;
      if (refusal?.code === 'TILL_RATE_CHANGED') {
        // The rate moved while the dialog was open: amounts in that currency were worked out at the old one.
        const code = String(refusal.currency ?? '');
        const keep = tenders.map((t) => t.tenderCurrency !== code);
        setTenders((prev) => prev.filter((_, i) => keep[i]));
        setTenderRaw((prev) => prev.filter((_, i) => keep[i]));
        setTenderLabels((prev) => prev.filter((_, i) => keep[i]));
        setChangeKey(''); setChangeAmounts({});
        void refetchTill();
      }
      setError(paymentErrorMessage(e, tx('Payment failed')));
    } finally {
      setBusy(false);
    }
  };

  // Settle on account: no money collected now — books the sale to the customer's
  // AR (postpaid) via the credit pipeline. Routed to the parent, not a tender.
  const settleOnAccount = async () => {
    if (!onCreditSale || busy) return;
    try {
      setBusy(true); setError(null);
      await onCreditSale();
    } catch (e: any) {
      setError(paymentErrorMessage(e, tx('Credit settlement failed')));
    } finally {
      setBusy(false);
    }
  };

  /** Look the gift card up and default the amount to what it can cover. */
  const checkGiftCard = async () => {
    const code = giftCode.trim();
    if (!giftCardCodeValid(code)) { setError(tx('A gift card code is 4 to 40 letters, digits or dashes.')); return; }
    setGiftBusy(true); setError(null);
    try {
      const card = await fetchGiftCard(code);
      setGiftCard(card);
      if (card.status !== 'active') {
        setError(tx('Gift card is void or expired'));
      } else {
        setTendered(String(giftCardTenderDefault(card.balance, remaining, giftCardUsed(tenders, card.code))));
        setTyped(false);
      }
    } catch (e) {
      setGiftCard(null);
      setError(apiErrorMessage(e, tx('Gift card not found')));
    } finally {
      setGiftBusy(false);
    }
  };

  const requestOverride = async () => {
    const result = await onRequestOverride('discount');
    if (result) { setOverrideId(result.managerId); setOverridePin(result.pin); setOverrideReason(result.reason); }
  };

  /** Enter in one of the boxes: put the payment on the list, or settle once the list covers the bill. */
  const onEnter = () => {
    if (busy) return;
    if (canSettle && !covers && tendered.trim() === '') void settle();
    else addTender();
  };

  return (
    // While the payment is being sent the window stays: closing it would hide whether the customer has paid.
    <Dialog open={open} onOpenChange={(o) => { if (!o && !busy) onClose(); }}>
      <DialogContent
        className="sm:max-w-[860px] p-0 overflow-hidden"
        onKeyDown={(e) => {
          // Enter settles once the tenders cover the bill (the amount box handles its own Enter).
          const tag = (e.target as HTMLElement)?.tagName;
          if (e.key === 'Enter' && tag !== 'INPUT' && tag !== 'TEXTAREA' && tag !== 'BUTTON' && canSettle && !busy && !isCredit) {
            e.preventDefault();
            void settle();
          }
        }}
      >
        <DialogHeader className="bg-gradient-to-r from-emerald-500 to-emerald-700 text-white p-4">
          <DialogTitle className="text-white text-base font-bold flex items-center gap-2">
            <Wallet className="h-4 w-4" /> {tx('Charge')}
          </DialogTitle>
          <DialogDescription className="text-emerald-100 text-xs">
            {tx('Pay with one or many methods. Split by adding tenders until the total is covered.')}
          </DialogDescription>
        </DialogHeader>

        <div className="grid grid-cols-1 md:grid-cols-[1fr_320px]">
          <div className="p-4 space-y-3">
            {/* Method tabs */}
            <div className="grid grid-cols-3 sm:grid-cols-6 gap-2">
              {methods.map((m) => {
                const active = activeKind === m.key;
                return (
                  <button
                    key={m.key}
                    type="button"
                    className="flex flex-col items-center gap-1 p-2.5 rounded-lg border-2 transition-all"
                    style={{
                      borderColor: active ? m.color : '#e2e8f0',
                      background: active ? `${m.color}15` : '#fff',
                      color: active ? m.color : '#64748b',
                    }}
                    disabled={busy}
                    onClick={() => pickKind(m.key)}
                  >
                    {m.icon}
                    <span className="text-[11px] font-bold">{m.label}</span>
                    {m.methods.length > 1 ? (
                      <span className="text-[9px] font-semibold opacity-70">{m.methods.length} {tx('accounts')}</span>
                    ) : null}
                  </button>
                );
              })}
            </div>

            {isCredit ? (
              <div className="space-y-2">
                <div className="rounded-lg border-2 border-sky-200 bg-sky-50 p-4 space-y-1.5">
                  <div className="flex items-center gap-2 text-sky-800 font-bold text-sm">
                    <Wallet className="h-4 w-4" /> {tx('Settle on account (credit)')}
                  </div>
                  <p className="text-xs text-sky-700">
                    {tx('No money is collected now.')} {fmt(total)} {tx('is booked to the customer\'s account (AR) and stays unpaid until a payment is recorded against the invoice.')}
                  </p>
                </div>

                {!creditEnabled ? (
                  <div className="rounded-lg border-2 border-amber-200 bg-amber-50 p-4 space-y-2.5">
                    <div className="flex items-center gap-2 text-amber-800 font-bold text-sm">
                      <AlertTriangle className="h-4 w-4" /> {tx('No customer selected')}
                    </div>
                    <p className="text-xs text-amber-700">
                      {tx('An on-account sale has to be billed to a named customer — somebody has to owe the money. Walk-in customers must pay now.')}
                    </p>
                    {onPickCustomer ? (
                      <Button onClick={onPickCustomer} className="w-full bg-amber-600 hover:bg-amber-700">
                        <UserPlus className="h-4 w-4 mr-1" /> {tx('Select customer')}
                      </Button>
                    ) : null}
                  </div>
                ) : (
                  <div className="rounded-lg border border-slate-200 bg-white p-3 space-y-1.5 text-sm">
                    <div className="flex justify-between">
                      <span className="text-slate-500">{tx('Customer')}</span>
                      <span className="font-bold">{customerName ?? '—'}</span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-slate-500">{tx('Credit limit')}</span>
                      <span className="font-mono">
                        {!creditInfo ? '—' : creditInfo.creditLimit > 0 ? fmt(creditInfo.creditLimit)
                          : creditInfo.allowUnlimited === false ? tx('None set') : tx('No limit')}
                      </span>
                    </div>
                    <div className="flex justify-between">
                      <span className="text-slate-500">{tx('Already owing')}</span>
                      <span className="font-mono">{creditInfo ? fmt(creditInfo.outstanding) : '—'}</span>
                    </div>
                    {creditInfo?.available != null ? (
                      <div className="flex justify-between">
                        <span className="text-slate-500">{tx('Available')}</span>
                        <span className="font-mono font-bold text-emerald-600">{fmt(creditInfo.available)}</span>
                      </div>
                    ) : null}
                    <div className="flex justify-between border-t border-slate-200 pt-1.5">
                      <span className="text-slate-500">{tx('Owing after this sale')}</span>
                      <span className="font-mono font-bold">{creditInfo ? fmt(balanceAfter) : '—'}</span>
                    </div>
                  </div>
                )}

                {/* Never read before the connection was lost: unknown is not the same as "owes nothing, no limit". */}
                {creditEnabled && !creditInfo && offline ? (
                  <div className="flex items-start gap-2 rounded-lg border-2 border-amber-200 bg-amber-50 p-3 text-xs font-semibold text-amber-800">
                    <AlertTriangle className="h-4 w-4 shrink-0" /> {tx('No connection: the till does not know what this customer owes. The limit is checked when the sale is sent; over the limit it comes back under Rejected offline sales.')}
                  </div>
                ) : null}

                {creditEnabled && creditBlockReason ? (
                  <div className="flex items-start gap-2 rounded-lg border-2 border-rose-200 bg-rose-50 p-3 text-xs font-semibold text-rose-700">
                    <AlertTriangle className="h-4 w-4 shrink-0" /> {creditBlockReason}
                  </div>
                ) : null}
              </div>
            ) : (
            <>
            {/* Nothing configured for this kind — say what to do instead of failing on Add. */}
            {unconfigured ? (
              <div className="rounded-lg border-2 border-amber-200 bg-amber-50 p-4 space-y-2">
                <div className="flex items-center gap-2 text-amber-800 font-bold text-sm">
                  <AlertTriangle className="h-4 w-4" /> {tx('No account is set up yet for {{method}}.', { method: activeTile?.label ?? '' })}
                </div>
                <p className="text-xs text-amber-700">
                  {tx('This money has to land in a named finance account. Ask finance to add one under Cash and Banks and to connect it in Settings → Payment methods. Until then, take another method.')}
                </p>
                {maySetUp ? (
                  <Link
                    to="/settings/payment-methods"
                    className="inline-flex items-center gap-1.5 rounded-md bg-amber-600 px-3 py-1.5 text-xs font-bold text-white hover:bg-amber-700"
                  >
                    <Settings2 className="h-3.5 w-3.5" /> {tx('Open Payment methods')}
                  </Link>
                ) : null}
              </div>
            ) : null}

            {/* Provider step — only when a kind actually has a choice to make. */}
            {needsMethod && kindMethods.length > 1 ? (
              <div>
                <Label>{activeKind === 'mobile_money' ? tx('Mobile money provider') : tx('Account')}</Label>
                <div className="flex flex-wrap gap-2 mt-1">
                  {kindMethods.map((m) => {
                    const picked = selectedMethod?.id === m.id;
                    return (
                      <button
                        key={m.id}
                        type="button"
                        onClick={() => {
                          setMethodId(m.id); setError(null);
                          if (!typed || tenderCcy) { setTendered(restFor(activeKind, tenders)); setTyped(false); }
                        }}
                        className="rounded-full border-2 px-3 py-1.5 text-xs font-bold transition-all"
                        style={{
                          borderColor: picked ? activeTile?.color : '#e2e8f0',
                          background: picked ? `${activeTile?.color}15` : '#fff',
                          color: picked ? activeTile?.color : '#64748b',
                        }}
                      >
                        {m.provider ?? m.label}
                      </button>
                    );
                  })}
                </div>
              </div>
            ) : null}

            {/* The account is configuration, not a cashier decision — show it, don't ask. */}
            {needsMethod && selectedMethod?.accountId ? (
              <div className="flex items-center justify-between rounded-lg border border-slate-200 bg-slate-50 px-3 py-2">
                <span className="text-[11px] font-bold uppercase tracking-wide text-slate-500">{tx('Receiving account')}</span>
                <span className="flex items-center gap-1.5 text-sm font-bold text-slate-700">
                  {selectedMethod.accountName} · {selectedMethod.accountCode}
                  <Check className="h-3.5 w-3.5 text-emerald-600" />
                </span>
              </div>
            ) : null}
            {isGift ? (
              <div className="space-y-1.5" data-testid="gift-card-tender">
                <Label>{tx('Gift card code')}</Label>
                <div className="flex gap-2">
                  <Input value={giftCode} className="font-mono" placeholder={tx('Scan or type the code')} disabled={offline}
                    onChange={(e) => { setGiftCode(e.target.value); setGiftCard(null); }}
                    onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); void checkGiftCard(); } }} />
                  <Button type="button" variant="outline" disabled={offline || giftBusy || !giftCode.trim()} onClick={() => void checkGiftCard()}>
                    {giftBusy ? tx('Checking…') : tx('Check balance')}
                  </Button>
                </div>
                {offline ? (
                  <p className="text-xs text-amber-700">{tx('Gift cards are not available offline. Take another payment method.')}</p>
                ) : giftCard ? (
                  <p className="text-xs font-semibold text-pink-700">
                    {tx('Card {{code}}: {{balance}} left', { code: giftCard.code, balance: fmt(giftLeft) })}
                    {giftCard.expiresAt ? ' · ' + tx('expires {{d}}', { d: localDayOf(giftCard.expiresAt) }) : ''}
                  </p>
                ) : null}
              </div>
            ) : null}
            {/* ADR-S106: the currency of the cash, the company's own first. One tap; no rate to type. */}
            {activeKind === 'cash' && cashCurrencies.length > 0 ? (
              <div className="flex flex-wrap items-center gap-1.5" data-testid="tender-currencies" role="group" aria-label={tx('Currency of the cash')}>
                {[{ code: '', label: baseCode }, ...cashCurrencies.map((c) => ({ code: c.currencyCode, label: c.currencyCode }))].map((c) => {
                  const picked = cashCcy === c.code;
                  return (
                    <button
                      key={c.label}
                      type="button"
                      aria-pressed={picked}
                      onClick={() => pickCashCcy(c.code)}
                      className={`min-w-[64px] rounded-lg border-2 px-3 py-2 text-sm font-extrabold transition-all ${picked
                        ? 'border-emerald-600 bg-emerald-50 text-emerald-700' : 'border-slate-200 bg-white text-slate-600 hover:border-slate-300'}`}
                    >
                      {c.label}
                    </button>
                  );
                })}
              </div>
            ) : null}
            <div>
              <Label>
                {activeKind === 'cash' ? tx('Cash tendered') : tx('Amount to charge')}
                {tenderCcy ? ` (${tenderCcy.currencyCode})` : ''}
              </Label>
              <Input
                ref={amountRef}
                type="number"
                inputMode="decimal"
                value={tendered}
                onChange={(e) => { setTendered(e.target.value); setTyped(e.target.value.trim() !== ''); }}
                onFocus={(e) => e.target.select()}
                placeholder="0"
                className="text-right text-xl h-12 font-mono font-bold"
                autoFocus={!isGift}
                disabled={busy || unconfigured || accountCcyRefused || (isGift && (!giftCard || offline))}
                onKeyDown={(e) => {
                  const held = scanGuard.key(e.key, keyTime(e.nativeEvent), { tendered, typed });
                  if (held) {
                    // A barcode was read into this box: it is no amount.
                    e.preventDefault();
                    setTendered(held.tendered); setTyped(held.typed);
                    errorBeep();
                    setError(tx('That was a barcode, not an amount. Close this window to scan more items.'));
                    return;
                  }
                  if (e.key !== 'Enter') return;
                  e.preventDefault();
                  onEnter();
                }}
              />
              {tenderCcy ? (
                <p className="mt-1 text-xs font-semibold text-slate-600" data-testid="tender-rate-line" dir="ltr">
                  {ccyAmount(tenderValid ? tenderNum : 0, tenderCcy.currencyCode, tenderCcy.decimals)} = {fmt(tenderValid ? tenderValue : 0)}
                  <span className="font-normal text-slate-500"> · 1 {tenderCcy.currencyCode} = {baseCode} {rateText(tenderCcy.buy!.rate)}</span>
                </p>
              ) : null}
              {/* Since when the rate holds; an old one is said, never refused: the drawer takes what the manager set. */}
              {tenderCcy?.buy?.inForceSince ? (
                rateIsOld(tenderCcy.buy.inForceSince, posSettings?.multiCurrency?.rateOldAfterHours) ? (
                  <p className="mt-1 flex items-center gap-1 text-xs font-semibold text-amber-700" data-testid="tender-rate-old">
                    <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                    {tx('This rate is from {{when}}. Ask a manager whether it still holds.', { when: rateSince(tenderCcy.buy.inForceSince) })}
                  </p>
                ) : (
                  <p className="mt-0.5 text-[11px] text-slate-500" data-testid="tender-rate-since">
                    {tx('Rate since {{when}}', { when: rateSince(tenderCcy.buy.inForceSince) })}
                  </p>
                )
              ) : null}
              {quickCash.length > 0 && !unconfigured ? (
                <div className="flex flex-wrap gap-1.5 mt-2" data-testid="quick-cash">
                  {quickCash.map((a, i) => (
                    <button
                      key={a}
                      type="button"
                      className="px-2.5 py-1.5 rounded-md border border-emerald-300 bg-emerald-50 text-emerald-800 text-xs font-bold hover:bg-emerald-100"
                      onClick={() => addQuickCash(a)}
                    >
                      {i === 0 ? tx('Exact') + ' ' : ''}{tenderCcy ? ccyAmount(a, tenderCcy.currencyCode, tenderCcy.decimals) : Number(a).toLocaleString()}
                    </button>
                  ))}
                </div>
              ) : null}
              {activeKind === 'store_credit' ? (
                <div className="flex items-center gap-2 mt-2 text-xs">
                  <span className="font-semibold text-sky-700">{tx('Available credit:')} {fmt(availableCredit)}</span>
                  <button
                    type="button"
                    className="px-2.5 py-1 rounded-md bg-sky-100 text-sky-700 hover:bg-sky-200 font-bold disabled:opacity-50"
                    disabled={availableCredit <= 0}
                    onClick={() => setTendered(String(Math.min(remaining, availableCredit)))}
                  >
                    {tx('Use max')}
                  </button>
                </div>
              ) : null}
            </div>

            {activeKind !== 'cash' && activeKind !== 'store_credit' && !isGift && !unconfigured ? (
              <div>
                <Label>
                  {tx('Reference / transaction id')} {selectedMethod?.requiresReference ? tx('(required)') : tx('(optional)')}
                </Label>
                <Input
                  value={reference}
                  onChange={(e) => setReference(e.target.value)}
                  disabled={busy}
                  onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); onEnter(); } }}
                  placeholder={tx('e.g. {{id}}', { id: selectedMethod?.provider ? `${selectedMethod.provider.toUpperCase()}-12345` : '1234567890' })}
                  className="font-mono"
                />
              </div>
            ) : null}

            <Button
              onClick={addTender}
              disabled={busy || blockedReason != null}
              className="w-full"
              style={{ background: activeTile?.color }}
            >
              <Plus className="h-4 w-4 mr-1" /> {tx('Add')} {payName} — {tenderCcy ? ccyAmount(tenderValid ? tenderNum : 0, tenderCcy.currencyCode, tenderCcy.decimals) : fmt(activeKind === 'cash' ? (tenderValid ? tenderNum : kindRemaining) : Math.min(tenderValid ? tenderNum : kindRemaining, activeKind === 'store_credit' ? Math.min(kindRemaining, availableCredit) : isGift ? Math.min(kindRemaining, giftLeft) : kindRemaining))}
            </Button>

            {/* Never leave a dead button unexplained. */}
            {blockedReason ? (
              <p className="text-center text-xs font-semibold text-slate-500">{blockedReason}</p>
            ) : null}
            </>

            )}

            {overTendered ? (
              <p className="text-sm text-amber-700">{tx('The total changed to {{v1}}. Remove a payment and enter it again.', { v1: fmt(due) })}</p>
            ) : null}
            {error ? <p className="text-sm text-rose-600">{error}</p> : null}
          </div>

          {/* Right column: total + tenders + settle */}
          <div className="bg-slate-50 border-l border-slate-200 p-4 flex flex-col">
            <div className="text-center mb-3">
              <div className="text-xs uppercase tracking-wider text-slate-500">{tx('Total due')}</div>
              <div className="text-3xl font-extrabold text-slate-800 mt-1">{fmt(shownDue)}</div>
              {rounded ? (
                <div className="text-[11px] text-slate-500 mt-1" data-testid="cash-rounding">
                  {cashBill - paidOtherwise <= EPS
                    ? tx('Bill {{v1}} (rounding {{v2}})', { v1: fmtWhole(total), v2: fmtWhole(cashBill - total) })
                    : paidOtherwise > 0
                    ? tx('Bill {{v1}} · in cash {{v2}} (rounding {{v3}})', { v1: fmtWhole(total), v2: fmtWhole(cashBill - paidOtherwise), v3: fmtWhole(cashBill - total) })
                    : tx('Bill {{v1}} · cash total {{v2}} (rounding {{v3}})', { v1: fmtWhole(total), v2: fmtWhole(cashBill), v3: fmtWhole(cashBill - total) })}
                </div>
              ) : null}
            </div>
            <div className="space-y-1 text-sm">
              <div className="flex justify-between"><span>{tx('Tenders entered')}</span><span className="font-mono">{fmt(paid)}</span></div>
              <div className="flex justify-between font-bold text-emerald-600"><span>{tx('Remaining')}</span><span className="font-mono">{fmt(stillOwed)}</span></div>
              {change > 0 ? (
                <div className="flex justify-between font-bold text-amber-600" data-testid="change-given"><span>{tx('Change')}</span><span className="font-mono">{fmt(given)}</span></div>
              ) : null}
              {change > 0 && changeRounding !== 0 ? (
                <div className="text-end text-[11px] text-slate-500" data-testid="change-rounding">
                  {tx('Due {{v1}} (rounding {{v2}})', { v1: fmtWhole(change), v2: fmtWhole(changeRounding) })}
                </div>
              ) : null}
            </div>
            {/* ADR-S106: how the change is given. The first choice (all in the company's currency) is already picked. */}
            {change > 0 && changeCurrencies.length > 0 && changeOptions.some((o) => o.legs.length > 0) ? (
              <div className="mt-2 rounded border border-amber-200 bg-amber-50 p-2 space-y-1.5" data-testid="change-options">
                <div className="text-[11px] font-bold uppercase tracking-wide text-amber-800">{tx('Give the change as')}</div>
                <div className="flex flex-wrap gap-1.5">
                  {changeOptions.map((o) => {
                    const picked = changeKey !== 'other' && pickedChange?.key === o.key;
                    return (
                      <button
                        key={o.key}
                        type="button"
                        dir="ltr"
                        aria-pressed={picked}
                        onClick={() => setChangeKey(o.key === baseCode ? '' : o.key)}
                        className={`rounded-md border-2 px-2 py-1.5 text-xs font-bold ${picked
                          ? 'border-amber-600 bg-white text-amber-800' : 'border-amber-200 bg-amber-50 text-amber-700 hover:border-amber-400'}`}
                      >
                        {o.legs.map((l) => ccyAmount(l.amount, l.currency, l.currency === baseCode ? baseDecimals
                          : till?.currencies.find((c) => c.currencyCode === l.currency)?.decimals ?? 2)).join(' + ')}
                      </button>
                    );
                  })}
                  <button
                    type="button"
                    aria-pressed={changeKey === 'other'}
                    onClick={() => setChangeKey('other')}
                    className={`rounded-md border-2 px-2 py-1.5 text-xs font-bold ${changeKey === 'other'
                      ? 'border-amber-600 bg-white text-amber-800' : 'border-amber-200 bg-amber-50 text-amber-700 hover:border-amber-400'}`}
                  >
                    {tx('Other')}
                  </button>
                </div>
                {changeKey === 'other' ? (
                  <div className="space-y-1">
                    {changeCurrencies.map((c) => (
                      <div key={c.currencyCode} className="flex items-center gap-1.5">
                        <span className="w-10 text-xs font-bold text-amber-800">{c.currencyCode}</span>
                        <Input
                          type="number" min={0} inputMode="decimal" className="h-8 text-sm text-right font-mono" placeholder="0"
                          aria-label={tx('Change in {{ccy}}', { ccy: c.currencyCode })}
                          value={changeAmounts[c.currencyCode] ?? ''}
                          onChange={(e) => setChangeAmounts((prev) => ({ ...prev, [c.currencyCode]: e.target.value }))}
                        />
                      </div>
                    ))}
                    {!changeError ? (
                      <div className="flex justify-between text-xs font-semibold text-amber-800" dir="ltr">
                        <span>{tx('Rest in {{ccy}}', { ccy: baseCode })}</span>
                        <span className="font-mono">{fmt(changeLegs.find((l) => l.currency === baseCode)?.amount ?? 0)}</span>
                      </div>
                    ) : null}
                  </div>
                ) : null}
                {changeError ? <p className="text-xs font-semibold text-rose-600">{changeError}</p> : null}
              </div>
            ) : null}
            {tooManyOver ? (
              <p className="mt-2 text-xs font-semibold text-rose-600">{tx('Only one payment may be more than what is owed. Remove a payment and enter it again.')}</p>
            ) : null}
            {tipsEnabled && !isCredit ? (
              <div className="mt-2 rounded border border-slate-200 bg-white p-2 space-y-1.5" data-testid="tip-input">
                <Label className="text-xs text-slate-600">{tx('Tip (not part of the bill)')}</Label>
                <div className="flex gap-1.5">
                  <Input
                    type="number" min={0} inputMode="decimal" className="h-8 text-sm"
                    placeholder="0" value={tipAmount} onChange={(e) => setTipAmount(e.target.value)}
                  />
                  <select
                    className="h-8 rounded border border-slate-300 text-xs px-1"
                    value={tipMethods.includes(tipMethod) ? tipMethod : 'cash'}
                    onChange={(e) => setTipMethod(e.target.value as TipMethod)}
                    aria-label={tx('Tip paid by')}
                  >
                    {tipMethods.map((m) => <option key={m} value={m}>{TENDER_KIND_LABEL[m] ?? m}</option>)}
                  </select>
                </div>
                {tip ? (
                  <div className="flex justify-between text-xs text-indigo-700"><span>{tx('Tip')}</span><span className="font-mono">{fmt(tip.amount)}</span></div>
                ) : null}
                {tipRefused ? (
                  <p className="text-xs font-semibold text-rose-600">
                    {tx('A cash tip is taken from {{ccy}} cash. Take it by another method or record the tip on its own.', { ccy: baseCode })}
                  </p>
                ) : null}
              </div>
            ) : null}
            <div className="mt-3 flex-1 overflow-y-auto space-y-1.5">
              {list.length === 0 ? (
                <p className="text-xs text-slate-400 text-center mt-4">{tx('No tenders yet')}</p>
              ) : null}
              {tenders.map((t, i) => (
                <div key={i} className="flex items-center justify-between bg-white rounded border border-slate-200 px-2 py-1.5 text-xs">
                  <div className="flex items-center gap-1.5">
                    <span className="w-2 h-2 rounded-full" style={{ background: TENDER_KIND_COLOR[t.method] }} />
                    <span className="font-bold">{tenderLabels[i] ?? TENDER_KIND_LABEL[t.method] ?? t.method.replace('_', ' ')}</span>
                  </div>
                  <div className="flex items-center gap-1.5">
                    <span className="font-mono font-bold">{fmt(t.amount)}</span>
                    <button type="button" disabled={busy} onClick={() => removeTender(i)} aria-label={tx('Remove this payment')}
                      className="-m-1 p-1 text-rose-500 hover:text-rose-700 disabled:opacity-40"><X className="h-3.5 w-3.5" /></button>
                  </div>
                </div>
              ))}
              {/* The amount being typed covers the rest: it is part of what Settle records. */}
              {covers && entry ? (
                <div className="flex items-center justify-between rounded border border-dashed border-slate-300 bg-white/60 px-2 py-1.5 text-xs" data-testid="typed-tender">
                  <div className="flex items-center gap-1.5">
                    <span className="w-2 h-2 rounded-full" style={{ background: TENDER_KIND_COLOR[entry.tender.method] }} />
                    <span className="font-bold">{entry.label}</span>
                  </div>
                  <span className="font-mono font-bold">{fmt(entry.tender.amount)}</span>
                </div>
              ) : null}
            </div>

            {/* Optional manager override indicator (already verified upstream via parent) */}
            {overrideId ? (
              <div className="mt-2 text-[11px] bg-emerald-50 text-emerald-700 border border-emerald-200 rounded px-2 py-1">
                {tx('✓ Manager override applied')}
              </div>
            ) : null}

            <Button
              onClick={isCredit ? settleOnAccount : settle}
              disabled={busy || (isCredit ? creditBlockReason != null : !canSettle)}
              className="w-full mt-3 h-12 text-base"
              style={{ background: isCredit ? '#0284c7' : '#16a34a' }}
            >
              {busy
                ? tx('Processing…')
                : isCredit
                  ? <><Wallet className="h-4 w-4 mr-1" /> {tx('Charge')} {fmt(total)} {tx('to account')}</>
                  : <><Check className="h-4 w-4 mr-1" /> {tx('Settle')} {fmt(shownDue)}</>}
            </Button>
          </div>
        </div>

        <DialogFooter className="border-t border-slate-200 p-3 bg-slate-50">
          <Button variant="ghost" onClick={onClose} disabled={busy}>{tx('Cancel')}</Button>
          {/* A discount above the organisation's approval tier and no override yet: let the cashier ask for one. */}
          {overrideOffered(effectiveDiscountPercent, overrideThresholdPercent) && !overrideId ? (
            <Button onClick={requestOverride} variant="outline" className="border-amber-300 text-amber-700">
              {tx('Request manager override')}
            </Button>
          ) : null}
          {/* Postpaid credit is now a payment mode ("Credit") in the method grid. */}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};