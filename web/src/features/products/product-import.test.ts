import { describe, expect, it } from 'vitest';
import { mapProductTable, parseProductCsv, PRODUCT_IMPORT_TEMPLATE } from './product-import';

describe('product import file (IIP E3)', () => {
  it('maps aliased columns in any order and keeps blanks as null', () => {
    const parsed = parseProductCsv('Item Code;Name;Sales_Price;Unit\nA-1;Water;1.50;\n');
    expect(parsed.errors).toEqual([]);
    expect(parsed.rows).toHaveLength(1);
    expect(parsed.rows[0]).toMatchObject({ rowNo: 2, code: 'A-1', name: 'Water', salesPrice: '1.50', uom: null });
  });

  it('needs a code column', () => {
    expect(mapProductTable([['name'], ['x']]).errors).toEqual(['Missing column: code']);
  });

  it('the template parses cleanly', () => {
    const parsed = parseProductCsv(PRODUCT_IMPORT_TEMPLATE);
    expect(parsed.errors).toEqual([]);
    expect(parsed.rows[0].trackInventory).toBe('yes');
  });
});
