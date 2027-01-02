/**
 * The open shift this till sells on, kept on the device. A computer that restarts while the server cannot be reached
 * would otherwise ask for a new shift, and the shop could not sell until the connection is back. Only what names the
 * shift is kept, never what is in the drawer. The server has the last word: its next answer replaces what is kept, and
 * a sale rung up on a shift that was closed meanwhile is refused there and waits for review, as for a till left on.
 */
export interface KeptShift {
  id: string;
  cashRegisterId: string;
  userId: string | null;
  status: 'open';
  openedAt: string | null;
  openingFloat: string;
  cashRegister?: { id: string; code: string; name: string; branchId?: string | null };
  /** From the device, not from the server: to be asked for again as soon as it answers. */
  kept: true;
}

/** Counted from the server's last word on the shift, for a till that is not registered for offline work. */
const MAX_AGE_MS = 24 * 3_600_000;

const untilSlot = (org: string) => `pos-offline-until:${org}`;

/**
 * Until when a registered till may sell without the server (its offline window, counted from its last sync). Its shift
 * is kept as long: otherwise a restart on the second day without a connection would stop a till that may still sell.
 */
export function keepOfflineUntil(org: string, until: number | null): void {
  try {
    if (until === null) localStorage.removeItem(untilSlot(org));
    else localStorage.setItem(untilSlot(org), String(until));
  } catch { /* as in keepShift */ }
}

const slot = (org: string, operator: string) => `pos-open-shift:${org}:${operator}`;

/** What the server said about the operator's shift on this till: kept, or dropped when there is none. */
export function keepShift(org: string | undefined, operator: string | undefined, shift: any, now = Date.now()): void {
  if (!org || !operator) return;
  try {
    if (!shift?.id || shift.status !== 'open') { localStorage.removeItem(slot(org, operator)); return; }
    const r = shift.cashRegister;
    const kept: KeptShift = {
      id: shift.id, cashRegisterId: shift.cashRegisterId, userId: shift.userId ?? null, status: 'open',
      openedAt: shift.openedAt ?? null, openingFloat: String(shift.openingFloat ?? '0'),
      cashRegister: r ? { id: r.id, code: r.code, name: r.name, branchId: r.branchId ?? null } : undefined, kept: true,
    };
    localStorage.setItem(slot(org, operator), JSON.stringify({ at: now, shift: kept }));
  } catch { /* storage full or blocked: the till works, it only does not survive a restart offline */ }
}

/** The kept shift of this operator on this register, unless it is too old: a day, or the end of the till's offline window. */
export function keptShift(org: string | undefined, operator: string | undefined, registerId?: string, now = Date.now()): KeptShift | null {
  if (!org || !operator) return null;
  try {
    const { at, shift } = JSON.parse(localStorage.getItem(slot(org, operator)) ?? 'null') ?? {};
    const until = Math.max(Number(at) + MAX_AGE_MS, Number(localStorage.getItem(untilSlot(org)) ?? 0));
    if (!shift?.id || !(now < until)) return null;
    return registerId && shift.cashRegisterId !== registerId ? null : shift;
  } catch { return null; }
}
