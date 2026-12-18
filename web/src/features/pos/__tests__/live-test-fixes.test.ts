import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

/**
 * Fixes from the live till test of 2026-12-18 (docs/audits/2026-12-08-pos-terminals-readiness.md):
 * a tile for a product the till may not sell, an open-shift dialog that started on the first register by code, and a
 * blind close that showed banked cash as an unexplained bank variance.
 */
const SRC = join(__dirname, '..', '..', '..');
const read = (file: string) => readFileSync(join(SRC, file), 'utf8');

describe('live till test fixes', () => {
  it('the retail grid gives no tile to a product the catalogue flags as saleBlocked', () => {
    expect(read('pages/pos/RetailTerminal.tsx')).toMatch(/catalogItems\.filter\(\(p: any\) => p\.saleBlocked !== true\)/);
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
