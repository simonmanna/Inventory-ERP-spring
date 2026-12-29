/** ADR-S113: a manager approves a sale at a till without a connection, and what of that leaves the till. */
import 'fake-indexeddb/auto';
import bcrypt from 'bcryptjs';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

/* eslint-disable @typescript-eslint/no-explicit-any */
const till = vi.hoisted(() => ({ engine: undefined as any }));
vi.mock('@/lib/offline/web', () => ({ syncEngineFor: () => till.engine }));

import { FakeServer } from '@/lib/offline/__tests__/fake-server';
import { SyncEngine } from '@/lib/offline/engine';
import { InProcessLocks } from '@/lib/offline/lock';
import { markUnreachable, resetReachability } from '@/lib/offline/reachability';
import { SyncStore } from '@/lib/offline/store';
import { useAuthStore } from '@/stores/auth.store';
import { usePosAuthStore } from '../pos-auth.store';
import { approveAtTill, routePosWrite } from '../pos-sync';
import type { ApprovalKind } from '../sale-approval';

let n = 0;
const browser = (server: FakeServer) =>
  new SyncEngine({ store: new SyncStore(`till-approval-${++n}`), transport: server, locks: new InProcessLocks(), channel: null, random: () => 1 });
const person = (id: string, pin: string, permissions: string[]) =>
  ({ id, firstName: id, lastName: null, pinHash: bcrypt.hashSync(pin, 4), isActive: true, roles: [{ name: 'R', permissions }] });
const staff = [
  person('prices', '5555', ['pos:override', 'pos:price_override']), person('discounts', '6666', ['pos:override', 'pos:discount']),
  person('both', '7777', ['pos:override', 'pos:price_override', 'pos:discount']), person('seller', '8888', ['pos:price_override', 'pos:discount']),
];

describe('a manager approves a sale at a till without a connection', () => {
  beforeEach(async () => {
    const server = new FakeServer();
    server.offline = true;
    till.engine = browser(server);
    await till.engine.adopt({ id: 'abcd1234-0000-0000-0000-000000000000', name: 'Till', organizationId: 'org', prefix: 'D4' }, 'tok-1');
    await till.engine.store.applyPull({ staff }, [], { lastSyncAt: Date.now() });
    useAuthStore.setState({ organization: { id: 'org' } as any });
    usePosAuthStore.setState({ user: { userId: 'cashier', firstName: 'Ann', lastName: null, email: '', permissions: ['pos:checkout'] } });
    markUnreachable();
  });
  afterEach(() => {
    till.engine.dispose();
    resetReachability();
    usePosAuthStore.setState({ user: null });
  });

  /** The manager whose PIN it is, else what the till says. */
  const asked = async (pin: string, ...kinds: ApprovalKind[]) => {
    const r = await approveAtTill(pin, kinds);
    return r.ok ? r.managerId : r.message;
  };

  it('with the rights the server would ask for, to everything that is approved', async () => {
    const no = 'Wrong PIN, or its owner may not approve this.';
    expect(await asked('5555', 'price_list')).toBe('prices');
    expect(await asked('5555', 'below_cost', 'price_change')).toBe('prices');
    expect(await asked('5555', 'price_list', 'discount')).toBe(no);
    expect(await asked('6666', 'discount')).toBe('discounts');
    expect(await asked('6666', 'price_list')).toBe(no);
    expect(await asked('8888', 'price_list')).toBe(no); // may change prices, but not approve what others do
    expect(await asked('7777', 'below_cost', 'price_list', 'discount', 'price_change')).toBe('both');
  });

  it('not where the browser is no registered till: there is nothing to check a PIN against', async () => {
    till.engine = browser(new FakeServer());
    expect(await approveAtTill('5555', ['price_list'])).toEqual({ ok: false, message: null });
  });

  it('and the sale the till keeps says who it was, for the server to look at, but no PIN', async () => {
    const tillApproval = { approvedById: 'prices', kinds: ['price_list'], approvedAt: '2026-12-29T10:00:00.000Z' };
    await expect(routePosWrite('/pos/checkout', { lines: [], pricelistId: 'l', tillApproval }, 'sale-1', false))
      .rejects.toMatchObject({ recordedOffline: true });
    // A PIN for the server is no use without one, and is not written down.
    await expect(routePosWrite('/pos/checkout', { lines: [], overrideById: 'prices', overridePin: '5555' }, 'sale-2', false))
      .rejects.toMatchObject({ needsConnection: true, response: { status: 409 } });
    const kept = (await till.engine.store.listOps()) as Array<{ opId: string; payload: Record<string, unknown> }>;
    expect(kept.map((o) => o.opId)).toEqual(['sale-1']);
    expect(kept[0].payload).toMatchObject({ pricelistId: 'l', tillApproval });
    expect(JSON.stringify(kept[0].payload)).not.toContain('5555');
  });

  it('while a sale that goes over the connection says nothing of it: the server asks for the PIN itself', async () => {
    const body = { lines: [], tillApproval: { approvedById: 'prices', kinds: ['price_list'] } };
    expect(await routePosWrite('/pos/checkout', body, 'sale-1', true)).toEqual({ lines: [] }); // sent before: finished as it was begun
    resetReachability();
    expect(await routePosWrite('/pos/checkout', body, 'sale-2', false)).toEqual({ lines: [] });
    expect(await till.engine.store.listOps()).toEqual([]);
  });
});
