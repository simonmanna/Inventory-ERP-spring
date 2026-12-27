import { describe, expect, it } from 'vitest';
import { cashFigures, NOTHING_TYPED, rateText, type CashTyped } from './cash-in-currency';

/** An order with 400,000 to pay; the shop gives a dollar out at 7,600; pounds are not divided here. */
const figures = (typed: Partial<CashTyped>, payable = 400000, usual: number | null = 7600, baseDecimals = 0) =>
  cashFigures({ ...NOTHING_TYPED, ...typed }, payable, usual, 2, baseDecimals);

describe('cashFigures: what cash of another currency settles on an order', () => {
  it('waits for the amount and for a rate', () => {
    expect(figures({})).toBeNull();
    expect(figures({ handed: '0' })).toBeNull();
    expect(figures({ handed: '-5' })).toBeNull();
    expect(figures({ handed: '100' }, 400000, null)).toBeNull();
    expect(figures({ handed: '100', rate: '' })).toBeNull();
    expect(figures({ handed: '100' }, 0)).toBeNull();
  });

  it('a note worth more than the order: the rest comes back', () => {
    expect(figures({ handed: '100' })).toEqual({ handed: 100, settles: 400000, change: 360000, left: 0, rate: 7600,
      over: true, under: false });
  });

  it('what really came back decides the rate', () => {
    expect(figures({ handed: '100', change: '350000' })).toMatchObject({ settles: 400000, change: 350000, rate: 7500 });
    expect(figures({ handed: '100', change: '0' })).toMatchObject({ settles: 400000, change: 0, rate: 4000 });
    // a field being emptied stays on the screen; without an amount nothing can be paid
    expect(figures({ handed: '100', change: '' })).toMatchObject({ over: true, change: null, rate: 7600 });
    expect(figures({ handed: '100', change: '-1' })).toMatchObject({ over: true, change: null });
  });

  it('worth less than the order: a part payment, unless the supplier takes it for all', () => {
    expect(figures({ handed: '50' })).toEqual({ handed: 50, settles: 380000, change: 0, left: 20000, rate: 7600,
      over: false, under: true });
    expect(figures({ handed: '50', settlesAll: true })).toMatchObject({ settles: 400000, left: 0, rate: 8000, under: true });
    // an amount of change typed before is not used while there is nothing to give back
    expect(figures({ handed: '50', change: '9000' })).toMatchObject({ settles: 380000, change: 0, rate: 7600 });
  });

  it('another rate than the usual one', () => {
    expect(figures({ handed: '50', rate: '7500' })).toMatchObject({ settles: 375000, left: 25000, rate: 7500 });
    expect(figures({ handed: '50', rate: '8000' })).toMatchObject({ settles: 400000, change: 0, left: 0, rate: 8000,
      over: false, under: false });
    expect(figures({ handed: '100', rate: '7500' }, 400000, null)).toMatchObject({ change: 350000, rate: 7500 });
    expect(figures({ handed: '50', settlesAll: true }, 400000, null)).toMatchObject({ settles: 400000, rate: 8000 });
  });

  it('counts in the smallest coin, never in fractions of a float', () => {
    expect(figures({ handed: '10.05', rate: '7600.35' }, 60000.1, null, 2)).toMatchObject({ settles: 60000.1,
      change: 16383.42, left: 0 });
    expect(figures({ handed: '0.1', rate: '0.7' }, 5, null, 2)).toMatchObject({ settles: 0.07, left: 4.93 });
  });
});

describe('rateText', () => {
  it('is short', () => {
    expect([7600, 7692.307692, 1.25, 0.00027027027].map(rateText)).toEqual(['7600', '7692.31', '1.25', '0.00027027']);
  });
});
