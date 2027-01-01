import { usePaymentAccounts } from '@/features/pos/payment-accounts';
import { FinancialAccountCounts } from './FinancialAccountCounts';
import { useAuthStore } from '@/stores/auth.store';
import { orgCur } from '@/features/pos/currency';
// Shift-open dialog. Cashier picks a register, enters opening float, opens session.
import React, { useEffect, useMemo, useState } from 'react';
import { AlertCircle, ArrowDownToLine, ArrowUpFromLine, Calculator, Power } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { useTillRegisters, useDrawerBalance, useOpenShift } from './api';
import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import { CurrencyDrawerCounts } from './CurrencyDrawerCounts';
import {
  countedOf, drawersOfRegister, EMPTY_DRAWER_COUNTS, openingFloats, openingMissing, openingState,
  type CurrencyDrawer, type DrawerCountState,
} from '@/features/pos/currency-drawers';
import { useTillBanking } from '@/features/pos/api';
import { ccyAmount, faces } from '@/features/pos/till-currency';
import { useTillCurrencies } from '@/features/pos/till-currency-api';
import { currencyDecimals } from '@/lib/format';

interface Props {
  preselectedRegisterId?: string;
  open: boolean;
  onClose: () => void;
  onOpened: () => void;
}

const QUICK_FLOATS = [0, 50000, 100000, 200000, 500000];

const SELECT = 'mt-1 h-10 w-full rounded-md border border-slate-200 bg-white px-3 text-sm';

export const ShiftOpenDialog: React.FC<Props> = ({ open, onClose, onOpened, preselectedRegisterId }) => {
  // W4: the till's own register list; a cashier does not hold the back-office `cash_register:read`.
  const { data: registers = [] } = useTillRegisters();
  const [registerId, setRegisterId] = useState<string>('');
  // The float starts at what the drawer's ledger says it holds (filled in once the balance loads), not a fixed
  // 50,000: a pre-filled figure the cashier never counted turned every opening into a silent drawer adjustment.
  const [openingFloat, setOpeningFloatRaw] = useState('');
  const [floatTouched, setFloatTouched] = useState(false);
  const setOpeningFloat = (v: string) => { setFloatTouched(true); setOpeningFloatRaw(v); };
  const [adjustmentReason, setAdjustmentReason] = useState('');
  const [approverEmail, setApproverEmail] = useState('');
  const [managerPin, setManagerPin] = useState('');
  const canApproveVariance = useAuthStore((s) => s.hasPermission('cash_session:approve_variance'));
  const [notes, setNotes] = useState('');
  const { data: fundingAccounts = [] } = usePaymentAccounts();
  const [openingSourceAccountId, setOpeningSourceAccountId] = useState('');
  const [accountCounts, setAccountCounts] = useState<Record<string, number>>({});
  const [err, setErr] = useState<string | null>(null);
  /** When accepted, a count above/below the drawer is auto-recorded as cash-in / withdrawal. */
  const [autoAdjust, setAutoAdjust] = useState(false);
  const openShift = useOpenShift();
  const { data: drawer, refetch: rereadDrawer } = useDrawerBalance(registerId || undefined, open);
  const drawerLedger = drawer ? Number(drawer.ledger) : null;
  // ADR-S106: a register with drawers of other currencies asks for each balance side by side, the company's own last.
  // Each box starts at what the ledger holds, so an opening that changes nothing posts nothing.
  const own = orgCur();
  const { data: tillData } = useTillCurrencies(registerId || undefined, undefined, open && !!registerId);
  const [ccyCounts, setCcyCounts] = useState<DrawerCountState>(EMPTY_DRAWER_COUNTS);
  const currencyDrawers = useMemo(() => drawersOfRegister(drawer?.currencies, tillData), [drawer, tillData]);
  const several = currencyDrawers.length > 0;
  const ownDrawer = useMemo<CurrencyDrawer>(
    () => ({ currency: own, decimals: currencyDecimals(own), expected: drawerLedger, faces: faces(tillData?.baseCurrency) }),
    [own, drawerLedger, tillData],
  );
  const allDrawers = useMemo(() => [...currencyDrawers, ownDrawer], [currencyDrawers, ownDrawer]);
  const counts = useMemo(() => openingState(allDrawers, ccyCounts), [allDrawers, ccyCounts]);
  const ccyOpening = useMemo(() => openingFloats(currencyDrawers, counts), [currencyDrawers, counts]);
  const ownCounted = several ? countedOf(ownDrawer, counts) : openingFloat.trim() === '' ? null : Number(openingFloat);
  const floatNum = ownCounted ?? NaN;
  const drawerDiff = drawerLedger != null && Number.isFinite(floatNum) ? floatNum - drawerLedger : null;
  // A company whose tills keep no bank is not offered one as the source of the float.
  const sourceTypes = useTillBanking() === false ? ['cash', 'petty_cash'] : ['cash', 'petty_cash', 'bank'];
  const baseDiffers = drawerDiff != null && Math.abs(drawerDiff) > 0.005 && Number.isFinite(floatNum);
  /** Taking cash out of the drawer at opening needs a reason and a variance approver (the server enforces it). */
  const shortageAccepted = autoAdjust
    && ((drawerDiff != null && drawerDiff < -0.005) || ccyOpening.differs.some((d) => d.difference < 0));
  const needsManager = shortageAccepted && !canApproveVariance;
  /** Only added cash comes from somewhere. With the drawer's balance not known, the question stays on screen. */
  const askSource = drawerLedger == null || (drawerDiff != null && drawerDiff > 0.005);

  useEffect(() => {
    if (open) {
      // The register this device sold on last comes first, so a till with several registers does not start on
      // whichever register sorts first by code.
      const org = useAuthStore.getState().organization?.id;
      const remembered = org ? localStorage.getItem(`pos-register:${org}`) : null;
      const lastUsed = remembered && registers.some((r: any) => r.id === remembered) ? remembered : undefined;
      setRegisterId(preselectedRegisterId ?? lastUsed ?? registers[0]?.id ?? '');
      setOpeningFloatRaw('');
      setFloatTouched(false);
      setNotes('');
      setAccountCounts({});
      setOpeningSourceAccountId('');
      setCcyCounts(EMPTY_DRAWER_COUNTS);
      setErr(null);
      setAutoAdjust(false);
      setAdjustmentReason('');
      setApproverEmail('');
      setManagerPin('');
    }
  }, [open, registers.length]);

  // After the reset above (effects run in order): pre-fill the drawer's ledger balance until the cashier types.
  useEffect(() => {
    if (open && !floatTouched && drawerLedger != null) setOpeningFloatRaw(String(drawerLedger));
  }, [open, floatTouched, drawerLedger, registerId]);

  const submit = async () => {
    setErr(null);
    if (!registerId) { setErr(tx('Pick a cash register')); return; }
    const missing = several ? openingMissing(allDrawers, counts) : [];
    if (missing.length > 0) { setErr(tx('Enter the opening balance in {{list}}. Enter 0 when the drawer is empty.', { list: missing.join(', ') })); return; }
    const float = floatNum;
    if (!Number.isFinite(float) || float < 0) { setErr(tx('Opening float must be a non-negative number')); return; }
    if (ccyOpening.invalid.length > 0) { setErr(tx('Check the amount entered for {{list}}.', { list: ccyOpening.invalid.join(', ') })); return; }
    if (ccyOpening.differs.length > 0 && !autoAdjust) {
      setErr(tx('The {{list}} count differs from what the drawer holds. Accept the difference below, or correct the amount.', { list: ccyOpening.differs.map((d) => d.currency).join(', ') }));
      return;
    }
    if (shortageAccepted && !adjustmentReason.trim()) { setErr(tx('Explain why the drawer holds less than its ledger')); return; }
    if (needsManager && (!approverEmail.trim() || !managerPin.trim())) { setErr(tx('A manager must approve removing cash from the drawer')); return; }
    try {
      await openShift.mutateAsync({
        cashRegisterId: registerId,
        openingFloat: float,
        openingSourceAccountId: (askSource && openingSourceAccountId) || undefined,
        openingAccounts: accountCounts,
        openingCurrencies: ccyOpening.floats.length > 0 ? ccyOpening.floats : undefined,
        notes: notes.trim() || undefined,
        autoAdjust,
        adjustmentReason: shortageAccepted ? adjustmentReason.trim() : undefined,
        approverEmail: needsManager ? approverEmail.trim() : undefined,
        managerPin: needsManager ? managerPin.trim() : undefined,
      });
      toast.success(tx('Shift opened — you can now sell'));
      onOpened();
      onClose();
    } catch (e: any) {
      setErr(e?.response?.data?.message || tx('Failed to open shift'));
      // The drawer may have moved since it was read: what the form asks depends on its balance.
      void rereadDrawer();
    }
  };

  const sourceField = (
    <div>
      <Label htmlFor="opening-source">{tx('Source of additional float (when adding money)')}</Label>
      <select id="opening-source" className={SELECT} value={openingSourceAccountId} onChange={(e) => setOpeningSourceAccountId(e.target.value)}>
        <option value="">{tx('Select…')}</option>
        {fundingAccounts.filter((a) => sourceTypes.includes(a.accountType) && !a.currencyId).map((a) => <option key={a.id} value={a.id}>{a.code} — {a.name}</option>)}
      </select>
      <p className="mt-1 text-xs text-slate-500">{tx('Adding float transfers funds from this account. Enter its reason in Notes.')}</p>
    </div>
  );
  const anyLess = (drawerDiff ?? 0) < 0 || ccyOpening.differs.some((d) => d.difference < 0);

  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="flex max-h-[92vh] flex-col gap-0 overflow-hidden p-0 sm:max-w-[600px]">
        <DialogHeader className="border-b border-slate-100 px-6 pb-4 pt-5">
          <div className="flex items-center gap-3">
            <span className="flex h-10 w-10 shrink-0 items-center justify-center rounded-full bg-emerald-50">
              <Power className="h-5 w-5 text-emerald-600" />
            </span>
            <div className="min-w-0 space-y-1 text-start">
              <DialogTitle>{tx('Open shift')}</DialogTitle>
              <DialogDescription>
                {tx('Pick the cash register you\'re working on today and count the opening float.')}
              </DialogDescription>
            </div>
          </div>
        </DialogHeader>

        <div className="min-h-0 flex-1 space-y-5 overflow-y-auto px-6 py-5">
          <div>
            <Label htmlFor="opening-register" className="font-bold">{tx('Cash register')}</Label>
            {registers.length === 0 ? (
              <div className="text-sm text-rose-600 bg-rose-50 border border-rose-200 rounded px-3 py-2 mt-1">
                {tx('No active cash registers. Ask a manager to create one under Accounting → Cash Registers.')}
              </div>
            ) : (
              <select
                id="opening-register"
                className={SELECT}
                value={registerId}
                onChange={(e) => { setRegisterId(e.target.value); setCcyCounts(EMPTY_DRAWER_COUNTS); }}
              >
                {registers.map((r: any) => (
                  <option key={r.id} value={r.id}>
                    {r.code} — {r.name}
                  </option>
                ))}
              </select>
            )}
          </div>

          {several ? <CurrencyDrawerCounts drawers={allDrawers} value={counts} onChange={(next) => { setCcyCounts(next); setErr(null); }} stage="opening" autoFocus /> : <div>
            <Label htmlFor="opening-float" className="flex items-center gap-1.5 font-bold">
              <Calculator className="h-3.5 w-3.5 text-slate-400" /> {tx('Opening float (')}{orgCur()})
            </Label>
            <Input
              id="opening-float"
              type="number"
              value={openingFloat}
              onChange={(e) => setOpeningFloat(e.target.value)}
              className="mt-2 h-12 text-right font-mono text-xl font-bold"
              autoFocus
            />
            {drawerLedger != null ? (
              <p className="mt-1.5 text-xs text-slate-500">
                {tx('This drawer currently holds')} <span className="font-mono font-bold text-slate-700">{ccyAmount(drawerLedger, own, ownDrawer.decimals)}</span>.
              </p>
            ) : null}
            <div className="mt-2 flex flex-wrap gap-1.5">
              {QUICK_FLOATS.map((q) => (
                <button
                  key={q}
                  type="button"
                  className="rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-semibold text-slate-600 hover:bg-slate-50"
                  onClick={() => setOpeningFloat(String(q))}
                >
                  {q === 0 ? tx('No float') : q.toLocaleString()}
                </button>
              ))}
            </div>
          </div>}

          {/* Asked right under the count, and only when the count is not what the drawer holds. */}
          {(baseDiffers && drawerDiff != null) || ccyOpening.differs.length > 0 ? (
            <div className="rounded-lg border border-amber-200 bg-amber-50 p-4">
              <p className="flex items-center gap-1.5 text-sm font-bold text-amber-900">
                {anyLess ? <ArrowDownToLine className="h-4 w-4 text-amber-600" /> : <ArrowUpFromLine className="h-4 w-4 text-amber-600" />}
                {tx('Drawer difference')}
              </p>
              {baseDiffers && drawerDiff != null ? (
                <p className="mt-1 text-sm text-amber-900">
                  {tx('You are entering')} <span className="font-mono font-bold">{ccyAmount(floatNum, own, ownDrawer.decimals)}</span> —{' '}
                  {drawerDiff < 0
                    ? <>{ccyAmount(Math.abs(drawerDiff), own, ownDrawer.decimals)} <b>{tx('less')}</b> {tx('than the drawer. If accepted, this is recorded as a')} <b>{tx('withdrawal')}</b>.</>
                    : <>{ccyAmount(drawerDiff, own, ownDrawer.decimals)} <b>{tx('more')}</b> {tx('than the drawer. If accepted, this is recorded as a')} <b>{tx('cash-in')}</b> {tx('(owner adds money).')}</>}
                </p>
              ) : null}
              {ccyOpening.differs.map((d) => {
                const places = currencyDrawers.find((x) => x.currency === d.currency)?.decimals ?? 2;
                return (
                  <p key={d.currency} className="mt-1 text-sm text-amber-900" data-testid={`opening-difference-${d.currency}`}>
                    {d.difference < 0
                      ? tx('{{amount}} less than the drawer holds. If accepted, it is recorded as missing cash.', { amount: ccyAmount(Math.abs(d.difference), d.currency, places) })
                      : tx('{{amount}} more than the drawer holds. If accepted, it is recorded as cash added.', { amount: ccyAmount(d.difference, d.currency, places) })}
                  </p>
                );
              })}
              <label className="mt-3 flex cursor-pointer items-start gap-2 rounded-md border border-amber-200 bg-white px-3 py-2 text-sm font-semibold text-slate-800">
                <input type="checkbox" checked={autoAdjust} onChange={(e) => { setAutoAdjust(e.target.checked); setErr(null); }} className="mt-0.5" />
                {tx('Accept — record the difference automatically')}
              </label>
              {!autoAdjust ? (
                <p className="mt-1.5 text-xs text-amber-800">
                  {tx('Without accepting, the count must match the drawer')}{(drawerDiff ?? 0) > 0 ? tx(' (and a funding source is required)') : ''}.
                </p>
              ) : null}
              {drawerLedger != null && askSource ? <div className="mt-3">{sourceField}</div> : null}
              {shortageAccepted ? (
                <div className="mt-3 space-y-2">
                  <Input
                    value={adjustmentReason}
                    onChange={(e) => setAdjustmentReason(e.target.value)}
                    placeholder={tx('Why is cash missing? (required)')}
                    aria-label={tx('Why is cash missing? (required)')}
                    className="bg-white"
                  />
                  {needsManager ? (
                    <>
                      <p className="text-xs text-amber-800">
                        {tx('Removing cash from the drawer needs a manager. The manager enters their own login below.')}
                      </p>
                      <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                        <Input
                          value={approverEmail}
                          onChange={(e) => setApproverEmail(e.target.value)}
                          placeholder={tx('Manager email')}
                          aria-label={tx('Manager email')}
                          autoComplete="off"
                          className="bg-white"
                        />
                        <Input
                          type="password"
                          value={managerPin}
                          onChange={(e) => setManagerPin(e.target.value)}
                          placeholder={tx('Manager PIN')}
                          aria-label={tx('Manager PIN')}
                          autoComplete="one-time-code"
                          className="bg-white"
                        />
                      </div>
                    </>
                  ) : null}
                </div>
              ) : null}
            </div>
          ) : null}

          {drawerLedger == null && registerId ? sourceField : null}

          <FinancialAccountCounts stage="opening" value={accountCounts} onChange={setAccountCounts} />

          <div>
            <Label htmlFor="opening-notes" className="font-bold">{tx('Notes (optional)')}</Label>
            <Input
              id="opening-notes"
              className="mt-1"
              value={notes}
              onChange={(e) => setNotes(e.target.value)}
              placeholder={tx('e.g. Morning shift')}
            />
          </div>
        </div>

        {/* Outside the scrolled part, next to the button: a refusal is seen wherever the form is scrolled to. */}
        {err ? (
          <p role="alert" className="flex items-start gap-2 border-t border-rose-200 bg-rose-50 px-6 py-2.5 text-sm font-semibold text-rose-700">
            <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" /> {err}
          </p>
        ) : null}
        <DialogFooter className="border-t border-slate-100 px-6 py-4">
          <Button variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
          <Button
            onClick={submit}
            disabled={openShift.isPending || registers.length === 0}
            style={{ background: '#16a34a' }}
          >
            {openShift.isPending ? tx('Opening…') : tx('Open shift')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
