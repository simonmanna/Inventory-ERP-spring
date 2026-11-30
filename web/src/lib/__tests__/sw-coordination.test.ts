import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  AWARE_FRESH_MS,
  answerUpdateQueries,
  askOtherTabs,
  reloadWhenSafe,
  shouldSkipWaitingOnInstall,
  type UpdateChannel,
} from '../sw-coordination';

/** In-memory BroadcastChannel: a message reaches every other member, never the sender. */
function bus() {
  const members: FakeChannel[] = [];
  class FakeChannel implements UpdateChannel {
    onmessage: ((e: any) => any) | null = null;
    constructor() { members.push(this); }
    postMessage(data: any) {
      for (const m of members) if (m !== this) queueMicrotask(() => m.onmessage?.({ data }));
    }
  }
  return FakeChannel;
}

// #112 review: one tab must not activate a new build that reloads another tab in the middle of a sale.
describe('service worker update coordination', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('a till mid-sale in another tab vetoes the update', async () => {
    const Ch = bus();
    const inventoryTab = new Ch();
    answerUpdateQueries(new Ch(), () => false); // the till: cart has lines
    const p = askOtherTabs(inventoryTab, 500);
    await vi.advanceTimersByTimeAsync(600);
    expect(await p).toBe(false);
  });

  it('with every tab idle the update may go ahead', async () => {
    const Ch = bus();
    const me = new Ch();
    answerUpdateQueries(new Ch(), () => true);
    const p = askOtherTabs(me, 500);
    await vi.advanceTimersByTimeAsync(600);
    expect(await p).toBe(true);
  });

  it('a tab that is reloaded onto the new build mid-sale waits until the sale is over', async () => {
    let safe = false;
    const reload = vi.fn();
    reloadWhenSafe(() => safe, reload, 1000);
    await vi.advanceTimersByTimeAsync(5000);
    expect(reload).not.toHaveBeenCalled();
    safe = true;
    await vi.advanceTimersByTimeAsync(1000);
    expect(reload).toHaveBeenCalledTimes(1);
  });

  // #112 review: pages from before W5 never post SKIP_WAITING, so the new worker must not wait for them.
  it('a new worker waits only when an update-aware page is open', () => {
    const now = 1_000_000_000;
    expect(shouldSkipWaitingOnInstall(0, now, now)).toBe(true);
    expect(shouldSkipWaitingOnInstall(1, null, now)).toBe(true);
    expect(shouldSkipWaitingOnInstall(1, now - AWARE_FRESH_MS - 1, now)).toBe(true);
    expect(shouldSkipWaitingOnInstall(2, now - 1000, now)).toBe(false);
  });
});
