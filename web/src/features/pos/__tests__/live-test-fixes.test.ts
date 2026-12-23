import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { rankByName } from '../name-search';
import { withoutSaleBlocked } from '../sale-blocked';

/**
 * Fixes from the live till test of 2026-12-18 (docs/audits/2026-12-08-pos-terminals-readiness.md):
 * a tile for a product the till may not sell, an open-shift dialog that started on the first register by code, and a
 * blind close that showed banked cash as an unexplained bank variance.
 */
const SRC = join(__dirname, '..', '..', '..');
const read = (file: string) => readFileSync(join(SRC, file), 'utf8');

describe('live till test fixes', () => {
  it('a product the catalogue flags as saleBlocked is dropped, every other product is kept', () => {
    const rows = [
      { id: 'a', saleBlocked: true },
      { id: 'b' },
      { id: 'c', saleBlocked: false },
      { id: 'd', saleBlocked: null },
    ];
    expect(withoutSaleBlocked(rows).map((r) => r.id)).toEqual(['b', 'c', 'd']);
    expect(withoutSaleBlocked([])).toEqual([]);
  });

  it('a blocked product stays out of the search results, however well its name fits', () => {
    const rows = [{ id: 'beer', name: 'Bavaria Original' }, { id: 'old', name: 'Gin', saleBlocked: true }, { id: 'gin', name: 'Gin 750 ml' }];
    expect(rankByName(withoutSaleBlocked(rows), 'gin').map((r) => r.id)).toEqual(['gin', 'beer']);
  });

  it('the retail grid, search and category counts drop blocked products from the catalogue rows themselves', () => {
    const src = read('pages/pos/RetailTerminal.tsx');
    // The first fix filtered the mapped tile objects, which do not carry the flag, so nothing was hidden on live.
    expect(src).toContain('const tileProducts = useMemo(() => withoutSaleBlocked(allProducts), [allProducts]);');
    // The server's answer to a search goes through the same filter, then the best names come first.
    expect(src).toContain('return rankByName(withoutSaleBlocked(searchHits) as any[], nameQuery);');
    expect(src).toContain('for (const p of tileProducts as any[])');
    expect(src).toContain('totalCount={tileProducts.length}');
    expect(src).not.toMatch(/catalogItems\.filter\(/);
  });

  it('the open-shift dialog starts on the register this device used last', () => {
    const src = read('pages/pos/ShiftOpenDialog.tsx');
    expect(src).toContain('localStorage.getItem(`pos-register:${org}`)');
    expect(src).toMatch(/preselectedRegisterId \?\? lastUsed \?\? registers\[0\]\?\.id/);
  });

  it('the shift close shows banked and moved money in a column of its own, also on a blind close', () => {
    const src = read('pages/pos/ShiftCloseDialog.tsx');
    expect(src).toContain('const anyOtherMovements = accountRows.some((row) => !!row.otherMovements);');
    const header = src.indexOf("tx('Banked / moved')");
    expect(header).toBeGreaterThan(0);
    // not inside the showClosingAmounts branch, which a blind close hides
    expect(src.slice(header - 400, header)).toContain('anyOtherMovements ? (');
  });
});
