/** POS terminals readiness W3: small rules of the till's safe drop and bank deposit dialogs. */
import { tx } from '@/lib/i18n/tx';

/** What the other side of a cash movement is, as a shopkeeper would say it. */
export type CounterpartKind = 'expense' | 'safe' | 'bank' | 'owner' | 'owed';

/** An account that can be the other side of a cash movement. */
export interface CashCounterpart {
  id: string; code: string; name: string; currencyId?: string | null;
  /** ADR-S106: it holds money itself (a safe, a bank), so money of another currency must fit it. */
  cash?: boolean;
  kind?: CounterpartKind;
}

/** The accounts the server offers for the shift's cash movements (`GET /cash-sessions/{id}/drop-targets`) in one list. */
export function cashCounterparts(t: { [k in 'expenses' | 'safes' | 'banks' | 'wallets' | 'owner' | 'owed']?: CashCounterpart[] } | undefined): CashCounterpart[] {
  const of = (rows: CashCounterpart[] | undefined, kind: CounterpartKind) =>
    (rows ?? []).map((a) => ({ ...a, kind, cash: kind === 'safe' || kind === 'bank' }));
  return [...of(t?.expenses, 'expense'), ...of(t?.safes, 'safe'), ...of(t?.banks, 'bank'), ...of(t?.wallets, 'bank'),
    ...of(t?.owner, 'owner'), ...of(t?.owed, 'owed')];
}

/** The accounts a cash movement may name, grouped in the order a shop uses them; empty groups are left out. */
export function counterpartGroups<T extends { kind?: CounterpartKind }>(accounts: readonly T[], direction: 'pay_in' | 'pay_out'): Array<{ kind: CounterpartKind; accounts: T[] }> {
  const order: CounterpartKind[] = direction === 'pay_out' ? ['expense', 'safe', 'bank', 'owner', 'owed'] : ['safe', 'bank', 'owner', 'owed'];
  return order.map((kind) => ({ kind, accounts: accounts.filter((a) => a.kind === kind) })).filter((g) => g.accounts.length > 0);
}

/** Why a typed amount cannot be sent, or null when it can. */
export function cashAmountProblem(raw: string): string | null {
  const n = Number(raw);
  if (raw.trim() === '' || !Number.isFinite(n) || n <= 0) return tx('Enter an amount above zero');
  return null;
}

/** The movement reason of a safe drop: the server requires one; the cashier's note is appended. */
export function dropReason(note: string): string {
  const trimmed = note.trim();
  return trimmed ? `Safe drop: ${trimmed}` : 'Safe drop';
}
