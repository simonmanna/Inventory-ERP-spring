/** POS terminals readiness W3: small rules of the till's safe drop and bank deposit dialogs. */
import { tx } from '@/lib/i18n/tx';

/** What the other side of a cash movement is, as a shopkeeper would say it. */
export type CounterpartKind = 'expense' | 'safe' | 'bank' | 'owner' | 'owed';

/**
 * The kind of an account of the chart, null when it is never the other side of a cash movement: sales, stock and other
 * assets, and the customer and supplier control accounts (that money goes through payments). As the server decides.
 */
export function counterpartKind(a: {
  controlAccountType?: string | null;
  category?: { key?: string | null; classification?: string | null; isCashEquivalent?: boolean | null } | null;
}): CounterpartKind | null {
  const c = a.category;
  if (!c || a.controlAccountType === 'ar' || a.controlAccountType === 'ap') return null;
  if (c.isCashEquivalent) return c.key === 'cash' || c.key === 'petty_cash' ? 'safe' : 'bank';
  if (c.classification === 'expense') return 'expense';
  if (c.classification === 'equity') return 'owner';
  return c.classification === 'liability' ? 'owed' : null;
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
