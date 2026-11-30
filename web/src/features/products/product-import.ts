/**
 * IIP E3 — the product-master import file (CSV or .xlsx), mapped in the browser into the rows that
 * `POST /products/import/preview` and `/apply` take. The server validates every row; this only maps columns.
 *
 * Columns (header row required, any order, case, spaces and underscores ignored): code · name · sku · barcode ·
 * description · type · category (name) · unit (code) · sales_price · cost_price · min_qty · reorder_qty ·
 * costing_method · track_inventory · batch_tracking · expiry_tracking · serial_tracking · active · can_be_sold
 */
import { parseCsvText } from '@/features/inventory/opening-stock-csv';

export interface ProductImportRow {
  rowNo: number;
  code: string | null;
  name: string | null;
  sku: string | null;
  barcode: string | null;
  description: string | null;
  productType: string | null;
  category: string | null;
  uom: string | null;
  salesPrice: string | null;
  costPrice: string | null;
  minQuantity: string | null;
  reorderQty: string | null;
  costingMethod: string | null;
  trackInventory: string | null;
  batchTracking: string | null;
  expiryTracking: string | null;
  serialTracking: string | null;
  isActive: string | null;
  canBeSold: string | null;
}

export interface ParsedProductImport {
  rows: ProductImportRow[];
  errors: string[];
}

export const PRODUCT_IMPORT_MAX_ROWS = 5000;

export const PRODUCT_IMPORT_TEMPLATE =
  'code,name,sku,barcode,type,category,unit,sales_price,cost_price,min_qty,reorder_qty,costing_method,track_inventory,batch_tracking,expiry_tracking,serial_tracking\n'
  + 'SKU-001,Bottled water 500ml,,6001234567890,stockable,,UNIT,1.50,0.80,24,48,AVCO,yes,no,no,no\n';

type Field = keyof Omit<ProductImportRow, 'rowNo'>;

const ALIASES: Record<string, Field> = {
  code: 'code', productcode: 'code', itemcode: 'code',
  name: 'name', productname: 'name',
  sku: 'sku',
  barcode: 'barcode', ean: 'barcode',
  description: 'description',
  type: 'productType', producttype: 'productType',
  category: 'category', categoryname: 'category',
  unit: 'uom', uom: 'uom', unitcode: 'uom',
  salesprice: 'salesPrice', price: 'salesPrice',
  costprice: 'costPrice', cost: 'costPrice',
  minqty: 'minQuantity', minquantity: 'minQuantity', min: 'minQuantity',
  reorderqty: 'reorderQty', reorderquantity: 'reorderQty',
  costingmethod: 'costingMethod', costing: 'costingMethod',
  trackinventory: 'trackInventory', track: 'trackInventory',
  batchtracking: 'batchTracking', lots: 'batchTracking',
  expirytracking: 'expiryTracking', expiry: 'expiryTracking',
  serialtracking: 'serialTracking', serials: 'serialTracking',
  active: 'isActive', isactive: 'isActive',
  canbesold: 'canBeSold', sellable: 'canBeSold',
};

const EMPTY: Omit<ProductImportRow, 'rowNo'> = {
  code: null, name: null, sku: null, barcode: null, description: null, productType: null, category: null, uom: null,
  salesPrice: null, costPrice: null, minQuantity: null, reorderQty: null, costingMethod: null, trackInventory: null,
  batchTracking: null, expiryTracking: null, serialTracking: null, isActive: null, canBeSold: null,
};

const blank = (v: string | undefined) => {
  const t = (v ?? '').trim();
  return t === '' ? null : t;
};

/** Map a table (header first) to import rows; row numbers are spreadsheet line numbers (header = line 1). */
export function mapProductTable(table: string[][]): ParsedProductImport {
  if (table.length === 0) return { rows: [], errors: ['The file is empty'] };
  const header = table[0].map((h) => ALIASES[h.toLowerCase().replace(/[\s_\-]/g, '')]);
  if (!header.includes('code')) return { rows: [], errors: ['Missing column: code'] };
  const rows: ProductImportRow[] = table.slice(1).map((cells, i) => {
    const r: ProductImportRow = { rowNo: i + 2, ...EMPTY };
    header.forEach((key, col) => {
      if (key) r[key] = blank(cells[col]);
    });
    return r;
  });
  const errors: string[] = [];
  if (rows.length === 0) errors.push('The file has a header but no rows');
  if (rows.length > PRODUCT_IMPORT_MAX_ROWS) {
    errors.push(`A product import file holds at most ${PRODUCT_IMPORT_MAX_ROWS} rows; split it`);
  }
  return { rows, errors };
}

export function parseProductCsv(text: string): ParsedProductImport {
  return mapProductTable(parseCsvText(text));
}

export const isExcelFile = (name: string) => /\.xlsx$/i.test(name);
