import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import axios, { AxiosError, type AxiosAdapter } from 'axios';
import { setPosToken } from '@/features/pos/pos-session';
import { api, serverUnreachable } from '@/lib/api';
import { markReachable } from '@/lib/offline/reachability';
import { useAuthStore } from '@/stores/auth.store';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), success: vi.fn() } }));

const answering = (status: number, data: unknown, contentType: string): AxiosAdapter => async (config) => {
  const response = { data, status, statusText: '', headers: { 'content-type': contentType }, config };
  throw new AxiosError(`HTTP ${status}`, 'ERR_BAD_RESPONSE', config, null, response);
};
const access = (exp: number) => `h.${btoa(JSON.stringify({ sub: 'u1', exp }))}.s`;
const [old, renewed] = [access(900), access(1800)];
const refusing = (message: string) => answering(401, { statusCode: 401, message }, 'application/json');
/** Takes the renewed access token only, as the server does when the old one has run out. */
const adapter: AxiosAdapter = async (config) => (String(config.headers.Authorization) === `Bearer ${renewed}`
  ? { data: { ok: true }, status: 200, statusText: 'OK', headers: {}, config }
  : refusing('Authentication required')(config));

describe('a form with a file', () => {
  it('is sent as a form, also when the caller does not say so', async () => {
    const form = new FormData();
    form.append('file', new Blob(['x']), 'products.xlsx');
    const sent = await api.post('/products/import/read-xlsx', form, {
      adapter: async (config) => ({ data: config.data, status: 200, statusText: 'OK', headers: {}, config }),
    });
    expect(sent.config.data).toBe(form);
    expect(sent.config.headers['Content-Type']).toBe('multipart/form-data');
  });
});

describe('whose request it is', () => {
  const sent = async (headers?: Record<string, boolean>) => (await api.post('/auth/change-password', {}, {
    headers, adapter: async (config) => ({ data: null, status: 200, statusText: 'OK', headers: {}, config }),
  })).config.headers.toJSON()['X-Pos-User'];
  afterEach(() => setPosToken(null));

  it('the one of the person signed in at the till, unless it is about the login itself', async () => {
    setPosToken('pin-token');
    expect(await sent()).toBe('pin-token');
    expect(await sent({ 'X-Pos-User': false })).toBeUndefined();
  });
});

describe('what counts as an answer of the server', () => {
  afterEach(() => markReachable());

  it('a page of the web server in front of it does not: the till goes on offline', async () => {
    const e = await api.get('/pos/settings', { adapter: answering(502, '<html>502 Bad Gateway</html>', 'text/html') }).catch((x) => x);
    expect(e.response).toBeUndefined();
    expect(serverUnreachable()).toBe(true);
  });

  it('its own error does, also when it is unavailable', async () => {
    const body = { statusCode: 503, message: 'The dashboard service is unavailable' };
    const e = await api.get('/bi', { adapter: answering(503, body, 'application/json') }).catch((x) => x);
    expect(e.response).toMatchObject({ status: 503, data: body });
    expect(serverUnreachable()).toBe(false);
  });
});

describe('a session that runs out while the till is open', () => {
  const refused = (status?: number) => vi.spyOn(axios, 'post').mockRejectedValue(
    Object.assign(new AxiosError('refresh'), status ? { response: { status, data: {} } } : {}));
  let saved: string | null = null;

  beforeEach(() => {
    vi.useFakeTimers();
    vi.stubGlobal('localStorage', { getItem: () => saved, setItem: () => undefined, removeItem: () => undefined });
    saved = null;
    useAuthStore.setState({ accessToken: old, refreshToken: 'r1', user: { id: 'u1' } as never });
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    markReachable();
  });
  const get = async () => {
    const result = api.get('/pos/settings', { adapter }).then((r) => r.data, (e) => e);
    await vi.advanceTimersByTimeAsync(1000);
    return result;
  };

  it.each([undefined, 502, 429])('stays signed in when the server cannot be asked (%s)', async (status) => {
    refused(status);
    expect((await get()).response).toBeUndefined();
    expect(serverUnreachable()).toBe(true);
    expect(useAuthStore.getState()).toMatchObject({ accessToken: old, refreshToken: 'r1' });
  });

  it('is over when the server refuses it', async () => {
    refused(401);
    expect((await get()).response.status).toBe(401);
    expect(useAuthStore.getState().accessToken).toBeNull();
  });

  it('goes on with what another tab has renewed, before or while this one asks', async () => {
    const other = JSON.stringify({ state: { accessToken: renewed, refreshToken: 'r2', user: { id: 'u1' } } });
    const post = refused(401);
    saved = other;
    expect(await get()).toEqual({ ok: true });
    expect(post).not.toHaveBeenCalled();
    expect(useAuthStore.getState()).toMatchObject({ accessToken: renewed, refreshToken: 'r2' });

    useAuthStore.setState({ accessToken: old, refreshToken: 'r1' });
    saved = null;
    post.mockImplementation(async () => { saved = other; throw Object.assign(new AxiosError('used'), { response: { status: 401 } }); });
    expect(await get()).toEqual({ ok: true });
  });

  it.each([['/pos/auth/staff', undefined], ['/pos/auth/pin-login', { pin: '0000' }], ['/pos/refund', { managerPin: '0000' }]])(
    'is renewed for the PIN screen and for a PIN (%s), but a wrong PIN is sent only once', async (url, body) => {
      const post = vi.spyOn(axios, 'post').mockResolvedValue({ data: { accessToken: renewed, refreshToken: 'r2' } });
      await expect(api.post(url, body, { adapter })).resolves.toMatchObject({ data: { ok: true } });
      expect(post).toHaveBeenCalledTimes(1);

      const wrong = vi.fn(refusing('Invalid PIN'));
      await expect(api.post(url, body, { adapter: wrong })).rejects.toMatchObject({ response: { data: { message: 'Invalid PIN' } } });
      expect(wrong).toHaveBeenCalledTimes(1);
      expect(post).toHaveBeenCalledTimes(1);
    });

  it.each([
    ['the session of somebody else', renewed, 'u2'],
    ['a token that another tab saved again after it had run out', access(300), 'u1'],
  ])('does not take over %s', async (_, accessToken, id) => {
    refused(401);
    saved = JSON.stringify({ state: { accessToken, refreshToken: 'r0', user: { id } } });
    expect((await get()).response.status).toBe(401);
    expect(useAuthStore.getState().accessToken).toBeNull();
  });
});
