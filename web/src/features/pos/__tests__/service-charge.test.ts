import { describe, expect, it } from 'vitest';
import { quoteOrderType, serviceChargeForm } from '../service-charge';

describe('quoteOrderType (ADR-S099)', () => {
  it('prices a table tab as dine-in whatever the store says', () => {
    expect(quoteOrderType('takeaway', 'table-1')).toBe('dine_in');
    expect(quoteOrderType(undefined, 'table-1')).toBe('dine_in');
  });
  it('prices a counter sale as checkout sends it', () => {
    expect(quoteOrderType('dine-in', undefined)).toBe('dine_in');
    expect(quoteOrderType('takeaway', null)).toBe('takeaway');
    expect(quoteOrderType('delivery', undefined)).toBe('delivery');
    expect(quoteOrderType(undefined, undefined)).toBe('delivery');
  });
});

describe('serviceChargeForm', () => {
  it('fills defaults: disabled, taxable, dine-in', () => {
    expect(serviceChargeForm(undefined)).toEqual({ enabled: false, percent: 0, taxable: true, label: 'Service charge',
      appliesTo: 'dine_in', taxId: null });
  });
  it('keeps stored values and clamps the percent', () => {
    const f = serviceChargeForm({ enabled: true, percent: 150, taxable: false, appliesTo: 'all' });
    expect(f.percent).toBe(100);
    expect(f.taxable).toBe(false);
    expect(f.appliesTo).toBe('all');
    expect(serviceChargeForm({ percent: -5 }).percent).toBe(0);
    expect(serviceChargeForm({ appliesTo: 'x' as any }).appliesTo).toBe('dine_in');
  });
});
