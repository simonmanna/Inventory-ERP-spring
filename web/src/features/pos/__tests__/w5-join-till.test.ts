import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { classify } from '@/lib/offline/cache-policy';
import { pointDeviceAtRegister } from '../till-register';

/**
 * POS readiness W5 (docs/spec/pos.md): a device that knows no register (a waiter's own tablet) joins a till whose
 * shift is open, and the customer form is offered only to staff who may add a customer.
 */
const SRC = join(__dirname, '..', '..', '..');
const read = (file: string) => readFileSync(join(SRC, file), 'utf8');

describe('W5: joining an open till', () => {
  const store = new Map<string, string>();
  const events: string[] = [];

  beforeEach(() => {
    store.clear();
    events.length = 0;
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => { store.set(k, v); },
      removeItem: (k: string) => { store.delete(k); },
    });
    vi.stubGlobal('window', { dispatchEvent: (e: Event) => { events.push(e.type); return true; }, addEventListener: () => {}, removeEventListener: () => {} });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('pointing the device at a register remembers it for the organisation and tells the open-shift lookup', () => {
    expect(pointDeviceAtRegister('org-1', 'reg-7')).toBe(true);
    expect(store.get('pos-register:org-1')).toBe('reg-7');
    expect(events).toEqual(['pos-register-changed']);
    // moving to another till replaces the remembered register
    expect(pointDeviceAtRegister('org-1', 'reg-9')).toBe(true);
    expect(store.get('pos-register:org-1')).toBe('reg-9');
    expect(store.size).toBe(1);
  });

  it('nothing is remembered without an organisation or a register', () => {
    expect(pointDeviceAtRegister(null, 'reg-7')).toBe(false);
    expect(pointDeviceAtRegister('org-1', '')).toBe(false);
    expect(store.size).toBe(0);
    expect(events).toEqual([]);
  });

  it('the till joins through that function with the signed-in organisation', () => {
    expect(read('pages/pos/api.ts')).toContain('pointDeviceAtRegister(useAuthStore.getState().organization?.id, cashRegisterId);');
  });

  it('the open-tills list is live state: never served stale from the offline cache', () => {
    expect(classify(['cash-session', 'open-tills'])).toBe(classify(['cash-session', 'open']));
    expect(read('pages/pos/api.ts')).toContain("queryKey: ['cash-session', 'open-tills']");
  });

  it('both tills offer the open tills on the locked screen, for staff who can and cannot open a shift', () => {
    for (const file of ['pages/pos/Terminal.tsx', 'pages/pos/RetailTerminal.tsx']) {
      const src = read(file);
      const at = src.indexOf('<JoinOpenTill');
      expect(at, file).toBeGreaterThan(0);
      // after the closing of the can-open / cannot-open branch, so both kinds of staff get it
      expect(src.slice(at - 260, at), file).toContain(')}');
      expect(src.slice(at, at + 260), file).toContain("tillUserCan('cash_session:open')");
    }
  });

  it('the open-shift lookup re-reads the remembered register when the device joins a till', () => {
    const src = read('pages/pos/api.ts');
    expect(src).toContain('window.addEventListener(REGISTER_CHANGED, registerChanged);');
  });
});

describe('W5: adding a customer at the till', () => {
  it('the form is offered only with partner:create; other staff are told to ask a manager', () => {
    const src = read('pages/pos/CustomerDialog.tsx');
    expect(src).toContain("const canCreate = tillUserCan('partner:create');");
    expect(src).toContain('{canCreate ? (');
    expect(src).toContain("tx('Not in the list? Ask a manager to add the customer.')");
  });
});
