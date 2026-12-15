import { describe, expect, it } from 'vitest';
import { openFindingsSummary } from './ledger-findings';

describe('openFindingsSummary', () => {
  it('is null while nothing is open', () => {
    expect(openFindingsSummary(undefined)).toBeNull();
    expect(openFindingsSummary([])).toBeNull();
    expect(openFindingsSummary([{ status: 'resolved', firstSeenAt: '2026-12-01T03:10:00.000Z' }])).toBeNull();
  });

  it('counts the open findings and gives the day the oldest opened', () => {
    expect(
      openFindingsSummary([
        { status: 'open', firstSeenAt: '2026-12-09T03:10:00.000Z' },
        { status: 'resolved', firstSeenAt: '2026-11-20T03:10:00.000Z' },
        { status: 'open', firstSeenAt: '2026-12-05T03:10:00.000Z' },
      ]),
    ).toEqual({ count: 2, since: '2026-12-05T03:10:00.000Z' });
  });
});
