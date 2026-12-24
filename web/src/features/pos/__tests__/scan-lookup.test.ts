import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createScanLookup, type ScanHit } from '../retail-scan';

const hit = (name: string): ScanHit => ({ productId: name, name, unitPrice: 2500, quantity: 1 });
/** A server that answers `value` (or fails with it) after `ms`. */
const after = (ms: number, value: ScanHit | null | Error) => () => new Promise<ScanHit | null>((ok, no) => {
  setTimeout(() => (value instanceof Error ? no(value) : ok(value)), ms);
});
const failed = (status?: number) => Object.assign(new Error('failed'), status ? { response: { status } } : {});

describe('where a scan is looked up', () => {
  beforeEach(() => { vi.useFakeTimers(); });
  afterEach(() => { vi.useRealTimers(); });

  it('takes the answer of the server, and does not ask the device', async () => {
    const device = vi.fn(async () => hit('device'));
    const answer = createScanLookup(after(300, hit('server')), device)('5449', false);
    await vi.advanceTimersByTimeAsync(300);
    expect(await answer).toEqual({ hit: hit('server'), offline: false });
    expect(device).not.toHaveBeenCalled();
  });

  it('puts a product the till knows on the sale when the server is slow, the next one sooner', async () => {
    const lookUp = createScanLookup(after(9_000, hit('server')), async () => hit('device'));
    const seen: string[] = [];
    void lookUp('5449', false).then((a) => seen.push(a.hit!.name));
    await vi.advanceTimersByTimeAsync(1_900);
    expect(seen).toEqual([]);
    await vi.advanceTimersByTimeAsync(200);
    expect(seen).toEqual(['device']);
    void lookUp('6009', false).then((a) => seen.push(a.hit!.name));
    await vi.advanceTimersByTimeAsync(450);
    expect(seen).toEqual(['device', 'device']);
  });

  it('waits for a slow server when the till does not know the code', async () => {
    const answer = createScanLookup(after(5_000, hit('server')), async () => null)('999', false);
    await vi.advanceTimersByTimeAsync(5_000);
    expect(await answer).toEqual({ hit: hit('server'), offline: false });
  });

  it('asks the device when the server cannot be reached or fails, and not when it answers "unknown"', async () => {
    const device = vi.fn(async () => hit('device'));
    for (const e of [failed(), failed(502)]) {
      const answer = createScanLookup(after(10, e), device)('5449', false);
      await vi.advanceTimersByTimeAsync(10);
      expect(await answer).toEqual({ hit: hit('device'), offline: true });
    }
    expect(await createScanLookup(after(10, hit('server')), device)('5449', true)).toEqual({ hit: hit('device'), offline: true });
    device.mockClear();
    for (const server of [after(10, null), after(10, failed(404))]) {
      const answer = createScanLookup(server, device)('999', false);
      await vi.advanceTimersByTimeAsync(10);
      expect(await answer).toEqual({ hit: null, offline: false });
    }
    expect(device).not.toHaveBeenCalled();
  });
});
