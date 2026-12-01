import { describe, expect, it } from 'vitest';
import { countTable, ledgerTable, stockLevelTable } from './stock-export';

describe('stock CSV exports (IIP E5)', () => {
  it('stock levels: cost columns only when the API sent costs', () => {
    const base = { code: 'A', name: 'Apple', totalQuantity: 5, reservedQuantity: 1, availableQuantity: 4, isLow: true };
    expect(stockLevelTable([{ ...base, averageCost: null, totalValue: null }]).headers).not.toContain('Value');
    const withCost = stockLevelTable([{ ...base, averageCost: 2, totalValue: 10 }]);
    expect(withCost.headers.slice(-2)).toEqual(['Average cost', 'Value']);
    expect(withCost.body[0]).toEqual(['A', 'Apple', '', '', '5', '1', '4', '', 'Low', '2', '10']);
  });

  it('ledger: one row per entry, cost hidden when null', () => {
    const t = ledgerTable([{ ledgerCode: 'L1', createdAt: '2026-11-30T10:00:00Z', type: 'receipt', quantityChange: '3',
      balanceAfter: 3, unitCost: null, totalValue: null, referenceType: 'purchase', notes: null,
      product: { code: 'A', name: 'Apple' }, location: { code: 'M', name: 'Main' }, batch: { batchNumber: 'LOT1' } }]);
    expect(t.headers).not.toContain('Unit cost');
    expect(t.body[0]).toEqual(['L1', '2026-11-30T10:00:00Z', 'receipt', 'A', 'Apple', '', 'Main', 'LOT1', '3', '3',
      'purchase', '']);
  });

  it('count: a blind count has no system or variance column', () => {
    const blind = countTable([{ productName: 'Apple', systemQty: null, countedQty: '2' }]);
    expect(blind.headers).toEqual(['Product', 'Lot', 'Unit', 'Counted qty', 'Reason']);
    const open = countTable([{ productName: 'Apple', systemQty: '5', countedQty: '3', reason: 'damaged' }]);
    expect(open.body[0]).toEqual(['Apple', '', '', '5', '3', '-2', 'damaged']);
  });
});
