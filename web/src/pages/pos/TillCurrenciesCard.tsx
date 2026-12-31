/**
 * ADR-S106: the other currencies a company's tills take — which currencies, their rates, notes and coins, and how a
 * refund is paid out. The page Exchange Rates of the POS (`ExchangeRatesPage`). Every change here saves on its own.
 *
 * Whoever sets the rates without the right to change every setting does it on the Currency page (`TillRatesCard`).
 */
import { useEffect, useMemo, useState } from 'react';
import { Coins, History, Plus, Trash2 } from 'lucide-react';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { useCurrencies } from '@/features/accounting/api';
import { usePosSettings } from '@/features/pos/api';
import { apiErrorMessage } from '@/lib/api-error';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import {
  useDenominations, useSaveDenominations, useSaveMultiCurrency, useSaveTillCurrency, useSaveTillRatePolicy,
  useTillCurrencySetup, type RefundPolicy, type TillCurrencySetupRow,
} from '@/features/pos/till-currency-api';
import { NewRateDialog, RateHistoryDialog, RateInForce } from './TillRateDialogs';

const selectCls = 'h-9 rounded-md border border-slate-200 bg-white px-2 text-sm';

const REFUND_POLICIES: Array<{ key: RefundPolicy; label: () => string; hint: () => string }> = [
  { key: 'base_original', label: () => tx('In the company\'s currency'), hint: () => tx('The customer gets back the value the sale received. No exchange difference.') },
  { key: 'tender_original', label: () => tx('In the currency paid, at the rate of the sale'), hint: () => tx('The customer gets back the notes they paid with, as far as whole notes go.') },
  { key: 'tender_current', label: () => tx('In the currency paid, at today\'s rate'), hint: () => tx('Valued at the rate for giving change in force now. Needs a manager at the till.') },
];

/** A number of the settings: saved when the field is left or Enter is pressed. */
function NumberSetting({ id, label, unit, hint, value, max, step = 1, disabled, onSave }: {
  id: string; label: string; unit: string; hint: string; value: number; max: number; step?: number; disabled: boolean;
  onSave: (value: number) => Promise<boolean>;
}) {
  const [draft, setDraft] = useState(String(value));
  useEffect(() => setDraft(String(value)), [value]);
  const commit = async () => {
    const n = Number(draft);
    if (draft.trim() !== '' && n === value) return;
    const valid = draft.trim() !== '' && n >= 0 && n <= max && (step < 1 || Number.isInteger(n));
    if (!valid || !(await onSave(n))) setDraft(String(value));
  };
  return (
    <div className="text-sm">
      <div className="flex flex-wrap items-center gap-2">
        <label htmlFor={id}>{label}</label>
        <Input id={id} type="number" min={0} max={max} step={step} inputMode="decimal" className="h-8 w-20 text-right font-mono"
          value={draft} disabled={disabled} onChange={(e) => setDraft(e.target.value)} onBlur={() => void commit()}
          onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); void commit(); } }} />
        <span>{unit}</span>
      </div>
      <p className="text-xs text-muted-foreground">{hint}</p>
    </div>
  );
}

export function TillCurrenciesCard() {
  const { data: setup, isLoading } = useTillCurrencySetup();
  const { data: settings } = usePosSettings();
  const canConfigure = useAuthStore((s) => s.hasPermission(PERMISSIONS.setting.update));
  const canEnterRate = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.update));
  const canReadRates = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.read));
  const canPolicy = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.policy));
  const { data: catalogue = [] } = useCurrencies();
  const save = useSaveTillCurrency();
  const savePolicy = useSaveTillRatePolicy();
  const saveMulti = useSaveMultiCurrency();
  const [adding, setAdding] = useState('');
  const [rateFor, setRateFor] = useState<TillCurrencySetupRow | null>(null);
  const [historyFor, setHistoryFor] = useState<string | null>(null);
  const [notesFor, setNotesFor] = useState<string | null>(null);

  const base = setup?.baseCurrency.currencyCode ?? '';
  const taken = useMemo(() => new Set((setup?.currencies ?? []).map((c) => c.currencyCode)), [setup]);
  const addable = (catalogue as Array<{ code: string; name?: string; isActive?: boolean }>)
    .filter((c) => c.code !== base && !taken.has(c.code) && c.isActive !== false);

  const multi = settings?.multiCurrency ?? {};
  const allowed = multi.refundPolicies?.length ? multi.refundPolicies : (['base_original'] as RefundPolicy[]);
  const defaultPolicy = multi.defaultRefundPolicy ?? 'base_original';

  const run = async (work: Promise<unknown>, done: string): Promise<boolean> => {
    try { await work; notify.success(done); return true; } catch (e) { notify.error(apiErrorMessage(e, tx('Could not save'))); return false; }
  };

  const togglePolicy = (key: RefundPolicy, on: boolean) => {
    const next = REFUND_POLICIES.map((p) => p.key).filter((k) => (k === key ? on : allowed.includes(k)));
    if (next.length === 0) { notify.error(tx('Keep at least one way to pay a refund out.')); return; }
    void run(saveMulti.mutateAsync({
      refundPolicies: next, defaultRefundPolicy: next.includes(defaultPolicy) ? defaultPolicy : next[0],
    }), tx('Refund rule saved'));
  };

  if (isLoading || !setup) return null;

  return (
    <Card data-testid="till-currencies-card">
      <CardHeader>
        <CardTitle className="text-base">{tx('Till currencies')}</CardTitle>
        <CardDescription>
          {tx('Other currencies the tills take as cash, mobile money and bank transfer. Prices and the books stay in {{ccy}}; a rate you set here values what the customer hands over.', { ccy: base })}
        </CardDescription>
      </CardHeader>
      <CardContent className="space-y-4">
        {!setup.enabled ? (
          <p className="rounded-md border border-amber-200 bg-amber-50 px-3 py-2 text-sm text-amber-900">
            {tx('Taking other currencies at the till is switched off on this installation. Ask your administrator to switch it on.')}
          </p>
        ) : null}

        {setup.currencies.length === 0 ? (
          <p className="text-sm text-muted-foreground">{tx('No other currency yet. The tills take {{ccy}} only.', { ccy: base })}</p>
        ) : (
          <div className="divide-y divide-slate-100 rounded-md border border-slate-200">
            {setup.currencies.map((c) => (
              <div key={c.currencyCode} className="space-y-2 p-3" data-testid={`till-currency-${c.currencyCode}`}>
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <span className="font-bold">{c.currencyCode}</span>{' '}
                    <span className="text-sm text-muted-foreground">{c.name}</span>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5">
                    {canEnterRate ? (
                      <Button size="sm" variant="outline" onClick={() => setRateFor(c)}><Plus className="me-1 h-3.5 w-3.5" />{tx('New rate')}</Button>
                    ) : null}
                    {canReadRates ? (
                      <Button size="sm" variant="ghost" onClick={() => setHistoryFor(c.currencyCode)}>
                        <History className="me-1 h-3.5 w-3.5" />{tx('Rate history')}
                        {c.pendingRates > 0 ? <span className="ms-1 rounded-full bg-amber-100 px-1.5 text-[11px] font-bold text-amber-800">{c.pendingRates}</span> : null}
                      </Button>
                    ) : null}
                    <Button size="sm" variant="ghost" onClick={() => setNotesFor(c.currencyCode)}><Coins className="me-1 h-3.5 w-3.5" />{tx('Notes and coins')}</Button>
                  </div>
                </div>
                <RateInForce currency={c} base={base} />
                {c.drawerAccounts === 0 ? (
                  <p className="text-xs font-semibold text-amber-700">
                    {tx('No register has a {{ccy}} drawer account yet. Name one under Settings → Registers to take {{ccy}} cash.', { ccy: c.currencyCode })}
                  </p>
                ) : null}
                <div className="flex flex-wrap items-center gap-x-5 gap-y-2 text-sm">
                  <label className="flex cursor-pointer items-center gap-2">
                    <input type="checkbox" className="rounded" checked={c.isActive} disabled={!canConfigure || save.isPending}
                      onChange={(e) => run(save.mutateAsync({ code: c.currencyCode, isActive: e.target.checked }), tx('Saved'))} />
                    {tx('Offered at the tills')}
                  </label>
                  <label className="flex cursor-pointer items-center gap-2">
                    <input type="checkbox" className="rounded" checked={c.allowChange} disabled={!canConfigure || save.isPending}
                      onChange={(e) => run(save.mutateAsync({ code: c.currencyCode, allowChange: e.target.checked }), tx('Saved'))} />
                    {tx('Change may be given in it')}
                  </label>
                  <label className="flex items-center gap-2">
                    {tx('Rates')}
                    <select className={selectCls} value={c.rateMode} disabled={!canConfigure || save.isPending}
                      onChange={(e) => run(save.mutateAsync({ code: c.currencyCode, rateMode: e.target.value as 'single' | 'buy_sell' }), tx('Saved'))}>
                      <option value="buy_sell">{tx('One for taking payment, one for giving change')}</option>
                      <option value="single">{tx('One rate for both')}</option>
                    </select>
                  </label>
                </div>
              </div>
            ))}
          </div>
        )}

        {canConfigure && addable.length > 0 ? (
          <div className="flex flex-wrap items-end gap-2">
            <div>
              <Label htmlFor="till-currency-add">{tx('Add a currency')}</Label>
              <select id="till-currency-add" className={`${selectCls} block min-w-[14rem]`} value={adding} onChange={(e) => setAdding(e.target.value)}>
                <option value="">{tx('Choose…')}</option>
                {addable.map((c) => <option key={c.code} value={c.code}>{c.code}{c.name ? ` · ${c.name}` : ''}</option>)}
              </select>
            </div>
            <Button variant="outline" disabled={!adding || save.isPending}
              onClick={() => run(save.mutateAsync({ code: adding, isActive: true }).then(() => setAdding('')), tx('Currency added. Enter its rate next.'))}>
              {tx('Add')}
            </Button>
          </div>
        ) : null}

        <div className="space-y-2 border-t border-slate-100 pt-3">
          {/* Absent on an older server, which would refuse the field. */}
          {setup.applyToBooks != null ? (
            <label className="flex cursor-pointer items-start gap-2 text-sm" data-testid="rate-everywhere">
              <input type="checkbox" className="mt-0.5 rounded" checked={setup.applyToBooks} disabled={!canPolicy || savePolicy.isPending}
                onChange={(e) => run(savePolicy.mutateAsync({ requireApproval: setup.requireRateApproval, applyToBooks: e.target.checked }), tx('Saved'))} />
              <span>
                {tx('Use this rate in the whole system')}
                <span className="block text-xs text-muted-foreground">{tx('A new rate for taking payment then also becomes the exchange rate of the day for sales, purchases, expenses, bank and accounting. Documents already made keep their rate.')}</span>
              </span>
            </label>
          ) : null}
          <label className="flex cursor-pointer items-start gap-2 text-sm">
            <input type="checkbox" className="mt-0.5 rounded" checked={setup.requireRateApproval} disabled={!canPolicy || savePolicy.isPending}
              onChange={(e) => run(savePolicy.mutateAsync({ requireApproval: e.target.checked }), tx('Saved'))} />
            <span>
              {tx('A new rate needs a second person\'s approval')}
              <span className="block text-xs text-muted-foreground">{tx('The person who enters a rate cannot approve it. Switch off only in a shop with one manager.')}</span>
            </span>
          </label>
          {/* Absent on an older server, which would refuse the field. */}
          {setup.largeChangePct != null ? (
            <NumberSetting id="till-rate-limit" label={tx('Ask twice when a new rate differs from the one in force by more than')} unit="%"
              hint={tx('Catches typing errors, such as 37,500 for 3,750.')} value={Number(setup.largeChangePct)} max={1000} step={0.1}
              disabled={!canPolicy || savePolicy.isPending}
              onSave={(n) => run(savePolicy.mutateAsync({ requireApproval: setup.requireRateApproval, largeChangePct: n }), tx('Saved'))} />
          ) : null}
          {multi.rateOldAfterHours != null ? (
            <NumberSetting id="till-rate-old" label={tx('Show a rate as old after')} unit={tx('hours')}
              hint={tx('The payment window then tells the cashier to ask a manager. The sale goes on. 0 = never.')}
              value={multi.rateOldAfterHours} max={720} disabled={!canConfigure || saveMulti.isPending}
              onSave={(n) => run(saveMulti.mutateAsync({ rateOldAfterHours: n }), tx('Saved'))} />
          ) : null}
        </div>

        <div className="space-y-2 border-t border-slate-100 pt-3" data-testid="refund-policies">
          <div className="text-sm font-semibold">{tx('Refund of a sale paid in another currency')}</div>
          {REFUND_POLICIES.map((p) => (
            <label key={p.key} className="flex cursor-pointer items-start gap-2 text-sm">
              <input type="checkbox" className="mt-0.5 rounded" checked={allowed.includes(p.key)} disabled={!canConfigure || saveMulti.isPending}
                onChange={(e) => togglePolicy(p.key, e.target.checked)} />
              <span>{p.label()}<span className="block text-xs text-muted-foreground">{p.hint()}</span></span>
            </label>
          ))}
          <label className="flex items-center gap-2 text-sm">
            {tx('Offered first')}
            <select className={selectCls} value={defaultPolicy} disabled={!canConfigure || saveMulti.isPending}
              onChange={(e) => run(saveMulti.mutateAsync({ refundPolicies: allowed, defaultRefundPolicy: e.target.value as RefundPolicy }), tx('Refund rule saved'))}>
              {REFUND_POLICIES.filter((p) => allowed.includes(p.key)).map((p) => <option key={p.key} value={p.key}>{p.label()}</option>)}
            </select>
          </label>
        </div>

        <div className="border-t border-slate-100 pt-3">
          <Button size="sm" variant="ghost" onClick={() => setNotesFor(base)}>
            <Coins className="me-1 h-3.5 w-3.5" />{tx('Notes and coins of {{ccy}}', { ccy: base })}
          </Button>
        </div>
      </CardContent>

      {rateFor ? (
        <NewRateDialog currency={rateFor} base={base} needsApproval={setup.requireRateApproval} limitPct={Number(setup.largeChangePct ?? 10)}
          onClose={() => setRateFor(null)} />
      ) : null}
      {historyFor ? <RateHistoryDialog code={historyFor} base={base} limitPct={Number(setup.largeChangePct ?? 10)} onClose={() => setHistoryFor(null)} /> : null}
      {notesFor ? <DenominationsDialog code={notesFor} canSave={canConfigure} onClose={() => setNotesFor(null)} /> : null}
    </Card>
  );
}

/* ------------------------------------------------------------------ notes and coins */

interface FaceRow { faceValue: string; kind: 'note' | 'coin'; isActive: boolean }

function DenominationsDialog({ code, canSave, onClose }: { code: string; canSave: boolean; onClose: () => void }) {
  const { data, isLoading } = useDenominations(code);
  const save = useSaveDenominations();
  const [rows, setRows] = useState<FaceRow[]>([]);
  const [err, setErr] = useState<string | null>(null);

  useEffect(() => {
    if (data) setRows(data.denominations.map((d) => ({ faceValue: String(d.faceValue), kind: d.kind === 'coin' ? 'coin' : 'note', isActive: d.isActive !== false })));
  }, [data]);

  const edit = (i: number, patch: Partial<FaceRow>) => setRows((list) => list.map((r, n) => (n === i ? { ...r, ...patch } : r)));

  const submit = async () => {
    setErr(null);
    const seen = new Set<number>();
    for (const r of rows) {
      const v = Number(r.faceValue);
      if (!(v > 0)) { setErr(tx('Every note or coin needs a value above zero.')); return; }
      if (seen.has(v)) { setErr(tx('{{value}} is listed twice.', { value: v.toLocaleString() })); return; }
      seen.add(v);
    }
    try {
      await save.mutateAsync({ code, denominations: rows.map((r) => ({ faceValue: Number(r.faceValue), kind: r.kind, isActive: r.isActive })) });
      notify.success(tx('Notes and coins saved'));
      onClose();
    } catch (e) {
      setErr(apiErrorMessage(e, tx('Could not save')));
    }
  };

  return (
    <Dialog open onOpenChange={(o) => { if (!o && !save.isPending) onClose(); }}>
      <DialogContent className="max-h-[85vh] overflow-y-auto sm:max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Notes and coins of {{ccy}}', { ccy: code })}</DialogTitle>
          <DialogDescription>
            {tx('The tills use this list for the quick amounts, the change they suggest and the count of the drawer.')}
            {data?.starter ? ` ${tx('This is a starting list: check it and save.')}` : ''}
          </DialogDescription>
        </DialogHeader>
        {isLoading ? <p className="text-sm text-muted-foreground">{tx('Loading…')}</p> : (
          <div className="space-y-1.5" data-testid="denominations">
            {rows.map((r, i) => (
              <div key={i} className="flex items-center gap-2">
                <Input type="number" min={0} step="any" inputMode="decimal" aria-label={tx('Value')} className="h-9 w-32 text-right font-mono"
                  value={r.faceValue} disabled={!canSave} onChange={(e) => edit(i, { faceValue: e.target.value })} />
                <select className={selectCls} aria-label={tx('Kind')} value={r.kind} disabled={!canSave} onChange={(e) => edit(i, { kind: e.target.value as 'note' | 'coin' })}>
                  <option value="note">{tx('Note')}</option>
                  <option value="coin">{tx('Coin')}</option>
                </select>
                <label className="flex cursor-pointer items-center gap-1.5 text-sm">
                  <input type="checkbox" className="rounded" checked={r.isActive} disabled={!canSave} onChange={(e) => edit(i, { isActive: e.target.checked })} />
                  {tx('In use')}
                </label>
                {canSave ? (
                  <button type="button" className="ms-auto text-slate-400 hover:text-rose-600" aria-label={tx('Remove')} onClick={() => setRows((list) => list.filter((_, n) => n !== i))}>
                    <Trash2 className="h-4 w-4" />
                  </button>
                ) : null}
              </div>
            ))}
            {canSave ? (
              <Button size="sm" variant="outline" onClick={() => setRows((list) => [...list, { faceValue: '', kind: 'note', isActive: true }])}>
                <Plus className="me-1 h-3.5 w-3.5" />{tx('Add a note or coin')}
              </Button>
            ) : null}
          </div>
        )}
        {err ? <p className="text-sm text-rose-600" role="alert">{err}</p> : null}
        <DialogFooter>
          <Button variant="ghost" onClick={onClose} disabled={save.isPending}>{canSave ? tx('Cancel') : tx('Close')}</Button>
          {canSave ? <Button onClick={submit} disabled={save.isPending || isLoading}>{save.isPending ? tx('Saving...') : tx('Save')}</Button> : null}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
