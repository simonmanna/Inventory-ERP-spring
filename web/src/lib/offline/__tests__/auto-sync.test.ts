import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/api', () => ({ api: {}, getApiBaseUrl: () => '' }));
vi.mock('@/lib/query-client', () => ({ wipeQueryCache: vi.fn() }));

import { SyncEngine } from '../engine';
import { InProcessLocks } from '../lock';
import { SyncStore } from '../store';
import { startAutoSync } from '../web';
import { FakeServer } from './fake-server';

let n = 0;
const op = { type: 'stock.adjust', actorUserId: 'u1', payload: { id: 'x' } };
const settle = () => new Promise((r) => setTimeout(r, 30));

describe('a registered browser sends from any page', () => {
  let stop: (() => void) | undefined;
  let engine: SyncEngine;
  beforeEach(async () => {
    vi.stubGlobal('window', new EventTarget());
    vi.stubGlobal('document', Object.assign(new EventTarget(), { visibilityState: 'visible' }));
    engine = new SyncEngine({ store: new SyncStore(`auto-sync-${++n}`), transport: new FakeServer(), locks: new InProcessLocks(), channel: null });
    await engine.adopt({ id: 'dev-1', name: 'Tablet', organizationId: 'org-1' }, 'tok-1');
  });
  afterEach(() => { stop?.(); stop = undefined; engine.dispose(); vi.unstubAllGlobals(); });

  it('sends what was recorded while no till is open', async () => {
    await engine.enqueue(op);
    stop = startAutoSync(engine, { intervalMs: 10 });
    await vi.waitFor(async () => expect((await engine.store.listOps()).map((o) => o.status)).toEqual(['applied']));
  });

  it('leaves the server alone when nothing waits and the last sync is recent', async () => {
    await engine.sync();
    const sync = vi.spyOn(engine, 'sync');
    stop = startAutoSync(engine, { intervalMs: 5 });
    await settle();
    expect(sync).not.toHaveBeenCalled();
    await engine.store.setMeta({ lastSyncAt: Date.now() - 6 * 60_000 });
    await vi.waitFor(() => expect(sync).toHaveBeenCalled());
  });

  it('waits while the till has unanswered payments, then sends; and stops when told', async () => {
    let held = true;
    await engine.enqueue(op);
    const sync = vi.spyOn(engine, 'sync');
    stop = startAutoSync(engine, { intervalMs: 5, hold: async () => held });
    await settle();
    expect(sync).not.toHaveBeenCalled();
    held = false;
    await vi.waitFor(() => expect(sync).toHaveBeenCalled());
    stop();
    await settle();
    await engine.enqueue(op);
    const calls = sync.mock.calls.length;
    window.dispatchEvent(new Event('online'));
    await settle();
    expect(sync.mock.calls.length).toBe(calls);
  });
});
