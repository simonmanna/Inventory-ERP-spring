/**
 * Retail till extras (R-series): settings form, gift cards, no-receipt returns and fiscal status. Pure, unit-tested.
 * Contract: docs/spec/pos-retail.md.
 */
import type { RetailSettings } from './api';
import { tx } from '@/lib/i18n/tx';

/* ------------------------------------------------------------------ settings */

/** Every retail setting, filled in with the server's documented defaults. */
export interface RetailSettingsForm {
  cashRounding: { increment: number; mode: 'nearest' | 'down' | 'up'; appliesTo: 'cash' | 'all' };
  serialCapture: 'off' | 'prompt' | 'required';
  lotCapture: 'auto' | 'prompt';
  expiredStock: 'allow' | 'warn' | 'block';
  scaleBarcode: {
    enabled: boolean;
    /** Comma / space separated in the form; a list on the wire. */
    prefixes: string;
    itemDigits: number;
    valueDigits: number;
    valueType: 'weight' | 'price';
    valueDecimals: number;
  };
  /** '' = no limit. */
  returnWindowDays: string;
  refundToStoreCredit: boolean;
  noSaleRequiresApproval: boolean;
  belowCostRequiresApproval: boolean;
  minimumMarginRequiresApproval: boolean;
  autoPrintReceipt: boolean;
  taxExemptCustomers: boolean;
  noReceiptReturns: 'off' | 'store_credit' | 'any';
  removalsRequireApproval: boolean;
  /** '' = never. */
  idleLockMinutes: string;
  registeredTillsOnly: boolean;
}

const DEFAULT_PREFIXES = ['20', '21', '22', '23', '24', '25', '26', '27', '28', '29'];

const pick = <T extends string>(v: unknown, allowed: readonly T[], fallback: T): T =>
  (allowed as readonly unknown[]).includes(v) ? (v as T) : fallback;

const num = (v: unknown, fallback: number): number => {
  const n = Number(v);
  return v != null && v !== '' && Number.isFinite(n) ? n : fallback;
};

/** The form from `GET /pos/settings` → `retail` (absent fields take the documented defaults). */
export function retailSettingsForm(raw?: RetailSettings | null): RetailSettingsForm {
  const r = raw ?? {};
  const cr = r.cashRounding ?? {};
  const sb = r.scaleBarcode ?? {};
  return {
    cashRounding: {
      increment: num(cr.increment, 0),
      mode: pick(cr.mode, ['nearest', 'down', 'up'] as const, 'nearest'),
      appliesTo: pick(cr.appliesTo, ['cash', 'all'] as const, 'cash'),
    },
    serialCapture: pick(r.serialCapture, ['off', 'prompt', 'required'] as const, 'prompt'),
    lotCapture: pick(r.lotCapture, ['auto', 'prompt'] as const, 'auto'),
    expiredStock: pick(r.expiredStock, ['allow', 'warn', 'block'] as const, 'warn'),
    scaleBarcode: {
      enabled: sb.enabled === true,
      prefixes: (Array.isArray(sb.prefixes) ? sb.prefixes : DEFAULT_PREFIXES).join(', '),
      itemDigits: num(sb.itemDigits, 5),
      valueDigits: num(sb.valueDigits, 5),
      valueType: pick(sb.valueType, ['weight', 'price'] as const, 'weight'),
      valueDecimals: num(sb.valueDecimals, 3),
    },
    returnWindowDays: r.returnWindowDays == null ? '' : String(r.returnWindowDays),
    refundToStoreCredit: r.refundToStoreCredit !== false,
    noSaleRequiresApproval: r.noSaleRequiresApproval === true,
    belowCostRequiresApproval: r.belowCostRequiresApproval === true,
    minimumMarginRequiresApproval: r.minimumMarginRequiresApproval === true,
    autoPrintReceipt: r.autoPrintReceipt === true,
    taxExemptCustomers: r.taxExemptCustomers !== false,
    noReceiptReturns: pick(r.noReceiptReturns, ['off', 'store_credit', 'any'] as const, 'store_credit'),
    removalsRequireApproval: r.removalsRequireApproval === true,
    idleLockMinutes: r.idleLockMinutes == null ? '' : String(r.idleLockMinutes),
    registeredTillsOnly: r.registeredTillsOnly === true,
  };
}

/** "20, 21 22;23" → ["20","21","22","23"] (digits only, no duplicates). */
export function parsePrefixes(text: string): string[] {
  const out: string[] = [];
  for (const p of text.split(/[\s,;]+/)) {
    const t = p.trim();
    if (/^\d+$/.test(t) && !out.includes(t)) out.push(t);
  }
  return out;
}

/** Why the form cannot be saved (null = it can). */
export function retailSettingsError(f: RetailSettingsForm): string | null {
  if (!(f.cashRounding.increment >= 0)) return tx('The cash rounding increment must be zero or more');
  if (f.returnWindowDays.trim() !== '') {
    const d = Number(f.returnWindowDays);
    if (!Number.isInteger(d) || d < 0) return tx('The return window must be a whole number of days');
  }
  if (f.idleLockMinutes.trim() !== '') {
    const m = Number(f.idleLockMinutes);
    if (!Number.isInteger(m) || m < 1 || m > 240) return tx('The till can lock after 1 to 240 minutes');
  }
  if (f.scaleBarcode.enabled) {
    if (parsePrefixes(f.scaleBarcode.prefixes).length === 0) return tx('Enter at least one scale barcode prefix');
    const { itemDigits, valueDigits, valueDecimals } = f.scaleBarcode;
    if (![itemDigits, valueDigits].every((n) => Number.isInteger(n) && n >= 1)) return tx('Scale barcode digits must be whole numbers of 1 or more');
    if (!Number.isInteger(valueDecimals) || valueDecimals < 0 || valueDecimals > valueDigits) {
      return tx('Scale barcode decimals must be between 0 and the value digits');
    }
  }
  return null;
}

/** The `retail` object for `PATCH /pos/settings` (the whole section; the server merges it). */
export function retailSettingsPatch(f: RetailSettingsForm): Required<Omit<RetailSettings, 'scaleBarcode' | 'cashRounding'>> & {
  cashRounding: RetailSettingsForm['cashRounding'];
  scaleBarcode: Omit<RetailSettingsForm['scaleBarcode'], 'prefixes'> & { prefixes: string[] };
} {
  const days = f.returnWindowDays.trim();
  return {
    cashRounding: { increment: Math.max(0, Number(f.cashRounding.increment) || 0), mode: f.cashRounding.mode, appliesTo: f.cashRounding.appliesTo },
    serialCapture: f.serialCapture,
    lotCapture: f.lotCapture,
    expiredStock: f.expiredStock,
    scaleBarcode: {
      enabled: f.scaleBarcode.enabled,
      prefixes: parsePrefixes(f.scaleBarcode.prefixes),
      itemDigits: Number(f.scaleBarcode.itemDigits),
      valueDigits: Number(f.scaleBarcode.valueDigits),
      valueType: f.scaleBarcode.valueType,
      valueDecimals: Number(f.scaleBarcode.valueDecimals),
    },
    returnWindowDays: days === '' ? null : Number(days),
    removalsRequireApproval: f.removalsRequireApproval,
    idleLockMinutes: f.idleLockMinutes.trim() === '' ? null : Number(f.idleLockMinutes),
    registeredTillsOnly: f.registeredTillsOnly,
    refundToStoreCredit: f.refundToStoreCredit,
    noSaleRequiresApproval: f.noSaleRequiresApproval,
    belowCostRequiresApproval: f.belowCostRequiresApproval,
    minimumMarginRequiresApproval: f.minimumMarginRequiresApproval,
    autoPrintReceipt: f.autoPrintReceipt,
    taxExemptCustomers: f.taxExemptCustomers,
    noReceiptReturns: f.noReceiptReturns,
  };
}

/* ------------------------------------------------------------------ gift cards */

export interface GiftCard {
  id: string;
  code: string;
  initialAmount: number | string;
  balance: number | string;
  status: string;
  expiresAt: string | null;
  partnerId: string | null;
}

/** A code the server accepts: 4–40 letters, digits or dashes. */
export function giftCardCodeValid(code: string): boolean {
  return /^[A-Za-z0-9-]{4,40}$/.test(code.trim());
}

/** What gift-card tenders already take from this card in the open payment. */
export function giftCardUsed(tenders: Array<{ method: string; amount: number; reference?: string }>, code: string): number {
  const c = code.trim().toLowerCase();
  return tenders
    .filter((t) => t.method === 'gift_card' && (t.reference ?? '').trim().toLowerCase() === c)
    .reduce((s, t) => s + (Number(t.amount) || 0), 0);
}

/** The default gift-card tender: what is left on the card (after tenders already using it), capped at what is owed. */
export function giftCardTenderDefault(balance: number | string, remaining: number, alreadyUsed = 0): number {
  const left = Math.max(0, (Number(balance) || 0) - alreadyUsed);
  return Math.max(0, Math.min(left, Math.max(0, remaining)));
}

/* ------------------------------------------------------------------ no-receipt return */

export interface NoReceiptLine {
  key: string;
  productId: string;
  variantId?: string;
  name: string;
  quantity: number;
  /** The catalog price (the server's ceiling). */
  catalogPrice: number;
  /** The price the cashier refunds at, when lower than the catalog ('' = the catalog price). */
  unitPrice: string;
}

/** The unit price the server will refund: min(catalog price, given price). */
export function noReceiptUnitPrice(l: Pick<NoReceiptLine, 'catalogPrice' | 'unitPrice'>): number {
  const given = l.unitPrice.trim() === '' ? NaN : Number(l.unitPrice);
  return Number.isFinite(given) && given >= 0 ? Math.min(l.catalogPrice, given) : l.catalogPrice;
}

/** Estimated refund (tax inclusive as the catalog price is; the server's answer is authoritative). */
export function noReceiptTotal(lines: NoReceiptLine[]): number {
  return lines.reduce((s, l) => s + noReceiptUnitPrice(l) * (Number(l.quantity) || 0), 0);
}

/** Refund destinations the policy allows ('off' → none: the action is hidden). */
export function noReceiptRefundOptions(policy: string | undefined): Array<'cash' | 'store_credit'> {
  if (policy === 'any') return ['cash', 'store_credit'];
  if (policy === 'store_credit') return ['store_credit'];
  return [];
}

/** Add a line, or one more of a line already there (same product + variant). */
export function addNoReceiptLine(lines: NoReceiptLine[], hit: Omit<NoReceiptLine, 'key' | 'quantity' | 'unitPrice'> & { quantity?: number }): NoReceiptLine[] {
  const i = lines.findIndex((l) => l.productId === hit.productId && (l.variantId ?? '') === (hit.variantId ?? ''));
  const qty = hit.quantity && hit.quantity > 0 ? hit.quantity : 1;
  if (i >= 0) return lines.map((l, j) => (j === i ? { ...l, quantity: l.quantity + qty } : l));
  return [...lines, {
    key: `${hit.productId}:${hit.variantId ?? ''}`, productId: hit.productId, variantId: hit.variantId, name: hit.name,
    quantity: qty, catalogPrice: hit.catalogPrice, unitPrice: '',
  }];
}

export interface NoReceiptInput {
  lines: NoReceiptLine[];
  reason: string;
  refundTo: 'cash' | 'store_credit';
  partnerId?: string | null;
  policy: string | undefined;
}

/** Why the return cannot be submitted (null = it can). Mirrors the server's refusals. */
export function noReceiptBlocker(i: NoReceiptInput): string | null {
  const allowed = noReceiptRefundOptions(i.policy);
  if (allowed.length === 0) return tx('No-receipt returns are turned off');
  if (!allowed.includes(i.refundTo)) return tx('No-receipt returns are refunded to store credit only');
  if (i.lines.length === 0) return tx('Add the items being returned');
  if (i.lines.some((l) => !(Number(l.quantity) > 0))) return tx('Every line needs a quantity above zero');
  if (!i.reason.trim()) return tx('Enter a reason for the return');
  if (i.refundTo === 'store_credit' && !i.partnerId) return tx('A refund to store credit needs a named customer');
  return null;
}

/** The `lines` of `POST /pos/returns/no-receipt` (unitPrice only when the cashier lowered it). */
export function noReceiptLinesPayload(lines: NoReceiptLine[]) {
  return lines.map((l) => {
    const price = noReceiptUnitPrice(l);
    return {
      productId: l.productId,
      ...(l.variantId ? { variantId: l.variantId } : {}),
      quantity: Number(l.quantity),
      ...(l.unitPrice.trim() !== '' && price < l.catalogPrice ? { unitPrice: price } : {}),
    };
  });
}

/* ------------------------------------------------------------------ fiscal */

export type FiscalStatus = 'pending' | 'sent' | 'unknown' | 'review' | 'succeeded' | 'failed';

export interface FiscalOperation {
  id: string;
  operation: 'issue' | 'credit_note' | string;
  status: FiscalStatus | string;
  attempts: number;
  lastError: string | null;
  fiscalNumber: string | null;
  createdAt: string;
  updatedAt?: string;
  [extra: string]: unknown;
}

/** Badge colour classes per status. */
export function fiscalStatusTone(status: string): string {
  switch (status) {
    case 'succeeded': return 'bg-emerald-100 text-emerald-800 border-emerald-200';
    case 'failed': return 'bg-rose-100 text-rose-800 border-rose-200';
    case 'review':
    case 'unknown': return 'bg-amber-100 text-amber-800 border-amber-200';
    default: return 'bg-slate-100 text-slate-700 border-slate-200';
  }
}

/** Retry re-sends open operations and re-queues a failed issue: offered while any operation is not succeeded. */
export function fiscalCanRetry(rows: Array<Pick<FiscalOperation, 'status'>>): boolean {
  return rows.some((r) => r.status !== 'succeeded');
}

/** Resolve by hand only applies to an operation whose outcome is unknown (status `review` or `unknown`). */
export function fiscalCanResolve(row: Pick<FiscalOperation, 'status'>): boolean {
  return row.status === 'review' || row.status === 'unknown';
}

/** Why a resolve cannot be sent (null = it can). `issued` needs the fiscal number; a note is always required. */
export function fiscalResolveBlocker(resolution: 'issued' | 'not_received', fiscalNumber: string, note: string): string | null {
  if (resolution === 'issued' && !fiscalNumber.trim()) return tx('Enter the fiscal document number (FDN) the authority issued');
  if (!note.trim()) return tx('Enter a note explaining how this was checked');
  return null;
}
