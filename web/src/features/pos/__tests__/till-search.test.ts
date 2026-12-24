import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));

import { ScanGuard, WedgeBuffer, codeInBox } from '../retail-scan';
import { isProductCode, matchNames, nameRank, rankByName } from '../name-search';

const mem = new Map<string, string>();
beforeAll(() => {
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => mem.get(k) ?? null,
    setItem: (k: string, v: string) => void mem.set(k, v),
    removeItem: (k: string) => void mem.delete(k),
  });
});

describe('a scan into the search box', () => {
  it('takes only the scanned code when a name is still in the box', () => {
    expect(codeInBox('absolut5449000000996', '5449000000996')).toBe('5449000000996');
    expect(codeInBox('abs5449000000996olut', '5449000000996')).toBe('5449000000996');
    expect(codeInBox('gin LQ-0007', 'LQ-0007')).toBe('LQ-0007');
  });

  it('takes the whole text when the rest is digits, or when nothing was scanned', () => {
    expect(codeInBox('5449000000996', '000000996')).toBe('5449000000996');
    expect(codeInBox('5449000000996', '5449000000996')).toBe('5449000000996');
    expect(codeInBox(' tusker ', null)).toBe('tusker');
  });

  it('takes the burst when it began before the cursor was in the box', () => {
    expect(codeInBox('0996', '5449000000996')).toBe('5449000000996');
    expect(codeInBox('', '5449000000996')).toBe('5449000000996');
  });
});

describe('a scan that lost its start', () => {
  const feed = (b: WedgeBuffer, s: string, from: number, how: 'key' | 'skip') => {
    let t = from;
    for (const ch of s) { if (how === 'skip') b.skip(ch, t); else b.key(ch, t); t += 8; }
    return t;
  };

  it('is not looked up: the cashier is told to scan again', () => {
    const b = new WedgeBuffer();
    let t = feed(b, '544900', 0, 'skip'); // a window was still closing
    t = feed(b, '0000996', t, 'key');
    expect(b.key('Enter', t)).toBeNull();
    expect(b.takeCut()).toBe(true);
    expect(b.takeCut()).toBe(false);
  });

  it('does not touch the next scan, nor one after a pause', () => {
    const b = new WedgeBuffer();
    let t = feed(b, '12', 0, 'skip');
    t = feed(b, '5449000000996', t + 400, 'key');
    expect(b.key('Enter', t)).toBe('5449000000996');
    expect(b.takeCut()).toBe(false);
  });
});

describe('name search order', () => {
  const list = [
    { name: 'Bavaria Original', sku: 'A1' }, { name: 'Gilbey\'s Gin', sku: 'A2' }, { name: 'Gin Tonic Can', sku: 'A3' },
    { name: 'Tusker Lager', sku: 'A4', barcode: '600' },
  ];

  it('names that begin with the text first, then words, then the rest', () => {
    expect(rankByName(list, 'gin').map((p) => p.sku)).toEqual(['A3', 'A2', 'A1', 'A4']);
    expect(nameRank('Crème de Cassis', 'creme')).toBe(0);
    expect(nameRank('Tusker', '')).toBe(3);
  });

  it('matches every word typed', () => {
    expect(matchNames(list, 'gin gil').map((p) => p.sku)).toEqual(['A2']);
    expect(matchNames(list, 'tusk').map((p) => p.sku)).toEqual(['A4']);
    expect(matchNames(list, '')).toEqual([]);
  });

  it('knows a product code from a name', () => {
    expect(isProductCode(list, 'a3')).toBe(true);
    expect(isProductCode(list, '600')).toBe(true);
    expect(isProductCode(list, 'gin')).toBe(false);
  });
});

// The number pad and the discount key act on the line the till marks: the one just added, also when it was already there.
describe('the line just added', () => {
  beforeEach(async () => {
    const { useCartStore } = await import('../cart.store');
    useCartStore.setState({ operationPending: false });
    useCartStore.getState().clear();
  });

  it('is named on every add, a repeated product included, and is not kept over a reload', async () => {
    const { useCartStore } = await import('../cart.store');
    const add = (id: string) => useCartStore.getState().addLine({ productId: id, name: id, quantity: 1, unitPrice: 1000 } as never);
    add('beer');
    const beer = useCartStore.getState().lastAdded!;
    add('gin');
    const gin = useCartStore.getState().lastAdded!;
    add('beer');
    const again = useCartStore.getState().lastAdded!;
    expect(gin.lineId).not.toBe(beer.lineId);
    expect(again.lineId).toBe(beer.lineId);
    expect(again.seq).toBeGreaterThan(gin.seq);
    expect(useCartStore.getState().lines.find((l) => l.lineId === beer.lineId)?.quantity).toBe(2);
    const stored = [...mem.values()].join('');
    expect(stored).toContain('beer');
    expect(stored).not.toContain('lastAdded');
  });
});

describe('a scan into the amount box of the payment window', () => {
  /** Feeds the keys one after another; the box takes digits only, as a number field does. */
  const press = (guard: ScanGuard<string>, keys: string, gap: number, at: number, box: string) => {
    let held: string | null = null;
    for (const k of [...keys, 'Enter']) {
      held = guard.key(k, at, box);
      if (/^[\d.]$/.test(k)) box += k;
      at += gap;
    }
    return { held, box, at };
  };

  it('puts back what the box held before the code', () => {
    expect(press(new ScanGuard<string>(), '5449000000996', 8, 1000, '62600').held).toBe('62600');
    expect(press(new ScanGuard<string>(), 'LQ-0007', 8, 1000, '').held).toBe('');
  });

  it('puts back an amount the cashier had begun to type', () => {
    const guard = new ScanGuard<string>();
    let box = '';
    let at = 1000;
    for (const k of '500') { expect(guard.key(k, at, box)).toBeNull(); box += k; at += 180; }
    expect(press(guard, '6009603340128', 8, at + 2000, box).held).toBe('500');
  });

  it('leaves an amount typed by hand alone, a short fast one included', () => {
    expect(press(new ScanGuard<string>(), '100000', 120, 1000, '').held).toBeNull();
    expect(press(new ScanGuard<string>(), '50000', 20, 1000, '').held).toBeNull();
  });
});
