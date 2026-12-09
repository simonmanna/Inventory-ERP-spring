import { toast } from 'sonner';
import type { CartLine } from './types';
import { tx } from '@/lib/i18n/tx';

/**
 * A numpad-cleared line sits on the order at quantity 0 (see OrderPanel) — it is
 * a line the cashier still has to resolve, deliberately kept visible instead of
 * being deleted behind their back. Nothing that commits the order (KOT, bill,
 * split, payment, settle) may proceed while one exists, or the kitchen gets a
 * ticket for nothing and the bill prints a free item.
 *
 * The button states already say so; this is the guard for the keyboard
 * shortcuts (F2 / F8) and every other door into the same actions.
 *
 * @returns true when the cart is fit to commit; toasts and returns false otherwise.
 */
export function cartReadyToCommit(lines: CartLine[]): boolean {
  if (lines.length === 0) {
    toast.error(tx('Cart is empty'));
    return false;
  }
  const zero = lines.filter((l) => !(l.quantity > 0));
  if (zero.length) {
    toast.error(
      tx('Set a quantity for {{v1}} — or void the line — before continuing', { v1: zero.map((l) => l.name).join(', ') }),
    );
    return false;
  }
  return true;
}

/**
 * A PIN login normally starts from an empty cart (a draft left by an earlier session must not block table
 * switching). A cart whose payment was sent and is still waiting for the server's answer is not a draft: it is kept,
 * still locked, until the pending-sale recovery confirms or refuses it. Clearing it hid a sale that was about to be
 * recorded, and the cashier charged the customer a second time.
 */
export function keepCartOnLogin(cart: { operationPending: boolean; lines: unknown[] }): boolean {
  return cart.operationPending && cart.lines.length > 0;
}
