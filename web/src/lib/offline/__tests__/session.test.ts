import 'fake-indexeddb/auto';
import bcrypt from 'bcryptjs';
import { describe, expect, it } from 'vitest';
import { CLOCK_SKEW_MS, OfflineSessions, offlineWindow } from '../session';
import { SyncStore } from '../store';
import { DEFAULT_POLICY } from '../types';

let n = 0;
const H = 3_600_000;

async function setup(now: { t: number }, policy = { offlineWindowHours: 72, idleTimeoutMinutes: 30, pinMaxAttempts: 3,
    pinLockoutMinutes: 5 }, more: Array<{ id: string } & Record<string, unknown>> = []) {
  const store = new SyncStore(`session-test-${++n}`);
  await store.applyPull({ staff: [
    { id: 'u1', firstName: 'Ann', lastName: 'Cashier', pinHash: bcrypt.hashSync('1234', 4), isActive: true,
      roles: [{ name: 'Cashier', permissions: ['pos:checkout', 'pos:read'] }, { name: 'X', permissions: ['pos:read'] }] },
    { id: 'u2', firstName: 'Gone', pinHash: bcrypt.hashSync('1111', 4), isActive: false, roles: [] },
    { id: 'u3', firstName: 'NoPin', pinHash: null, isActive: true, roles: [] }, ...more,
  ] }, [], { lastSyncAt: now.t, offlinePolicy: policy });
  return { store, sessions: new OfflineSessions(store, () => now.t) };
}

describe('offline sessions (ADR-S083 S2/C4)', () => {
  it('checks the PIN against the pulled bcrypt hash and snapshots permissions', async () => {
    const now = { t: 10 * H };
    const { sessions } = await setup(now);
    const r = await sessions.login('u1', '1234');
    expect(r.ok).toBe(true);
    if (r.ok) {
      expect(r.session.permissions).toEqual(['pos:checkout', 'pos:read']);
      expect(r.session.permissionsAt).toBe(10 * H);
      expect(r.session.displayName).toBe('Ann Cashier');
    }
    expect(await sessions.login('u2', '1111')).toMatchObject({ ok: false, reason: 'inactive' });
    expect(await sessions.login('u3', '')).toMatchObject({ ok: false, reason: 'no_pin' });
    expect(await sessions.login('nobody', '1')).toMatchObject({ ok: false, reason: 'unknown_user' });
  });

  it('locks out after the allowed failures, escalating, and survives a reload', async () => {
    const now = { t: 10 * H };
    const { store, sessions } = await setup(now);
    expect(await sessions.login('u1', '0000')).toMatchObject({ reason: 'wrong_pin', attemptsLeft: 2 });
    expect(await sessions.login('u1', '0000')).toMatchObject({ reason: 'wrong_pin', attemptsLeft: 1 });
    const locked = await sessions.login('u1', '0000');
    expect(locked).toMatchObject({ reason: 'locked', lockedUntil: now.t + 5 * 60_000 });
    const reloaded = new OfflineSessions(store, () => now.t);
    expect(await reloaded.login('u1', '1234')).toMatchObject({ ok: false, reason: 'locked' });
    now.t += 5 * 60_000 + 1;
    for (let i = 0; i < 2; i++) await reloaded.login('u1', '0000');
    const second = await reloaded.login('u1', '0000');
    expect(second).toMatchObject({ reason: 'locked', lockedUntil: now.t + 10 * 60_000 }); // doubled
    now.t += 10 * 60_000 + 1;
    expect((await reloaded.login('u1', '1234')).ok).toBe(true);
  });

  it('offline window: writable until it lapses; a clock rolled back is read-only', () => {
    const p = { ...DEFAULT_POLICY, offlineWindowHours: 72 };
    expect(offlineWindow(null, p, 0)).toEqual({ writable: false, reason: 'never_synced' });
    expect(offlineWindow(100 * H, p, 171 * H)).toMatchObject({ writable: true });
    expect(offlineWindow(100 * H, p, 173 * H)).toEqual({ writable: false, reason: 'window_expired' });
    expect(offlineWindow(100 * H, p, 100 * H - CLOCK_SKEW_MS - 1)).toEqual({ writable: false, reason: 'clock_rollback' });
    expect(offlineWindow(100 * H, p, 100 * H - 1000)).toMatchObject({ writable: true });
  });

  it('canWrite needs a live session, the permission and an open window; idle timeout ends the session', async () => {
    const now = { t: 10 * H };
    const { sessions } = await setup(now);
    expect(await sessions.canWrite('pos:checkout')).toEqual({ ok: false, reason: 'no_session' });
    await sessions.login('u1', '1234');
    expect(await sessions.canWrite('pos:checkout')).toEqual({ ok: true });
    expect(await sessions.canWrite('pos:override')).toEqual({ ok: false, reason: 'permission' });
    now.t += 29 * 60_000;
    await sessions.touch();
    now.t += 29 * 60_000;
    expect(await sessions.active()).not.toBeNull();
    now.t += 31 * 60_000;
    expect(await sessions.active()).toBeNull();
    await sessions.login('u1', '1234');
    now.t = 10 * H + 73 * H;
    await sessions.touch();
    expect(await sessions.canWrite('pos:checkout')).toEqual({ ok: false, reason: 'no_session' });
  });

  it('window expiry blocks writes even with a live session', async () => {
    const now = { t: 10 * H };
    const { sessions } = await setup(now, { offlineWindowHours: 1, idleTimeoutMinutes: 600, pinMaxAttempts: 3,
      pinLockoutMinutes: 5 });
    await sessions.login('u1', '1234');
    now.t += 2 * H;
    expect(await sessions.canWrite('pos:checkout')).toEqual({ ok: false, reason: 'window_expired' });
  });
});

describe('a manager approves at a till without a connection (ADR-S113)', () => {
  const PRICES = ['pos:override', 'pos:price_override'];
  const DISCOUNTS = ['pos:override', 'pos:discount'];
  const person = (id: string, pin: string, permissions: string[], over: Record<string, unknown> = {}) =>
    ({ id, firstName: id, lastName: 'Boss', pinHash: bcrypt.hashSync(pin, 4), isActive: true, roles: [{ name: 'R', permissions }], ...over });
  const team = [
    person('all', '5555', [...PRICES, 'pos:discount']), person('discounts', '6666', DISCOUNTS),
    person('twin-1', '7777', PRICES), person('twin-2', '7777', PRICES), person('left', '8888', PRICES, { isActive: false }),
  ];

  it('is the one whose PIN it is, when they hold every right that is asked; the cashier stays signed in', async () => {
    const { sessions } = await setup({ t: 10 * H }, undefined, team);
    await sessions.login('u1', '1234');
    expect(await sessions.approve('5555', PRICES)).toEqual({ ok: true, userId: 'all', displayName: 'all Boss' });
    expect(await sessions.approve('6666', DISCOUNTS)).toEqual({ ok: true, userId: 'discounts', displayName: 'discounts Boss' });
    expect(await sessions.approve('6666', PRICES)).toEqual({ ok: false, reason: 'wrong_pin' });
    expect(await sessions.approve('1234', PRICES)).toEqual({ ok: false, reason: 'wrong_pin' }); // the cashier's own
    expect(await sessions.active()).toMatchObject({ userId: 'u1', permissions: ['pos:checkout', 'pos:read'] });
  });

  it('is nobody who left, and nobody at all when two people share the PIN', async () => {
    const { sessions } = await setup({ t: 10 * H }, undefined, team);
    expect(await sessions.approve('8888', PRICES)).toEqual({ ok: false, reason: 'wrong_pin' });
    expect(await sessions.approve('7777', PRICES)).toEqual({ ok: false, reason: 'shared_pin' });
  });

  it('is asked no more after too many wrong PINs, also after a reload; signing in is not held up by that', async () => {
    const now = { t: 10 * H };
    const { store, sessions } = await setup(now, undefined, team);
    expect(await sessions.approve('0000', PRICES)).toEqual({ ok: false, reason: 'wrong_pin' });
    expect(await sessions.approve('7777', PRICES)).toEqual({ ok: false, reason: 'shared_pin' });
    const until = now.t + 5 * 60_000;
    expect(await sessions.approve('0000', DISCOUNTS)).toEqual({ ok: false, reason: 'locked', lockedUntil: until });
    const reloaded = new OfflineSessions(store, () => now.t);
    expect(await reloaded.approve('5555', PRICES)).toEqual({ ok: false, reason: 'locked', lockedUntil: until });
    expect((await reloaded.login('u1', '1234')).ok).toBe(true);
    now.t = until + 1;
    expect((await reloaded.approve('5555', PRICES)).ok).toBe(true);
    // A right one starts the count anew.
    expect(await reloaded.approve('0000', PRICES)).toEqual({ ok: false, reason: 'wrong_pin' });
    expect(await reloaded.approve('0000', PRICES)).toEqual({ ok: false, reason: 'wrong_pin' });
  });

  it('leaves the PIN nowhere on the device', async () => {
    const { store, sessions } = await setup({ t: 10 * H }, undefined, team);
    await sessions.approve('5555', PRICES);
    await sessions.approve('4321', PRICES);
    const written = await new Promise<unknown[]>((resolve) => {
      const open = indexedDB.open(store.name);
      open.onsuccess = () => {
        const all = open.result.transaction('meta').objectStore('meta').getAll();
        all.onsuccess = () => resolve(all.result);
      };
    });
    expect(written).toContainEqual({ key: 'pinThrottle:#approvals', value: { failures: 1, lockouts: 0, lockedUntil: 0 } });
    expect(JSON.stringify(written)).not.toMatch(/5555|4321/);
  });
});
