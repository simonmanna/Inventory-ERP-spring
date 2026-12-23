// Manager override dialog. Verifies the manager's PIN (or password) via
// POST /pos/override/verify. Returns the managerId on success.
import React, { useEffect, useState } from 'react';
import { KeyRound, ShieldCheck, X } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { useVerifyOverride } from './api';
import { tx } from '@/lib/i18n/tx';

export interface OverrideResult {
  managerId: string;
  pin: string;
}

/** What a manager approves (the server's `APPROVER_PERMISSION` kinds the till asks for). */
export type OverrideKind = 'discount' | 'void' | 'manual_refund' | 'price_change' | 'no_sale' | 'cash_out';

interface Props {
  open: boolean;
  /** What is being overridden. Recorded in audit + event. */
  kind: OverrideKind;
  /** Optional title override. */
  title?: string;
  /** What exactly is approved, one row each (a changed price: from, to). */
  details?: string[];
  onClose: () => void;
  /** Resolves with the verified manager result (id + pin), or null if cancelled/failed. */
  onVerified: (result: OverrideResult | null) => void;
}

/** Said when the dialog is drawn, in the language in use by then. */
const kindText = (kind: OverrideKind): string => ({
  discount: tx('A manager must approve this discount.'),
  void: tx('A manager must approve taking this off the sale.'),
  manual_refund: tx('A manager must approve giving this money back.'),
  price_change: tx('A manager must approve the changed price.'),
  no_sale: tx('A manager must approve opening the drawer without a sale.'),
  cash_out: tx('A manager must approve taking this cash out of the drawer.'),
}[kind]);

export const OverrideDialog: React.FC<Props> = ({ open, kind, title, details, onClose, onVerified }) => {
  const [email, setEmail] = useState('');
  const [pin, setPin] = useState('');
  const [usePassword, setUsePassword] = useState(false);
  const [password, setPassword] = useState('');
  const [err, setErr] = useState<string | null>(null);
  const verify = useVerifyOverride();

  useEffect(() => {
    if (!open) {
      setEmail(''); setPin(''); setPassword(''); setUsePassword(false); setErr(null);
    }
  }, [open]);

  const submit = async () => {
    setErr(null);
    if (usePassword) {
      if (!email) { setErr(tx('Manager email is required for password verification')); return; }
      if (!password) { setErr(tx('Password is required')); return; }
    } else if (!pin) {
      setErr(tx('PIN is required'));
      return;
    }
    try {
      const res = await verify.mutateAsync({
        email: usePassword ? email.trim().toLowerCase() : undefined,
        pin: !usePassword ? pin : undefined,
        password: usePassword ? password : undefined,
        overrideKind: kind,
      });
      onVerified({ managerId: res.managerId, pin: usePassword ? `password:${password}` : pin });
    } catch (e: any) {
      setErr(e?.response?.data?.message || tx('Invalid credentials'));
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
            {kindText(kind)}
          </DialogDescription>
        </DialogHeader>
        {details?.length ? (
          <ul className="max-h-40 space-y-0.5 overflow-y-auto rounded-md border border-amber-200 bg-amber-50 p-2 text-sm text-amber-900">
            {details.map((d, i) => <li key={i}>{d}</li>)}
          </ul>
        ) : null}

        {usePassword && (
          <div>
            <Label>{tx('Manager email')}</Label>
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
            <Label className="flex items-center gap-1">
              <KeyRound className="h-3 w-3" /> {tx('Manager PIN (4–8 digits)')}
            </Label>
            <Input
              type="password"
              value={pin}
              onChange={(e) => setPin(e.target.value.replace(/\D/g, ''))}
              placeholder="••••"
              maxLength={8}
              autoFocus
              onKeyDown={(e) => { if (e.key === 'Enter') submit(); }}
            />
            {/* A drawer movement takes the approver's PIN only. */}
            {kind === 'cash_out' ? null : (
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
            <Label>{tx('Manager password')}</Label>
            <Input
              type="password"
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
          <Button onClick={submit} disabled={verify.isPending} style={{ background: '#f59e0b' }}>
            {verify.isPending ? tx('Verifying…') : tx('Verify')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
