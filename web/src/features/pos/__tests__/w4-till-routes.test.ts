import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { classify } from '@/lib/offline/cache-policy';

/**
 * POS terminals readiness W4. At the till the acting user is the PIN cashier, whose role holds the POS permissions
 * and none of the back-office reads (`product:read`, `product_category:read`, `cash_register:read`, `user:read`).
 * The till screens therefore read through the till routes; a back-office list here is refused for a cashier and
 * leaves the till without registers or products.
 */
const SRC = join(__dirname, '..', '..', '..');

/** Screens a cashier or waiter has on the till. */
const TILL_SCREENS = [
  'pages/pos/RetailTerminal.tsx',
  'pages/pos/Terminal.tsx',
  'pages/pos/ShiftOpenDialog.tsx',
  'pages/pos/ShiftCloseDialog.tsx',
  'pages/pos/HandoverDialog.tsx',
  'pages/pos/HandoverSlip.tsx',
  'pages/pos/ProductVariantDialog.tsx',
  'pages/pos/RetailExtrasDialogs.tsx',
  'pages/pos/RetailLineDialogs.tsx',
  'pages/pos/PaymentDialog.tsx',
  'pages/pos/CustomerDialog.tsx',
  'pages/pos/cash/TillCashDialogs.tsx',
  'pages/pos/cash/SafeAndBankDialogs.tsx',
];

/** Hooks that read a back-office list. */
const BACK_OFFICE_HOOKS = ['useProductsForPos', 'useProductCategories', 'useCashRegisters', 'useUsers',
  'useProductVariantOptions', 'fetchVariantOptions'];

/** Back-office list routes, as a request literal. */
const BACK_OFFICE_ROUTES = [/['"`]\/products['"`/?]/, /['"`]\/product-categories['"`/?]/, /['"`]\/product-variants['"`/?]/,
  /['"`]\/cash-registers['"`?]/, /['"`]\/users['"`/?]/];

describe('W4: the till reads through till routes', () => {
  it.each(TILL_SCREENS)('%s asks for no back-office list', (file) => {
    const text = readFileSync(join(SRC, file), 'utf8');
    for (const hook of BACK_OFFICE_HOOKS) {
      expect(text, `${file} uses ${hook}`).not.toMatch(new RegExp(`\\b${hook}\\b`));
    }
    for (const route of BACK_OFFICE_ROUTES) {
      expect(text, `${file} requests ${route}`).not.toMatch(route);
    }
  });

  it('the till hooks call the till routes', () => {
    const posApi = readFileSync(join(SRC, 'features/pos/api.ts'), 'utf8');
    for (const route of ['/pos/catalog/products', '/pos/catalog/categories', '/pos/catalog/variants', '/pos/auth/staff']) {
      expect(posApi).toContain(`'${route}'`);
    }
    expect(readFileSync(join(SRC, 'pages/pos/api.ts'), 'utf8')).toContain("'/cash-registers/for-till'");
    // The open shift: the full answer for staff who may read shifts, the till route for the rest (a waiter).
    expect(readFileSync(join(SRC, 'pages/pos/api.ts'), 'utf8'))
      .toContain("tillUserCan('cash_session:read') ? '/cash-sessions/open' : '/cash-sessions/open-for-till'");
    expect(readFileSync(join(SRC, 'pages/pos/RetailTerminal.tsx'), 'utf8')).toContain("'/pos/catalog/resolve-barcode'");
  });

  it('the till lists are kept for the offline view as catalogue data', () => {
    for (const key of ['pos-till-products', 'pos-till-categories', 'pos-till-variants', 'pos-till-registers',
      'pos-till-staff']) {
      expect(classify([key]), key).toBe('cache');
    }
  });
});
