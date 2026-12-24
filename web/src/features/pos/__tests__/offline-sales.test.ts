import { describe, expect, it, vi } from 'vitest';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), info: vi.fn(), success: vi.fn(), warning: vi.fn() } }));
// The app's query cache lives in the browser's database, which a test run does not have.
vi.mock('idb-keyval', () => ({ get: vi.fn(async () => undefined), set: vi.fn(async () => undefined), del: vi.fn(async () => undefined) }));

import { serverOnThisPc } from '../offline-queue';

describe('whether the till has a connection to watch', () => {
  it('has none when the server runs on the same PC', () => {
    expect(serverOnThisPc('/api/v1', 'http://localhost:8080/pos/retail')).toBe(true);
    expect(serverOnThisPc('/api/v1', 'http://127.0.0.1/pos/retail')).toBe(true);
    expect(serverOnThisPc('http://localhost:3001/api/v1', 'http://localhost:5173/pos')).toBe(true);
    expect(serverOnThisPc('/api/v1', 'http://[::1]:8080/pos')).toBe(true);
  });

  it('has one over the internet and on the network of the shop', () => {
    expect(serverOnThisPc('/api/v1', 'https://shop.example.com/pos/retail')).toBe(false);
    expect(serverOnThisPc('/api/v1', 'http://192.168.1.20:8080/pos/retail')).toBe(false);
    expect(serverOnThisPc('https://api.example.com/api/v1', 'http://localhost:5173/pos')).toBe(false);
  });
});
