import { describe, expect, it } from 'vitest';
import type { CurrencyRate } from '../api';
import { entriesToDecide, pendingEntries } from '../pending-rates';

const row = (over: Partial<CurrencyRate>): CurrencyRate => ({
  id: 'r', fromCode: 'USD', toCode: 'UGX', asOf: '2026-12-23T08:00:00.000Z', rate: 3750, source: 'till', rateType: 'till_buy',
  status: 'pending', ...over,
});

describe('rates waiting for approval', () => {
  it("shows a till's two rates as one decision", () => {
    const buy = row({ id: 'b' });
    const sell = row({ id: 's', rateType: 'till_sell', rate: 3800 });
    expect(pendingEntries([sell, buy])).toEqual([{ rate: buy, sell }]);
  });

  it('keeps other currencies, other moments and other kinds of rate apart', () => {
    const rows = [
      row({ id: 'usd' }),
      row({ id: 'ssp', fromCode: 'SSP', rateType: 'till_sell' }),
      row({ id: 'later', rateType: 'till_sell', asOf: '2026-12-24T08:00:00.000Z' }),
      row({ id: 'official', rateType: 'official' }),
    ];
    expect(pendingEntries(rows).map((e) => [e.rate.id, e.sell?.id])).toEqual([
      ['usd', undefined], ['ssp', undefined], ['later', undefined], ['official', undefined],
    ]);
  });

  it('an older server names no pair: every rate is its own decision', () => {
    const rows = [row({ id: 'b', fromCode: undefined, toCode: undefined }), row({ id: 's', rateType: 'till_sell', fromCode: undefined, toCode: undefined })];
    expect(pendingEntries(rows)).toHaveLength(2);
  });

  it('leaves out what the person entered: somebody else approves it', () => {
    const rows = [
      row({ id: 'mine', createdBy: 'ann' }), row({ id: 'mine-change', rateType: 'till_sell', createdBy: 'ann' }),
      row({ id: 'theirs', fromCode: 'SSP', createdBy: 'ben' }),
    ];
    expect(entriesToDecide(rows, 'ann').map((e) => e.rate.id)).toEqual(['theirs']);
    expect(entriesToDecide(rows, 'ben').map((e) => e.rate.id)).toEqual(['mine']);
    expect(entriesToDecide(rows, 'eve')).toHaveLength(2);
  });
});
