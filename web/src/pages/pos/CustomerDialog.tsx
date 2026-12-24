// Customer dialog — search existing partners (isCustomer=true) or create a new one.
import React, { useEffect, useState } from 'react';
import { Search, UserPlus, User, UserX } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { tillUserCan, useCustomers, useCreateCustomer } from './api';
import type { Customer } from './types';
import { tx } from '@/lib/i18n/tx';

interface Props {
  open: boolean;
  onClose: () => void;
  onPick: (c: Customer) => void;
  /** The customer on the sale now, and how to take them off it again. */
  current?: { name: string } | null;
  onClear?: () => void;
}

export const CustomerDialog: React.FC<Props> = ({ open, onClose, onPick, current, onClear }) => {
  const [q, setQ] = useState('');
  const [name, setName] = useState('');
  const [phone, setPhone] = useState('');
  const [email, setEmail] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const { data: list } = useCustomers(q.trim() || undefined);
  const create = useCreateCustomer();
  // W5: adding a customer needs `partner:create`. Staff without it are told so instead of being offered a form the
  // server refuses.
  const canCreate = tillUserCan('partner:create');

  useEffect(() => {
    if (!open) return;
    setQ(''); setName(''); setPhone(''); setEmail(''); setErr(null);
  }, [open]);

  /** The walk-in customer stands for "nobody in particular": picked, the sale has no customer. */
  const pick = (c: Customer) => {
    if (c.code === 'WALKIN' && onClear) onClear(); else onPick(c);
    onClose();
  };

  const createAndAttach = async () => {
    if (!name.trim()) { setErr(tx('Name is required')); return; }
    try {
      setBusy(true); setErr(null);
      const c = await create.mutateAsync({ name: name.trim(), phone: phone || undefined, email: email || undefined });
      onPick(c); onClose();
    } catch (e: any) {
      setErr(e?.response?.data?.message || tx('Create failed'));
    } finally { setBusy(false); }
  };

  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[750px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><User className="h-4 w-4" /> {tx('Attach customer')}</DialogTitle>
          <DialogDescription>
            {canCreate ? tx('Search an existing customer or create a new one on the fly.') : tx('Search an existing customer.')}
          </DialogDescription>
        </DialogHeader>

        <div className="space-y-2">
          <div className="relative">
            <Search className="absolute left-2.5 top-1/2 -translate-y-1/2 h-3.5 w-3.5 text-slate-400" />
            <Input
              autoFocus
              value={q}
              onChange={(e) => setQ(e.target.value)}
              placeholder={tx('Search by name or phone…')}
              className="pl-8"
            />
          </div>
          <div className="border rounded-lg max-h-[180px] overflow-y-auto">
            {list.length === 0 ? (
              <p className="text-xs text-slate-400 text-center py-4">{tx('No customers found')}</p>
            ) : (
              list.map((c: any) => (
                <button
                  key={c.id}
                  type="button"
                  onClick={() => pick(c)}
                  className="w-full flex items-center gap-3 px-3 py-2 text-left hover:bg-slate-50 border-b last:border-b-0"
                >
                  <div className="w-7 h-7 rounded-full bg-blue-100 text-blue-700 font-bold text-xs flex items-center justify-center">
                    {(c.name || '?').split(' ').map((s: string) => s[0]).slice(0, 2).join('')}
                  </div>
                  <div className="flex-1">
                    <div className="text-sm font-semibold">{c.name}</div>
                    <div className="text-[11px] text-slate-500">{c.phone || c.email || c.code || '—'}</div>
                  </div>
                </button>
              ))
            )}
          </div>
        </div>

        {canCreate ? (
        <div className="border-t border-slate-200 pt-3">
          <p className="text-xs uppercase tracking-wider text-slate-500 font-bold mb-2 flex items-center gap-1">
            <UserPlus className="h-3 w-3" /> {tx('Create new')}
          </p>
          <div className="grid grid-cols-2 gap-2">
            <div>
              <Label>{tx('Name *')}</Label>
              <Input value={name} onChange={(e) => setName(e.target.value)} placeholder={tx('Walk-in')} />
            </div>
            <div>
              <Label>{tx('Phone')}</Label>
              <Input value={phone} onChange={(e) => setPhone(e.target.value)} placeholder="0700…" />
            </div>
            <div className="col-span-2">
              <Label>{tx('Email')}</Label>
              <Input value={email} onChange={(e) => setEmail(e.target.value)} placeholder={tx('optional')} />
            </div>
          </div>
          {err ? <p className="text-xs text-rose-600 mt-1">{err}</p> : null}
        </div>
        ) : (
          <p className="border-t border-slate-200 pt-3 text-xs text-slate-500" data-testid="customer-create-not-allowed">
            {tx('Not in the list? Ask a manager to add the customer.')}
          </p>
        )}

        <DialogFooter>
          {current && onClear ? (
            <Button variant="outline" className="sm:me-auto" onClick={() => { onClear(); onClose(); }}>
              <UserX className="me-1 h-4 w-4" /> {tx('Remove {{name}}', { name: current.name })}
            </Button>
          ) : null}
          <Button variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
          {canCreate ? (
            <Button onClick={createAndAttach} disabled={busy || !name.trim()}>
              <UserPlus className="h-4 w-4 mr-1" /> {tx('Create & attach')}
            </Button>
          ) : null}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};