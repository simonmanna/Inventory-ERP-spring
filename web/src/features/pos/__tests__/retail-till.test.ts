import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));
import {
  WedgeBuffer, createScanQueue, expiryVerdict, lookupRowToHit, matchOffline, pickLookupRow, resolveBarcodeToHit,
  scanTargetBlocked,
} from '../retail-scan';
import { cashRound, cashRuleFor, cashTotalFor, dueFor, leftFor, quickCashAmounts, refundTotal } from '../retail-money';
import { QtyDropTracker, checkoutLine, lineVoidLine, serialsNeeded, shouldFallbackToCheckout } from '../retail-sale';
import { RecordedOfflineError, opFor } from '../pos-ops';
import { fetchAllPages } from '../paging';
import { cartLinePayload, draftRestore, serverLineToCart } from '../cart-payload';
import type { CartLine } from '../types';
import { useAuthStore } from '@/stores/auth.store';

const line = (over: Partial<CartLine> = {}): CartLine => ({
  lineId: 'l1', productId: 'p1', name: 'Soap', quantity: 3, unitPrice: 2500, discountPercent: 0, ...over,
});

describe('a parked sale called back', () => {
  it('has no customer when it was saved for nobody in particular', () => {
    expect(draftRestore({ customer: { id: 'w', code: 'WALKIN', name: 'Walk-in Customer' } }).customer).toBeNull();
    expect(draftRestore({ customer: null }).customer).toBeNull();
    const named = { id: 'c', code: 'C-1', name: 'Kololo' };
    expect(draftRestore({ customer: named }).customer).toEqual(named);
  });

  it('keeps a changed price, the serials and the lot, and sends them back with the next save', () => {
    const line = serverLineToCart({ id: 'l1', productId: 'p', description: 'Gin', quantity: '1', unitPrice: '240000',
      overridePrice: '240000', priceOverrideReason: 'Price match', serialNumbers: ['S1'], lotId: 'lot' });
    expect(line).toMatchObject({ overridePrice: 240000, priceOverrideReason: 'Price match', serialNumbers: ['S1'], lotId: 'lot' });
    expect(cartLinePayload(line)).toMatchObject({ overridePrice: 240000, priceOverrideReason: 'Price match', serialNumbers: ['S1'], lotId: 'lot' });
  });
});

describe('keyboard-wedge scan capture', () => {
  const feed = (b: WedgeBuffer, s: string, start: number, gap: number) => {
    let t = start;
    for (const ch of s) { b.key(ch, t); t += gap; }
    return t;
  };

  it('a fast burst ended by Enter is a scan', () => {
    const b = new WedgeBuffer();
    const t = feed(b, '6001234567890', 1000, 8);
    expect(b.key('Enter', t)).toBe('6001234567890');
  });

  it('accepts a Tab suffix', () => {
    const b = new WedgeBuffer();
    const t = feed(b, 'ABC123', 0, 5);
    expect(b.key('Tab', t)).toBe('ABC123');
  });

  it('slow typing is never a scan', () => {
    const b = new WedgeBuffer();
    const t = feed(b, 'soap', 0, 180);
    expect(b.key('Enter', t)).toBeNull();
  });

  it('two scans back to back are two codes, not one concatenation', () => {
    const b = new WedgeBuffer();
    let t = feed(b, '111111', 0, 5);
    expect(b.key('Enter', t)).toBe('111111');
    t = feed(b, '222222', t + 30, 5);
    expect(b.key('Enter', t)).toBe('222222');
  });

  it('a pause restarts the buffer', () => {
    const b = new WedgeBuffer();
    let t = feed(b, 'xy', 0, 5);
    t = feed(b, '98765', t + 500, 5);
    expect(b.key('Enter', t)).toBe('98765');
  });
});

describe('scan queue', () => {
  it('processes scans one at a time, in order, and survives a failing lookup', async () => {
    const seen: string[] = [];
    let running = 0;
    let maxRunning = 0;
    const q = createScanQueue(async (code) => {
      running += 1; maxRunning = Math.max(maxRunning, running);
      await new Promise((r) => setTimeout(r, code === 'A' ? 20 : 1));
      running -= 1;
      if (code === 'B') throw new Error('lookup failed');
      seen.push(code);
    });
    q.push('A'); q.push('B');
    await q.push('C');
    expect(seen).toEqual(['A', 'C']);
    expect(maxRunning).toBe(1);
    expect(q.size).toBe(0);
  });
});

describe('scan target', () => {
  // Node test env (no DOM): minimal element stand-ins.
  const el = (tagName: string, inDialog = false) => ({
    tagName, isContentEditable: false, closest: (sel: string) => (inDialog && sel.includes('dialog') ? {} : null),
  }) as unknown as Element;
  it('ignores fields other than the search box and open dialogs', () => {
    const search = el('INPUT');
    expect(scanTargetBlocked(el('BODY'), search)).toBe(false);
    expect(scanTargetBlocked(search, search)).toBe(false);
    expect(scanTargetBlocked(el('INPUT'), search)).toBe(true);
    expect(scanTargetBlocked(el('BUTTON', true), search)).toBe(true);
    expect(scanTargetBlocked(el('BUTTON'), search)).toBe(false);
  });

  it('takes a scan from a drop-down that was closed without a choice and still has the keyboard, where it says so', () => {
    const marked = (value: string | null) => Object.assign(el('SELECT'), { getAttribute: (name: string) => (name === 'data-scan' ? value : null) });
    expect(scanTargetBlocked(marked('through'), el('INPUT'))).toBe(false);
    expect(scanTargetBlocked(marked(null), el('INPUT'))).toBe(true);
  });
});

describe('lookup row choice', () => {
  it('an older server: only an exact sku/barcode/code match, never the first row', () => {
    const rows = [{ id: 'a', sku: 'AB-1X' }, { id: 'b', sku: 'ab-1', barcode: null }];
    expect(pickLookupRow(rows, 'AB-1')?.id).toBe('b');
    expect(pickLookupRow([{ id: 'a', sku: 'AB-10' }], 'AB-1')).toBeNull();
    expect(pickLookupRow([{ id: 'c', barcode: '600' }], '600')?.id).toBe('c');
  });

  it('a tagged answer prefers sku, barcode, variant, packaging, scale, code', () => {
    const rows = [
      { id: 'pk', match: 'packaging' }, { id: 'cd', match: 'code' }, { id: 'v', match: 'variant' },
    ];
    expect(pickLookupRow(rows, 'x')?.id).toBe('v');
    expect(pickLookupRow([{ id: 'c', match: 'code' }, { id: 'b', match: 'barcode' }], 'x')?.id).toBe('b');
  });

  it('pack, variant and scale rows become the right quantity and price', () => {
    expect(lookupRowToHit({ id: 'p', name: 'Water', salesPrice: '1000', match: 'packaging', packaging: { id: 'k', name: 'Case', quantity: 24 } }))
      .toMatchObject({ productId: 'p', quantity: 24, unitPrice: 1000 });
    // salesQuantity (sales unit) wins over the base-unit quantity
    expect(lookupRowToHit({ id: 'p', name: 'Water', salesPrice: '1000', match: 'packaging', packaging: { id: 'k', name: 'Case', quantity: 24000, salesQuantity: 24 } }).quantity).toBe(24);
    expect(lookupRowToHit({ id: 'p', name: 'Shirt', salesPrice: 10, hasVariants: true, variantId: 'v1', variant: { id: 'v1', name: 'L', price: 12 } }))
      .toMatchObject({ variantId: 'v1', unitPrice: 12, name: 'Shirt (L)', needsVariant: false });
    expect(lookupRowToHit({ id: 'p', name: 'Beef', salesPrice: 20000, scale: { quantity: 0.75 } }).quantity).toBe(0.75);
    expect(lookupRowToHit({ id: 'p', name: 'Beef', salesPrice: 20000, scale: { price: 15000 } }).quantity).toBe(0.75);
    expect(lookupRowToHit({ id: 'm', kind: 'menu_item', menuItemId: 'm', name: 'Tea', salesPrice: 1 }))
      .toMatchObject({ menuItemId: 'm', productId: undefined });
    expect(lookupRowToHit({ id: 'p', name: 'Shirt', hasVariants: true }).needsVariant).toBe(true);
  });

  it('a pack barcode from resolve-barcode adds the pack quantity', () => {
    expect(resolveBarcodeToHit({ productId: 'p', product: { name: 'Water', salesPrice: 1000 }, quantity: 12, packaging: { id: 'k', quantity: 12 } }))
      .toMatchObject({ productId: 'p', quantity: 12, unitPrice: 1000 });
    expect(resolveBarcodeToHit({ productId: 'p', product: { name: 'Shirt' }, quantity: 1, variantId: 'v', variant: { id: 'v', name: 'M', displayName: 'Shirt (M)', salesPrice: 9 } }))
      .toMatchObject({ variantId: 'v', name: 'Shirt (M)', unitPrice: 9, quantity: 1 });
    expect(resolveBarcodeToHit(null)).toBeNull();
  });
});

describe('offline scan match', () => {
  const cat = {
    products: [
      { id: 'p1', name: 'Soap', sku: 'SOAP-1', barcode: '6001', salesPrice: '2500' },
      { id: 'p2', name: 'Shirt', sku: 'SH', salesPrice: 10, hasVariants: true },
      { id: 'p3', name: 'Gone', sku: 'GONE', deletedAt: '2026-01-01' },
    ],
    variants: [{ id: 'v1', productId: 'p2', name: 'L', barcode: '7001', price: 12 }],
    packagings: [{ id: 'k1', productId: 'p1', name: 'Box', barcode: '8001', quantity: 6 }],
  };
  it('matches sku, barcode, variant barcode and pack barcode', () => {
    expect(matchOffline('soap-1', cat)).toMatchObject({ productId: 'p1', quantity: 1, unitPrice: 2500 });
    expect(matchOffline('6001', cat)?.productId).toBe('p1');
    expect(matchOffline('7001', cat)).toMatchObject({ productId: 'p2', variantId: 'v1', unitPrice: 12, needsVariant: false });
    expect(matchOffline('8001', cat)).toMatchObject({ productId: 'p1', quantity: 6 });
    expect(matchOffline('GONE', cat)).toBeNull();
    expect(matchOffline('nope', cat)).toBeNull();
  });
});

describe('expiry at the till', () => {
  const today = new Date('2026-12-01T10:00:00Z');
  it('warns on expired stock, blocks only when the sellable stock is short', () => {
    expect(expiryVerdict({ expiredOnHand: 2, sellableOnHand: 10 }, 1, 'warn', today)).toBe('warn');
    expect(expiryVerdict({ nearest: '2026-11-30', sellableOnHand: 10 }, 1, 'warn', today)).toBe('warn');
    expect(expiryVerdict({ expiredOnHand: 2, sellableOnHand: 0 }, 1, 'block', today)).toBe('block');
    expect(expiryVerdict({ expiredOnHand: 0, sellableOnHand: 5, nearest: '2027-01-01' }, 1, 'block', today)).toBe('ok');
    expect(expiryVerdict({ expiredOnHand: 3 }, 1, 'allow', today)).toBe('ok');
    expect(expiryVerdict(null, 1, 'block', today)).toBe('ok');
  });

  it('a lot is good through its expiry date, by the company\'s calendar', () => {
    const before = useAuthStore.getState().organization;
    useAuthStore.setState({ organization: { timezone: 'Africa/Juba' } as any });
    try {
      for (const nearest of ['2026-12-01', '2026-12-01T00:00:00.000Z']) {
        const lot = { nearest, sellableOnHand: 10 };
        expect(expiryVerdict(lot, 1, 'warn', today)).toBe('ok');
        expect(expiryVerdict(lot, 1, 'warn', new Date('2026-12-01T21:59:59Z'))).toBe('ok');
        expect(expiryVerdict(lot, 1, 'warn', new Date('2026-12-01T22:00:00Z'))).toBe('warn'); // midnight in Juba
      }
    } finally {
      useAuthStore.setState({ organization: before });
    }
  });
});

describe('cash rounding', () => {
  it('nearest rounds half up; down and up go one way', () => {
    expect(cashRound(2833.05, 50, 'nearest')).toBe(2850);
    expect(cashRound(2825, 50, 'nearest')).toBe(2850);
    expect(cashRound(2824.99, 50, 'nearest')).toBe(2800);
    expect(cashRound(2833.05, 50, 'down')).toBe(2800);
    expect(cashRound(2800, 50, 'up')).toBe(2800);
    expect(cashRound(2800.01, 50, 'up')).toBe(2850);
    expect(cashRound(12.33, 0.05, 'nearest')).toBe(12.35);
    expect(cashRound(12.325, 0.05, 'nearest')).toBe(12.35);
    expect(cashRound(2833.05, 0)).toBe(2833.05);
  });

  it('prefers the server cash total, computes it offline, else the total', () => {
    expect(cashTotalFor(2833, { cashTotal: 2850 }, { increment: 100 }, true)).toBe(2850);
    expect(cashTotalFor(2833, null, { increment: 100, mode: 'nearest' }, true)).toBe(2800);
    expect(cashTotalFor(2833, null, { increment: 100 }, false)).toBe(2833);
    expect(cashTotalFor(2833, undefined, undefined, true)).toBe(2833);
  });

  it('a bill with a cash tender is due at its cash total', () => {
    expect(dueFor([{ method: 'card' }], 2833, 2850)).toBe(2833);
    expect(dueFor([{ method: 'card' }, { method: 'cash' }], 2833, 2850)).toBe(2850);
    expect(dueFor([{ method: 'cash' }], 2833)).toBe(2833);
  });

  it('never rounds an amount down to nothing', () => {
    expect(cashRound(40, 100, 'nearest')).toBe(40);
    expect(cashRound(0, 100, 'nearest')).toBe(0);
  });
});

describe('only the part paid in cash is rounded', () => {
  const rule = { increment: 100, mode: 'nearest' };
  const momo = (amount: number) => ({ method: 'mobile_money', amount });
  const cash = (amount: number) => ({ method: 'cash', amount });

  it('the rule is the one of the server, or of the settings while there is no connection', () => {
    expect(cashRuleFor({ cashTotal: 12800, increment: 100, mode: 'nearest', appliesTo: 'cash' }, undefined, false)).toEqual(rule);
    expect(cashRuleFor(null, { increment: 100 }, true)).toEqual(rule);
    expect(cashRuleFor(null, { increment: 100 }, false)).toBeUndefined();
    expect(cashRuleFor({ cashTotal: 12833, increment: 0, mode: 'nearest' }, { increment: 100 }, false)).toBeUndefined(); // off by now
    // where every total is rounded the rule is only for the cash next to money in another currency (till-rounding.test.ts)
    expect(cashRuleFor({ cashTotal: 12800, increment: 100, mode: 'nearest', appliesTo: 'all' }, undefined, false)).toEqual({ ...rule, everyTotal: true });
    expect(cashRuleFor({ cashTotal: 12800, increment: 100 }, { increment: 100 }, false)).toBeUndefined(); // a server that rounds the whole bill
  });

  it('a bill is due at what the others pay plus the rounded cash', () => {
    expect(dueFor([momo(12833)], 12833, 12800, rule)).toBe(12833);
    expect(dueFor([cash(12800)], 12833, 12800, rule)).toBe(12800);
    expect(dueFor([momo(5025), cash(7800)], 12833, 12800, rule)).toBe(12825);
    expect(dueFor([cash(7800), momo(5033)], 12833, 12800, rule)).toBe(12833);
    expect(dueFor([momo(5025), cash(5000)], 10000, undefined, rule)).toBe(10025); // a round bill, an odd rest
    expect(dueFor([momo(12833), { method: 'cash' }], 12833, 12800, rule)).toBe(12833); // nothing left for cash
  });

  it('says what is left for each way to pay, whichever came first', () => {
    expect(leftFor('cash', [], 12833, 12800, rule)).toBe(12800);
    expect(leftFor('mobile_money', [], 12833, 12800, rule)).toBe(12833);
    expect(leftFor('cash', [momo(5025)], 12833, 12800, rule)).toBe(7800);
    expect(leftFor('mobile_money', [cash(7800)], 12833, 12800, rule)).toBe(5033);
    expect(leftFor('mobile_money', [cash(12800)], 12833, 12800, rule)).toBe(0); // paid: 33 are rounded off
    expect(leftFor('cash', [momo(5025), cash(7800)], 12833, 12800, rule)).toBe(0);
    expect(leftFor('cash', [cash(5000)], 12833)).toBe(7833); // no rounding at all
    expect(leftFor('mobile_money', [cash(5000)], 12833)).toBe(7833);
    expect(leftFor('mobile_money', [cash(5000)], 12833, 12800)).toBe(7800); // the server that rounds the whole bill
  });

  it('a return shows what will be paid back: round cash, and with the last goods all that is left', () => {
    const p = { value: 9666.666667, left: 29000, everything: false, allCash: true, rule, decimals: 0 };
    expect(refundTotal(p)).toBe(9700);
    expect(refundTotal({ ...p, allCash: false })).toBe(9667);
    expect(refundTotal({ ...p, rule: undefined })).toBe(9667);
    expect(refundTotal({ ...p, everything: true, left: 9600 })).toBe(9600);
    expect(refundTotal({ ...p, value: 2866, left: 2900 })).toBe(2866); // goods are still out: never all that is left
  });
});

describe('quick cash', () => {
  it('UGX: exact, then the next round notes above the due amount', () => {
    expect(quickCashAmounts(37300, 'UGX')).toEqual([37300, 38000, 40000, 50000]);
    expect(quickCashAmounts(50000, 'UGX')).toEqual([50000, 60000]);
    expect(quickCashAmounts(0, 'UGX')).toEqual([]);
  });
  it('other currencies get small-note steps', () => {
    expect(quickCashAmounts(12.37, 'USD')).toEqual([12.37, 13, 14, 15, 20]);
  });
});

describe('offline mid-sale fallback', () => {
  it('falls back only when the server could not be reached', () => {
    expect(shouldFallbackToCheckout(new Error('Network Error'))).toBe(true);
    expect(shouldFallbackToCheckout({ message: 'timeout of 8000ms exceeded', code: 'ECONNABORTED' })).toBe(true);
    expect(shouldFallbackToCheckout({ needsConnection: true, response: { status: 409, data: { message: 'Sync first' } } })).toBe(true);
    expect(shouldFallbackToCheckout({ response: { status: 400, data: { message: 'Insufficient tender' } } })).toBe(false);
    expect(shouldFallbackToCheckout({ response: { status: 403, data: { message: 'manager override' } } })).toBe(false);
    expect(shouldFallbackToCheckout({ response: { status: 409, data: { message: 'changed on another terminal' } } })).toBe(false);
    expect(shouldFallbackToCheckout(new RecordedOfflineError({ opId: 'o', clientId: 'c', type: 'sale.checkout' }))).toBe(false);
    expect(shouldFallbackToCheckout(null)).toBe(false);
  });

  it('never sells the cart again when the payment itself was sent: only its answer may be lost', () => {
    expect(shouldFallbackToCheckout(Object.assign(new Error('timeout of 30000ms exceeded'), { keptOnDevice: true }))).toBe(false);
  });
});

describe('line voids', () => {
  it('has an offline form', () => {
    const body = { reason: 'Customer changed mind', lines: [lineVoidLine(line(), 1)], orderId: 'o1', occurredAt: '2026-12-01T00:00:00Z' };
    expect(opFor('/pos/line-voids', body)).toEqual({
      type: 'pos.line_void', isSale: false,
      payload: { reason: 'Customer changed mind', orderId: 'o1', lines: [{ productId: 'p1', variantId: undefined, menuItemId: undefined, description: 'Soap', quantity: 1, unitPrice: 2500 }] },
    });
  });

  it('records a lowered quantity once per burst of edits, never an increase', () => {
    const t = new QtyDropTracker();
    const l = line({ quantity: 10 });
    t.note(l);
    t.note({ ...l, quantity: 1 }); // the numpad's first digit — baseline stays 10
    expect(t.flush([{ ...l, quantity: 15 }])).toEqual([]);
    t.note(l);
    expect(t.flush([{ ...l, quantity: 7 }])).toEqual([{ line: l, dropped: 3 }]);
    t.note(l);
    expect(t.flush([])).toEqual([]); // the line left through a recorded void / sale
    t.note(l);
    t.forget();
    expect(t.size).toBe(0);
  });
});

describe('line payload', () => {
  it('sends serials and price overrides only when set', () => {
    expect(cartLinePayload(line())).not.toHaveProperty('serialNumbers');
    expect(cartLinePayload(line())).not.toHaveProperty('overridePrice');
    const p = cartLinePayload(line({ serialNumbers: ['S1'], overridePrice: 2000, priceOverrideReason: 'Damaged box', unitPrice: 2000 }));
    expect(p).toMatchObject({ serialNumbers: ['S1'], overridePrice: 2000, priceOverrideReason: 'Damaged box' });
    expect(checkoutLine(line()).discountPercent).toBeUndefined();
  });
  it('asks one serial per unit', () => {
    expect(serialsNeeded({ quantity: 3, serialNumbers: ['a'] })).toBe(2);
    expect(serialsNeeded({ quantity: 1 })).toBe(1);
  });
});

describe('catalog paging', () => {
  it('reads every page until a short page', async () => {
    const pages: number[] = [];
    const rows = await fetchAllPages(async (page, size) => {
      pages.push(page);
      return { data: Array.from({ length: page < 3 ? size : 7 }, (_, i) => ({ id: `${page}-${i}` })) };
    }, 500);
    expect(pages).toEqual([1, 2, 3]);
    expect(rows).toHaveLength(1007);
  });
  it('stops at the served totalPages', async () => {
    const rows = await fetchAllPages(async () => ({ data: [{ id: 'x' }, { id: 'y' }], meta: { totalPages: 1 } }), 2);
    expect(rows).toHaveLength(2);
  });
});
