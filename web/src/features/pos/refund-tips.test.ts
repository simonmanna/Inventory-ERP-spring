import { describe, expect, it } from 'vitest';
import { refundTipSummary } from './refund-tips';

describe('refundTipSummary (accounting Wave D, D5)', () => {
  it('is null for a bill without a tip', () => {
    expect(refundTipSummary(undefined)).toBeNull();
    expect(refundTipSummary({ reversed: [], notReversed: [] })).toBeNull();
  });

  it('adds up the reversed tips by how they go back: cash from the drawer, the rest by its payment method', () => {
    expect(
      refundTipSummary({
        reversed: [
          { tipId: 'a', amount: 2000, method: 'cash' },
          { tipId: 'b', amount: '3000', method: 'card' },
        ],
        notReversed: [],
      }),
    ).toEqual({ cash: 2000, other: 3000, kept: 0, keptReason: null });
  });

  it('reports a tip that stayed with its reason', () => {
    expect(
      refundTipSummary({
        reversed: [],
        notReversed: [{ tipId: 'c', amount: 1500, method: 'cash', reason: 'A tip can only be reversed while its shift is open' }],
      }),
    ).toEqual({ cash: 0, other: 0, kept: 1500, keptReason: 'A tip can only be reversed while its shift is open' });
  });
});
