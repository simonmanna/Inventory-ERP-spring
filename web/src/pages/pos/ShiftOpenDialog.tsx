import { usePaymentAccounts } from '@/features/pos/payment-accounts';
import { FinancialAccountCounts } from './FinancialAccountCounts';
import { useAuthStore } from '@/stores/auth.store';
import { orgCur } from '@/features/pos/currency';
// Shift-open dialog. Cashier picks a register, enters opening float, opens session.
import React, { useEffect, useMemo, useState } from 'react';
import { Power, Calculator, ArrowDownToLine, ArrowUpFromLine } from 'lucide-react';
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
  const { data: drawer } = useDrawerBalance(registerId || undefined, open);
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
        openingSourceAccountId: openingSourceAccountId || undefined,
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
    }
  };

  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[560px] max-h-[90vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Power className="h-4 w-4 text-emerald-600" /> {tx('Open shift')}
          </DialogTitle>
          <DialogDescription>
            {tx('Pick the cash register you\'re working on today and count the opening float.')}
          </DialogDescription>
        </DialogHeader>

        <div>
          <Label>{tx('Cash register')}</Label>
          {registers.length === 0 ? (
            <div className="text-sm text-rose-600 bg-rose-50 border border-rose-200 rounded px-3 py-2 mt-1">
              {tx('No active cash registers. Ask a manager to create one under Accounting → Cash Registers.')}
            </div>
          ) : (
            <select
              className="w-full mt-1 px-3 py-2 border border-slate-200 rounded-md text-sm"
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
          <Label className="flex items-center gap-1 mb-2">
            <Calculator className="h-3 w-3" /> {tx('Opening float (')}{orgCur()})
          </Label>
          <Input
            type="number"
            value={openingFloat}
            onChange={(e) => setOpeningFloat(e.target.value)}
            className="text-right text-lg h-11 font-mono font-bold"
            autoFocus
          />
          <div className="flex gap-1.5 mt-2 flex-wrap">
            {QUICK_FLOATS.map((q) => (
              <button
                key={q}
                type="button"
                className="px-2.5 py-1 rounded-md bg-slate-100 hover:bg-slate-200 text-xs font-bold"
                onClick={() => setOpeningFloat(String(q))}
              >
                {q === 0 ? tx('No float') : q.toLocaleString()}
              </button>
            ))}
          </div>
          {drawerLedger != null ? (
            <p className="mt-2 text-xs text-slate-500">
              {tx('This drawer currently holds')} <span className="font-mono font-bold text-slate-700">{orgCur()} {drawerLedger.toLocaleString()}</span>.
            </p>
          ) : null}
        </div>}

        {(baseDiffers && drawerDiff != null) || ccyOpening.differs.length > 0 ? (
          <div className="rounded-lg border border-amber-200 bg-amber-50 px-3 py-2.5">
            <p className="flex items-center gap-1.5 text-[11px] font-bold uppercase tracking-wide text-amber-700">
              {(drawerDiff ?? 0) < 0 || ccyOpening.differs.some((d) => d.difference < 0)
                ? <ArrowDownToLine className="h-3.5 w-3.5" /> : <ArrowUpFromLine className="h-3.5 w-3.5" />}
              {tx('Drawer difference')}
            </p>
            {baseDiffers && drawerDiff != null ? (
              <p className="mt-1 text-sm text-amber-900">
                {tx('You are entering')} <span className="font-mono font-bold">{orgCur()} {floatNum.toLocaleString()}</span> —{' '}
                {drawerDiff < 0
                  ? <>{orgCur()} {Math.abs(drawerDiff).toLocaleString()} <b>{tx('less')}</b> {tx('than the drawer. If accepted, this is recorded as a')} <b>{tx('withdrawal')}</b>.</>
                  : <>{orgCur()} {drawerDiff.toLocaleString()} <b>{tx('more')}</b> {tx('than the drawer. If accepted, this is recorded as a')} <b>{tx('cash-in')}</b> {tx('(owner adds money).')}</>}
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
            <label className="mt-2 flex items-start gap-2 text-sm font-semibold text-amber-900 cursor-pointer">
              <input type="checkbox" checked={autoAdjust} onChange={(e) => { setAutoAdjust(e.target.checked); setErr(null); }} className="mt-0.5" />
              {tx('Accept — record the difference automatically')}
            </label>
            {!autoAdjust ? (
              <p className="mt-1 text-xs text-amber-800">
                {tx('Without accepting, the count must match the drawer')}{(drawerDiff ?? 0) > 0 ? tx(' (and a funding source is required)') : ''}.
              </p>
            ) : null}
            {shortageAccepted ? (
              <div className="mt-2 space-y-2">
                <Input
                  value={adjustmentReason}
                  onChange={(e) => setAdjustmentReason(e.target.value)}
                  placeholder={tx('Why is cash missing? (required)')}
                />
                {needsManager ? (
                  <>
                    <p className="text-xs text-amber-800">
                      {tx('Removing cash from the drawer needs a manager. The manager enters their own login below.')}
                    </p>
                    <div className="grid grid-cols-2 gap-2">
                      <Input
                        value={approverEmail}
                        onChange={(e) => setApproverEmail(e.target.value)}
                        placeholder={tx('Manager email')}
                        autoComplete="off"
                      />
                      <Input
                        type="password"
                        value={managerPin}
                        onChange={(e) => setManagerPin(e.target.value)}
                        placeholder={tx('Manager PIN')}
                        autoComplete="one-time-code"
                      />
                    </div>
                  </>
                ) : null}
              </div>
            ) : null}
          </div>
        ) : null}

        <div>
          <Label>{tx('Notes (optional)')}</Label>
          <Input
            value={notes}
            onChange={(e) => setNotes(e.target.value)}
            placeholder={tx('e.g. Morning shift')}
          />
        </div>

        {err ? <p className="text-sm text-rose-600">{err}</p> : null}

        <label className="text-sm">{tx('Source of additional float (when adding money)')}
          <select className="w-full border rounded p-2" value={openingSourceAccountId} onChange={(e) => setOpeningSourceAccountId(e.target.value)}>
            <option value="">{tx('Use cash already recorded in this drawer')}</option>
            {fundingAccounts.filter((a) => sourceTypes.includes(a.accountType) && !a.currencyId).map((a) => <option key={a.id} value={a.id}>{a.code} — {a.name}</option>)}
          </select>
          <span className="text-xs text-slate-500">{tx('Adding float transfers funds from this account. Enter its reason in Notes.')}</span>
        </label>
        <FinancialAccountCounts stage="opening" value={accountCounts} onChange={setAccountCounts} />
        <DialogFooter>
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