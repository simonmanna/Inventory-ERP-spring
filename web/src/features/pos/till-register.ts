/**
 * Which cash register this device works on.
 *
 * The web till has no device registration: it remembers the register in `localStorage` (`pos-register:<orgId>`) when
 * a shift is opened or found on it, and every till screen looks up the open shift of that register. W5 adds a third
 * way in: the device is pointed at a register whose shift is already open (a waiter's own tablet).
 */
export const REGISTER_CHANGED = 'pos-register-changed';

export function registerKey(orgId: string): string {
  return `pos-register:${orgId}`;
}

/** Remember the register for the organisation and tell the open-shift lookup to read it again. */
export function pointDeviceAtRegister(orgId: string | null | undefined, cashRegisterId: string | null | undefined): boolean {
  if (!orgId || !cashRegisterId) return false;
  localStorage.setItem(registerKey(orgId), cashRegisterId);
  window.dispatchEvent(new Event(REGISTER_CHANGED));
  return true;
}
