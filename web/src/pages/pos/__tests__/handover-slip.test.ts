import { describe, expect, it } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import { buildHandoverSlipText, type HandoverSlipInput } from '../closing-statement';

const slip: HandoverSlipInput = {
  outgoingSessionId: 's1', registerName: 'TILL-1 - Till 1', shiftOpenedAt: '2026-12-23T06:00:00.000Z', handedOverAt: '2026-12-23T12:05:00.000Z',
  outgoingCashierName: 'Peter', incomingCashierName: 'Joyce', approvedByName: 'Martha',
  openingFloat: '20000.00', expected: '30000.00', counted: '29500.00', difference: '-500.00',
  varianceReason: 'Coins short after a customer changed a large note at the counter this morning', carriedOpenOrders: 1,
};

describe('the handover slip', () => {
  useAuthStore.setState({ organization: { id: 'o', name: 'Corner Shop', currencyCode: 'UGX' } as any });
  const text = buildHandoverSlipText(slip);

  it('names both cashiers, the manager and the cash that went along', () => {
    expect(text).toContain('CORNER SHOP');
    expect(text).toMatch(/Outgoing cashier\s+Peter/);
    expect(text).toMatch(/Incoming cashier\s+Joyce/);
    expect(text).toMatch(/Approved by\s+Martha/);
    expect(text).toMatch(/Cash Expected\s+UGX 30,000/);
    expect(text).toMatch(/Difference\s+UGX -500/);
    expect(text).toMatch(/Cash handed over\s+UGX 29,500/);
    expect(text).toMatch(/Open orders handed over\s+1/);
    expect(text.replace(/\s+/g, ' ')).toContain(`Reason: ${slip.varianceReason}`);
  });

  it('fits the paper and has a line for each signature', () => {
    for (const row of text.split('\n')) expect(row.length, row).toBeLessThanOrEqual(44);
    expect(text.match(/_{44}/g)).toHaveLength(3);
  });

  it('has no manager on it when the company hands over without an approval', () => {
    const alone = buildHandoverSlipText({ ...slip, approvedByName: null });
    expect(alone).not.toContain('Approved by');
    expect(alone).not.toContain('Manager');
    expect(alone.match(/_{44}/g)).toHaveLength(2);
  });

  it('keeps a blind count blind', () => {
    const blind = buildHandoverSlipText({ ...slip, expected: undefined, difference: undefined, carriedOpenOrders: 0 });
    expect(blind).not.toContain('Cash Expected');
    expect(blind).not.toContain('Difference');
    expect(blind).toMatch(/Cash Counted\s+UGX 29,500/);
    expect(blind).not.toContain('Open orders');
  });

  it('shows each drawer of another currency in that currency', () => {
    const more = buildHandoverSlipText({ ...slip, currencies: [{ currency: 'USD', expected: 47, counted: 46, difference: -1 }] });
    expect(more).toMatch(/USD Counted\s+USD 46/);
    expect(more).toMatch(/USD Difference\s+USD -1/);
    // what goes along with the till is all of it, and both cashiers sign for it
    expect(more).toMatch(/Cash handed over\s+UGX 29,500\n\s+USD 46\n/);
    expect(buildHandoverSlipText({ ...slip, currencies: [{ currency: 'USD', counted: 0 }] })).toMatch(/Cash handed over\s+UGX 29,500\n[^U\n]*Open/);
  });
});
