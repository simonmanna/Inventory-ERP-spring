import { useState } from 'react';
import { MapPin, MoreHorizontal, Pencil, Plus, Star, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import {
  AlertDialog, AlertDialogAction, AlertDialogCancel, AlertDialogContent, AlertDialogDescription, AlertDialogFooter,
  AlertDialogHeader, AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { notify } from '@/lib/notify';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import {
  useAddAddress, useDeleteAddress, useUpdateAddress, type AddressInput, type Partner, type PartnerAddress,
} from '@/features/partners/api';
import { selectCls } from './profile-forms';

const TYPES: Array<{ value: NonNullable<AddressInput['type']>; label: string }> = [
  { value: 'billing', label: tx('Billing') },
  { value: 'shipping', label: tx('Shipping / delivery') },
  { value: 'office', label: tx('Office') },
  { value: 'branch', label: tx('Branch') },
  { value: 'home', label: tx('Home') },
];

const EMPTY: AddressInput = { type: 'billing', line1: '', line2: '', city: '', state: '', postalCode: '', country: '', isPrimary: false };

/** Address cards with add / edit / make-primary / delete, one address at a time (nothing else is replaced). */
export function AddressesTab({ partner, canEdit }: { partner: Partner; canEdit: boolean }) {
  const addresses = [...(partner.addresses ?? [])].sort((a, b) => Number(b.isPrimary) - Number(a.isPrimary));
  const add = useAddAddress(partner.id);
  const update = useUpdateAddress(partner.id);
  const del = useDeleteAddress(partner.id);
  const [editing, setEditing] = useState<PartnerAddress | 'new' | null>(null);
  const [form, setForm] = useState<AddressInput>(EMPTY);
  const [deleting, setDeleting] = useState<PartnerAddress | null>(null);
  const [error, setError] = useState<string | null>(null);
  const busy = add.isPending || update.isPending || del.isPending;

  const open = (a: PartnerAddress | 'new') => {
    setEditing(a);
    setError(null);
    setForm(a === 'new' ? { ...EMPTY, isPrimary: addresses.length === 0 } : {
      type: a.type as AddressInput['type'], line1: a.line1, line2: a.line2 ?? '', city: a.city ?? '', state: a.state ?? '',
      postalCode: a.postalCode ?? '', country: a.country ?? '', isPrimary: a.isPrimary,
    });
  };

  const save = async () => {
    if (!form.line1?.trim()) {
      setError(tx('Address line 1 is required'));
      return;
    }
    const n = (s?: string | null) => (s && s.trim() ? s.trim() : null);
    const body: AddressInput = {
      type: form.type, line1: form.line1.trim(), line2: n(form.line2), city: n(form.city), state: n(form.state),
      postalCode: n(form.postalCode), country: n(form.country), isPrimary: !!form.isPrimary,
    };
    try {
      if (editing === 'new') await add.mutateAsync(body);
      else if (editing) await update.mutateAsync({ id: editing.id, data: body });
      notify.success(editing === 'new' ? tx('Address added') : tx('Address updated'));
      setEditing(null);
    } catch (e) {
      setError(apiErrorMessage(e, tx('Could not save address')));
    }
  };

  const makePrimary = async (a: PartnerAddress) => {
    try {
      await update.mutateAsync({ id: a.id, data: { isPrimary: true, line1: a.line1 } });
      notify.success(tx('Primary address changed'));
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not save address')));
    }
  };

  const remove = async () => {
    if (!deleting) return;
    try {
      await del.mutateAsync(deleting.id);
      notify.success(tx('Address deleted'));
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not delete address')));
    } finally {
      setDeleting(null);
    }
  };

  const set = (patch: Partial<AddressInput>) => setForm((f) => ({ ...f, ...patch }));
  const typeLabel = (t: string) => TYPES.find((x) => x.value === t)?.label ?? t;

  return (
    <div className="rounded-xl border bg-card">
      <div className="flex items-center justify-between border-b px-4 py-3">
        <div className="text-sm text-muted-foreground">
          {addresses.length === 0 ? tx('No addresses yet') : `${addresses.length} ${addresses.length === 1 ? tx('address') : tx('addresses')}`}
        </div>
        {canEdit && (
          <Button size="sm" onClick={() => open('new')} disabled={busy}>
            <Plus className="mr-1.5 h-4 w-4" /> {tx('Add address')}
          </Button>
        )}
      </div>

      {addresses.length === 0 ? (
        <div className="flex flex-col items-center justify-center py-12 text-center">
          <div className="mb-3 flex h-12 w-12 items-center justify-center rounded-full bg-muted">
            <MapPin className="h-6 w-6 text-muted-foreground" aria-hidden />
          </div>
          <p className="text-sm text-muted-foreground">{tx('Add billing and delivery addresses for invoices and deliveries.')}</p>
        </div>
      ) : (
        <div className="grid gap-3 p-4 sm:grid-cols-2 xl:grid-cols-3">
          {addresses.map((a) => (
            <div key={a.id} className="relative rounded-lg border bg-background p-4">
              <div className="mb-2 flex items-center gap-2">
                <Badge variant="secondary" className="capitalize">{typeLabel(a.type)}</Badge>
                {a.isPrimary && (
                  <Badge variant="outline" className="gap-1 border-emerald-300 text-emerald-700 dark:border-emerald-800 dark:text-emerald-300">
                    <Star className="h-3 w-3" aria-hidden />{tx('Primary')}
                  </Badge>
                )}
              </div>
              <address className="space-y-0.5 text-sm not-italic text-foreground">
                <div>{a.line1}</div>
                {a.line2 && <div>{a.line2}</div>}
                {(a.city || a.state || a.postalCode) && <div>{[a.city, a.state, a.postalCode].filter(Boolean).join(', ')}</div>}
                {a.country && <div className="text-muted-foreground">{a.country}</div>}
              </address>
              {canEdit && (
                <div className="absolute right-2 top-2">
                  <DropdownMenu>
                    <DropdownMenuTrigger asChild>
                      <Button size="sm" variant="ghost" className="h-8 w-8 p-0" aria-label={tx('Address actions')} disabled={busy}>
                        <MoreHorizontal className="h-4 w-4" />
                      </Button>
                    </DropdownMenuTrigger>
                    <DropdownMenuContent align="end">
                      <DropdownMenuItem onClick={() => open(a)}><Pencil className="mr-2 h-4 w-4" />{tx('Edit')}</DropdownMenuItem>
                      {!a.isPrimary && <DropdownMenuItem onClick={() => makePrimary(a)}><Star className="mr-2 h-4 w-4" />{tx('Make primary')}</DropdownMenuItem>}
                      <DropdownMenuItem className="text-destructive focus:text-destructive" onClick={() => setDeleting(a)}>
                        <Trash2 className="mr-2 h-4 w-4" />{tx('Delete')}
                      </DropdownMenuItem>
                    </DropdownMenuContent>
                  </DropdownMenu>
                </div>
              )}
            </div>
          ))}
        </div>
      )}

      <Dialog open={editing !== null} onOpenChange={(o) => !o && setEditing(null)}>
        <DialogContent className="sm:max-w-[520px]">
          <DialogHeader><DialogTitle>{editing === 'new' ? tx('Add address') : tx('Edit address')}</DialogTitle></DialogHeader>
          <div className="grid gap-3 sm:grid-cols-2">
            <div className="space-y-1.5 sm:col-span-2">
              <Label htmlFor="ad-type">{tx('Type')}</Label>
              <select id="ad-type" className={selectCls} value={form.type} onChange={(e) => set({ type: e.target.value as AddressInput['type'] })}>
                {TYPES.map((t) => <option key={t.value} value={t.value}>{t.label}</option>)}
              </select>
            </div>
            <div className="space-y-1.5 sm:col-span-2">
              <Label htmlFor="ad-l1">{tx('Address line 1')} *</Label>
              <Input id="ad-l1" value={form.line1 ?? ''} onChange={(e) => set({ line1: e.target.value })} placeholder={tx('Plot, street, building')} autoFocus />
            </div>
            <div className="space-y-1.5 sm:col-span-2">
              <Label htmlFor="ad-l2">{tx('Address line 2')}</Label>
              <Input id="ad-l2" value={form.line2 ?? ''} onChange={(e) => set({ line2: e.target.value })} />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="ad-city">{tx('City')}</Label>
              <Input id="ad-city" value={form.city ?? ''} onChange={(e) => set({ city: e.target.value })} />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="ad-state">{tx('State / district')}</Label>
              <Input id="ad-state" value={form.state ?? ''} onChange={(e) => set({ state: e.target.value })} />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="ad-pc">{tx('Postal code')}</Label>
              <Input id="ad-pc" value={form.postalCode ?? ''} onChange={(e) => set({ postalCode: e.target.value })} />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="ad-country">{tx('Country')}</Label>
              <Input id="ad-country" value={form.country ?? ''} onChange={(e) => set({ country: e.target.value })} />
            </div>
            <label className="flex items-center gap-2 text-sm sm:col-span-2">
              <input type="checkbox" checked={!!form.isPrimary} onChange={(e) => set({ isPrimary: e.target.checked })} />
              {tx('Primary address')}
            </label>
          </div>
          {error && <p className="text-sm text-destructive" role="alert">{error}</p>}
          <DialogFooter>
            <Button variant="outline" onClick={() => setEditing(null)}>{tx('Cancel')}</Button>
            <Button onClick={save} disabled={busy}>{tx('Save')}</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <AlertDialog open={!!deleting} onOpenChange={(o) => !o && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>{tx('Delete this address?')}</AlertDialogTitle>
            <AlertDialogDescription>{deleting ? [deleting.line1, deleting.city].filter(Boolean).join(', ') : ''}</AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
            <AlertDialogAction onClick={remove} className="bg-destructive text-destructive-foreground hover:bg-destructive/90">{tx('Delete')}</AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  );
}
