import { beforeEach, describe, expect, it, vi } from 'vitest';
import axios, { AxiosError, type AxiosAdapter } from 'axios';
import { api } from '@/lib/api';
import { companyZone } from '@/lib/dates';
import { useAuthStore } from '@/stores/auth.store';

vi.mock('sonner', () => ({ toast: { error: vi.fn(), success: vi.fn() } }));

const org = { id: 'o1', code: 'DEMO', name: 'Demo', currencyCode: 'UGX', timezone: 'Africa/Kampala' };

/** Refuses the old access token and answers with the new one, as the server does when a token runs out. */
const adapter: AxiosAdapter = async (config) => {
  if (String(config.headers.Authorization) === 'Bearer new') {
    return { data: { ok: true }, status: 200, statusText: 'OK', headers: {}, config };
  }
  const response = { data: { message: 'Unauthorized' }, status: 401, statusText: 'Unauthorized', headers: {}, config };
  throw new AxiosError('Unauthorized', 'ERR_BAD_REQUEST', config, null, response);
};

describe('a session that stays open', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    useAuthStore.setState({ accessToken: 'old', refreshToken: 'r1', organization: org });
  });

  it('follows the company to its new time zone with the next token', async () => {
    vi.spyOn(axios, 'post').mockResolvedValue({
      data: { accessToken: 'new', refreshToken: 'r2', organization: { ...org, timezone: 'Africa/Juba' } },
    });
    expect(companyZone()).toBe('Africa/Kampala');
    await expect(api.get('/reports', { adapter })).resolves.toMatchObject({ data: { ok: true } });
    expect(companyZone()).toBe('Africa/Juba');
  });

  it('keeps its company when the server sends none', async () => {
    vi.spyOn(axios, 'post').mockResolvedValue({ data: { accessToken: 'new', refreshToken: 'r2' } });
    await api.get('/reports', { adapter });
    expect(useAuthStore.getState().organization).toEqual(org);
  });
});
