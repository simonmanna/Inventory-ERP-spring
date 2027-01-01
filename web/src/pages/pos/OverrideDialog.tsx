// Manager override dialog. Verifies the manager's PIN (or password) via
// POST /pos/override/verify. Returns the managerId on success.
// For a sale a registered till checks the PIN by itself while there is no connection (ADR-S113, `tillChecks`).
import React, { useEffect, useRef, useState } from 'react';
import { KeyRound, ShieldCheck, X } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { useVerifyOverride } from './api';
import { tx } from '@/lib/i18n/tx';
import { useOnline } from '@/lib/offline/reachability';
import { approveAtTill } from '@/features/pos/pos-sync';
import type { LowPrice, OverrideKind, TillCheckedKind } from '@/features/pos/sale-approval';

export interface OverrideResult {
  managerId: string;
  managerName?: string;
  /** Empty when the till checked it by itself: then there is nothing to send. */
  pin: string;
  /** Why, where the approval is kept with a reason (selling below cost or below the smallest margin). */
  reason?: string;
}

export type { OverrideKind } from '@/features/pos/sale-approval';

interface Props {
  open: boolean;
  /** What is being overridden. Recorded in audit + event. */
  kind: OverrideKind;
  /** What the same approval covers besides `kind`: the manager must have the right to each of them. */
  alsoKinds?: OverrideKind[];
  /** Optional title override. */
  title?: string;
  /** What exactly is approved, one row each (a changed price: from, to). */
  details?: string[];
  /** For `below_cost`: 'margin' when the goods cost less than this, but leave too little. */
  low?: LowPrice;
  /** The reason already given on the sale (of its discount, of a changed price); the manager sees it and may change it. */
  initialReason?: string;
  /**
   * All that is approved, where the till may check the PIN by itself without a connection: for a sale it keeps for later,
   * which then says who approved it. Everything else needs the server.
   */
  tillChecks?: TillCheckedKind[];
  onClose: () => void;
  /** Resolves with the verified manager result (id + pin), or null if cancelled/failed. */
  onVerified: (result: OverrideResult | null) => void;
}

/** Said when the dialog is drawn, in the language in use by then. */
const kindText = (kind: OverrideKind, low?: LowPrice): string => ({
  discount: tx('A manager must approve this discount.'),
  void: tx('A manager must approve taking this off the sale.'),
  manual_refund: tx('A manager must approve giving this money back.'),
  price_change: tx('A manager must approve the changed price.'),
  below_cost: low === 'margin'
    ? tx('This leaves less than the smallest margin. A manager must approve it and say why; both are kept with the sale.')
    : tx('This is less than the goods cost. A manager must approve it and say why; both are kept with the sale.'),
  price_list: tx('A manager must approve this price list for this customer.'),
  no_sale: tx('A manager must approve opening the drawer without a sale.'),
  cash_out: tx('A manager must approve taking this cash out of the drawer.'),
  discard_sale: tx('A manager must approve giving up this refused sale. It will not be in the books.'),
}[kind]);

/** The usual reasons for selling that low, one tap each; anything else is typed. */
const belowCostReasons = () => [tx('Damaged item'), tx('Short date'), tx('Clearance'), tx('Price match'), tx('Staff purchase')];

export const OverrideDialog: React.FC<Props> = ({ open, kind, alsoKinds, title, details, low, initialReason, tillChecks, onClose, onVerified }) => {
  const [email, setEmail] = useState('');
  const [pin, setPin] = useState('');
  const [usePassword, setUsePassword] = useState(false);
  const [password, setPassword] = useState('');
  const [reason, setReason] = useState('');
  const [err, setErr] = useState<string | null>(null);
  const pinBox = useRef<HTMLInputElement>(null);
  const verify = useVerifyOverride();
  const [checking, setChecking] = useState(false);
  const connected = useOnline();
  const atTill = !!tillChecks && !connected;
  const wantsReason = kind === 'below_cost';
  /** Which question is asked. An answer that comes after the window was closed belongs to none, also not to the next one. */
  const question = useRef(0);
  useEffect(() => { question.current += 1; }, [open]);

  useEffect(() => {
    if (open) setReason(initialReason ?? '');
    else { setEmail(''); setPin(''); setPassword(''); setReason(''); setUsePassword(false); setErr(null); }
  }, [open, initialReason]);
  // A password can only be checked by the server.
  useEffect(() => { if (atTill) setUsePassword(false); }, [atTill]);

  const done = (managerId: string, managerName: string | undefined, sent: string) =>
    onVerified({ managerId, managerName, pin: sent, ...(wantsReason ? { reason: reason.trim() } : {}) });

  /** Without a connection: the till checks the PIN against the staff it has synced. */
  const askTill = async (kinds: TillCheckedKind[]) => {
    const asked = question.current;
    setChecking(true);
    try {
      const res = await approveAtTill(pin, kinds);
      if (question.current !== asked) return;
      if (res.ok) done(res.managerId, res.managerName, '');
      else setErr(res.message ?? tx('This needs a connection: a manager PIN cannot be checked offline.'));
    } catch {
      if (question.current === asked) setErr(tx('This needs a connection: a manager PIN cannot be checked offline.'));
    } finally {
      setChecking(false);
    }
  };

  const submit = async () => {
    if (checking || verify.isPending) return;
    setErr(null);
    if (wantsReason && !reason.trim()) {
      setErr(low === 'margin' ? tx('Say why the price is this low.') : tx('Say why this is sold below cost.'));
      return;
    }
    if (usePassword) {
      if (!email) { setErr(tx('Manager email is required for password verification')); return; }
      if (!password) { setErr(tx('Password is required')); return; }
    } else if (!pin) {
      setErr(tx('PIN is required'));
      return;
    }
    if (tillChecks && atTill) { await askTill(tillChecks); return; }
    const asked = question.current;
    try {
      let managerId: string | null = null, managerName: string | undefined;
      for (const k of [kind, ...(alsoKinds ?? [])]) {
        const res = await verify.mutateAsync({
          email: usePassword ? email.trim().toLowerCase() : undefined,
          pin: !usePassword ? pin : undefined,
          password: usePassword ? password : undefined,
          overrideKind: k,
        });
        if (question.current !== asked) return;
        // One person approves the sale: a PIN two managers share could answer for one of them here and the other there.
        if (managerId && res.managerId !== managerId) { setErr(tx('Use the manager\'s email and password: this PIN belongs to more than one person.')); return; }
        managerId = res.managerId;
        managerName = res.managerName;
      }
      done(managerId!, managerName, usePassword ? `password:${password}` : pin);
    } catch (e: any) {
      if (question.current !== asked) return;
      if (tillChecks && !e?.response) { // the connection broke while the server was asked
        if (usePassword) setErr(tx('Without a connection only a PIN can be checked.'));
        else await askTill(tillChecks);
        return;
      }
      const refusal = e?.response?.data?.message || tx('Invalid credentials');
      // The server looks for a manager with this PIN who may approve it: it does not say which of the two is missing.
      setErr(/invalid override pin/i.test(refusal) ? tx('Wrong PIN, or its owner may not approve this.') : refusal);
    }
  };

  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[440px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <ShieldCheck className="h-4 w-4 text-amber-600" />
            {title ?? tx('Manager override required')}
          </DialogTitle>
          <DialogDescription>
            {kindText(kind, low)}
          </DialogDescription>
        </DialogHeader>
        {details?.length ? (
          <ul className="max-h-40 space-y-0.5 overflow-y-auto rounded-md border border-amber-200 bg-amber-50 p-2 text-sm text-amber-900">
            {details.map((d, i) => <li key={i}>{d}</li>)}
          </ul>
        ) : null}

        {wantsReason ? (
          <div>
            <Label htmlFor="override-why">{low === 'margin' ? tx('Reason for the low price') : tx('Reason for selling below cost')}</Label>
            <div className="my-1.5 flex flex-wrap gap-1.5">
              {belowCostReasons().map((r) => (
                <button key={r} type="button" aria-pressed={reason === r}
                  className={'min-h-9 rounded-full border px-3 text-xs font-medium '
                    + (reason === r ? 'border-amber-400 bg-amber-50 text-amber-900' : 'border-slate-200 hover:bg-slate-50')}
                  onClick={() => { setReason(r); pinBox.current?.focus(); }}>{r}</button>
              ))}
            </div>
            <Input id="override-why" value={reason} maxLength={200} autoFocus={!initialReason}
              placeholder={tx('Or type the reason')}
              onChange={(e) => setReason(e.target.value)}
              onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); pinBox.current?.focus(); } }} />
          </div>
        ) : null}

        {usePassword && (
          <div>
            <Label className="mb-1.5 block">{tx('Manager email')}</Label>
            <Input
              type="email"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              placeholder={tx('manager@cafe.com')}
            />
          </div>
        )}

        {!usePassword ? (
          <div>
            <Label className="mb-1.5 flex items-center gap-1">
              <KeyRound className="h-3 w-3" /> {tx('Manager PIN (4–8 digits)')}
            </Label>
            <Input
              ref={pinBox}
              type="password"
              autoComplete="one-time-code"
              value={pin}
              onChange={(e) => setPin(e.target.value.replace(/\D/g, ''))}
              placeholder="••••"
              maxLength={8}
              autoFocus={!wantsReason || !!initialReason}
              onKeyDown={(e) => { if (e.key === 'Enter') submit(); }}
            />
            {/* A drawer movement takes the approver's PIN only. */}
            {atTill ? (
              <p className="mt-1 text-[11px] text-slate-500">{tx('There is no connection: this till checks the PIN by itself.')}</p>
            ) : kind === 'cash_out' ? null : (
              <button
                type="button"
                onClick={() => setUsePassword(true)}
                className="text-[11px] text-blue-600 hover:underline mt-1"
              >
                {tx('Use manager password instead')}
              </button>
            )}
          </div>
        ) : (
          <div>
            <Label className="mb-1.5 block">{tx('Manager password')}</Label>
            <Input
              type="password"
              autoComplete="new-password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder="••••••••"
              onKeyDown={(e) => { if (e.key === 'Enter') submit(); }}
            />
            <button
              type="button"
              onClick={() => setUsePassword(false)}
              className="text-[11px] text-blue-600 hover:underline mt-1"
            >
              {tx('Use PIN instead')}
            </button>
          </div>
        )}

        {err ? <p className="text-sm text-rose-600">{err}</p> : null}

        <DialogFooter>
          <Button variant="ghost" onClick={() => onVerified(null)}>
            <X className="h-4 w-4 mr-1" /> {tx('Cancel')}
          </Button>
          <Button onClick={submit} disabled={verify.isPending || checking} style={{ background: '#f59e0b' }}>
            {verify.isPending || checking ? tx('Verifying…') : tx('Verify')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
