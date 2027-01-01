import { describe, expect, it } from 'vitest';
import type { PriceList } from '@/features/sales-field/offline-sales';
import { lookupRowToHit, matchOffline, resolveBarcodeToHit } from '../retail-scan';
import { catalogPacks, choicePrice, inUnits, unitChoices, withSyncedUnits } from '../unit-choice';

const unit = (uomId: string, name: string, factor: number, over: Record<string, unknown> = {}) =>
  ({ uomId, uom: { id: uomId, code: uomId.toUpperCase(), name }, factor: String(factor), isSales: true, isActive: true, pack: true, salePrice: null, ...over });

/** A cigarette counted by the piece: 1,100 each, a packet of 20 for 20,500, a carton of 200 for 195,100. */
const cigarette = {
  id: 'cig', uomId: 'pcs', uom: { code: 'UNIT', name: 'Piece' }, salesUomId: null, salesPrice: '1100', askUnitAtTill: true,
  units: [unit('carton', 'Carton of 200', 200, { salePrice: '195100' }), unit('packet', 'Packet of 20', 20, { salePrice: '20500' })],
};
const cost = (quantity: number, over: Partial<Parameters<typeof choicePrice>[0]> = {}) =>
  Math.round(choicePrice({ product: cigarette, quantity, priceLists: [], inForce: null, today: '2026-12-31', ...over }) * 100) / 100;

describe('the units a cashier may choose from', () => {
  it('are the piece and every pack, the smallest first, with the pieces that go on the sale', () => {
    expect(unitChoices(cigarette)).toEqual([
      { uomId: 'pcs', name: 'Piece', quantity: 1 }, { uomId: 'packet', name: 'Packet of 20', quantity: 20 }, { uomId: 'carton', name: 'Carton of 200', quantity: 200 },
    ]);
  });

  it('leave out a unit it is not sold in, and one that is switched off', () => {
    const units = [unit('packet', 'Packet', 20), unit('carton', 'Carton', 200, { isSales: false }), unit('box', 'Box', 10, { isActive: false })];
    expect(unitChoices({ ...cigarette, units }).map((u) => u.name)).toEqual(['Piece', 'Packet']);
  });

  it('are counted in the unit it is sold in, when that is not the stock unit', () => {
    const byPacket = { ...cigarette, salesUomId: 'packet', salesUom: { code: 'PACKET', name: 'Packet of 20' } };
    // One piece is a twentieth of a line: it cannot be put on the sale.
    expect(unitChoices(byPacket)).toEqual([{ uomId: 'packet', name: 'Packet of 20', quantity: 1 }, { uomId: 'carton', name: 'Carton of 200', quantity: 10 }]);
    expect(unitChoices({ ...byPacket, units: [unit('carton', 'Carton', 200)] })).toEqual([]);
  });

  it('are the same out of what the till has synced, without a connection', () => {
    const { units, ...product } = cigarette;
    const synced = units.map((u) => ({ productId: 'cig', uomId: u.uomId, uomCode: u.uom.code, uomName: u.uom.name, factor: Number(u.factor), isSales: true, pack: true, salePrice: Number(u.salePrice), variantPrices: {} }));
    const [row, other] = withSyncedUnits([product, { id: 'beer' }] as Record<string, any>[], synced);
    expect(unitChoices(row)).toEqual(unitChoices(cigarette));
    expect(choicePrice({ product: row, quantity: 23, priceLists: [], inForce: null, today: '2026-12-31' })).toBeCloseTo(23800, 2);
    expect(other.units).toEqual([]);
    const byPacket = { ...row, salesUomId: 'packet' }; // the synced product has no name of its sales unit
    expect(unitChoices(byPacket)[0]).toEqual({ uomId: 'packet', name: 'Packet of 20', quantity: 1 });
  });

  it('are none for a product without units, with sizes, or that the till does not know', () => {
    expect(unitChoices({ ...cigarette, units: undefined })).toHaveLength(1);
    expect(unitChoices({ ...cigarette, hasVariants: true })).toEqual([]);
    expect(unitChoices(undefined)).toEqual([]);
  });
});

describe('what the window says it costs', () => {
  it('is the pack price for full packs and the single price for the rest', () => {
    expect([1, 3, 20, 23, 40, 200, 220].map((n) => cost(n))).toEqual([1100, 3300, 20500, 23800, 41000, 195100, 215600]);
  });

  it('is the single price times the pieces where the company has no pack prices', () => {
    const units = cigarette.units.map((u) => ({ ...u, pack: false }));
    expect(catalogPacks({ ...cigarette, units })).toEqual([]);
    expect(cost(20, { product: { ...cigarette, units } })).toBe(22000);
  });

  it('follows the price list of the sale', () => {
    const wholesale: PriceList = { id: 'whole', name: 'Wholesale', items: [
      { id: 'r', scope: 'product', productId: 'cig', uomId: 'packet', compute: 'fixed', value: 18500 },
    ] };
    expect(cost(20, { priceLists: [wholesale], inForce: 'whole' })).toBe(18500);
    expect(cost(20, { priceLists: [wholesale] })).toBe(20500);
  });
});

describe('a line in packs and single ones', () => {
  it('names the full packs, the largest first, and the rest', () => {
    expect(inUnits(cigarette, 23)).toBe('1 × Packet of 20 + 3 × Piece');
    expect(inUnits(cigarette, 240)).toBe('1 × Carton of 200 + 2 × Packet of 20');
    expect(inUnits(cigarette, 20)).toBe('1 × Packet of 20');
  });

  it('says nothing where the number says it all', () => {
    expect(inUnits(cigarette, 3)).toBe('');
    expect(inUnits(cigarette, 0)).toBe('');
    expect(inUnits({ ...cigarette, units: [] }, 40)).toBe('');
  });
});

describe('a scanned code that says itself how much is sold', () => {
  it('is a pack barcode or a label of the scale, and never the barcode of the product', () => {
    const row = { id: 'cig', name: 'Cigarette', salesPrice: 1100 };
    expect(lookupRowToHit({ ...row, match: 'barcode' }).saysHowMany).toBeUndefined();
    expect(lookupRowToHit({ ...row, match: 'packaging', packaging: { quantity: 20, salesQuantity: 20 } })).toMatchObject({ quantity: 20, saysHowMany: true });
    expect(lookupRowToHit({ ...row, match: 'scale', scale: { quantity: 0.5 } }).saysHowMany).toBe(true);
    expect(resolveBarcodeToHit({ productId: 'cig', product: row })!.saysHowMany).toBeUndefined();
    expect(resolveBarcodeToHit({ productId: 'cig', product: row, packaging: { quantity: 20 } })!.saysHowMany).toBe(true);
    const till = { products: [{ ...row, barcode: '111' }], packagings: [{ productId: 'cig', barcode: '222', quantity: 20 }] };
    expect(matchOffline('111', till)!.saysHowMany).toBeUndefined();
    expect(matchOffline('222', till)).toMatchObject({ quantity: 20, saysHowMany: true });
  });
});
