/**
 * IIP E5 — CSV exports for Stock Levels, the Stock Ledger and a count session. Row builders are pure (unit-tested);
 * the fetchers walk every page so an export covers the whole filtered result, not only the page on screen. Cost
 * columns are left out when the API returned them as null (no `inventory_valuation:read`).
 */
import { api } from '@/lib/api';
import { exportCSV } from '@/lib/export-csv';
import { fetchAllPages } from '@/lib/export-list';
import { localDay } from '@/lib/dates';

type Num = number | string | null | undefined;
const n = (v: Num) => (v === null || v === undefined || v === '' ? '' : String(Number(v)));
const stamp = () => localDay();

export interface StockLevelExportRow {
  code: string; name: string; sku?: string | null; uom?: string | null; totalQuantity: Num;
  reservedQuantity?: Num; availableQuantity?: Num; minQuantity?: Num; averageCost?: Num; totalValue?: Num;
  isLow?: boolean; isOut?: boolean;
}

export function stockLevelTable(rows: StockLevelExportRow[]): { headers: string[]; body: string[][] } {
  const withCost = rows.some((r) => r.averageCost !== null && r.averageCost !== undefined);
  const headers = ['Code', 'Name', 'SKU', 'Unit', 'On hand', 'Reserved', 'Available', 'Minimum', 'Status'];
  if (withCost) headers.push('Average cost', 'Value');
  const body = rows.map((r) => {
    const cells = [r.code, r.name, r.sku ?? '', r.uom ?? '', n(r.totalQuantity), n(r.reservedQuantity),
      n(r.availableQuantity), n(r.minQuantity), r.isOut ? 'Out of stock' : r.isLow ? 'Low' : 'OK'];
    if (withCost) cells.push(n(r.averageCost), n(r.totalValue));
    return cells;
  });
  return { headers, body };
}

export interface LedgerExportRow {
  ledgerCode: string; createdAt: string; type: string; quantityChange: Num; balanceAfter: Num; unitCost: Num;
  totalValue: Num; referenceType: string | null; notes: string | null;
  product: { code: string; name: string }; variant?: { name: string } | null;
  location: { code: string; name: string }; batch?: { batchNumber: string } | null;
}

export function ledgerTable(rows: LedgerExportRow[]): { headers: string[]; body: string[][] } {
  const withCost = rows.some((r) => r.unitCost !== null && r.unitCost !== undefined);
  const headers = ['Ledger', 'Date', 'Type', 'Product code', 'Product', 'Variant', 'Location', 'Lot', 'Quantity',
    'Balance after', 'Reference', 'Notes'];
  if (withCost) headers.push('Unit cost', 'Value');
  const body = rows.map((r) => {
    const cells = [r.ledgerCode, r.createdAt, r.type, r.product?.code ?? '', r.product?.name ?? '',
      r.variant?.name ?? '', r.location?.name ?? '', r.batch?.batchNumber ?? '', n(r.quantityChange),
      n(r.balanceAfter), r.referenceType ?? '', r.notes ?? ''];
    if (withCost) cells.push(n(r.unitCost), n(r.totalValue));
    return cells;
  });
  return { headers, body };
}

export interface CountExportLine {
  productName: string; parentProductName?: string | null; unit?: string | null; batchNumber?: string | null;
  systemQty: Num; countedQty: Num; reason?: string | null;
}

/** A count's lines; the system quantity column only when the API showed it (blind counts hide it). */
export function countTable(lines: CountExportLine[], counted: (l: CountExportLine) => Num = (l) => l.countedQty):
  { headers: string[]; body: string[][] } {
  const withSystem = lines.some((l) => l.systemQty !== null && l.systemQty !== undefined);
  const headers = ['Product', 'Lot', 'Unit'];
  if (withSystem) headers.push('System qty');
  headers.push('Counted qty');
  if (withSystem) headers.push('Variance');
  headers.push('Reason');
  const body = lines.map((l) => {
    const c = counted(l);
    const cells = [l.productName, l.batchNumber ?? '', l.unit ?? ''];
    if (withSystem) cells.push(n(l.systemQty));
    cells.push(n(c));
    if (withSystem) cells.push(c === null || c === undefined || c === '' ? '' : String(Number(c) - Number(l.systemQty ?? 0)));
    cells.push(l.reason ?? '');
    return cells;
  });
  return { headers, body };
}

async function allPages<T>(path: string, params: URLSearchParams): Promise<T[]> {
  const { rows } = await fetchAllPages<T>(async (page, pageSize) => {
    const p = new URLSearchParams(params);
    p.set('page', String(page));
    p.set('pageSize', String(pageSize));
    const res = (await api.get(`${path}?${p.toString()}`)).data as { data: T[]; meta: { totalPages: number } };
    return { rows: res.data, totalPages: res.meta.totalPages };
  }, { pageSize: 200, maxRows: 50_000 });
  return rows;
}

export async function exportStockLevels(params: URLSearchParams) {
  const rows = await allPages<StockLevelExportRow>('/inventory/product-stock-levels', params);
  const t = stockLevelTable(rows);
  exportCSV(`stock-levels-${stamp()}.csv`, t.headers, t.body);
}

export async function exportLedger(params: URLSearchParams) {
  const rows = await allPages<LedgerExportRow>('/inventory/ledger', params);
  const t = ledgerTable(rows);
  exportCSV(`stock-ledger-${stamp()}.csv`, t.headers, t.body);
}

export function exportCount(code: string, lines: CountExportLine[], counted?: (l: CountExportLine) => Num) {
  const t = countTable(lines, counted);
  exportCSV(`count-${code}.csv`, t.headers, t.body);
}
