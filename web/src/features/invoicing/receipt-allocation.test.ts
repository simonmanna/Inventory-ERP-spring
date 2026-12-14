import { describe, expect, it } from 'vitest';
import { fillInOrder, summariseReceipt, tickAmount } from './receipt-allocation';

const invoices = [{ id: 'old', residual: 100.1 }, { id: 'mid', residual: 200.2 }, { id: 'new', residual: 50 }];

describe('fillInOrder', () => {
  it('pays the oldest first and part-pays the one the money runs out on', () => {
    expect(fillInOrder(150, invoices)).toEqual({ old: '100.1', mid: '49.9' });
  });
  it('never puts more than the balance on an invoice', () => {
    const out = fillInOrder(1000, invoices);
    expect(out).toEqual({ old: '100.1', mid: '200.2', new: '50' });
    expect(summariseReceipt(1000, invoices, out).onAccount).toBe(649.7);
  });
  it('rounds a fractional balance down, never above what is owed', () => {
    expect(fillInOrder(500, [{ id: 'f', residual: 100.006 }])).toEqual({ f: '100' });
    expect(fillInOrder(500, [{ id: 'g', residual: 1.15 }])).toEqual({ g: '1.15' });
  });
  it('allocates nothing for an empty, zero or negative amount', () => {
    for (const a of ['', 0, -5, 'abc']) expect(fillInOrder(a, invoices)).toEqual({});
  });
});

describe('summariseReceipt', () => {
  it('adds without floating-point drift', () => {
    const s = summariseReceipt(0.3, [{ id: 'a', residual: 0.1 }, { id: 'b', residual: 0.2 }], { a: '0.1', b: '0.2' });
    expect(s).toEqual({ allocated: 0.3, onAccount: 0, overpaidIds: [], allocations: [{ documentId: 'a', amount: 0.1 }, { documentId: 'b', amount: 0.2 }] });
  });
  it('flags an invoice given more than it owes and a receipt that is too small', () => {
    const s = summariseReceipt(40, invoices, { new: '60' });
    expect(s.overpaidIds).toEqual(['new']);
    expect(s.onAccount).toBe(-20);
  });
  it('ignores blanks, zeros and amounts of invoices no longer listed', () => {
    expect(summariseReceipt(10, invoices, { old: '', mid: '0', gone: '99' }).allocations).toEqual([]);
  });
});

describe('tickAmount', () => {
  it('takes the whole balance while no amount was typed', () => {
    expect(tickAmount(invoices[0], false, summariseReceipt('', invoices, {}))).toBe('100.1');
  });
  it('takes only what is left of a typed amount', () => {
    expect(tickAmount(invoices[1], true, summariseReceipt(150, invoices, { old: '100.1' }))).toBe('49.9');
    expect(tickAmount(invoices[1], true, summariseReceipt(100, invoices, { old: '100' }))).toBe('');
  });
});
