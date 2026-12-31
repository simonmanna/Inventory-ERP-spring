import { resolveCapabilities } from '@/features/pos/capabilities';
import { orgCur } from '@/features/pos/currency';
// Shift-handover dialog (module 8). Hands the register from the outgoing cashier
// to the incoming one without closing the day: blind cash count + variance, the
// incoming cashier's PIN, and a manager PIN approval unless POS Settings switch it off. Backend closes the
// outgoing session and opens a new one on the same register atomically.
import React, { useEffect, useMemo, useState } from 'react';
import { ArrowLeftRight, AlertTriangle, Check } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { useShiftHandover, useExpectedCash } from './api';
import { usePosSettings, useTillStaff, type TillStaff } from '@/features/pos/api';
import { shiftTrackedAccounts, usePosPaymentMethods } from '@/features/pos/payment-accounts';
import { useSessionReconciliation } from '@/features/pos/session-reconciliation';
import { apiErrorMessage } from '@/lib/api-error';
import type { CashSession } from './types';
import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import { CurrencyDrawerCounts } from './CurrencyDrawerCounts';
import { decodeError } from './ShiftCloseDialog';
import {
  closingCounts, drawerDifference, drawersOfShift, EMPTY_DRAWER_COUNTS, type DrawerCountState,
} from '@/features/pos/currency-drawers';
import { useTillCurrencies } from '@/features/pos/till-currency-api';
import { handoverApprovers, handoverRules, handoverStart } from '@/features/pos/handover-start';
import type { HandoverSlipInput } from './closing-statement';
import { HandoverDone } from './HandoverSlip';

interface Props {
  open: boolean;
  session: CashSession | null;
  /** Who is signed in at the terminal: when the shift is somebody else's, its approver or the one who takes it over. */
  currentUserId?: string;
  onClose: () => void;
  onDone: () => void;
}

const fmt = (n: number | string | null | undefined) => `${orgCur()} ${Number(n || 0).toLocaleString()}`;
const fullName = (u: TillStaff) => [u.firstName, u.lastName].filter(Boolean).join(' ');

export const HandoverDialog: React.FC<Props> = ({ open, session, currentUserId, onClose, onDone }) => {
  const [counted, setCounted] = useState('');
  /** Null until somebody chooses: the window then proposes who it is (see `handoverStart`). */
  const [incomingChoice, setIncomingChoice] = useState<string | null>(null);
  const [incomingPin, setIncomingPin] = useState('');
  const [approverChoice, setApproverChoice] = useState<string | null>(null);
  const [managerPin, setManagerPin] = useState('');
  /** The company needs no approval, but the server asked for a manager: money is missing or a wallet was not checked. */
  const [managerAsked, setManagerAsked] = useState(false);
  const [varianceReason, setVarianceReason] = useState('');
  const [accountCounts, setAccountCounts] = useState<Record<string, string>>({});
  const [uncounted, setUncounted] = useState<Record<string, string>>({});
  const [err, setErr] = useState<string | null>(null);
  /** ADR-S106: the count of each drawer of another currency. */
  const [ccyCounts, setCcyCounts] = useState<DrawerCountState>(EMPTY_DRAWER_COUNTS);

  /** The handover that has just been done: its slip stays on screen, although the till has another shift by then. */
  const [slip, setSlip] = useState<HandoverSlipInput | null>(null);

  const handover = useShiftHandover();
  const { data: expected } = useExpectedCash(open && session ? session.id : undefined);
  const { data: posSettings } = usePosSettings();
  // W4: the till's staff list (`pos:read`); a cashier does not hold the back-office `user:read`.
  const { data: users } = useTillStaff(open);
  const { data: paymentMethods = [] } = usePosPaymentMethods();
  const trackedAccounts = useMemo(() => shiftTrackedAccounts(paymentMethods), [paymentMethods]);
  const { data: recon } = useSessionReconciliation(open && session ? session.id : undefined, 20_000);
  const expectedByAccount = useMemo(
    () => new Map((recon?.accounts ?? []).map((a) => [a.accountId, Number(a.expected ?? 0)])),
    [recon],
  );
  // ADR-S106: the drawers this shift keeps in other currencies; the incoming shift opens with what is counted here.
  const { data: tillData } = useTillCurrencies(session?.cashRegisterId, session?.id, open && !!session);
  const currencyDrawers = useMemo(() => drawersOfShift(recon?.currencies, tillData), [recon, tillData]);

  /* The till is handed over by whoever runs its shift, also when a colleague who stays starts the handover. */
  const outgoingId = session?.userId ?? currentUserId;

  useEffect(() => {
    if (open) {
      setCounted('');
      setIncomingChoice(null);
      setIncomingPin('');
      setApproverChoice(null);
      setManagerPin('');
      setManagerAsked(false);
      setVarianceReason('');
      setAccountCounts({});
      setUncounted({});
      setCcyCounts(EMPTY_DRAWER_COUNTS);
      setErr(null);
    }
  }, [open]);

  const staff = users ?? [];
  const rules = handoverRules(posSettings);
  const askManager = rules.needsManager || managerAsked;
  const start = handoverStart(staff.find((u) => u.id === currentUserId), outgoingId, rules);
  const incomingUserId = incomingChoice ?? start.incoming;
  // Unless the company allows it, nobody approves their own takeover: who comes in is no longer the approver.
  const chosenApprover = approverChoice ?? start.approver;
  const approvedById = chosenApprover === incomingUserId && !rules.cashierMayApprove ? '' : chosenApprover;
  const incoming = staff.filter((u) => u.id !== outgoingId && u.canSell !== false);
  const { choices: approvers, leftOut } = handoverApprovers(staff, outgoingId, incomingUserId, rules);

  if (slip) return <HandoverDone slip={slip} onClose={() => { setSlip(null); onDone(); onClose(); }} />;
  if (!session) return null;

  // W2b: with blind close the server sends no expected cash; the count is then taken without a difference.
  const blind = !!expected && expected.expectedCash == null;
  const expectedCash = blind ? 0 : Number(expected?.expectedCash ?? session.openingFloat ?? 0);
  /* POS Settings → "Blind session closing": on hides the
   * expected figure here too, so the handover count is blind. */
  // ADR-S098: blind close is a capability (the legacy showClosingAmounts=false still turns it on).
  const showClosingAmounts = !blind && !resolveCapabilities(posSettings as any).blindClose;
  const countedNum = Number(counted);
  // An empty box is no count: read as 0, it would hand over a drawer of nothing.
  const hasCount = counted.trim() !== '' && Number.isFinite(countedNum) && countedNum >= 0;
  const variance = hasCount && !blind ? countedNum - expectedCash : 0;
  // ADR-S106: a difference in any other currency needs the reason too.
  const ccyDiffers = !blind && currencyDrawers.some((d) => Math.abs(drawerDifference(d, ccyCounts) ?? 0) > 1e-9);
  const needsReason = hasCount && !blind && (variance !== 0 || ccyDiffers);

  const submit = async () => {
    setErr(null);
    if (!hasCount) { setErr(tx('Counted cash must be a non-negative number')); return; }
    if (!incomingUserId) { setErr(tx('Select the incoming cashier')); return; }
    if (incomingUserId === outgoingId) { setErr(tx('Incoming cashier must be different from the current one')); return; }
    if (!incomingPin) { setErr(tx('Enter the incoming cashier\'s PIN')); return; }
    if (askManager && !approvedById) { setErr(tx('Select the approving manager')); return; }
    if (askManager && !managerPin) { setErr(tx('Enter the manager\'s PIN')); return; }
    if (askManager && !rules.cashierMayApprove && (approvedById === session.userId || approvedById === incomingUserId)) { setErr(tx('The approving manager must be neither the outgoing nor the incoming cashier')); return; }
    if (needsReason && !varianceReason.trim()) { setErr(tx('A variance reason is required when the drawer is off')); return; }
    const drawerCounts = closingCounts(currencyDrawers, ccyCounts);
    if (drawerCounts.missing.length > 0) {
      setErr(tx('Enter what the drawer holds in {{list}}. Enter 0 when it is empty.', { list: drawerCounts.missing.join(', ') }));
      return;
    }
    if (drawerCounts.invalid.length > 0) { setErr(tx('Check the amount entered for {{list}}.', { list: drawerCounts.invalid.join(', ') })); return; }
    const closingAccounts: Record<string, number> = {};
    const uncountedAccounts: Record<string, string> = {};
    for (const a of trackedAccounts) {
      if (a.accountId in uncounted) {
        if (!uncounted[a.accountId].trim()) { setErr(tx('Say why {{account}} was not checked', { account: a.label })); return; }
        uncountedAccounts[a.accountId] = uncounted[a.accountId].trim();
      } else {
        const v = accountCounts[a.accountId];
        if (v == null || v.trim() === '' || !(Number(v) >= 0)) {
          if (expectedByAccount.get(a.accountId) === 0) { closingAccounts[a.accountId] = 0; continue; }
          setErr(tx('Enter what the provider shows for {{account}}, or mark it not checked', { account: a.label }));
          return;
        }
        closingAccounts[a.accountId] = Number(v);
      }
    }
    try {
      const done: any = await handover.mutateAsync({
        cashRegisterId: session.cashRegisterId,
        closingCounted: countedNum,
        incomingUserId,
        incomingPin,
        ...(askManager ? { approvedById, managerPin } : {}),
        varianceReason: varianceReason.trim() || undefined,
        closingAccounts: Object.keys(closingAccounts).length ? closingAccounts : undefined,
        uncountedAccounts: Object.keys(uncountedAccounts).length ? uncountedAccounts : undefined,
        closingCurrencies: drawerCounts.counts.length > 0 ? drawerCounts.counts : undefined,
      });
      toast.success(tx('Register handed over to the incoming cashier'));
      const nameOf = (id?: string | null) => { const u = staff.find((s) => s.id === id); return u ? fullName(u) : null; };
      setSlip({
        outgoingSessionId: done?.outgoingSessionId ?? session.id,
        registerName: session.cashRegister?.name ?? null, shiftOpenedAt: session.openedAt, handedOverAt: new Date().toISOString(),
        outgoingCashierName: nameOf(outgoingId), incomingCashierName: nameOf(incomingUserId), approvedByName: askManager ? nameOf(approvedById) : null,
        openingFloat: session.openingFloat, counted: countedNum, varianceReason: varianceReason.trim() || null,
        // A till that hides what was expected hides it on this paper too; the managers' report has it.
        ...(showClosingAmounts ? { expected: done?.expected, difference: done?.variance } : {}),
        currencies: (done?.currencies ?? []).map((c: any) => (showClosingAmounts ? c : { currency: c.currency, counted: c.counted })),
      });
    } catch (e: any) {
      if (e?.response?.data?.code === 'MANAGER_APPROVAL_REQUIRED') {
        // Missing money or an unchecked wallet: never approved by whoever hands over their own till.
        setManagerAsked(true);
        if (chosenApprover === outgoingId) { setApproverChoice(''); setManagerPin(''); }
        setErr(tx('The difference is large, or a wallet was not checked. A manager other than the one who hands over must approve it: choose their name and enter their PIN, then hand over again.'));
        return;
      }
      const refused = e?.response?.data?.code ? decodeError(e.response.data) : null;
      setErr(refused ? `${refused.title}. ${refused.detail}` : apiErrorMessage(e, tx('Handover failed')));
    }
  };

  const selectCls = 'w-full h-10 rounded-md border border-slate-200 bg-white px-3 text-sm';

  return (
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="flex max-h-[85vh] flex-col overflow-hidden sm:max-w-[720px]">
        <DialogHeader className="shrink-0">
          <DialogTitle className="flex items-center gap-2">
            <ArrowLeftRight className="h-4 w-4 text-indigo-600" /> {tx('Shift handover')}
          </DialogTitle>
          <DialogDescription>
            {tx('Hand the register to the next cashier without closing the day. The day\'s sales stay on the same register; the counted cash carries over as the opening float.')}
          </DialogDescription>
        </DialogHeader>

        <div className="flex-1 min-h-0 space-y-4 overflow-y-auto pr-1">
          <div className="grid gap-3 sm:grid-cols-2">
            <div>
              <Label>{tx('Counted cash (blind count,')} {orgCur()})</Label>
              <Input
                type="number"
                value={counted}
                onChange={(e) => setCounted(e.target.value)}
                placeholder="0"
                className="h-12 text-right font-mono text-xl font-bold"
                autoFocus
              />
            </div>
            {showClosingAmounts ? (
              <div className="flex flex-col justify-center space-y-1 rounded-lg border border-slate-200 bg-slate-50 p-3">
                <div className="flex justify-between text-sm">
                  <span className="text-slate-600">{tx('Expected cash')}</span>
                  <span className="font-mono font-bold">{fmt(expectedCash)}</span>
                </div>
              </div>
            ) : null}
          </div>

        {hasCount && !blind ? (
          <div
            className={
              'rounded-lg px-3 py-2 text-sm font-bold flex items-center gap-2 ' +
              (variance === 0
                ? 'bg-emerald-50 text-emerald-700 border border-emerald-200'
                : variance > 0
                  ? 'bg-blue-50 text-blue-700 border border-blue-200'
                  : 'bg-rose-50 text-rose-700 border border-rose-200')
            }
          >
            {variance === 0 ? <Check className="h-4 w-4" /> : <AlertTriangle className="h-4 w-4" />}
            {tx('Variance:')} {variance >= 0 ? '+' : ''}{fmt(variance)}
            <span className="ml-auto font-normal text-xs opacity-75">
              {variance === 0 ? tx('Balanced') : variance > 0 ? tx('Over') : tx('Short')}
            </span>
          </div>
        ) : null}

        <CurrencyDrawerCounts drawers={currencyDrawers} value={ccyCounts} onChange={setCcyCounts} stage="closing"
          hideExpected={!showClosingAmounts} />

        {/* Not only when a difference is known here: a blind till does not see it, and a wallet can differ too. */}
        {hasCount ? (
          <div>
            <Label>
              {needsReason ? tx('Variance reason *') : (
                <>
                  {tx('If the drawer or a wallet doesn’t balance, why?')}{' '}
                  <span className="font-normal text-slate-400">{tx('(only needed if it does not balance)')}</span>
                </>
              )}
            </Label>
            <Input
              value={varianceReason}
              onChange={(e) => setVarianceReason(e.target.value)}
              placeholder={tx('e.g. Gave excess change to a customer')}
            />
          </div>
        ) : null}

          <div className="grid gap-3 sm:grid-cols-4">
            <div>
              <Label>{tx('Incoming cashier')}</Label>
              <select className={selectCls} value={incomingUserId} onChange={(e) => { setIncomingChoice(e.target.value); setIncomingPin(''); }}>
                <option value="">{tx('Select…')}</option>
                {incoming.map((u) => <option key={u.id} value={u.id}>{fullName(u)}</option>)}
              </select>
            </div>
            <div>
              <Label>{tx('Their PIN')}</Label>
              <Input type="password" autoComplete="one-time-code" inputMode="numeric" value={incomingPin} onChange={(e) => setIncomingPin(e.target.value)} placeholder="••••" />
            </div>
            {askManager ? (<>
            <div>
              <Label>{tx('Approving manager')}</Label>
              <select className={selectCls} value={approvedById} onChange={(e) => { setApproverChoice(e.target.value); setManagerPin(''); }}>
                <option value="">{tx('Select…')}</option>
                {approvers.map((u) => <option key={u.id} value={u.id}>{fullName(u)}</option>)}
              </select>
            </div>
            <div>
              <Label>{tx('Manager PIN')}</Label>
              <Input type="password" autoComplete="one-time-code" inputMode="numeric" value={managerPin} onChange={(e) => setManagerPin(e.target.value)} placeholder="••••" />
            </div>
            </>) : null}
          </div>
          {askManager && approvers.length === 0 && staff.length > 0 ? (
            <p className="text-xs text-amber-700">{tx('Nobody in this list: only managers who have set a PIN can approve. A PIN is set on the Staff page.')}</p>
          ) : null}
          {askManager && leftOut.length > 0 ? (
            <p className="text-xs text-slate-500">
              {tx('{{names}} cannot approve: they hand over or take over this till. POS Settings → "Approval of a shift handover" can allow it.', { names: leftOut.map(fullName).join(', ') })}
            </p>
          ) : null}

        {trackedAccounts.length ? (
          <div className="space-y-2 rounded-lg border border-slate-200 p-3">
            <p className="text-[11px] font-bold uppercase tracking-wide text-slate-500">{posSettings?.tillBanking === false ? tx('Mobile money and card') : tx('Wallet and bank balances')}</p>
            {trackedAccounts.map((a) => (
              <div key={a.accountId} className="flex items-center gap-2">
                <span className="flex-1 text-sm text-slate-700">{a.label}</span>
                {a.accountId in uncounted ? (
                  <>
                    <Input
                      className="h-8 w-40 text-xs"
                      placeholder={tx('Why not checked?')}
                      value={uncounted[a.accountId]}
                      onChange={(e) => setUncounted((u) => ({ ...u, [a.accountId]: e.target.value }))}
                    />
                    <button type="button" className="text-[11px] font-semibold text-slate-500" onClick={() => setUncounted((u) => { const n = { ...u }; delete n[a.accountId]; return n; })}>{tx('Count')}</button>
                  </>
                ) : (
                  <>
                    <Input
                      type="number"
                      min={0}
                      className="h-8 w-40 text-right font-mono text-xs"
                      placeholder={tx('Provider shows')}
                      value={accountCounts[a.accountId] ?? ''}
                      onChange={(e) => setAccountCounts((c) => ({ ...c, [a.accountId]: e.target.value }))}
                    />
                    <button type="button" className="text-[11px] font-semibold text-slate-500" onClick={() => setUncounted((u) => ({ ...u, [a.accountId]: '' }))}>{tx('Not checked')}</button>
                  </>
                )}
              </div>
            ))}
            <p className="text-[11px] text-slate-500">{tx('The counted cash carries over as the next cashier\'s opening float.')}</p>
          </div>
        ) : (
          <p className="text-xs text-slate-500">{tx('The counted cash carries over as the next cashier\'s opening float.')}</p>
        )}

        </div>

        {/* Outside the part that scrolls: below the wallets it was out of sight, and the button seemed to do nothing. */}
        {err ? <p role="alert" className="shrink-0 text-sm font-medium text-rose-600">{err}</p> : null}
        <DialogFooter className="shrink-0 border-t border-slate-200 pt-4">
          <Button variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
          <Button onClick={submit} disabled={handover.isPending} style={{ background: '#4f46e5' }}>
            {handover.isPending ? tx('Handing over…') : tx('Hand over register')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
