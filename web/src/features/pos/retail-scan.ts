/**
 * Retail till scanning (R-series, audit 2026-12-01 P0-2/P1). Pure helpers — no React, no axios — so they are
 * unit-tested in isolation; the terminal wires them to the DOM and the API.
 *
 * - `WedgeBuffer`: a keyboard-wedge scanner "types" a code fast (a few ms per key) and ends it with Enter (or Tab).
 *   Keys that arrive slower than `maxGapMs` are a person typing and start a new buffer.
 * - `createScanQueue`: scans are processed one at a time, in arrival order; a scan that arrives during a lookup waits
 *   its turn instead of being lost or concatenated with the next one.
 * - `createScanLookup`: the server answers a scan; the till's own list does when the server cannot or is slow.
 * - `pickLookupRow` / `lookupRowToHit` / `resolveBarcodeToHit` / `matchOffline`: turn a code into one cart line.
 */
import { companyClock, localDay, localDayOf } from '@/lib/dates';

/**
 * When the key was pressed (the event's own time), not when the till got to it: a busy page must not split one
 * scanner burst into two because the queued keys were handled late.
 */
export function keyTime(e: { timeStamp?: number }): number {
  return typeof e.timeStamp === 'number' && e.timeStamp > 0 ? e.timeStamp : performance.now();
}

/** Keyboard-wedge capture outside the search box. */
export class WedgeBuffer {
  private buf = '';
  private last = 0;
  private skipped = 0;
  private cut = false;

  constructor(private readonly maxGapMs = 50, private readonly minLength = 3) {}

  /**
   * Feed one keydown. Returns the completed code when a terminator ends a fast burst, else null. A printable key
   * after a pause longer than `maxGapMs` restarts the buffer (a person typing, not a scanner).
   */
  key(key: string, at: number): string | null {
    if (this.skipped && at - this.skipped <= this.maxGapMs * (key === 'Enter' || key === 'Tab' ? 4 : 1)) {
      // The start of this burst went elsewhere: what is left of the code is not a code.
      if (key === 'Enter' || key === 'Tab') { this.reset(); this.cut = true; } else this.skipped = at;
      return null;
    }
    this.skipped = 0;
    if (key === 'Enter' || key === 'Tab') {
      const code = this.buf;
      const fresh = at - this.last <= this.maxGapMs * 4; // the terminator follows the last digit closely
      this.reset();
      return code.length >= this.minLength && fresh ? code : null;
    }
    if (key.length !== 1) {
      if (key !== 'Shift') this.reset();
      return null;
    }
    if (this.buf && at - this.last > this.maxGapMs) this.buf = '';
    this.buf += key;
    this.last = at;
    return null;
  }

  /** A printable key that went elsewhere (a window was open): the rest of the same burst is not taken for a code. */
  skip(key: string, at: number): void {
    this.reset();
    if (key.length === 1) this.skipped = at;
  }

  /** True once after a burst that lost its start: the cashier scans again. */
  takeCut(): boolean {
    const was = this.cut;
    this.cut = false;
    return was;
  }

  /** True while a fast burst is being collected (the caller may swallow the key). */
  get collecting(): boolean {
    return this.buf.length > 0;
  }

  reset(): void {
    this.buf = '';
    this.last = 0;
    this.skipped = 0;
  }
}

/**
 * Keeps a scanned code out of a box meant for an amount: a bottle read while the payment window is open would become
 * the amount paid. Feed it every keydown with what the box holds; when a fast burst turns out to be a code it answers
 * with what the box held before that burst, to be put back. A person typing "50000" is far slower than a scanner.
 */
export class ScanGuard<T> {
  private before: T | null = null;
  private last = 0;
  private readonly wedge: WedgeBuffer;

  constructor(private readonly maxGapMs = 50) {
    this.wedge = new WedgeBuffer(maxGapMs);
  }

  key(key: string, at: number, held: T): T | null {
    if (!this.wedge.collecting || at - this.last > this.maxGapMs) this.before = held;
    if (key.length === 1) this.last = at;
    const code = this.wedge.key(key, at);
    return code && (code.length >= 8 || !/^[\d.,]+$/.test(code)) ? this.before : null;
  }
}

/**
 * The code to look up when Enter (or a scanner's Tab) lands in the search box. A scanner that fires while a name is
 * still in the box adds its code to it ("absolut5449000000996"): only the fast burst is the code then. When everything
 * around the burst is digits the whole text counts (a number typed by hand, or a scanner slow on its first digits). A
 * burst that began before the cursor was in the box is longer than the text: the burst counts.
 */
export function codeInBox(boxText: string, burst: string | null): string {
  const text = boxText.trim();
  const code = burst?.trim() ?? '';
  if (!code) return text;
  if (code.endsWith(text)) return code;
  const at = text.lastIndexOf(code);
  if (at < 0) return text;
  return /^\d*$/.test(text.slice(0, at) + text.slice(at + code.length)) ? text : code;
}

/** A FIFO that runs `process` for one code at a time. A failing scan never blocks the next one. */
export function createScanQueue(process: (code: string) => Promise<void>) {
  let chain: Promise<void> = Promise.resolve();
  let pending = 0;
  return {
    push(code: string): Promise<void> {
      pending += 1;
      chain = chain
        .then(() => process(code))
        .catch(() => undefined)
        .finally(() => { pending -= 1; });
      return chain;
    },
    get size(): number {
      return pending;
    },
  };
}

/** One resolved scan, ready to become a cart line. */
export interface ScanHit {
  productId?: string;
  menuItemId?: string;
  name: string;
  sku?: string;
  unitPrice: number;
  quantity: number;
  variantId?: string;
  variantName?: string;
  /** The product has variants and none was identified: the cashier picks one. */
  needsVariant?: boolean;
  serialTracking?: boolean;
  expiry?: { nearest?: string | null; expiredOnHand?: number; sellableOnHand?: number } | null;
  taxInclusive?: boolean;
  match?: string;
  /** The code itself says how much is sold: a pack barcode, or a label of the scale. */
  saysHowMany?: boolean;
}

/** How long a scan waits for the server before a product the till knows itself goes on the sale. */
const PATIENCE_MS = 2_000;
/** The same while the server is known to be slow. */
const SHORT_PATIENCE_MS = 400;

/**
 * Where a scanned code is looked up. The server answers first. When it cannot be reached or fails, the products on the
 * device answer. When it is slow, a product the device knows goes on the sale after `PATIENCE_MS`, so that the queue at
 * the counter moves on (the server still decides price and stock rules at payment); a code the device does not know
 * keeps waiting for the server.
 */
export function createScanLookup(
  server: (code: string) => Promise<ScanHit | null>,
  device: (code: string) => Promise<ScanHit | null>,
) {
  let slow = false;
  return async (code: string, noConnection: boolean): Promise<{ hit: ScanHit | null; offline: boolean }> => {
    if (noConnection) return { hit: await device(code), offline: true };
    const asked = server(code).then(
      (hit) => ({ hit, offline: false }),
      (e: any) => ({ hit: null, offline: !e?.response || e.response.status >= 500 }),
    );
    let timer: ReturnType<typeof setTimeout> | undefined;
    const late = new Promise<null>((done) => { timer = setTimeout(() => done(null), slow ? SHORT_PATIENCE_MS : PATIENCE_MS); });
    let answer = await Promise.race([asked, late]);
    clearTimeout(timer);
    slow = !answer;
    if (!answer) {
      const known = await device(code);
      if (known) return { hit: known, offline: false };
      answer = await asked;
    }
    return !answer.hit && answer.offline ? { hit: await device(code), offline: true } : answer;
  };
}

const MATCH_ORDER = ['sku', 'barcode', 'variant', 'packaging', 'scale', 'code'];

const eqi = (a: unknown, b: string) => a != null && String(a).toLowerCase() === b.toLowerCase();

/**
 * The lookup row a scan stands for. A server that tags rows with `match` answers exact matches only: the best tag
 * wins (sku → barcode → variant → packaging → scale → code). An older server answers untagged rows: only a row whose
 * sku, barcode or code equals the scanned code is taken — never "the first row".
 */
export function pickLookupRow<T extends Record<string, any>>(rows: T[] | null | undefined, code: string): T | null {
  const valid = (rows ?? []).filter((r) => r && r.id);
  const tagged = valid.filter((r) => typeof r.match === 'string' && r.match);
  if (tagged.length) {
    const rank = (m: string) => { const i = MATCH_ORDER.indexOf(m); return i < 0 ? MATCH_ORDER.length : i; };
    return [...tagged].sort((a, b) => rank(a.match) - rank(b.match))[0];
  }
  return valid.find((r) => eqi(r.sku, code) || eqi(r.barcode, code) || eqi(r.code, code)) ?? null;
}

const round3 = (n: number) => Math.round(n * 1000) / 1000;

/** A `/pos/lookup` row as a cart line: pack quantity, scale weight / price, variant price. */
export function lookupRowToHit(row: Record<string, any>): ScanHit {
  const variant = row.variant ?? null;
  const basePrice = Number(row.salesPrice ?? row.basePrice ?? 0);
  const unitPrice = variant?.price != null ? Number(variant.price) : basePrice;
  let quantity = 1;
  // A pack line is sold in the product's SALES unit: `salesQuantity` (fall back to the base-unit `quantity`).
  const packQty = Number(row.packaging?.salesQuantity ?? row.packaging?.quantity);
  if (row.packaging && packQty > 0) quantity = packQty;
  if (row.scale) {
    if (row.scale.quantity != null && Number(row.scale.quantity) > 0) quantity = Number(row.scale.quantity);
    else if (row.scale.price != null && unitPrice > 0) quantity = round3(Number(row.scale.price) / unitPrice);
  }
  const isMenu = row.kind === 'menu_item';
  const variantId = row.variantId ?? variant?.id ?? undefined;
  return {
    productId: isMenu ? undefined : row.id,
    menuItemId: isMenu ? (row.menuItemId ?? row.id) : undefined,
    name: variant?.name ? `${row.name} (${variant.name})` : row.name,
    sku: variant?.sku ?? row.sku ?? undefined,
    unitPrice,
    quantity,
    variantId,
    variantName: variant?.name ?? undefined,
    needsVariant: !variantId && !!row.hasVariants,
    serialTracking: !!row.serialTracking,
    expiry: row.expiry ?? null,
    taxInclusive: row.taxInclusive ?? undefined,
    match: row.match,
    saysHowMany: !!(row.packaging || row.scale) || undefined,
  };
}

/** `GET /products/resolve-barcode` answer as a cart line (product, variant or pack barcode), or null. */
export function resolveBarcodeToHit(hit: Record<string, any> | null | undefined): ScanHit | null {
  if (!hit?.productId) return null;
  const product = hit.product ?? {};
  const variant = hit.variant ?? null;
  const qty = Number(hit.packaging?.quantity ?? hit.quantity ?? 1);
  return {
    productId: hit.productId,
    name: variant ? (variant.displayName || `${product.name ?? ''} (${variant.name})`) : (product.name ?? ''),
    sku: product.sku ?? undefined,
    unitPrice: Number(variant ? variant.salesPrice ?? 0 : product.salesPrice ?? 0),
    quantity: qty > 0 ? qty : 1,
    variantId: hit.variantId ?? undefined,
    variantName: variant?.name ?? undefined,
    needsVariant: !hit.variantId && !!product.hasVariants,
    serialTracking: !!product.serialTracking,
    saysHowMany: !!hit.packaging || undefined,
  };
}

export interface OfflineCatalog {
  products: Array<Record<string, any>>;
  variants?: Array<Record<string, any>>;
  packagings?: Array<Record<string, any>>;
}

/** Match a code against the cached catalog (sku, barcode, code, variant barcode/sku, pack barcode). */
export function matchOffline(code: string, cat: OfflineCatalog): ScanHit | null {
  const live = (r: Record<string, any>) => r && !r.deletedAt && r.isActive !== false;
  const byId = new Map(cat.products.filter(live).map((p) => [p.id, p]));
  const asHit = (p: Record<string, any>, quantity = 1): ScanHit => ({
    productId: p.id, name: p.name, sku: p.sku ?? undefined, unitPrice: Number(p.salesPrice ?? 0), quantity,
    needsVariant: !!p.hasVariants, serialTracking: !!p.serialTracking, taxInclusive: p.taxInclusive ?? undefined,
  });
  const product = [...byId.values()].find((p) => p.barcode === code || eqi(p.sku, code) || eqi(p.code, code));
  if (product) return asHit(product);
  const variant = (cat.variants ?? []).filter(live).find((v) => v.barcode === code || eqi(v.sku, code));
  const parent = variant ? byId.get(variant.productId) : undefined;
  if (variant && parent) {
    return {
      ...asHit(parent), name: `${parent.name} (${variant.name})`, sku: variant.sku ?? parent.sku ?? undefined,
      unitPrice: Number(variant.price ?? parent.salesPrice ?? 0), variantId: variant.id, variantName: variant.name,
      needsVariant: false,
    };
  }
  const pack = (cat.packagings ?? []).filter(live).find((p) => p.barcode === code);
  const packProduct = pack ? byId.get(pack.productId) : undefined;
  if (pack && packProduct) return { ...asHit(packProduct, Number(pack.quantity) > 0 ? Number(pack.quantity) : 1), saysHowMany: true };
  return null;
}

/** What the till does with a batch-tracked lookup row under `retail.expiredStock`. A lot is good through its expiry date. */
export function expiryVerdict(expiry: ScanHit['expiry'], qty: number, mode: string | undefined, today = new Date()):
    'ok' | 'warn' | 'block' {
  if (!expiry || !mode || mode === 'allow') return 'ok';
  const expiredOnHand = Number(expiry.expiredOnHand ?? 0);
  const nearestPassed = !!expiry.nearest && localDayOf(expiry.nearest) < localDay(companyClock(today));
  if (mode === 'block' && expiry.sellableOnHand != null && Number(expiry.sellableOnHand) < qty) return 'block';
  if (expiredOnHand > 0 || nearestPassed) return 'warn';
  return 'ok';
}

/**
 * Is this element one the global scanner must leave alone (a field other than the search box, or a dialog)? Not a field
 * that is marked to let a scan through: nobody types there.
 */
export function scanTargetBlocked(el: Element | null, searchBox: Element | null): boolean {
  if (!el || el === searchBox || el.getAttribute?.('data-scan') === 'through') return false;
  if (el.closest?.('[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"]')) return true;
  const tag = el.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return true;
  return (el as HTMLElement).isContentEditable === true;
}

/** A short error tone for an unknown code. Silent when the browser has no audio. */
export function errorBeep(): void {
  try {
    const Ctx = (globalThis as any).AudioContext ?? (globalThis as any).webkitAudioContext;
    if (!Ctx) return;
    const ctx = new Ctx();
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = 'square';
    osc.frequency.value = 440;
    gain.gain.value = 0.08;
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start();
    osc.stop(ctx.currentTime + 0.18);
    osc.onended = () => { try { ctx.close(); } catch { /* noop */ } };
  } catch { /* no audio */ }
}

/* ============== Camera scanning ==============
 * A phone, tablet or laptop camera reads the code through the browser's BarcodeDetector and hands it to the same
 * scan queue as the keyboard wedge. The camera sees the same code many times a second, so a code is taken once and
 * then ignored until it has been out of view for `holdMs` (scan the next item, or take the same item away and show
 * it again, to add it again). */

/** Retail symbologies the till asks the detector for (only those the browser supports are used). */
export const RETAIL_BARCODE_FORMATS = [
  'ean_13', 'ean_8', 'upc_a', 'upc_e', 'code_128', 'code_39', 'code_93', 'itf', 'codabar', 'qr_code', 'data_matrix',
];

/** Turns a stream of camera detections into scans: one scan per code each time it comes into view. */
export class CameraScanGate {
  private lastCode = '';
  private lastSeen = 0;

  constructor(private readonly holdMs = 1500) {}

  /** Feed one detection (or null for an empty frame). Returns the code when it should become a scan, else null. */
  see(code: string | null, at: number): string | null {
    const c = code?.trim() ?? '';
    if (!c) return null;
    const repeat = c === this.lastCode && at - this.lastSeen < this.holdMs;
    this.lastCode = c;
    this.lastSeen = at;
    return repeat ? null : c;
  }

  reset(): void {
    this.lastCode = '';
    this.lastSeen = 0;
  }
}

/** Can this page scan with a camera? `insecure`: the browser only opens the camera on HTTPS (or localhost). */
export function cameraScanAvailability(w: Record<string, any> | undefined = globalThis as any):
    'ok' | 'insecure' | 'unsupported' {
  if (!w) return 'unsupported';
  if (w.isSecureContext === false) return 'insecure';
  if (!('BarcodeDetector' in w) || !w.navigator?.mediaDevices?.getUserMedia) return 'unsupported';
  return 'ok';
}

/** A short confirmation tone for a camera scan. Silent when the browser has no audio. */
export function okBeep(): void {
  try {
    const Ctx = (globalThis as any).AudioContext ?? (globalThis as any).webkitAudioContext;
    if (!Ctx) return;
    const ctx = new Ctx();
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = 'sine';
    osc.frequency.value = 1800;
    gain.gain.value = 0.06;
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start();
    osc.stop(ctx.currentTime + 0.08);
    osc.onended = () => { try { ctx.close(); } catch { /* noop */ } };
  } catch { /* no audio */ }
}
