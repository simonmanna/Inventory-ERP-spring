import { apiErrorMessage } from '@/lib/api-error';
import { ShiftOpenDialog as OpenShiftDialog } from '../ShiftOpenDialog';
import { ShiftCloseDialog as CloseShiftDialog } from '../ShiftCloseDialog';
import { orgCur } from '@/features/pos/currency';
import { useAuthStore } from '@/stores/auth.store';
/**
 * Cash Register Management — full lifecycle page.
 *
 * Covers:
 *   - Register selection (multi-register support)
 *   - Session state (open / closed)
 *   - Cash drawer audit trail
 *   - Cash in / Cash out
 *   - Shift close with variance
 *   - Variance explanation + approval
 *   - Session history
 *   - Daily reconciliation report
 */
import React, { useEffect, useMemo, useState } from 'react';
import { useSearchParams } from 'react-router';
import {
  ArrowLeftRight, Banknote, Calculator, CheckCheck,
  ClipboardList, Eye, ThumbsUp, ThumbsDown,
  History, List, LogOut, Minus, Plus,
  RefreshCw, X,
} from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { toast } from 'sonner';
import {
  tillUserCan, useCashRegisters, useDailyReconciliation,
  useDropTargets, useOpenSession, useRecordDrawerOpening, useRecordMovement,
  useReconcileDay, useReconcileSession,
  useRegisterOpenSession, useSessionHistory, useSessionMovements, useUpdateVariance,
  type ReconcileDayResult,
} from '../api';
import { HandoverDialog } from '../HandoverDialog';
import { OverrideDialog } from '../OverrideDialog';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { cashAmountProblem, cashCounterparts, counterpartGroups, type CounterpartKind } from '@/features/pos/till-cash';
import { DrawerCurrencyChips } from './DrawerCurrencyChips';
import { SafeAndBankButtons } from './SafeAndBankDialogs';
import { counterpartsOf } from '@/features/pos/currency-drawers';
import { dayCurrencies, perCurrency } from '@/features/pos/till-cash-book';
import { useTillBanking } from '@/features/pos/api';
import { BankClosedShiftCard, ForceCloseCard } from './ShiftCustodyPanels';
import { CashBook, CashBookDialog, DrawerCards, movementIcon, openingText, PerCurrency, RegisterDrawers, typeLabel } from './TillCashBook';
import { PaymentAccountsPanel } from './PaymentAccountsPanel';
import { UnsettledTenderNotice } from '@/components/money/UnsettledTenderNotice';
import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import type {
  CashMovementItem, CashSession, DailyReconciliationRow, DayCurrencyFigures,
  SessionDetail, SessionHistoryItem, ShiftCurrencyFigures,
} from '../types';
import '../pos-pro.css';
import { tx } from '@/lib/i18n/tx';
import { PERMISSIONS } from '@erp/shared';
import { tillDay } from '@/lib/dates';
import { currencyDecimals, dateAs, dateTime, timeOfDay } from '@/lib/format';
import { dayCash } from './day-cash';

const fmt = (n: number | string | null | undefined) => (n == null ? '—' : `${orgCur()} ${Number(n).toLocaleString()}`);

/**
 * A figure of a shift: with drawers in other currencies (ADR-S106) one line per currency, else as always. `signed`
 * colours each line by itself; the caller colours the one figure of a shift with one drawer.
 */
function shiftFigure<T extends { currency: string; decimals: number }>(
  others: T[] | undefined, pick: (row: T) => string | number | null, own: string | number | null | undefined, signed = false,
): React.ReactNode {
  if (!others?.length) return own ? fmt(own) : null;
  const base = orgCur();
  return <PerCurrency signed={signed} figures={perCurrency(others, pick, { currency: base, decimals: currencyDecimals(base), value: own })} />;
}

type Tab = 'register' | 'history' | 'reconciliation';

const SHOW_CASH_MOVEMENTS = true;

/* ==========================================================================
   Main Page
   ========================================================================== */

const CashRegistersPage: React.FC = () => {
  // `?tab=history` deep-links from Cash and Banks (variances, cash awaiting banking).
  const [searchParams] = useSearchParams();
  const initialTab = searchParams.get('tab');
  const [tab, setTab] = useState<Tab>(initialTab === 'history' || initialTab === 'reconciliation' ? initialTab : 'register');
  const [selectedRegisterId, setSelectedRegisterId] = useState<string>('');

  const { data: registers = [] } = useCashRegisters();
  const { data: openSession, refetch: refetchSession } = useOpenSession();
  const autoRegisterId = openSession?.cashRegisterId ?? registers[0]?.id ?? '';
  const registerId = selectedRegisterId || autoRegisterId;

  // If an open session exists, auto-select its register
  useEffect(() => {
    if (openSession?.cashRegisterId) {
      setSelectedRegisterId(openSession.cashRegisterId);
    }
  }, [openSession?.cashRegisterId]);

  const selectedRegister = registers.find((r) => r.id === registerId);

  return (
        <div className="pos-reports-shell">
          {/* Header */}
          <div className="pos-reports-header">
            <div>
              <h1 className="text-2xl font-bold flex items-center gap-2">
                <Banknote className="h-6 w-6" /> {tx('Cash Register Management')}
              </h1>
              <p className="text-sm text-slate-600">
                {tx('Manage registers, sessions, cash movements, and reconciliation.')}
              </p>
            </div>
            <div className="flex gap-2">
              <Button variant="outline" onClick={() => refetchSession()}>
                <RefreshCw className="h-4 w-4 mr-1" /> {tx('Refresh')}
              </Button>
            </div>
          </div>

      {/* Tabs */}
      <div className="pos-reports-tabs pos-reports-tabs-wide">
        <button className={'pos-reports-tab' + (tab === 'register' ? ' active' : '')} onClick={() => setTab('register')}>
          <Banknote className="h-3.5 w-3.5 inline mr-1" /> {tx('Register')}
        </button>
        <button className={'pos-reports-tab' + (tab === 'history' ? ' active' : '')} onClick={() => setTab('history')}>
          <History className="h-3.5 w-3.5 inline mr-1" /> {tx('Session History')}
        </button>
        <button className={'pos-reports-tab' + (tab === 'reconciliation' ? ' active' : '')} onClick={() => setTab('reconciliation')}>
          <ClipboardList className="h-3.5 w-3.5 inline mr-1" /> {tx('Daily Reconciliation')}
        </button>
      </div>

      {/* Register selector */}
      {registers.length > 0 && (
        <div className="flex items-center gap-2">
          <Label className="text-sm whitespace-nowrap">{tx('Register:')}</Label>
          <select
            className="px-3 py-1.5 border border-slate-200 rounded-md text-sm font-semibold"
            value={registerId}
            onChange={(e) => setSelectedRegisterId(e.target.value)}
          >
            {registers.map((r) => (
              <option key={r.id} value={r.id}>{r.code} — {r.name}</option>
            ))}
          </select>
          {selectedRegister && (
            <span className="text-sm text-slate-500 ml-2">
              {tx('Register:')} {selectedRegister.name}
            </span>
          )}
        </div>
      )}

      {/* Tab content */}
      {tab === 'register' && (
        registerId ? (
          <RegisterView
            registerId={registerId}
            registerName={selectedRegister?.name}
            openSession={openSession as any}
            onSessionChange={() => refetchSession()}
          />
        ) : (
          <div className="rounded-lg border border-slate-200 bg-white p-8 text-center text-slate-500">
            <Banknote className="h-10 w-10 mx-auto mb-2 opacity-50" />
            <p className="font-semibold">{tx('No cash registers configured')}</p>
            <p className="text-sm mt-1">{tx('Ask a manager to create a cash register under Accounting.')}</p>
          </div>
        )
      )}

      {tab === 'history' && <SessionHistoryView registerId={registerId} registerName={selectedRegister?.name} />}
      {tab === 'reconciliation' && <ReconciliationView />}
    </div>
  );
};

/* ==========================================================================
   Register View — active session management
   ========================================================================== */

interface RegisterViewProps {
  registerId: string;
  registerName?: string;
  openSession: CashSession | null;
  onSessionChange: () => void;
}

const RegisterView: React.FC<RegisterViewProps> = ({ registerId, registerName, openSession, onSessionChange }) => {
  const thisSession = openSession && openSession.cashRegisterId === registerId ? openSession : null;
  const [showOpenShift, setShowOpenShift] = useState(false);
  const [showCloseShift, setShowCloseShift] = useState(false);
  const [showHandover, setShowHandover] = useState(false);
  const currentUserId = usePosAuthStore((s) => s.user?.userId);
  // The drawer's cash is usually carried to the bank after the Z-read, so the
  // last closed session still owns it. Until it is banked, its counted cash sits
  // on the drawer ledger and the next open is refused for being below it.
  const { data: recent, refetch: refetchRecent } = useSessionHistory(1, 1, registerId);
  const lastClosed = (recent?.data ?? []).find((s: SessionHistoryItem) => s.status === 'closed') ?? null;
  // Any open shift on this register, whoever runs it.
  const { data: registerSession, refetch: refetchRegisterSession } = useRegisterOpenSession(registerId);
  const someoneElsesShift = !thisSession && registerSession && registerSession.cashRegisterId === registerId ? registerSession : null;
  // A company whose tills keep no bank (POS Settings) sees this till's own drawers only: no list of accounts, no banking.
  const banking = useTillBanking();
  // ADR-S106: the drawers of a till that keeps more than one currency.
  const { data: book } = useSessionMovements((thisSession ?? someoneElsesShift)?.id);
  const drawers = book?.drawers ?? [];

  // Refresh when dialogs close
  const handleSessionChange = () => {
    setShowOpenShift(false);
    setShowCloseShift(false);
    setShowHandover(false);
    refetchRecent();
    refetchRegisterSession();
    onSessionChange();
  };

  return (
    <div className="space-y-4">
      {thisSession ? (
        <>
          {/* Active session banner */}
          <div className="pos-shift-banner">
            <span>
              <span className="pos-active-dot inline-block mr-2" />
              {tx('Session open since')} {dateTime(thisSession.openedAt)}
            </span>
            <span className="font-mono">
              {drawers.length > 0
                ? <>{tx('Opening balance')}: <span dir="ltr">{openingText(drawers)}</span></>
                : <>{tx('Float:')} {fmt(thisSession.openingFloat)}</>}
            </span>
          </div>

          {/* Actions */}
          <div className="flex gap-2 flex-wrap">
            {SHOW_CASH_MOVEMENTS && (<>
              <CashInOutButton sessionId={thisSession.id} onDone={onSessionChange} direction="pay_in" />
              <CashInOutButton sessionId={thisSession.id} onDone={onSessionChange} direction="pay_out" />
              <SafeAndBankButtons sessionId={thisSession.id} onDone={onSessionChange} />
            </>)}
            <NoSaleButton sessionId={thisSession.id} />
            {tillUserCan(PERMISSIONS.pos.closeSession) && (
              <Button variant="outline" className="border-indigo-300 text-indigo-700" onClick={() => setShowHandover(true)}>
                <ArrowLeftRight className="h-4 w-4 mr-1" /> {tx('Handover')}
              </Button>
            )}
            <Button variant="outline" className="border-rose-300 text-rose-700" onClick={() => setShowCloseShift(true)}>
              <LogOut className="h-4 w-4 mr-1" /> {tx('Close register')}
            </Button>
          </div>

          {drawers.length > 0 ? <DrawerCards drawers={drawers} /> : null}

          {/* Money buckets: every cash account + whether the POS can receive into it */}
          <PaymentAccountsPanel session={thisSession} registerId={registerId} accounts={banking === true} drawersShown={drawers.length > 0} />

          {/* Drawer audit trail */}
          <CashDrawerAudit sessionId={thisSession.id} />
        </>
      ) : someoneElsesShift ? (
        <>
          {/* A colleague's open shift is closable from here with the ordinary
              count — the server records who closed whose. Force-close stays for
              the blind-count route when the count cannot be trusted to the
              closer (it makes them the variance approver of record). */}
          <div className="flex flex-wrap gap-2">
            <Button variant="outline" className="border-rose-300 text-rose-700" onClick={() => setShowCloseShift(true)}>
              <LogOut className="h-4 w-4 mr-1" /> {tx('Close register')}
            </Button>
          </div>
          {drawers.length > 0 ? <DrawerCards drawers={drawers} /> : null}
          <PaymentAccountsPanel session={someoneElsesShift} registerId={registerId} accounts={banking === true} drawersShown={drawers.length > 0} />
          <ForceCloseCard session={someoneElsesShift} onDone={handleSessionChange} />
          <CashDrawerAudit sessionId={someoneElsesShift.id} />
        </>
      ) : (
        <>
          {/* No open session */}
          <div className="rounded-lg border border-slate-200 bg-white p-8 text-center text-slate-500">
            <Power className="h-10 w-10 mx-auto mb-2 opacity-50" />
            <p className="font-semibold">{tx('Register is closed')}</p>
            <p className="text-sm mt-1 mb-4">{tx('Open this register to start recording cash movements and sales.')}</p>
            <Button onClick={() => setShowOpenShift(true)} style={{ background: '#16a34a' }}>
              <Calculator className="h-4 w-4 mr-1" /> {tx('Open register')}
            </Button>
          </div>

          <RegisterDrawers registerId={registerId} registerName={registerName} always={banking === false} />

          {banking ? <BankClosedShiftCard registerId={registerId} lastClosed={lastClosed} onDone={handleSessionChange} /> : null}

          {/* Money buckets are worth seeing even with the register closed */}
          <PaymentAccountsPanel session={null} registerId={registerId} accounts={banking === true} />

          {/* Past sessions for this register */}
          <div>
            <h3 className="text-sm font-bold text-slate-600 uppercase tracking-wide mb-2">{tx('Past sessions')}</h3>
            <RegisterSessionList registerId={registerId} />
          </div>
        </>
      )}

      {/* Dialogs */}
      <OpenShiftDialog
        open={showOpenShift}
        onClose={() => setShowOpenShift(false)}
        onOpened={handleSessionChange}
        preselectedRegisterId={registerId}
      />
      <CloseShiftDialog
        open={showCloseShift}
        session={thisSession ?? someoneElsesShift}
        onClose={() => setShowCloseShift(false)}
        onClosed={handleSessionChange}
      />
      <HandoverDialog
        open={showHandover}
        session={thisSession}
        currentUserId={currentUserId}
        onClose={() => setShowHandover(false)}
        onDone={handleSessionChange}
      />
    </div>
  );
};

/* ==========================================================================
   Power icon (missing from lucide context)
   ========================================================================== */
const Power: React.FC<{ className?: string }> = ({ className }) => (
  <svg className={className} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
    <path d="M18.36 6.64a9 9 0 1 1-12.73 0" />
    <line x1="12" y1="2" x2="12" y2="12" />
  </svg>
);

/* ==========================================================================
   No sale: open the drawer without a sale (LP2b). Recorded as a drawer opening
   with reason no_sale on the caller's own open shift; loss prevention counts
   these per cashier. Kept through a lost response like every cash operation.
   ========================================================================== */

export const NoSaleButton: React.FC<{
  sessionId: string;
  /** R-series `retail.noSaleRequiresApproval`: a manager approves the opening first (sent as overrideById + PIN). */
  requestApproval?: () => Promise<{ managerId: string; pin?: string } | null>;
  onDone?: () => void;
  /** Controlled mode (the retail till's More dialog): no trigger button is rendered. */
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
}> = ({ sessionId, requestApproval, onDone, open: openProp, onOpenChange }) => {
  const [openState, setOpenState] = useState(false);
  const controlled = openProp !== undefined;
  const open = controlled ? openProp : openState;
  const setOpen = (o: boolean) => (controlled ? onOpenChange?.(o) : setOpenState(o));
  const [note, setNote] = useState('');
  const record = useRecordDrawerOpening();

  const close = () => { setNote(''); setOpen(false); };

  const handleSubmit = async () => {
    try {
      let approval: { managerId: string; pin?: string } | null = null;
      if (requestApproval) {
        approval = await requestApproval();
        if (!approval) { toast.error(tx('Manager approval cancelled — the drawer stays closed')); return; }
      }
      const trimmed = note.trim().slice(0, 500);
      await record.mutateAsync({
        sessionId, reason: 'no_sale', note: trimmed || undefined,
        ...(approval ? { overrideById: approval.managerId, overridePin: approval.pin } : {}),
      });
      toast.success(tx('Drawer opening recorded'));
      close();
      onDone?.();
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to record the drawer opening')));
    }
  };

  return (
    <>
      {controlled ? null : (
        <Button variant="outline" className="border-slate-300 text-slate-700" onClick={() => setOpen(true)}>
          <Banknote className="h-4 w-4 mr-1" /> {tx('No sale')}
        </Button>
      )}

      <Dialog open={open} onOpenChange={(o) => { if (!o && !record.isPending) close(); }}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2"><Banknote className="h-4 w-4 text-slate-600" /> {tx('No sale (open drawer)')}</DialogTitle>
            <DialogDescription>{tx('Every drawer opening without a sale is recorded against your shift.')}</DialogDescription>
          </DialogHeader>
          <div>
            <Label htmlFor="no-sale-note">{tx('Note (optional)')}</Label>
            <Input id="no-sale-note" value={note} maxLength={500} onChange={(e) => setNote(e.target.value)} placeholder={tx('e.g. Change for a customer')} autoFocus />
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={close} disabled={record.isPending}>{tx('Cancel')}</Button>
            <Button onClick={handleSubmit} disabled={record.isPending}>
              {record.isPending ? tx('Recording…') : tx('Open drawer')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
};

/* ==========================================================================
   Cash In / Cash Out Button + Dialog (shown while SHOW_CASH_MOVEMENTS is on;
   the API enforces cash_session:cash_out or manager approval for pay-outs)
   ========================================================================== */

/** Said when the dialog is drawn, in the language in use by then. */
const counterpartGroupLabel = (kind: CounterpartKind): string => ({
  expense: tx('Expenses'),
  safe: tx('Petty cash and safe'),
  bank: tx('Bank and mobile money'),
  owner: tx('Owner'),
  owed: tx('Loans and other money owed'),
}[kind]);

export const CashInOutButton: React.FC<{
  sessionId: string;
  onDone: () => void;
  direction: 'pay_in' | 'pay_out';
  /** Controlled mode (the retail till's More dialog): no trigger button is rendered. */
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
}> = ({ sessionId, onDone, direction, open: openProp, onOpenChange }) => {
  const [openState, setOpenState] = useState(false);
  const controlled = openProp !== undefined;
  const open = controlled ? openProp : openState;
  const setOpen = (o: boolean) => (controlled ? onOpenChange?.(o) : setOpenState(o));
  const isIn = direction === 'pay_in';
  const [amount, setAmount] = useState('');
  const [reason, setReason] = useState('');
  // W3: read only while the dialog is open: the accounts the server takes for this shift, and (ADR-S106) its drawers of
  // other currencies.
  const { data: dropTargets, isLoading: loadingAccounts } = useDropTargets(sessionId, open);
  const banking = useTillBanking();
  /** '' is the company's own drawer. */
  const [ccy, setCcy] = useState('');
  const [counterpartAccountId, setCounterpartAccountId] = useState('');
  // A drawer of another currency moves against a cash or bank account held in that currency, or against an account
  // that holds no money (an expense). Anything else is an exchange, which the server refuses here.
  const groups = useMemo(
    () => counterpartGroups(counterpartsOf(cashCounterparts(dropTargets), ccy, orgCur()), direction),
    [dropTargets, ccy, direction],
  );
  const record = useRecordMovement();
  const [asking, setAsking] = useState(false);

  const close = () => { setAmount(''); setReason(''); setCcy(''); setCounterpartAccountId(''); setAsking(false); setOpen(false); };

  const ready = (): boolean => {
    const problem = cashAmountProblem(amount) ?? (!counterpartAccountId
      ? (isIn ? tx('Choose where the money comes from') : tx('Choose where the money goes')) : !reason.trim() ? tx('Enter a reason') : null);
    if (problem) toast.error(problem);
    return !problem;
  };

  const save = async (approval?: { managerId: string; pin: string }) => {
    try {
      await record.mutateAsync({
        sessionId,
        movementType: direction,
        amount: Number(amount),
        currency: ccy || undefined,
        reason: reason.trim(),
        counterpartAccountId,
        approvedById: approval?.managerId, managerPin: approval?.pin,
      });
      toast.success(isIn ? tx('Cash in recorded') : tx('Cash out recorded'));
      close();
      onDone();
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to record movement')));
    }
  };

  // Cash leaves the drawer only with a manager other than the shift's cashier: their PIN is asked for once the rest is
  // filled in (it used to be an e-mail and a PIN typed on the same form).
  const submit = () => { if (ready()) { if (isIn) void save(); else setAsking(true); } };

  return (
    <>
      {controlled ? null : (
        <Button
          variant="outline"
          className={isIn ? 'border-emerald-300 text-emerald-700' : 'border-amber-300 text-amber-700'}
          onClick={() => setOpen(true)}
        >
          {isIn ? <Plus className="h-4 w-4 mr-1" /> : <Minus className="h-4 w-4 mr-1" />}
          {isIn ? tx('Cash In') : tx('Cash Out')}
        </Button>
      )}

      <Dialog open={open} onOpenChange={(o) => { if (!o && !record.isPending) close(); }}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2">
              {isIn ? <Plus className="h-4 w-4 text-emerald-600" /> : <Minus className="h-4 w-4 text-amber-600" />}
              {isIn ? tx('Cash In') : tx('Cash Out')}
            </DialogTitle>
            <DialogDescription>
              {isIn ? tx('Money put into the drawer that is not a sale. The shift\'s expected cash goes up by this amount.')
                : tx('Money taken out of the drawer. The shift\'s expected cash goes down by this amount. A manager approves it.')}
            </DialogDescription>
          </DialogHeader>

          <div className="space-y-3">
            <DrawerCurrencyChips currencies={dropTargets?.currencies} value={ccy} onChange={(c) => { setCcy(c); setCounterpartAccountId(''); }} />
            <div>
              <Label htmlFor="cash-move-amount">{tx('Amount (')}{ccy || orgCur()})</Label>
              <Input id="cash-move-amount" type="number" min={0} value={amount} onChange={(e) => setAmount(e.target.value)} placeholder="0"
                className="text-right font-mono" autoFocus />
            </div>
            {ccy ? (
              <p className="text-xs text-slate-500">
                {banking === false
                  ? tx('{{ccy}} cash moves to or from a safe held in {{ccy}}, or an account that holds no money.', { ccy })
                  : tx('{{ccy}} cash moves to or from a cash or bank account held in {{ccy}}, or an account that is not cash or bank.', { ccy })}
              </p>
            ) : null}
            <div>
              <Label htmlFor="cash-move-account">{isIn ? tx('Where does it come from?') : tx('Where does it go?')}</Label>
              {!loadingAccounts && groups.length === 0 ? (
                <p className="rounded-md border border-amber-200 bg-amber-50 p-2 text-sm text-amber-900">
                  {tx('No account is set up for this. Add one under Accounting → Cash & bank accounts.')}
                </p>
              ) : (
                <select id="cash-move-account" className="h-10 w-full rounded-md border border-slate-200 bg-white px-3 text-sm"
                  value={counterpartAccountId} disabled={loadingAccounts} onChange={(e) => setCounterpartAccountId(e.target.value)}>
                  <option value="">{loadingAccounts ? tx('Loading…') : tx('Choose…')}</option>
                  {groups.map((g) => (
                    <optgroup key={g.kind} label={g.kind === 'bank' && banking === false ? tx('Mobile money') : counterpartGroupLabel(g.kind)}>
                      {g.accounts.map((a) => <option key={a.id} value={a.id}>{a.name}</option>)}
                    </optgroup>
                  ))}
                </select>
              )}
            </div>
            <div>
              <Label htmlFor="cash-move-reason">{tx('Reason')}</Label>
              <Input id="cash-move-reason" value={reason} onChange={(e) => setReason(e.target.value)}
                placeholder={isIn ? tx('e.g. Added change money') : tx('e.g. Transport, cleaning, tea')}
                onKeyDown={(e) => { if (e.key === 'Enter') submit(); }} />
            </div>
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={close} disabled={record.isPending}>{tx('Cancel')}</Button>
            <Button onClick={submit} disabled={record.isPending} style={{ background: isIn ? '#16a34a' : '#d97706' }}>
              {record.isPending ? tx('Recording…') : isIn ? tx('Record Cash In') : tx('Record Cash Out')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
      <OverrideDialog open={asking} kind="cash_out" title={tx('Manager approval: cash out {{amount}}', { amount: `${ccy || orgCur()} ${Number(amount || 0).toLocaleString()}` })}
        onClose={() => setAsking(false)}
        onVerified={(result) => { setAsking(false); if (result) void save(result); }} />
    </>
  );
};

/* ==========================================================================
   Cash Drawer Audit Trail
   ========================================================================== */

/** Movements that take cash out of a drawer (ADR-S106 adds the change given from it). */
const takesCashOut = (type: string) => ['refund', 'pay_out', 'supplier_payment', 'change'].includes(type);

const CashDrawerAudit: React.FC<{ sessionId: string }> = ({ sessionId }) => {
  const [showAllMovements, setShowAllMovements] = useState(false);
  const { data, isLoading } = useSessionMovements(sessionId);

  if (isLoading) {
    return <div className="flex items-center gap-2 text-sm text-slate-500 p-4"><RefreshCw className="h-4 w-4 animate-spin" /> {tx('Loading audit trail…')}</div>;
  }
  if (!data) {
    return <div className="text-sm text-slate-500 p-4">{tx('No data')}</div>;
  }

  const { session, movements } = data;

  // ADR-S106: a till with drawers in several currencies lists what changed hands in each.
  if (data.drawers && data.transactions) {
    return (
      <div className="pos-report-card">
        <h3 className="mb-3 text-sm font-bold text-slate-700 uppercase tracking-wide">{tx('Transactions of this shift')} ({data.transactions.length})</h3>
        <CashBook drawers={data.drawers} transactions={data.transactions} openedAt={session.openedAt} closed={session.status !== 'open'} />
      </div>
    );
  }

  return (
    <div className="pos-report-card">
      <div className="flex items-center justify-between mb-3">
        <h3 className="text-sm font-bold text-slate-700 uppercase tracking-wide">{tx('Cash Drawer Audit Trail')}</h3>
        <Button size="sm" variant="outline" className="border-blue-300 text-blue-700" onClick={() => setShowAllMovements(true)}>
          <List className="h-3.5 w-3.5 mr-1" /> {tx('View all (')}{movements.length})
        </Button>
      </div>

      {/* Session summary */}
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3 mb-3 text-sm">
        <div><span className="text-slate-500">{tx('Float:')}</span> <span className="font-bold">{fmt(session.openingFloat)}</span></div>
        {session.closingExpected && <div><span className="text-slate-500">{tx('Expected:')}</span> <span className="font-bold">{fmt(session.closingExpected)}</span></div>}
        {session.closingCounted && <div><span className="text-slate-500">{tx('Counted:')}</span> <span className="font-bold">{fmt(session.closingCounted)}</span></div>}
        {session.closingDifference && (
          <div>
            <span className="text-slate-500">{tx('Variance:')}</span>
            <span className={'font-bold ' + (Number(session.closingDifference) >= 0 ? 'text-emerald-600' : 'text-rose-600')}>
              {fmt(session.closingDifference)}
            </span>
          </div>
        )}
      </div>

      {/* Movement table */}
      <div className="overflow-x-auto max-h-80 overflow-y-auto">
        <table className="w-full text-sm">
          <thead className="text-left text-slate-500 border-b border-slate-200 sticky top-0 bg-white">
            <tr>
              <th className="py-1.5 pr-2">{tx('Time')}</th>
              <th className="py-1.5 pr-2">{tx('Action')}</th>
              <th className="py-1.5 pr-2 text-right">{tx('Amount')}</th>
              <th className="py-1.5 pr-2 text-right">{tx('Balance')}</th>
              <th className="py-1.5 pr-2">{tx('Reason')}</th>
            </tr>
          </thead>
          <tbody>
            {/* Opening float row */}
            <tr className="border-b border-slate-100 text-slate-600">
              <td className="py-1.5 pr-2 font-mono">{session.openedAt ? dateAs(session.openedAt, { timeStyle: 'medium' }) : ''}</td>
              <td className="py-2.5 pr-2 flex items-center gap-2">
                <Calculator className="h-3 w-3" /> {tx('Opening Float')}
              </td>
              <td className="py-1.5 pr-2 text-right font-mono font-bold">{fmt(session.openingFloat)}</td>
              <td className="py-1.5 pr-2 text-right font-mono">{fmt(session.openingFloat)}</td>
              <td className="py-1.5 pr-2 text-slate-400">—</td>
            </tr>
            {movements.map((m: CashMovementItem) => {
              const isNegative = takesCashOut(m.movementType);
              return (
                <tr key={m.id} className="border-b border-slate-100">
                  <td className="py-1.5 pr-2 font-mono text-slate-500">{dateAs(m.createdAt, { timeStyle: 'medium' })}</td>
                  <td className="py-1.5 pr-2 flex items-center gap-1">
                    {movementIcon(m.movementType)}
                    <span>{typeLabel(m.movementType)}</span>
                    {m.paymentMethod && <span className="text-slate-400">({m.paymentMethod})</span>}
                  </td>
                  <td className={'py-1.5 pr-2 text-right font-mono font-bold ' + (isNegative ? 'text-rose-600' : 'text-emerald-700')}>
                    {m.amount == null ? '' : isNegative ? '-' : '+'}{fmt(m.amount)}
                  </td>
                  <td className="py-1.5 pr-2 text-right font-mono">{fmt(m.runningTotal)}</td>
                  <td className="py-1.5 pr-2 text-slate-500 max-w-[200px] truncate" title={m.reason ?? ''}>
                    {m.reason ?? '—'}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>

      <MovementsDialog
        open={showAllMovements}
        onClose={() => setShowAllMovements(false)}
        session={session}
        movements={movements}
      />
    </div>
  );
};

/** Pill colours of a shift's state: open, closed (counted, waiting for the review) and reconciled (final). */
const sessionStatusClass = (status: string) =>
  status === 'open' ? 'bg-emerald-100 text-emerald-800'
    : status === 'reconciled' ? 'bg-blue-100 text-blue-800'
      : 'bg-slate-100 text-slate-600';

/** What the cashier wrote about the difference, then the reviewer's note: in view where the manager decides. */
const VarianceReason: React.FC<{ text?: string | null }> = ({ text }) =>
  text ? <div className="mt-1 max-w-[180px] whitespace-normal text-xs text-slate-500">{text}</div> : null;

const openedWith = (c: ShiftCurrencyFigures) => c.openingFloat;
const expectedAtClose = (c: ShiftCurrencyFigures) => c.closingExpected;
const countedAtClose = (c: ShiftCurrencyFigures) => c.closingCounted;
const overOrShort = (c: ShiftCurrencyFigures) => c.closingDifference;

/* ==========================================================================
   Register Session List (past sessions for a register)
   ========================================================================== */

const RegisterSessionList: React.FC<{ registerId: string }> = ({ registerId }) => {
  const [page, setPage] = useState(1);
  const { data, isLoading } = useSessionHistory(page, 10, registerId);
  const updateVariance = useUpdateVariance();
  // A till with several currencies opens the transactions of a past shift from here (ADR-S106 section 20).
  const [viewingSessionId, setViewingSessionId] = useState<string | null>(null);
  const { data: viewed } = useSessionMovements(viewingSessionId ?? undefined);

  const handleApprove = async (sessionId: string, reason: string) => {
    try {
      const note = window.prompt(tx('Review note (why the variance is accepted)'), reason ? tx('Accepted: {{reason}}', { reason }) : '');
      if (note == null || !note.trim()) return;
      await updateVariance.mutateAsync({ sessionId, reason: note.trim(), status: 'approved' });
      toast.success(tx('Variance approved'));
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to update variance')));
    }
  };

  const handleReject = async (sessionId: string, _reason: string) => {
    try {
      const note = window.prompt(tx('Review note (why the variance is rejected and what happens next)'), '');
      if (note == null || !note.trim()) return;
      await updateVariance.mutateAsync({ sessionId, reason: note.trim(), status: 'rejected' });
      toast.success(tx('Variance rejected'));
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to update variance')));
    }
  };

  if (isLoading) return <div className="text-sm text-slate-500">{tx('Loading sessions…')}</div>;
  if (!data || data.data.length === 0) {
    return <div className="text-sm text-slate-400">{tx('No past sessions for this register.')}</div>;
  }

  return (
    <div className="pos-report-card">
      <div className="overflow-x-auto">
        <table className="w-full text-sm">
          <thead>
            <tr className="text-left border-b border-slate-200 text-slate-600">
              <th className="py-2 pr-3">{tx('Opened')}</th>
              <th className="py-2 pr-3">{tx('Closed')}</th>
              <th className="py-2 pr-3">{tx('Status')}</th>
              <th className="py-2 pr-3 text-right">{tx('Float')}</th>
              <th className="py-2 pr-3 text-right">{tx('Expected')}</th>
              <th className="py-2 pr-3 text-right">{tx('Counted')}</th>
              <th className="py-2 pr-3 text-right">{tx('Variance')}</th>
              <th className="py-2 pr-3">{tx('Variance Status')}</th>
              <th className="py-2 pr-3">{tx('Movements')}</th>
            </tr>
          </thead>
          <tbody>
            {data.data.map((s: SessionHistoryItem) => {
              const diff = Number(s.closingDifference ?? 0);
              const varStatus = s.varianceStatus;
              const needsApproval = varStatus === 'pending_review';
              return (
                <tr key={s.id} className="border-b border-slate-100">
                  <td className="py-2 pr-3 text-sm font-mono">{dateTime(s.openedAt)}</td>
                  <td className="py-2 pr-3 text-sm font-mono">{s.closedAt ? dateTime(s.closedAt) : '—'}</td>
                  <td className="py-2 pr-3">
                    <span className={'px-2 py-0.5 rounded-full text-sm font-bold ' + sessionStatusClass(s.status)}>
                      {s.status}
                    </span>
                  </td>
                  <td className="py-2 pr-3 text-right font-mono text-sm">{shiftFigure(s.currencies, openedWith, s.openingFloat)}</td>
                  <td className="py-2 pr-3 text-right font-mono text-sm">{shiftFigure(s.currencies, expectedAtClose, s.closingExpected) ?? '—'}</td>
                  <td className="py-2 pr-3 text-right font-mono text-sm">{shiftFigure(s.currencies, countedAtClose, s.closingCounted) ?? '—'}</td>
                  <td className={'py-2 pr-3 text-right font-mono text-sm font-bold ' + (diff >= 0 ? 'text-emerald-600' : 'text-rose-600')}>
                    {shiftFigure(s.currencies, overOrShort, s.closingDifference, true) ?? '—'}
                  </td>
                  <td className="py-2 pr-3 text-sm">
                    {needsApproval ? (
                      <div className="flex items-center gap-1">
                        <span className="px-1.5 py-0.5 rounded text-sm font-bold bg-amber-100 text-amber-800">{tx('Review')}</span>
                        <button
                          className="p-1 rounded hover:bg-emerald-100 text-emerald-600"
                          title={tx('Approve variance')}
                          onClick={() => handleApprove(s.id, s.varianceReason ?? '')}
                        >
                          <ThumbsUp className="h-3 w-3" />
                        </button>
                        <button
                          className="p-1 rounded hover:bg-rose-100 text-rose-600"
                          title={tx('Reject variance')}
                          onClick={() => handleReject(s.id, s.varianceReason ?? '')}
                        >
                          <ThumbsDown className="h-3 w-3" />
                        </button>
                      </div>
                    ) : varStatus === 'approved' ? (
                      <span className="px-1.5 py-0.5 rounded text-sm font-bold bg-emerald-100 text-emerald-800">{tx('Approved')}</span>
                    ) : varStatus === 'rejected' ? (
                      <span className="px-1.5 py-0.5 rounded text-sm font-bold bg-rose-100 text-rose-800">{tx('Rejected')}</span>
                    ) : (
                      <span className="text-slate-400">—</span>
                    )}
                    <VarianceReason text={s.varianceReason} />
                  </td>
                  <td className="py-2 pr-3 text-sm">
                    {s.currencies?.length ? (
                      <button type="button" className="inline-flex items-center gap-1.5 whitespace-nowrap rounded px-1.5 py-1 font-semibold text-blue-700 hover:bg-blue-50"
                        onClick={() => setViewingSessionId(s.id)}>
                        <Eye className="h-3.5 w-3.5" /> {tx('View transactions')}
                      </button>
                    ) : s.movementCount}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {data.totalPages > 1 && (
        <div className="flex justify-center gap-2 mt-3">
          <Button variant="outline" size="sm" disabled={page <= 1} onClick={() => setPage(p => p - 1)}>{tx('Previous')}</Button>
          <span className="text-sm text-slate-500 self-center">{tx('Page')} {page} {tx('of')} {data.totalPages}</span>
          <Button variant="outline" size="sm" disabled={page >= data.totalPages} onClick={() => setPage(p => p + 1)}>{tx('Next')}</Button>
        </div>
      )}
      {viewed?.drawers && viewingSessionId ? <CashBookDialog book={viewed} onClose={() => setViewingSessionId(null)} /> : null}
    </div>
  );
};

/* ==========================================================================
   Session History View (full page)
   ========================================================================== */

const SessionHistoryView: React.FC<{ registerId: string; registerName?: string }> = ({ registerId, registerName }) => {
  const [page, setPage] = useState(1);
  const { data, isLoading } = useSessionHistory(page, 20, registerId);
  const updateVariance = useUpdateVariance();
  const reconcileSession = useReconcileSession();
  const canReconcile = useAuthStore((st) => st.hasPermission(PERMISSIONS.cashSession.reconcile));
  const banking = useTillBanking();
  const [viewingSessionId, setViewingSessionId] = useState<string | null>(null);
  const { data: viewMovements } = useSessionMovements(viewingSessionId ?? undefined);

  const handleApprove = async (sessionId: string, reason: string) => {
    try {
      const note = window.prompt(tx('Review note (why the variance is accepted)'), reason ? tx('Accepted: {{reason}}', { reason }) : '');
      if (note == null || !note.trim()) return;
      await updateVariance.mutateAsync({ sessionId, reason: note.trim(), status: 'approved' });
      toast.success(tx('Variance approved'));
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to update variance')));
    }
  };

  const handleReject = async (sessionId: string, _reason: string) => {
    try {
      const note = window.prompt(tx('Review note (why the variance is rejected and what happens next)'), '');
      if (note == null || !note.trim()) return;
      await updateVariance.mutateAsync({ sessionId, reason: note.trim(), status: 'rejected' });
      toast.success(tx('Variance rejected'));
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to update variance')));
    }
  };

  // Wave D9: the review that makes a closed shift final. A period cannot be closed while a shift up to its end
  // is still only closed. The server refuses a variance that was not reviewed, and the shift's own cashier unless the
  // company switched off "Till shift reconciliation" under Approval controls → Separation of duties (Wave D13, for a
  // company with one user).
  const handleReconcile = async (sessionId: string) => {
    const note = window.prompt(
      banking === false ? tx('Reconcile this shift? It becomes final. Note (optional):')
        : tx('Reconcile this shift? It becomes final: bank its cash first. Note (optional):'),
      '',
    );
    if (note == null) return;
    try {
      await reconcileSession.mutateAsync({ sessionId, notes: note.trim() || undefined });
      toast.success(tx('Shift reconciled'));
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to reconcile the shift')));
    }
  };

  return (
    <div className="space-y-4">
      <div className="pos-report-card">
        <h3>{tx('All Sessions')}{registerName ? ` — ${registerName}` : ''}</h3>
        {isLoading ? (
          <div className="text-sm text-slate-500">{tx('Loading…')}</div>
        ) : !data || data.data.length === 0 ? (
          <div className="text-sm text-slate-400 py-4 text-center">{tx('No sessions found.')}</div>
        ) : (
          <>
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <thead>
                  <tr className="text-left border-b border-slate-200 text-slate-600">
                    <th className="py-2 pr-3">{tx('Cashier')}</th>
                    <th className="py-2 pr-3">{tx('Opened')}</th>
                    <th className="py-2 pr-3">{tx('Closed')}</th>
                    <th className="py-2 pr-3">{tx('Status')}</th>
                    <th className="py-2 pr-3 text-right">{tx('Float')}</th>
                    <th className="py-2 pr-3 text-right">{tx('Expected')}</th>
                    <th className="py-2 pr-3 text-right">{tx('Counted')}</th>
                    <th className="py-2 pr-3 text-right">{tx('Variance')}</th>
                    <th className="py-2 pr-3">{tx('Review')}</th>
                    <th className="py-2 pr-3">{tx('Notes')}</th>
                    <th className="sticky right-0 bg-card py-2 pl-3">{tx('Actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {data.data.map((s: SessionHistoryItem) => {
                    const diff = Number(s.closingDifference ?? 0);
                    const varStatus = s.varianceStatus;
                    const needsApproval = varStatus === 'pending_review';
                    return (
                      <tr key={s.id} className="border-b border-slate-100">
                        <td className="py-2 pr-3 text-sm font-semibold">{s.cashierName ?? '—'}</td>
                        <td className="py-2 pr-3 text-sm font-mono">{dateTime(s.openedAt)}</td>
                        <td className="py-2 pr-3 text-sm font-mono">{s.closedAt ? dateTime(s.closedAt) : '—'}</td>
                        <td className="py-2 pr-3">
                          <span className={'px-2 py-0.5 rounded-full text-sm font-bold ' + sessionStatusClass(s.status)}>
                            {s.status}
                          </span>
                        </td>
                        <td className="py-2 pr-3 text-right font-mono text-sm">{shiftFigure(s.currencies, openedWith, s.openingFloat)}</td>
                        <td className="py-2 pr-3 text-right font-mono text-sm">{shiftFigure(s.currencies, expectedAtClose, s.closingExpected) ?? '—'}</td>
                        <td className="py-2 pr-3 text-right font-mono text-sm">{shiftFigure(s.currencies, countedAtClose, s.closingCounted) ?? '—'}</td>
                        <td className={'py-2 pr-3 text-right font-mono text-sm font-bold ' + (diff >= 0 ? 'text-emerald-600' : 'text-rose-600')}>
                          {shiftFigure(s.currencies, overOrShort, s.closingDifference, true) ?? '—'}
                        </td>
                        <td className="py-2 pr-3 text-sm">
                          {needsApproval ? (
                            <div className="flex items-center gap-1">
                              <span className="px-1.5 py-0.5 rounded text-sm font-bold bg-amber-100 text-amber-800">{tx('Review')}</span>
                              <button className="p-1 rounded hover:bg-emerald-100 text-emerald-600" title={tx('Approve')} onClick={() => handleApprove(s.id, s.varianceReason ?? '')}>
                                <ThumbsUp className="h-3 w-3" />
                              </button>
                              <button className="p-1 rounded hover:bg-rose-100 text-rose-600" title={tx('Reject')} onClick={() => handleReject(s.id, s.varianceReason ?? '')}>
                                <ThumbsDown className="h-3 w-3" />
                              </button>
                            </div>
                          ) : varStatus === 'approved' ? (
                            <span className="px-1.5 py-0.5 rounded text-sm font-bold bg-emerald-100 text-emerald-800">{tx('Approved')}</span>
                          ) : varStatus === 'rejected' ? (
                            <span className="px-1.5 py-0.5 rounded text-sm font-bold bg-rose-100 text-rose-800">{tx('Rejected')}</span>
                          ) : (
                            <span className="text-slate-400">—</span>
                          )}
                          <VarianceReason text={s.varianceReason} />
                        </td>
                        <td className="py-2 pr-3 text-sm text-slate-500 max-w-[150px] truncate" title={s.notes || undefined}>{s.notes || '—'}</td>
                        <td className="sticky right-0 whitespace-nowrap bg-card py-2 pl-3">
                          <button className="p-1 rounded hover:bg-blue-100 text-blue-600" title={tx('View transactions')} onClick={() => setViewingSessionId(s.id)}>
                            <Eye className="h-3.5 w-3.5" />
                          </button>
                          {canReconcile && s.status === 'closed' && (
                            <button
                              className="ml-1 inline-flex items-center gap-1 rounded border border-blue-200 px-1.5 py-0.5 text-xs font-semibold text-blue-700 hover:bg-blue-50 disabled:opacity-50"
                              title={tx('Mark this closed shift reconciled')}
                              disabled={reconcileSession.isPending}
                              onClick={() => handleReconcile(s.id)}
                            >
                              <CheckCheck className="h-3.5 w-3.5" /> {tx('Reconcile')}
                            </button>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            {data.totalPages > 1 && (
              <div className="flex justify-center gap-2 mt-3">
                <Button variant="outline" size="sm" disabled={page <= 1} onClick={() => setPage(p => p - 1)}>{tx('Previous')}</Button>
                <span className="text-sm text-slate-500 self-center">{tx('Page')} {page} {tx('of')} {data.totalPages}</span>
                <Button variant="outline" size="sm" disabled={page >= data.totalPages} onClick={() => setPage(p => p + 1)}>{tx('Next')}</Button>
              </div>
            )}
            {viewMovements?.drawers && viewingSessionId ? (
              <CashBookDialog book={viewMovements} onClose={() => setViewingSessionId(null)} />
            ) : viewMovements && viewingSessionId && (
              <MovementsDialog
                open={true}
                onClose={() => setViewingSessionId(null)}
                session={viewMovements.session}
                movements={viewMovements.movements}
              />
            )}
          </>
        )}
      </div>
    </div>
  );
};

/* ==========================================================================
   Daily Reconciliation View
   ========================================================================== */

/** A figure of the day's shift, with a line per currency for a till that keeps several. */
const ofDay = (s: DailyReconciliationRow, key: Exclude<keyof DayCurrencyFigures, 'currency' | 'decimals'>, signed = false) =>
  shiftFigure(s.currencies, (c) => c[key], s[key], signed) ?? fmt(s[key]);

const ReconciliationView: React.FC = () => {
  const [date, setDate] = useState(() => tillDay());
  const { data, isLoading, refetch } = useDailyReconciliation(date);
  const reconcileDay = useReconcileDay();
  const canReconcile = useAuthStore((st) => st.hasPermission(PERMISSIONS.cashSession.reconcile));
  const banking = useTillBanking();
  const [dayResult, setDayResult] = useState<ReconcileDayResult | null>(null);

  const t = data?.totals;
  const cash = useMemo(() => dayCash(data?.sessions ?? []), [data]);
  /** ADR-S106: the same in each other currency of the tills. */
  const others = useMemo(() => dayCurrencies(data?.sessions ?? []), [data]);
  /** Not in a company without a bank, unless something was banked on that day after all: the figures have to add up. */
  const showBanked = banking !== false
    || (data?.sessions ?? []).some((s: DailyReconciliationRow) => [s, ...(s.currencies ?? [])].some((c) => Number(c.bankedAmount ?? 0) !== 0));

  // Wave D9: reconcile every closed shift opened on this day in one step; the answer names the shifts left out.
  const handleReconcileDay = async () => {
    if (!window.confirm(banking === false ? tx('Reconcile every closed shift of this day? Reconciled shifts are final.')
      : tx('Reconcile every closed shift of this day? Reconciled shifts are final: bank their cash first.'))) return;
    try {
      const result = await reconcileDay.mutateAsync(date);
      setDayResult(result);
      toast.success(tx('{{n}} shift(s) reconciled, {{s}} left out', { n: result.reconciledCount, s: result.skippedCount }));
      refetch();
    } catch (e: any) {
      toast.error(apiErrorMessage(e, tx('Failed to reconcile the day')));
    }
  };

  return (
    <div className="space-y-4">
      <div className="flex items-end gap-2">
        <div>
          <Label>{tx('Date')}</Label>
          <Input type="date" value={date} onChange={(e) => { setDate(e.target.value); setDayResult(null); }} />
        </div>
        <Button variant="outline" size="sm" onClick={() => refetch()}>
          <RefreshCw className="h-4 w-4 mr-1" /> {tx('Refresh')}
        </Button>
        {canReconcile && (
          <Button size="sm" disabled={reconcileDay.isPending || !data || data.sessionCount === 0} onClick={handleReconcileDay}>
            <CheckCheck className="h-4 w-4 mr-1" /> {tx("Reconcile the day's closed shifts")}
          </Button>
        )}
      </div>
      {dayResult && dayResult.skippedCount > 0 && (
        <div className="rounded-lg border border-amber-200 bg-amber-50 p-3 text-sm text-amber-900">
          <p className="font-semibold">{tx('Shifts left out')}</p>
          <ul className="mt-1 list-disc pl-5">
            {dayResult.skipped.map((k) => {
              const shift = data?.sessions.find((x: any) => x.sessionId === k.sessionId);
              return (
                <li key={k.sessionId}>{shift?.cashRegisterName ? `${shift.cashRegisterName}: ` : ''}{k.reason}</li>
              );
            })}
          </ul>
        </div>
      )}

      {isLoading ? (
              <div className="text-slate-500 p-4">{tx('Loading reconciliation…')}</div>
            ) : !data ? (
              <div className="rounded-lg border border-slate-200 bg-white p-8 text-center text-slate-500">
                <ClipboardList className="h-10 w-10 mx-auto mb-2 opacity-50" />
                <p className="font-semibold">{tx('No data for')} {date}</p>
              </div>
            ) : (
              <>
                {/* W2b: what card and mobile money is still with the provider, and where to settle it. Nothing to settle
                    in a company without a bank. */}
                {banking ? <UnsettledTenderNotice /> : null}
                {/* Summary cards */}
                <div className="pos-report-grid">
                  <ReportCard title={tx('Opening float')} value={shiftFigure(others, (c) => c.opening, cash.opening) ?? fmt(cash.opening)}
                    sub={tx('{{tills}} till(s), {{shifts}} shift(s): each till as its first shift began', { tills: cash.tills, shifts: data.sessionCount })} />
                  <ReportCard title={tx('Cash sales')} value={shiftFigure(others, (c) => c.sales, t!.salesTotal) ?? fmt(t!.salesTotal)} />
                  <ReportCard title={tx('Expected cash')} value={shiftFigure(others, (c) => c.expected, cash.expected) ?? fmt(cash.expected)}
                    sub={tx('each till at the end of its last shift')} accent />
                </div>

          {/* Session breakdown */}
          {data.sessions.length > 0 && (
            <div className="pos-report-card">
              <h3>{tx('Session breakdown')}</h3>
              <div className="overflow-x-auto">
                <table className="w-full text-sm">
                  <thead>
                    <tr className="text-left border-b border-slate-200 text-slate-600">
                      <th className="py-2 pr-3">{tx('Register')}</th>
                      <th className="py-2 pr-3">{tx('Cashier')}</th>
                      <th className="py-2 pr-3">{tx('Float')}</th>
                      <th className="py-2 pr-3 text-right">{tx('Sales')}</th>
                      <th className="py-2 pr-3 text-right">{tx('Pay In')}</th>
                      <th className="py-2 pr-3 text-right">{tx('Pay Out')}</th>
                      <th className="py-2 pr-3 text-right">{tx('Refunds')}</th>
                      {showBanked ? <th className="py-2 pr-3 text-right">{tx('Banked')}</th> : null}
                      <th className="py-2 pr-3 text-right">{tx('Expected')}</th>
                      <th className="py-2 pr-3 text-right">{tx('Actual')}</th>
                      <th className="py-2 pr-3 text-right">{tx('Variance')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.sessions.map((s: any) => {
                      const v = Number(s.variance ?? 0);
                      return (
                        <tr key={s.sessionId} className="border-b border-slate-100">
                          <td className="py-2 pr-3 font-semibold text-sm">{s.cashRegisterName}</td>
                          <td className="py-2 pr-3 text-sm">
                            {s.cashierName}
                            <div className="whitespace-nowrap text-xs text-slate-500">
                              {timeOfDay(s.openedAt)} – {s.closedAt ? timeOfDay(s.closedAt) : tx('open')}
                            </div>
                          </td>
                          <td className="py-2 pr-3 font-mono text-sm">{ofDay(s, 'openingFloat')}</td>
                          <td className="py-2 pr-3 text-right font-mono text-sm">{ofDay(s, 'salesTotal')}</td>
                          <td className="py-2 pr-3 text-right font-mono text-sm">{ofDay(s, 'payInsTotal')}</td>
                          <td className="py-2 pr-3 text-right font-mono text-sm">{ofDay(s, 'payOutsTotal')}</td>
                          <td className="py-2 pr-3 text-right font-mono text-sm">{ofDay(s, 'refundsTotal')}</td>
                          {showBanked ? <td className="py-2 pr-3 text-right font-mono text-sm">{ofDay(s, 'bankedAmount')}</td> : null}
                          <td className="py-2 pr-3 text-right font-mono text-sm">{ofDay(s, 'expectedCash')}</td>
                          <td className="py-2 pr-3 text-right font-mono text-sm">{s.actualCash ? ofDay(s, 'actualCash') : '—'}</td>
                          <td className={'py-2 pr-3 text-right font-mono text-sm font-bold ' + (v >= 0 ? 'text-emerald-600' : 'text-rose-600')}>
                            {s.variance ? ofDay(s, 'variance', true) : '—'}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </>
      )}
    </div>
  );
};

/* ==========================================================================
   Movements Dialog — read-only full list of cash movements
   ========================================================================== */

const MovementsDialog: React.FC<{
  open: boolean;
  onClose: () => void;
  session: CashSession | SessionDetail | null;
  movements: CashMovementItem[];
}> = ({ open, onClose, session, movements }) => {
  if (!open) return null;
  if (!session) return null;

  const rows = [
    {
      id: 'opening',
      time: session.openedAt ? dateAs(session.openedAt, { timeStyle: 'medium' }) : '',
      movementType: '',
      type: 'Opening Float',
      method: '',
      amount: session.openingFloat,
      runningTotal: session.openingFloat,
      reason: '',
      isOpening: true,
      isNegative: false,
    },
    ...movements.map((m) => ({
      id: m.id,
      time: dateAs(m.createdAt, { timeStyle: 'medium' }),
      movementType: m.movementType,
      type: typeLabel(m.movementType),
      method: m.paymentMethod || '',
      amount: m.amount,
      runningTotal: m.runningTotal,
      reason: m.reason ?? '',
      isOpening: false,
      isNegative: takesCashOut(m.movementType),
    })),
  ];

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40" onClick={onClose}>
      <div className="bg-white rounded-xl shadow-2xl w-full max-w-3xl max-h-[85vh] flex flex-col overflow-hidden" onClick={(e) => e.stopPropagation()}>
        <div className="bg-[#3b82f6] text-white px-6 py-4 shrink-0">
          <div className="flex items-center justify-between">
            <div>
              <h2 className="text-base font-semibold">{tx('Cash Movements')}</h2>
              <p className="text-white/75 text-sm mt-0.5">
                {tx('Session opened')} {session.openedAt ? dateTime(session.openedAt) : '—'} · {rows.length} {tx('entries')}
              </p>
            </div>
            <button onClick={onClose}><X className="h-5 w-5 text-white/80 hover:text-white" /></button>
          </div>
        </div>

        <div className="flex-1 overflow-y-auto px-6 py-4">
          <table className="w-full text-sm">
            <thead className="text-left text-slate-500 border-b border-slate-200 sticky top-0 bg-white">
              <tr>
                <th className="py-2 pr-3 font-medium">{tx('Time')}</th>
                <th className="py-2 pr-3 font-medium">{tx('Action')}</th>
                <th className="py-2 pr-3 text-right font-medium">{tx('Amount')}</th>
                <th className="py-2 pr-3 text-right font-medium">{tx('Balance')}</th>
                <th className="py-2 pr-3 font-medium">{tx('Reason')}</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id} className={`border-b border-slate-100 ${r.isOpening ? 'text-slate-600 bg-slate-50/50' : ''}`}>
                  <td className="py-2.5 pr-3 font-mono text-sm">{r.time}</td>
                  <td className="py-2.5 pr-3 flex items-center gap-1.5">
                    {r.isOpening ? <Calculator className="h-3.5 w-3.5 text-slate-400" /> : movementIcon((r as any).movementType)}
                    <span className="font-medium">{r.type}</span>
                    {r.method && <span className="text-sm text-slate-400">({r.method})</span>}
                  </td>
                  <td className={'py-2.5 pr-3 text-right font-mono font-bold ' + (r.isNegative && !r.isOpening ? 'text-rose-600' : r.isOpening ? 'text-slate-700' : 'text-emerald-700')}>
                    {r.isOpening || r.amount == null ? '' : r.isNegative ? '-' : '+'}{fmt(r.amount)}
                  </td>
                  <td className="py-2.5 pr-3 text-right font-mono">{fmt(r.runningTotal)}</td>
                  <td className="py-2.5 pr-3 text-sm text-slate-500 max-w-[220px] truncate" title={r.reason}>{r.reason || '—'}</td>
                </tr>
              ))}
              {rows.length === 0 && (
                <tr>
                  <td colSpan={5} className="py-8 text-center text-sm text-slate-400">{tx('No movements recorded yet')}</td>
                </tr>
              )}
            </tbody>
          </table>
        </div>

        <div className="px-6 py-3 border-t border-slate-200 bg-slate-50 flex justify-end gap-2 shrink-0">
          <Button variant="outline" onClick={onClose} className="rounded-lg border-gray-300 hover:bg-gray-100">{tx('Close')}</Button>
        </div>
      </div>
    </div>
  );
};

/* ==========================================================================
   Shared ReportCard
   ========================================================================== */

const ReportCard: React.FC<{ title: string; value: React.ReactNode; sub?: string; accent?: boolean }> = ({ title, value, sub, accent }) => (
  <div className="pos-report-card">
    <h3>{title}</h3>
    <div className={'big ' + (accent ? 'text-emerald-600' : '')}>{value}</div>
    {sub && <p className="text-sm text-slate-500 mt-1">{sub}</p>}
  </div>
);

export default CashRegistersPage;
