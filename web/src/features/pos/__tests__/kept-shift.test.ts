import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { keepOfflineUntil, keepShift, keptShift } from '../kept-shift';

const HOUR = 3_600_000;
const shift = {
  id: 's1', cashRegisterId: 'r1', userId: 'u1', status: 'open', openedAt: '2026-12-22T05:00:00Z', openingFloat: '300000',
  closingExpected: '900000', movements: [{ amount: '5000' }], cashRegister: { id: 'r1', code: 'TILL1', name: 'Till 1', defaultAccountId: 'a1' },
};

describe('the open shift a till keeps for a restart without a connection', () => {
  const store = new Map<string, string>();
  beforeEach(() => {
    store.clear();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null, setItem: (k: string, v: string) => { store.set(k, v); }, removeItem: (k: string) => { store.delete(k); },
    });
  });
  afterEach(() => vi.unstubAllGlobals());

  it('comes back for the same operator and register, without what is in the drawer', () => {
    keepShift('org', 'u1', shift, 0);
    expect(keptShift('org', 'u1', 'r1', HOUR)).toMatchObject({ id: 's1', status: 'open', kept: true, cashRegister: { name: 'Till 1' } });
    expect(JSON.stringify([...store.values()])).not.toMatch(/900000|5000|defaultAccountId/);
  });
  it('knows the branch of its register, which decides what price lists the till offers', () => {
    keepShift('org', 'u1', { ...shift, cashRegister: { ...shift.cashRegister, branchId: 'north' } }, 0);
    expect(keptShift('org', 'u1', 'r1', HOUR)?.cashRegister).toEqual({ id: 'r1', code: 'TILL1', name: 'Till 1', branchId: 'north' });
    keepShift('org', 'u1', shift, 0);
    expect(keptShift('org', 'u1', 'r1', HOUR)?.cashRegister?.branchId).toBeNull();
  });
  it('is nobody else’s, and no other till’s', () => {
    keepShift('org', 'u1', shift, 0);
    expect(keptShift('org', 'u2', 'r1', HOUR)).toBeNull();
    expect(keptShift('other', 'u1', 'r1', HOUR)).toBeNull();
    expect(keptShift('org', 'u1', 'r2', HOUR)).toBeNull();
  });
  it('is gone once the server says the shift is closed, and after a day without a word from it', () => {
    keepShift('org', 'u1', shift, 0);
    expect(keptShift('org', 'u1', 'r1', 25 * HOUR)).toBeNull();
    keepShift('org', 'u1', null, HOUR);
    expect(store.size).toBe(0);
    keepShift('org', 'u1', { ...shift, status: 'closed' }, HOUR);
    expect(keptShift('org', 'u1', 'r1', HOUR)).toBeNull();
  });
  it('ignores a slot it cannot read', () => {
    store.set('pos-open-shift:org:u1', '{broken');
    expect(keptShift('org', 'u1', 'r1')).toBeNull();
  });

  it('of a registered till lasts as long as the till may sell without the server', () => {
    keepShift('org', 'u1', shift, 0);
    keepOfflineUntil('org', 72 * HOUR);
    expect(keptShift('org', 'u1', 'r1', 60 * HOUR)).toMatchObject({ id: 's1' });
    expect(keptShift('org', 'u1', 'r1', 73 * HOUR)).toBeNull();
    keepOfflineUntil('org', null);
    expect(keptShift('org', 'u1', 'r1', 60 * HOUR)).toBeNull();
  });
});
