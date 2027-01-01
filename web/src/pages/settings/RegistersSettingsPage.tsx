import { useEffect, useMemo, useState } from 'react';
import { Link } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { Banknote, ChevronDown, Coins, Loader2, Pencil, Plus, Power, PowerOff } from 'lucide-react';
import { toast } from 'sonner';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { api } from '@/lib/api';
import { locationsApi } from '@/lib/api/locations';
import { apiErrorMessage } from '@/lib/api-error';
import { useCashAccounts, type CashAccount } from '@/features/accounting/api';
import { useRegisterConfigs, useSaveRegister, type RegisterConfig } from '@/features/money/api';
import { EmptyState, MoneyPageHeader } from '@/components/money/money-ui';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { tx } from '@/lib/i18n/tx';
import { useSetTillDrawer, useTillCurrencySetup, useTillDrawers } from '@/features/pos/till-currency-api';

type RegisterRow = RegisterConfig & { defaultAccount?: { id: string; code: string; name: string } | null; location?: { id: string; name: string } | null };

function useBranches(enabled: boolean) {
  return useQuery({
    queryKey: ['branches-switch'],
    enabled,
    queryFn: async () => (await api.get<{ data: { id: string; code: string; name: string }[] }>('/branches', { params: { pageSize: 200 } })).data,
  });
}

function RegisterDialog({ open, onClose, editing }: { open: boolean; onClose: () => void; editing: RegisterRow | null }) {
  const save = useSaveRegister();
  const { data: branches } = useBranches(open);
  const { data: locations } = useQuery({ queryKey: ['locations-for-registers'], queryFn: () => locationsApi.list({ pageSize: 200 }), enabled: open });
  const { data: accounts = [] } = useCashAccounts(open);
  const [name, setName] = useState('');
  const [code, setCode] = useState('');
  const [branchId, setBranchId] = useState('');
  const [locationId, setLocationId] = useState('');
  const [advanced, setAdvanced] = useState(false);
  const [drawerId, setDrawerId] = useState('');

  useEffect(() => {
    if (!open) return;
    setName(editing?.name ?? ''); setCode(editing?.code ?? '');
    setBranchId(editing?.branchId ?? ''); setLocationId(editing?.locationId ?? '');
    setDrawerId(editing?.defaultAccountId ?? ''); setAdvanced(false);
  }, [open, editing]);

  // Eligible existing drawers: active cash / petty-cash accounts not used by another register.
  const eligibleDrawers = useMemo(() => (accounts as CashAccount[]).filter((a) =>
    ['cash', 'petty_cash'].includes(a.accountType) && !(a.registers ?? []).some((r) => r.isActive && r.id !== editing?.id),
  ), [accounts, editing]);

  const suggestedCode = code.trim() ? `DRW-${code.trim().toUpperCase()}` : 'DRW-<code>';

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!name.trim() || !code.trim()) { toast.error(tx('Name and code are required')); return; }
    try {
      await save.mutateAsync({
        id: editing?.id,
        ...(editing ? {} : { code: code.trim().toUpperCase() }),
        name: name.trim(),
        branchId: branchId || undefined,
        locationId: locationId || undefined,
        defaultAccountId: advanced && drawerId && drawerId !== editing?.defaultAccountId ? drawerId : undefined,
      });
      toast.success(editing ? tx('Register updated') : tx('Register created with its drawer account'));
      onClose();
    } catch (err) {
      toast.error(apiErrorMessage(err, tx('The register was not saved')));
    }
  };

  return (
    <Dialog open={open} onOpenChange={(v) => { if (!v && !save.isPending) onClose(); }}>
      <DialogContent className="max-h-[92vh] overflow-y-auto sm:max-w-md">
        <DialogHeader>
          <DialogTitle>{editing ? tx('Edit {{name}}', { name: editing.name }) : tx('Add a register')}</DialogTitle>
          <DialogDescription>{tx('A till where cashiers open shifts and take cash. Each register has its own drawer account.')}</DialogDescription>
        </DialogHeader>
        <form onSubmit={submit} className="space-y-4">
          <div className="grid gap-4 sm:grid-cols-[1fr_140px]">
            <div className="space-y-1.5">
              <Label htmlFor="reg-name">{tx('Name')}</Label>
              <Input id="reg-name" required value={name} onChange={(e) => setName(e.target.value)} placeholder={tx('e.g. Main Counter')} />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="reg-code">{tx('Code')}</Label>
              <Input id="reg-code" required disabled={!!editing} className="font-mono" value={code} onChange={(e) => setCode(e.target.value.toUpperCase())} placeholder="MAIN" />
            </div>
          </div>
          <div className="space-y-1.5">
            <Label>{tx('Branch')} <span className="font-normal text-muted-foreground">{tx('(optional)')}</span></Label>
            <SearchableSelect
              value={branchId}
              onValueChange={setBranchId}
              placeholder={tx('Choose branch')}
              options={(branches?.data ?? []).map((b) => ({ value: b.id, label: `${b.name} · ${b.code}` }))}
            />
          </div>
          <div className="space-y-1.5">
            <Label>{tx('Stock location')} <span className="font-normal text-muted-foreground">{tx('(optional)')}</span></Label>
            <SearchableSelect
              value={locationId}
              onValueChange={setLocationId}
              placeholder={tx('Choose where sold stock is taken from')}
              options={(locations?.data ?? []).filter((l) => l.isActive).map((l) => ({ value: l.id, label: `${l.name} · ${l.code}` }))}
            />
          </div>

          <div className="rounded-lg border bg-muted/40 p-3 text-sm">
            <p className="flex items-center gap-2 font-medium"><Banknote className="h-4 w-4" aria-hidden /> {tx('Drawer account')}</p>
            <p className="mt-1 text-xs text-muted-foreground">
              {editing
                ? <>{tx('Currently')} <strong>{editing.defaultAccount?.name ?? 'set'}</strong>{editing.defaultAccount?.code ? ` (${editing.defaultAccount.code})` : ''}.</>
                : <>{tx('Created automatically as')} <strong className="font-mono">{suggestedCode}</strong>{tx('. Cash sales on this register are booked there.')}</>}
            </p>
            <button type="button" onClick={() => setAdvanced((v) => !v)} aria-expanded={advanced} className="mt-2 inline-flex min-h-[36px] items-center gap-1 text-xs font-medium text-primary">
              {tx('Advanced: use an existing cash account')} <ChevronDown className={`h-3.5 w-3.5 transition-transform ${advanced ? 'rotate-180' : ''}`} aria-hidden />
            </button>
            {advanced ? (
              <div className="mt-2 space-y-1">
                <select aria-label={tx('Existing drawer account')} className="min-h-[40px] w-full rounded-md border bg-background px-3 text-sm" value={drawerId} onChange={(e) => setDrawerId(e.target.value)}>
                  <option value="">{editing ? tx('Keep current account') : tx('Create automatically')}</option>
                  {eligibleDrawers.map((a) => <option key={a.id} value={a.id}>{a.name} · {a.code}</option>)}
                </select>
                <p className="text-[11px] text-muted-foreground">{tx('Only unused cash or petty-cash accounts are listed. The account cannot change while a shift is open.')}</p>
              </div>
            ) : null}
          </div>

          <DialogFooter className="gap-2">
            <Button type="button" variant="ghost" onClick={onClose} disabled={save.isPending}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={save.isPending}>{save.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : null}{editing ? tx('Save changes') : tx('Add register')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

/**
 * ADR-S106: the account that holds a register's cash of each till currency. Cash in another currency goes to its own
 * drawer account, held in that currency; a register without one does not take that currency as cash.
 */
function CurrencyDrawersDialog({ register, canEdit, onClose }: { register: RegisterRow; canEdit: boolean; onClose: () => void }) {
  const { data: setup } = useTillCurrencySetup();
  const { data: drawers = [], isLoading } = useTillDrawers(register.id);
  const { data: accounts = [] } = useCashAccounts();
  const setDrawer = useSetTillDrawer();
  const [busy, setBusy] = useState<string | null>(null);

  const choose = async (code: string, accountId: string) => {
    if (!accountId) return;
    setBusy(code);
    try {
      await setDrawer.mutateAsync({ code, cashRegisterId: register.id, accountId });
      toast.success(tx('{{ccy}} drawer account saved', { ccy: code }));
    } catch (err) {
      toast.error(apiErrorMessage(err, tx('The drawer account was not saved')));
    } finally {
      setBusy(null);
    }
  };

  return (
    <Dialog open onOpenChange={(v) => { if (!v && !setDrawer.isPending) onClose(); }}>
      <DialogContent className="max-h-[92vh] overflow-y-auto sm:max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Other currencies of {{name}}', { name: register.name })}</DialogTitle>
          <DialogDescription>
            {tx('Cash in another currency is kept in its own drawer account, held in that currency. Each register needs its own.')}
          </DialogDescription>
        </DialogHeader>
        {isLoading || !setup ? (
          <div className="flex h-20 items-center justify-center"><Loader2 className="h-5 w-5 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>
        ) : setup.currencies.length === 0 ? (
          <p className="text-sm text-muted-foreground">
            {tx('The tills take no other currency yet. Add one under')} <Link className="font-medium text-primary underline" to="/pos/settings/exchange-rates">{tx('Exchange Rates')}</Link>.
          </p>
        ) : (
          <div className="space-y-3" data-testid="currency-drawers-setup">
            {setup.currencies.map((c) => {
              const current = drawers.find((d) => d.currencyCode === c.currencyCode);
              // Cash accounts held in the currency that are no other register's drawer.
              const eligible = (accounts as CashAccount[]).filter((a) => ['cash', 'petty_cash'].includes(a.accountType)
                && (a.currencyCode ?? a.currencyId ?? '').toString().toUpperCase() === c.currencyCode
                && (a.id === current?.accountId || !(a.registers ?? []).some((r) => r.id !== register.id)));
              return (
                <div key={c.currencyCode} className="space-y-1">
                  <Label htmlFor={`drawer-${c.currencyCode}`}>{c.currencyCode} <span className="font-normal text-muted-foreground">{c.name}</span></Label>
                  <select
                    id={`drawer-${c.currencyCode}`}
                    className="min-h-[40px] w-full rounded-md border bg-background px-3 text-sm"
                    value={current?.accountId ?? ''}
                    disabled={!canEdit || busy === c.currencyCode}
                    onChange={(e) => choose(c.currencyCode, e.target.value)}
                  >
                    <option value="">{tx('No {{ccy}} drawer', { ccy: c.currencyCode })}</option>
                    {current && !eligible.some((a) => a.id === current.accountId)
                      ? <option value={current.accountId}>{current.accountName} · {current.accountCode}</option> : null}
                    {eligible.map((a) => <option key={a.id} value={a.id}>{a.name} · {a.code}</option>)}
                  </select>
                  {eligible.length === 0 && !current ? (
                    <p className="text-[11px] text-amber-700">
                      {tx('No free cash account is held in {{ccy}}. Add one under Accounting → Cash & bank accounts, with {{ccy}} as its currency.', { ccy: c.currencyCode })}
                    </p>
                  ) : null}
                </div>
              );
            })}
          </div>
        )}
        <DialogFooter><Button variant="ghost" onClick={onClose} disabled={setDrawer.isPending}>{tx('Close')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function RegistersSettingsPage() {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canEdit = hasPermission(PERMISSIONS.cashRegister.update);
  const { data = [], isLoading } = useRegisterConfigs();
  const save = useSaveRegister();
  const [dialog, setDialog] = useState<{ editing: RegisterRow | null } | null>(null);
  // ADR-S106: shown only when the company's tills take another currency.
  const canSeeTill = hasPermission(PERMISSIONS.pos.read);
  const { data: tillSetup } = useTillCurrencySetup(canSeeTill);
  const { data: allDrawers = [] } = useTillDrawers(undefined, canSeeTill && (tillSetup?.currencies.length ?? 0) > 0);
  const [currenciesOf, setCurrenciesOf] = useState<RegisterRow | null>(null);
  const rows = data as RegisterRow[];

  const toggle = async (r: RegisterRow) => {
    try {
      await save.mutateAsync({ id: r.id, isActive: !r.isActive });
      toast.success(r.isActive ? `${r.name} deactivated` : `${r.name} activated`);
    } catch (err) {
      toast.error(apiErrorMessage(err, tx('The register was not changed')));
    }
  };

  return (
    <div className="mx-auto w-full max-w-5xl space-y-5 p-4 md:p-6">
      <MoneyPageHeader
        title={tx('Registers')}
        description={tx('Tills where cashiers open shifts. Day-to-day shifts, cash in/out and banking happen on the register page.')}
        actions={(
          <>
            <Button asChild variant="outline" className="min-h-[44px]"><Link to="/pos/cash-registers">{tx('Open register page')}</Link></Button>
            {hasPermission(PERMISSIONS.cashRegister.create) ? (
              <Button className="min-h-[44px]" onClick={() => setDialog({ editing: null })}><Plus className="mr-2 h-4 w-4" /> {tx('Add register')}</Button>
            ) : null}
          </>
        )}
      />
      {isLoading ? (
        <div className="flex h-32 items-center justify-center"><Loader2 className="h-6 w-6 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>
      ) : rows.length === 0 ? (
        <EmptyState icon={Banknote} title={tx('No registers yet')}>{tx('Add a register so the POS can take cash.')}</EmptyState>
      ) : (
        <ul className="divide-y rounded-xl border bg-card">
          {rows.map((r) => (
            <li key={r.id} className="flex flex-col gap-3 p-3 sm:flex-row sm:items-center sm:justify-between">
              <div className="text-sm">
                <p className="font-medium text-foreground">{r.name} <span className="font-mono text-xs text-muted-foreground">{r.code}</span></p>
                <p className="text-xs text-muted-foreground">
                  {tx('Drawer:')} {r.defaultAccount ? `${r.defaultAccount.name} (${r.defaultAccount.code})` : '—'}
                  {r.location ? tx(' · Stock from {{name}}', { name: r.location.name }) : ''}
                </p>
                {allDrawers.some((d) => d.cashRegisterId === r.id) ? (
                  <p className="text-xs text-muted-foreground">
                    {tx('Other currencies:')} {allDrawers.filter((d) => d.cashRegisterId === r.id).map((d) => `${d.currencyCode} → ${d.accountName}`).join(' · ')}
                  </p>
                ) : null}
              </div>
              <div className="flex flex-wrap items-center gap-2">
                <span className={`rounded-full px-2 py-0.5 text-[11px] font-semibold ${r.isActive ? 'bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-300' : 'bg-muted text-muted-foreground'}`}>
                  {r.isActive ? tx('Active') : tx('Inactive')}
                </span>
                {(tillSetup?.currencies.length ?? 0) > 0 ? (
                  <Button variant="outline" size="sm" className="min-h-[40px]" onClick={() => setCurrenciesOf(r)}>
                    <Coins className="mr-1 h-3.5 w-3.5" aria-hidden /> {tx('Other currencies')}
                  </Button>
                ) : null}
                {canEdit ? (
                  <>
                    <Button variant="outline" size="sm" className="min-h-[40px]" onClick={() => setDialog({ editing: r })}><Pencil className="mr-1 h-3.5 w-3.5" aria-hidden /> {tx('Edit')}</Button>
                    <Button variant="ghost" size="sm" className="min-h-[40px]" onClick={() => toggle(r)} disabled={save.isPending}>
                      {r.isActive ? <><PowerOff className="mr-1 h-3.5 w-3.5 text-destructive" aria-hidden /> {tx('Deactivate')}</> : <><Power className="mr-1 h-3.5 w-3.5 text-emerald-600" aria-hidden /> {tx('Activate')}</>}
                    </Button>
                  </>
                ) : null}
              </div>
            </li>
          ))}
        </ul>
      )}
      <RegisterDialog open={!!dialog} onClose={() => setDialog(null)} editing={dialog?.editing ?? null} />
      {currenciesOf ? <CurrencyDrawersDialog register={currenciesOf} canEdit={canEdit} onClose={() => setCurrenciesOf(null)} /> : null}
    </div>
  );
}
