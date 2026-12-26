import { describe, expect, it } from 'vitest';
import { dayCash } from '../cash/day-cash';
import type { DailyReconciliationRow } from '../types';

const shift = (till: string, openingFloat: string, expectedCash: string | null, over: Partial<DailyReconciliationRow> = {}) =>
  ({ sessionId: `${till}-${openingFloat}`, cashRegisterId: till, cashRegisterName: 'Till', openingFloat, expectedCash, ...over }) as DailyReconciliationRow;

describe('dayCash: what the tills began the day with and should hold at its end', () => {
  it('counts the cash of a till once, however often it was handed over', () => {
    const day = [shift('1', '100000', '180000'), shift('2', '50000', '75000.50'), shift('1', '180000', '240000'), shift('1', '240000', '310000')];
    expect(dayCash(day)).toEqual({ tills: 2, opening: 150000, expected: 385000.5 });
  });

  it('is the plain sum when every till had one shift', () => {
    expect(dayCash([shift('1', '100000', '180000'), shift('2', '50000', '75000')])).toEqual({ tills: 2, opening: 150000, expected: 255000 });
  });

  it('says nothing about the end while a till counts blind', () => {
    expect(dayCash([shift('1', '100000', '180000'), shift('2', '50000', null)])).toEqual({ tills: 2, opening: 150000, expected: null });
  });

  it('knows a till by its name when an older server sends no id, and an empty day is zero', () => {
    const old = (name: string, float: string, end: string) => shift(name, float, end, { cashRegisterId: undefined, cashRegisterName: name });
    expect(dayCash([old('Front', '10', '20'), old('Front', '20', '30'), old('Back', '5', '5')])).toEqual({ tills: 2, opening: 15, expected: 35 });
    expect(dayCash([])).toEqual({ tills: 0, opening: 0, expected: 0 });
  });
});
