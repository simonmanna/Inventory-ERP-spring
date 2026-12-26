import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { AxiosError, type InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const { held, state } = vi.hoisted(() => {
  const rights = new Set<string>();
  return { held: rights, state: { accessToken: 'a.login.token', hasPermission: (p: string) => rights.has(p) } };
});
vi.mock('@/stores/auth.store', () => ({
  useAuthStore: Object.assign((pick: (s: typeof state) => unknown) => pick(state), { getState: () => state, subscribe: () => () => {} }),
}));
// Rendering to a string runs no effects, and the effect is all this component has.
vi.mock('react', async (load) => ({ ...(await load<typeof import('react')>()), useEffect: (run: () => unknown) => { run(); } }));
vi.mock('@/lib/notify', () => ({ notify: { error: vi.fn(), success: vi.fn() } }));

import { PushBootstrap } from '@/components/push-bootstrap';
import { setPosToken } from '@/features/pos/pos-session';
import { api } from '@/lib/api';
import { notify } from '@/lib/notify';

const askBrowser = vi.fn(async () => 'granted');
const device = { toJSON: () => ({ endpoint: 'https://push.example/device', keys: { p256dh: 'k', auth: 'a' } }) };
const worker = { pushManager: { getSubscription: async () => device } };
const usual = api.defaults.adapter;
let sent: InternalAxiosRequestConfig[] = [];

/** A page is opened by someone with these rights; the server refuses the device when it is told to. */
async function openPage(rights: string[], refuse = false): Promise<InternalAxiosRequestConfig[]> {
  held.clear();
  rights.forEach((r) => held.add(r));
  api.defaults.adapter = async (config) => {
    sent.push(config);
    const response = { data: { publicKey: 'AAAA' } as unknown, status: 200, statusText: '', headers: {}, config };
    if (!refuse || config.method === 'get') return response;
    const data = { statusCode: 403, message: 'Missing required permission(s): notifications:write' };
    throw new AxiosError('refused', 'ERR_BAD_REQUEST', config, null, { ...response, status: 403, data });
  };
  renderToStaticMarkup(createElement(PushBootstrap));
  await new Promise((done) => setTimeout(done, 20));
  return sent.filter((r) => r.url === '/push/subscribe');
}

/** It runs on every page, unasked: whatever it is refused must never reach the person as an error. */
describe('registering the browser for notifications', () => {
  beforeEach(() => {
    vi.stubGlobal('window', { PushManager: class {}, addEventListener: () => {} });
    vi.stubGlobal('navigator', { userAgent: 'a browser', serviceWorker: { register: async () => worker, ready: Promise.resolve(worker) } });
    vi.stubGlobal('Notification', { requestPermission: askBrowser });
  });
  afterEach(() => {
    sent = [];
    api.defaults.adapter = usual;
    setPosToken(null);
    vi.unstubAllGlobals();
    vi.clearAllMocks();
  });

  it('is left alone for people without the right: no request, no question from the browser', async () => {
    await openPage(['pos:order:create']);
    expect(sent).toEqual([]);
    expect(askBrowser).not.toHaveBeenCalled();
  });

  it('is done for people with the right', async () => {
    const [request] = await openPage(['notifications:write']);
    expect(JSON.parse(request.data)).toEqual({ endpoint: 'https://push.example/device', keys: { p256dh: 'k', auth: 'a' }, userAgent: 'a browser' });
  });

  it('is done for the login of the browser, not for the cashier who entered a PIN', async () => {
    setPosToken('the-pin-of-a-cashier');
    const [request] = await openPage(['notifications:write']);
    expect(request.headers.toJSON()).toMatchObject({ Authorization: 'Bearer a.login.token' });
    expect(request.headers.toJSON()['X-Pos-User']).toBeUndefined();
  });

  it('stays quiet when the server refuses it all the same, the right was taken away a moment ago', async () => {
    expect(await openPage(['notifications:write'], true)).toHaveLength(1);
    expect(notify.error).not.toHaveBeenCalled();
  });
});
