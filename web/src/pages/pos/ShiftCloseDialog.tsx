/**
 * Shift-close dialog — a three-step walk-through: Check → Count → Confirm.
 *
 * The closing amounts are visible from the first step: the expected drawer cash
 * and every wallet/bank account figure are shown up front, so the cashier knows
 * what the shift should finish with before sealing it. The count is therefore a
 * verification against a known target rather than a blind guess; the drawer
 * difference is still only revealed once the count is committed. POS Settings →
 * "Blind session closing" turns that disclosure off: the expected figures, and
 * the takings they can be worked out from, disappear until the shift is closed;
 * the closing summary then states the difference. What changed is
 * everything around that rule — readiness problems are explained in plain
 * language before the count starts, the numpad shows its own arithmetic, and
 * every server refusal is translated into a sentence that says what to do next
 * instead of echoing an API message.
 *
 * Provider balances are never RE-typed from scratch: the POS already knows what
 * it took into each wallet/bank account, so the confirm step shows opening,
 * received, refunds and the expected figure for every account. Confirming the
 * balance the provider actually shows is optional per account — blank means
 * "not checked", exactly as at shift open — and only then is a variance claimed.
 */
import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { counterShop, resolveCapabilities } from '@/features/pos/capabilities';
import {
  PowerOff, AlertTriangle, Check, ShieldCheck, Calculator, RefreshCw,
  CircleCheck, Info, ArrowLeft, ArrowRight, ChevronDown, Loader2, Trash2, Printer, CloudUpload,
} from 'lucide-react';
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter,
} from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import { tillUserCan, useCloseShift } from './api';
import { TipsPayoutPanel } from './TipsPayoutPanel';
import {
  buildClosingStatementHtml, buildClosingStatementText, statementCurrencies, type ClosingStatementInput,
} from './closing-statement';
import { api, serverUnreachable } from '@/lib/api';
import { OfflineShiftCloseDialog } from './OfflineShiftCloseDialog';
import {
  useSessionReconciliation, closeBlockers, blockerCount, closingBalances, tenderAccountRows, visibleCash } from '@/features/pos/session-reconciliation';
import { finishPrint, type PrintAnswer } from '@/features/pos/print-ticket';
import {
  blockingOperationsForSession, replaySale, retryAndSyncFailed, discardFailed,
  type QueuedSale, type FailedSale,
} from '@/features/pos/offline-queue';
import { tellOutcome, waitingAmount, waitingLabel } from '@/features/pos/waiting-sale';
import { shiftTrackedAccounts, usePosPaymentMethods } from '@/features/pos/payment-accounts';
import { usePosSettings, useTillBanking, useTillStaff } from '@/features/pos/api';
import type { CashSession } from './types';
import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import { currencyDecimals, dateAs } from '@/lib/format';
import { localDay, localDayOf } from '@/lib/dates';

import { orgCur, cashDenominations, denominationTotal } from '@/features/pos/currency';
import { COUNT_SWITCH, CurrencyCard, CurrencyDrawerCounts } from './CurrencyDrawerCounts';
import {
  cashDifferences, closingCounts, countedOf, differenceKind, drawerDifference, drawersOfShift, EMPTY_DRAWER_COUNTS,
  type DrawerCountState,
} from '@/features/pos/currency-drawers';
import { ccyAmount, faces } from '@/features/pos/till-currency';
import { useTillCurrencies } from '@/features/pos/till-currency-api';
import { perCurrency } from '@/features/pos/till-cash-book';
import { PerCurrency } from './cash/TillCashBook';
const fmt = (n: number | string | null | undefined) => ccyAmount(Number(n || 0), orgCur(), currencyDecimals(orgCur()));
const plain = (n: number | string | null | undefined) => Number(n || 0).toLocaleString();


/** Screen-only height bounds for the closing-summary paper (px). */
const PAPER_MIN_H = 320;
const PAPER_MAX_H = 660;

type Step = 'check' | 'count' | 'confirm' | 'done';

const STEPS: { key: Step; label: string }[] = [
  { key: 'check', label: tx('Check') },
  { key: 'count', label: tx('Count') },
  { key: 'confirm', label: tx('Confirm') },
];

interface Props {
  open: boolean;
  session: CashSession | null;
  onClose: () => void;
  onClosed: () => void;
}

/* ----------------------------------------------------------------- notices */

type Tone = 'ok' | 'warn' | 'error' | 'info';

const TONES: Record<Tone, { box: string; icon: string }> = {
  ok: { box: 'border-emerald-200 bg-emerald-50 text-emerald-900', icon: 'text-emerald-600' },
  warn: { box: 'border-amber-200 bg-amber-50 text-amber-900', icon: 'text-amber-600' },
  error: { box: 'border-rose-200 bg-rose-50 text-rose-900', icon: 'text-rose-600' },
  info: { box: 'border-slate-200 bg-slate-50 text-slate-700', icon: 'text-slate-500' },
};

const Notice: React.FC<{ tone: Tone; title: string; children?: React.ReactNode }> = ({ tone, title, children }) => {
  const t = TONES[tone];
  const Icon = tone === 'ok' ? CircleCheck : tone === 'info' ? Info : AlertTriangle;
  return (
    <div className={`rounded-lg border px-3 py-2.5 text-sm ${t.box}`}>
      <p className="flex items-center gap-2 font-bold">
        <Icon className={`h-4 w-4 shrink-0 ${t.icon}`} /> {title}
      </p>
      {children ? <div className="mt-1 space-y-1 pl-6 text-[13px] leading-snug">{children}</div> : null}
    </div>
  );
};

/** The box around the reason: every drawer that is off is short, every one is over, or some are each. */
const DIFFERENCE_BOX = {
  shortage: 'border-rose-300 bg-rose-50 text-rose-900',
  overage: 'border-blue-300 bg-blue-50 text-blue-900',
  mixed: 'border-amber-300 bg-amber-50 text-amber-900',
} as const;

/* ------------------------------------------------- device-queue resolution */

/** One stuck payment with its resolve actions, rendered inside the check step. */
const DeviceOpRow: React.FC<{
  op: QueuedSale | FailedSale;
  busy: boolean;
  confirmingDiscard: boolean;
  onStartDiscard: () => void;
  onCancelDiscard: () => void;
  onSync: () => void;
  onRetry: () => void;
  onDiscard: () => void;
}> = ({ op, busy, confirmingDiscard, onStartDiscard, onCancelDiscard, onSync, onRetry, onDiscard }) => {
  const failed = !!(op as FailedSale).failedAt;
  const amount = waitingAmount(op);
  return (
    <li className="rounded border border-amber-200 bg-white/70 px-2.5 py-2">
      <div className="flex items-center justify-between gap-2">
        <span className="font-semibold">
          {waitingLabel(op)}
          {amount != null ? ` · ${orgCur()} ${Number(amount).toLocaleString()}` : ''}
        </span>
        <span className="text-[11px] text-slate-500">{dateAs(op.createdAt, { timeStyle: 'medium' })}</span>
      </div>
      {failed ? (
        <p className="mt-0.5 text-[12px] text-rose-700 break-words">
          {(op as FailedSale).httpStatus ? tx('HTTP {{httpStatus}} — ', { httpStatus: (op as FailedSale).httpStatus }) : ''}
          {(op as FailedSale).rejection?.message || (op as FailedSale).lastError || tx('Rejected by the server')}
        </p>
      ) : op.lastError ? (
        <p className="mt-0.5 text-[12px] text-slate-600 break-words">{op.lastError}</p>
      ) : null}
      <div className="mt-1.5 flex justify-end gap-2">
        {failed ? (
          <>
            {confirmingDiscard ? (
              <>
                <button
                  type="button"
                  disabled={busy}
                  onClick={onDiscard}
                  className="inline-flex items-center gap-1 rounded-md bg-rose-600 px-2 py-1 text-[11px] font-semibold text-white hover:bg-rose-500 disabled:opacity-50"
                >
                  <Trash2 className="h-3 w-3" /> {tx('Discard forever')}
                </button>
                <button
                  type="button"
                  onClick={onCancelDiscard}
                  className="rounded-md border border-slate-300 px-2 py-1 text-[11px] font-semibold text-slate-600 hover:bg-slate-50"
                >
                  {tx('Keep')}
                </button>
              </>
            ) : (
              <>
                <button
                  type="button"
                  disabled={busy}
                  onClick={onRetry}
                  className="inline-flex items-center gap-1 rounded-md border border-emerald-300 bg-emerald-50 px-2 py-1 text-[11px] font-semibold text-emerald-700 hover:bg-emerald-100 disabled:opacity-50"
                >
                  <RefreshCw className="h-3 w-3" /> {tx('Retry sync')}
                </button>
                <button
                  type="button"
                  disabled={busy}
                  onClick={onStartDiscard}
                  className="rounded-md border border-rose-300 px-2 py-1 text-[11px] font-semibold text-rose-700 hover:bg-rose-50 disabled:opacity-50"
                >
                  {tx('Discard…')}
                </button>
              </>
            )}
          </>
        ) : (
          <button
            type="button"
            disabled={busy}
            onClick={onSync}
            className="inline-flex items-center gap-1 rounded-md border border-slate-300 bg-white px-2 py-1 text-[11px] font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-50"
          >
            {busy ? <Loader2 className="h-3 w-3 animate-spin" /> : <CloudUpload className="h-3 w-3" />}
            {tx('Sync now')}
          </button>
        )}
      </div>
    </li>
  );
};

/* --------------------------------------------------- server-error decoding */

interface Decoded {
  tone: Tone;
  title: string;
  detail: string;
  /** Step to send the cashier back to so they can actually fix it. */
  goTo?: Step;
  revealManager?: boolean;
  focusReason?: boolean;
}

/**
 * The API speaks in constraints; a cashier at 11pm needs a next action. Every
 * branch here names the thing to do, not the rule that was broken.
 */
export function decodeError(body: unknown): Decoded {
  const data = (body && typeof body === 'object' ? body : { message: body }) as {
    code?: string; message?: string | string[]; openOrderCount?: number;
    accounts?: Array<{ name?: string; expected?: string | null; observed?: string; difference?: string | null }>;
  };
  const msg = (Array.isArray(data.message) ? data.message.join('; ') : data.message) || tx('Something went wrong while closing the shift');
  // Structured codes first; the regexes below remain for older servers.
  switch (data.code) {
    case 'PROVIDER_BALANCE_VARIANCE': {
      const lines = (data.accounts ?? []).map((a) => {
        // Blind close: the server names the account and keeps the expected figure to itself.
        if (a.expected == null) return tx('{{name}}: you entered {{amount}}', { name: a.name ?? tx('Account'), amount: Number(a.observed ?? 0).toLocaleString() });
        const d = Number(a.difference ?? 0);
        return `${a.name ?? 'Account'}: expected ${Number(a.expected ?? 0).toLocaleString()}, entered ${Number(a.observed ?? 0).toLocaleString()} (${d > 0 ? '+' : ''}${d.toLocaleString()})`;
      });
      return {
        tone: 'warn',
        title: tx('A wallet or bank balance does not match'),
        detail: `${lines.length ? lines.join('. ') + '. ' : ''}${tx('Re-check the figure, or write why it differs and ask a manager to approve below.')}`,
        goTo: 'confirm',
        focusReason: true,
        revealManager: true,
      };
    }
    case 'OPEN_ORDERS':
      return {
        tone: 'warn',
        title: tx('There are still open orders'),
        detail: tx('What is still open must be paid or given up before the shift can close. The list below shows it.'),
        goTo: 'check',
      };
    case 'RECONCILIATION_ISSUES':
      return {
        tone: 'warn',
        title: tx('There is still open work on this shift'),
        detail: tx('The list below shows what is left. Clear it, tap Check again, then come back.'),
        goTo: 'check',
      };
    case 'CASH_VARIANCE_REASON_REQUIRED':
      return {
        tone: 'warn',
        title: tx('The drawer does not balance'),
        detail: tx('That is fine — it happens. Write one line about why, and we can finish closing.'),
        goTo: 'confirm',
        focusReason: true,
      };
    case 'MANAGER_APPROVAL_REQUIRED':
      return {
        tone: 'warn',
        title: tx('This needs a manager'),
        detail: tx('Ask a manager to choose their name below and enter their PIN, then close the shift again.'),
        goTo: 'confirm',
        revealManager: true,
      };
    case 'TENDER_NOT_COUNTED':
      return { tone: 'error', title: tx('Check every wallet and bank account'), detail: msg, goTo: 'confirm' };
    case 'CURRENCY_NOT_COUNTED':
      // ADR-S106: a drawer of another currency was left without a count.
      return { tone: 'error', title: tx('Count every currency in the drawer'), detail: msg, goTo: 'count' };
  }
  if (/variance reason/i.test(msg)) {
    return {
      tone: 'warn',
      title: tx('The drawer does not balance'),
      detail: tx('That is fine — it happens. Write one line about why, and we can finish closing.'),
      goTo: 'confirm',
      focusReason: true,
    };
  }
  if (/manager approval|approver|manager pin|approve/i.test(msg)) {
    return {
      tone: 'warn',
      title: tx('This difference is large enough to need a manager'),
      detail: tx('Ask a manager to choose their name below and enter their PIN, then close the shift again.'),
      goTo: 'confirm',
      revealManager: true,
    };
  }
  if (/unsettled order|pending payment|posting difference|Resolve unsettled/i.test(msg)) {
    return {
      tone: 'warn',
      title: tx('There is still open work on this shift'),
      detail: tx('The list below shows what is left. Clear it, tap Check again, then come back.'),
      goTo: 'check',
    };
  }
  if (/pending device operation|pending or rejected payments|server has not confirmed/i.test(msg)) {
    return {
      tone: 'warn',
      title: tx('This device still has payments waiting to sync'),
      detail: tx('The list below shows each one. Sync it, or retry/discard it if the server rejected it, then close the shift. A supervisor can close anyway with a reason.'),
      goTo: 'check',
    };
  }
  if (/unconfirmed payments needs a supervisor/i.test(msg)) {
    return {
      tone: 'warn',
      title: tx('A supervisor must close this shift'),
      detail: tx('This till still holds payments the server has not confirmed. Sync them first, or ask a supervisor to sign in and close the shift with a reason.'),
      goTo: 'check',
    };
  }
  if (/previous drawer operation/i.test(msg)) {
    return {
      tone: 'warn',
      title: tx('An earlier drawer action never got a reply'),
      detail: tx('Retry that one first with its original amount — the pending-operation notice at the top right has it.'),
      goTo: 'check',
    };
  }
  if (/no open cash session/i.test(msg)) {
    return {
      tone: 'error',
      title: tx('This register is not open any more'),
      detail: tx('Someone may have closed it already. Refresh the page to see where it stands.'),
    };
  }
  if (/negative/i.test(msg)) {
    return {
      tone: 'error',
      title: tx('The counted amount cannot be negative'),
      detail: tx('Enter the cash actually in the drawer — use 0 if the drawer is empty.'),
      goTo: 'count',
    };
  }
  if (/network|timeout|Network Error/i.test(msg)) {
    return {
      tone: 'error',
      title: tx('Could not reach the server'),
      detail: tx('Your count has not been lost. Check the connection and try closing again.'),
    };
  }
  return { tone: 'error', title: tx('The shift could not be closed'), detail: msg };
}

/* ------------------------------------------------------------------ dialog */

/**
 * ADR-S083 O2: with the server unreachable (or a shift opened offline that has not synced), the offline close is used;
 * the full close needs the server's reconciliation.
 */
export const ShiftCloseDialog: React.FC<Props> = (props) => {
  // Decided when the dialog opens (not in an effect), so the online dialog never mounts and fires requests offline.
  const offline = useMemo(
    () => props.open && (serverUnreachable() || !!(props.session as { offline?: boolean } | null)?.offline),
    [props.open, props.session],
  );
  return offline ? <OfflineShiftCloseDialog {...props} /> : <OnlineShiftCloseDialog {...props} />;
};

const OnlineShiftCloseDialog: React.FC<Props> = ({ open, session: openSession, onClose, onClosed }) => {
  const [step, setStep] = useState<Step>('check');
  // The till has no open shift the moment the close is recorded. The result of the close (what was counted in each
  // currency, the closing statement) stays on screen until the cashier closes it.
  const closedSession = useRef<Props['session']>(null);
  if (openSession) closedSession.current = openSession;
  // `||`, not `??`: a till with no open shift is given an empty answer, which is not null.
  const session = openSession || (step === 'done' ? closedSession.current : null);
  const [counted, setCounted] = useState('');
  const [notes, setNotes] = useState('');
  const [varianceReason, setVarianceReason] = useState('');
  /** Provider balances the cashier chose to confirm, accountId → amount. */
  const [accountCounts, setAccountCounts] = useState<Record<string, number>>({});
  /** Tracked accounts the cashier could not check, accountId → reason (needs a manager). */
  const [uncounted, setUncounted] = useState<Record<string, string>>({});
  const [byDenom, setByDenom] = useState(false);
  const [denom, setDenom] = useState<Record<number, string>>({});
  const [showManager, setShowManager] = useState(false);
  const [approverId, setApproverId] = useState('');
  const [approverEmail, setApproverEmail] = useState('');
  const [managerPin, setManagerPin] = useState('');
  /** ADR-S106: the count of each drawer of another currency. */
  const [ccyCounts, setCcyCounts] = useState<DrawerCountState>(EMPTY_DRAWER_COUNTS);
  const [problem, setProblem] = useState<Decoded | null>(null);
  const [result, setResult] = useState<CashSession | null>(null);
  const reasonRef = useRef<HTMLTextAreaElement>(null);
  const noticeRef = useRef<HTMLDivElement>(null);

  const closeShift = useCloseShift();
  const { data: paymentMethods = [] } = usePosPaymentMethods();
  // Poll faster than the register page: the cashier is standing here waiting
  // for open orders to clear.
  const { data: lastLook, dataUpdatedAt, isFetching: checking, refetch: recheck } = useSessionReconciliation(
    open && session ? session.id : undefined,
    10_000,
  );
  // Until this opening's own answer is in, the last one is not shown: it would still list a sale paid a moment ago.
  const openedAt = useMemo(() => (open ? Date.now() : 0), [open]);
  const recon = checking && dataUpdatedAt < openedAt ? undefined : lastLook;

  /* Device-local payments bound to this shift: sales not sent yet, and sales
   * the server refused. The server cannot see these — its
   * reconciliation can read "all clear" while the close gate still refuses —
   * so the check step surfaces them here and resolves them in place. */
  const [deviceOps, setDeviceOps] = useState<Array<QueuedSale | FailedSale>>([]);
  const [deviceOpsLoaded, setDeviceOpsLoaded] = useState(false);
  const [busyOp, setBusyOp] = useState<string | null>(null);
  const [confirmDiscard, setConfirmDiscard] = useState<string | null>(null);
  const [syncOverrideReason, setSyncOverrideReason] = useState('');
  const sessionId = session?.id;
  // A shift opened from a registered sync device pushes its payments later (ADR-S083); a browser till cannot.
  const browserTill = !(session as { deviceId?: string | null } | null)?.deviceId;
  const refreshDeviceOps = useCallback(async () => {
    if (!sessionId) return;
    setDeviceOps(await blockingOperationsForSession(sessionId));
    setDeviceOpsLoaded(true);
  }, [sessionId]);

  useEffect(() => {
    if (!open || step !== 'check' || !sessionId) return;
    void refreshDeviceOps();
    const id = setInterval(refreshDeviceOps, 5000);
    return () => clearInterval(id);
  }, [open, step, refreshDeviceOps, sessionId]);

  const syncOne = async (op: QueuedSale) => {
    setBusyOp(op.idempotencyKey);
    try {
      tellOutcome(await replaySale(op), false);
      await refreshDeviceOps();
      void recheck();
    } finally {
      setBusyOp(null);
    }
  };

  const retryOne = async (op: FailedSale) => {
    setBusyOp(op.idempotencyKey);
    try {
      tellOutcome(await retryAndSyncFailed(op), true);
      await refreshDeviceOps();
      void recheck();
    } finally {
      setBusyOp(null);
    }
  };

  const discardOne = async (op: FailedSale) => {
    setBusyOp(op.idempotencyKey);
    try {
      await discardFailed(op.idempotencyKey);
      toast.warning(tx('Rejected payment discarded permanently'));
      await refreshDeviceOps();
    } finally {
      setBusyOp(null);
      setConfirmDiscard(null);
    }
  };

  useEffect(() => {
    if (open) {
      setStep('check');
      setCounted(''); setNotes(''); setVarianceReason('');
      setAccountCounts({});
      setUncounted({});
      setByDenom(false); setDenom({});
      setShowManager(false); setApproverEmail(''); setManagerPin('');
      setCcyCounts(EMPTY_DRAWER_COUNTS);
      setProblem(null); setResult(null);
      setDeviceOps([]); setDeviceOpsLoaded(false); setBusyOp(null); setConfirmDiscard(null);
      setSyncOverrideReason('');
    }
  }, [open]);

  // "Close shift" is pressed with the window scrolled down: what is wrong is brought into view, or nothing seems to happen.
  useEffect(() => {
    if (problem?.focusReason) reasonRef.current?.focus();
    noticeRef.current?.scrollIntoView({ block: 'nearest' });
  }, [problem]);

  // ADR-S106: the drawers this shift keeps in other currencies (none for a till that takes only the company's own),
  // and the notes of every currency as the company lists them.
  const { data: tillData } = useTillCurrencies(session?.cashRegisterId, session?.id, open && !!session);
  const currencyDrawers = useMemo(() => drawersOfShift((recon as any)?.currencies, tillData), [recon, tillData]);
  /** False: the tills keep no bank (POS Settings), so this form does not send the money of a provider on to one. */
  const banking = useTillBanking();
  const openingBalances = perCurrency(recon?.currencies, (c) => c.openingFloat,
    { currency: orgCur(), decimals: currencyDecimals(orgCur()), value: session?.openingFloat });
  // The notes and coins of the organisation's own currency: the company's list when its tills take other currencies
  // (ADR-S106 rule 9), else the list this screen always used.
  const serverFaces = tillData?.enabled ? faces(tillData.baseCurrency) : [];
  const DENOMS = useMemo(
    () => (serverFaces.length > 0 ? serverFaces : cashDenominations(orgCur())),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [serverFaces.join(',')],
  );
  const denomTotal = useMemo(() => denominationTotal(DENOMS, denom), [DENOMS, denom]);
  const denomPieces = useMemo(
    () => DENOMS.reduce((s, face) => s + (parseInt(denom[face] || '0', 10) || 0), 0),
    [DENOMS, denom],
  );

  // When counting by denomination, the grid drives the counted total.
  const countedNum = byDenom ? denomTotal : Number(counted);
  const countedValid = Number.isFinite(countedNum) && countedNum >= 0 && (byDenom || counted.trim() !== '');

  /* POS Settings → "Blind session closing". Off: the expected figures are shown
   * before the count. On: the cashier counts first and only learns the
   * difference afterwards. */
  const { data: posSettings } = usePosSettings();
  const shop = counterShop(posSettings?.posMode);
  const blockers = closeBlockers(recon, shop);
  // Who may sign the close off: a manager other than the cashier of the shift.
  const { data: staff } = useTillStaff(open);
  const approvers = (staff ?? []).filter((u) => u.id !== session?.userId && u.canApproveShift !== false);
  const problemCount = blockerCount(blockers);
  // Unsynced device payments surface for a sync / retry / discard below. On a
  // browser till what is still left needs a supervisor's reason to close over
  // (readiness 2026-12-08, finding 3): its cash is in the drawer, not in the books.
  const needsSyncOverride = browserTill && deviceOps.length > 0;
  const ready = !!recon && blockers.length === 0 && deviceOpsLoaded
    && (!needsSyncOverride || syncOverrideReason.trim().length > 0);

  // Per-account movement for every wallet/bank account this till collects into.
  const trackedAccounts = useMemo(() => shiftTrackedAccounts(paymentMethods), [paymentMethods]);
  const { accountRows, balances } = useMemo(() => {
    const shift = { accounts: trackedAccounts, recon, openingAccounts: (session as any)?.openingAccounts };
    const closing = closingBalances(tenderAccountRows(shift), accountCounts, uncounted, !!recon);
    return { balances: closing, accountRows: tenderAccountRows({ ...shift, counted: closing }) };
  }, [trackedAccounts, recon, session, accountCounts, uncounted]);
  // Cash banked from the drawer, settlements and transfers move a wallet or bank balance without being a sale or a
  // refund. They get a column of their own when there are any: on a blind close the Expected column is hidden, and a
  // deposit the cashier made showed up as an unexplained variance.
  const anyOtherMovements = accountRows.some((row) => !!row.otherMovements);

  /* The closing summary is built as soon as the shift closes and previewed on
   * the done step — the same shape as the receipt / bill / KOT flow: the paper
   * is shown, nothing is printed until the cashier asks for it. It lives INSIDE
   * this dialog rather than in a second one, because a modal opened on top of a
   * modal is the one thing a cashier standing at the till never sees.
   *
   * These hooks must stay above the `!session` early return (Rules of Hooks);
   * the builder is defined below, so it is reached through a ref. */
  const [statement, setStatement] = useState<ClosingStatementInput | null>(null);
  const [printing, setPrinting] = useState(false);
  const [printed, setPrinted] = useState(false);
  const [paperH, setPaperH] = useState(PAPER_MIN_H);
  const paperRef = useRef<HTMLIFrameElement>(null);
  const builtOnce = useRef(false);
  const showSummaryRef = useRef<() => void>(() => {});
  useEffect(() => {
    if (step === 'done' && result && !builtOnce.current) {
      builtOnce.current = true;
      showSummaryRef.current();
    }
  }, [step, result]);

  /* Shrink the preview paper to the ticket's real height (receipt-preview
   * pattern) — a fixed box either clips a long statement or floats in space. */
  const fitPaper = useCallback(() => {
    const doc = paperRef.current?.contentDocument;
    if (!doc?.body) return;
    const h = Math.ceil(doc.body.scrollHeight) + 2;
    if (h > 0) setPaperH(Math.min(PAPER_MAX_H, Math.max(PAPER_MIN_H, h)));
  }, []);

  /* Build the ticket once per statement so the "Printed" stamp on screen is the
   * one that goes on the paper. */
  const paper = useMemo(
    () => (statement
      ? { text: buildClosingStatementText(statement), html: buildClosingStatementHtml(statement) }
      : null),
    [statement],
  );

  const printSummary = useCallback(async () => {
    if (!paper || !sessionId) return;
    setPrinting(true);
    try {
      const { data } = await api.post<PrintAnswer>('/pos/receipts/print-closing-statement', { sessionId, text: paper.text });
      const by = await finishPrint(data, paper.html, tx('This browser could not print.'));
      if (by) setPrinted(true);
      if (by === 'server') toast.success(tx('Closing summary sent to printer'));
    } catch (e: any) {
      toast.error(e?.response?.data?.message || tx('Print failed'));
    } finally {
      setPrinting(false);
    }
  }, [paper, sessionId]);

  /* Closing the dialog ends that run. The component stays mounted between
   * shifts, so anything left behind — the finished done step, its figures, the
   * summary paper, a typed count, a manager's PIN — would be presented as
   * belonging to the NEXT shift being closed. Wipe it on the way out. */
  useEffect(() => {
    if (open) return;
    setStep('check');
    setResult(null);
    setProblem(null);
    setCounted('');
    setNotes('');
    setVarianceReason('');
    setByDenom(false);
    setDenom({});
    setShowManager(false);
    setApproverId('');
    setApproverEmail('');
    setManagerPin('');
    setStatement(null);
    setPrinted(false);
    setPrinting(false);
    setPaperH(PAPER_MIN_H);
    builtOnce.current = false;
  }, [open]);

  if (!session) return null;

  /* What the server (or the check before it) told us, in plain words. */
  const notice = problem ? (
    <div ref={noticeRef}>
      <Notice tone={problem.tone} title={problem.title}>
        <p>{problem.detail}</p>
      </Notice>
    </div>
  ) : null;

  /* ADR-S106: every currency the drawer keeps is counted before the review, the same as the cash in the company's
   * currency. Says what is missing and answers true when the cashier has to go back to the count. */
  const currencyCountProblem = (): boolean => {
    const c = closingCounts(currencyDrawers, ccyCounts);
    if (c.missing.length === 0 && c.invalid.length === 0) return false;
    setProblem({
      tone: 'error',
      title: tx('Count every currency in the drawer'),
      detail: c.missing.length > 0
        ? tx('Enter what the drawer holds in {{list}}. Enter 0 when it is empty.', { list: c.missing.join(', ') })
        : tx('Check the amount entered for {{list}}.', { list: c.invalid.join(', ') }),
      goTo: 'count',
    });
    return true;
  };

  const submit = async () => {
    setProblem(null);
    if (!countedValid) {
      setProblem({
        tone: 'error',
        title: tx('We still need the counted amount'),
        detail: tx('Enter the cash in the drawer, or switch to counting note by note.'),
        goTo: 'count',
      });
      setStep('count');
      return;
    }
    // Every tracked wallet/bank account needs a closing observation, or an
    // explicit "not counted" with a reason — the server refuses silence.
    const unchecked = accountRows.filter((row) => !(row.accountId in balances) && !(uncounted[row.accountId] ?? '').trim());
    if (unchecked.length) {
      setProblem({
        tone: 'error',
        title: tx('Check every wallet and bank account'),
        detail: tx('Enter what the provider shows for {{list}}, or choose "Could not check" and say why.', { list: unchecked.map((r) => r.label).join(', ') }),
        goTo: 'confirm',
      });
      setStep('confirm');
      return;
    }
    const uncountedAccounts = Object.fromEntries(Object.entries(uncounted).map(([k, v]) => [k, v.trim()]).filter(([, v]) => v));
    const needsManager = showManager || Object.keys(uncountedAccounts).length > 0;
    if (Object.keys(uncountedAccounts).length > 0 && (!(approverId || approverEmail.trim()) || !managerPin.trim())) {
      setShowManager(true);
      setProblem({
        tone: 'error',
        title: tx('A manager must approve uncounted accounts'),
        detail: tx('Ask a manager to choose their name below and enter their PIN.'),
        goTo: 'confirm',
      });
      setStep('confirm');
      return;
    }
    const drawerCounts = closingCounts(currencyDrawers, ccyCounts);
    if (currencyCountProblem()) {
      setStep('count');
      return;
    }
    // A difference the till can see needs its reason before anything is sent (the server refuses it without one).
    if (differences.length > 0 && !varianceReason.trim()) {
      setProblem({
        tone: 'warn',
        title: tx('Write the reason for the difference'),
        detail: tx('The cash counted is not what the drawer should hold. Write why, then close the shift.'),
        focusReason: true,
      });
      return;
    }
    const closingDenomination = byDenom
      ? Object.fromEntries(
          DENOMS.map((f) => [String(f), parseInt(denom[f] || '0', 10) || 0]).filter(([, c]) => (c as number) > 0),
        )
      : undefined;
    try {
      const res = await closeShift.mutateAsync({
        closingCounted: countedNum,
        notes: notes.trim() || undefined,
        varianceReason: varianceReason.trim() || undefined,
        approvedById: needsManager ? approverId || undefined : undefined,
        approverEmail: needsManager && !approverId ? approverEmail.trim() || undefined : undefined,
        managerPin: needsManager ? managerPin.trim() || undefined : undefined,
        closingDenomination,
        closingCurrencies: drawerCounts.counts.length > 0 ? drawerCounts.counts : undefined,
        // Only accounts the cashier actually confirmed; the server treats an
        // absent account as unchecked rather than as a zero balance.
        closingAccounts: Object.keys(balances).length ? balances : undefined,
        uncountedAccounts: Object.keys(uncountedAccounts).length ? uncountedAccounts : undefined,
        sessionId: session.id,
        syncOverrideReason: needsSyncOverride ? syncOverrideReason.trim() || undefined : undefined,
      });
      setResult(res as CashSession);
      setStep('done');
      toast.success(tx('Shift closed'));
    } catch (e: any) {
      const decoded = decodeError(e?.response?.data ?? e?.message);
      setProblem(decoded);
      if (decoded.revealManager) setShowManager(true);
      if (decoded.goTo === 'check') { void recheck(); void refreshDeviceOps(); }
      if (decoded.goTo) setStep(decoded.goTo);
    }
  };

  const finish = () => {
    onClosed();
    onClose();
  };

  /* Small receipt-size closing statement: opening float, total sales and the
   * sales breakdown per payment mode — previewed on the done step as soon as
   * the shift closes; printed only when the cashier asks. */
  const showSummary = async () => {
    // Read after the close: the polled figures can be a sale behind, and a blind close keeps the cash out of them until
    // the shift is sealed (the statement had no cash line). The frozen Z-report is the record; it needs pos:reports
    // (W3: not asked for when the server would refuse it), a cashier without it gets the shift's own reconciliation.
    let report: any = recon?.report ?? {};
    try {
      const sealed = tillUserCan('pos:reports')
        ? (await api.get('/pos/reports/z-report', { params: { cashSessionId: session.id } })).data
        : (await api.get(`/cash-sessions/${session.id}/reconciliation`)).data?.report;
      if (sealed && typeof sealed === 'object') report = sealed;
    } catch {
      /* keep the polled figures */
    }
    setStatement({
      openingFloat: session.openingFloat,
      openedAt: session.openedAt,
      closedAt: (result as any)?.closedAt ?? new Date().toISOString(),
      registerName: session.cashRegister?.name ?? report.cashSession?.registerName,
      cashierName: report.cashSession?.cashierName ?? null,
      totals: report.totals,
      byMethod: report.byMethod,
      counted: (result as any)?.closingCounted,
      expected: (result as any)?.closingExpected,
      difference: (result as any)?.closingDifference,
      varianceReason: result?.varianceReason,
      currencies: statementCurrencies(report.currencies, (result as any)?.currencies),
    });
  };
  showSummaryRef.current = showSummary;

  const variance = Number(result?.closingDifference ?? 0);
  // ADR-S106: a drawer of another currency that was not exact (the close answers each one).
  const currencyOff = (((result as any)?.currencies ?? []) as Array<Record<string, any>>)
    .some((c) => Math.abs(Number(c.difference ?? 0)) > 1e-9);
  const stepIndex = STEPS.findIndex((s) => s.key === step);
  /* Live drawer difference on the confirm step (display only — the server
   * recomputes authoritatively at close time). */
  // W2b: a blind close arrives without the expected cash (the server hides it), so no difference is worked out
  // before the close; the closing summary states it afterwards.
  const expectedCash = recon && !recon.blind ? visibleCash(recon.report?.totals?.expectedCash) : null;
  // ADR-S098: blind close is a capability (the legacy showClosingAmounts=false still turns it on).
  const caps = resolveCapabilities(posSettings as any);
  const showClosingAmounts = !recon?.blind && !caps.blindClose;
  const shiftSales = showClosingAmounts || !caps.blindSales ? visibleCash(recon?.report?.totals?.salesTotal) : null;
  const placesOf = (currency: string) => currencyDrawers.find((d) => d.currency === currency)?.decimals ?? currencyDecimals(currency);
  const cashVariance = expectedCash != null && countedValid
    ? Number((countedNum - expectedCash).toFixed(currencyDecimals(orgCur()))) : null;
  /** The drawers that are short or over, the company's own first; none on a blind close. */
  const differences = showClosingAmounts ? cashDifferences([
    { currency: orgCur(), difference: cashVariance },
    ...currencyDrawers.map((d) => ({ currency: d.currency, difference: drawerDifference(d, ccyCounts) })),
  ]) : [];
  const differenceTone = differences.every((d) => d.kind === 'shortage') ? 'shortage'
    : differences.every((d) => d.kind === 'overage') ? 'overage' : 'mixed';

  return (
    <Dialog open={open} onOpenChange={(o) => !o && (step === 'done' ? finish() : onClose())}>
      <DialogContent className={`flex max-h-[92vh] flex-col gap-0 overflow-hidden p-0 ${accountRows.length > 0 ? 'sm:max-w-[min(1000px,96vw)]' : 'sm:max-w-[min(780px,96vw)]'}`}>
        <DialogHeader className="border-b border-slate-100 px-6 pb-4 pt-5">
          <div className="flex items-center gap-3">
            <span className={`flex h-10 w-10 shrink-0 items-center justify-center rounded-full ${step === 'done' ? 'bg-emerald-50' : 'bg-rose-50'}`}>
              {step === 'done' ? <Check className="h-5 w-5 text-emerald-600" /> : <PowerOff className="h-5 w-5 text-rose-600" />}
            </span>
            <div className="min-w-0 space-y-1 text-start">
              <DialogTitle>
                {step === 'done' ? tx('Shift closed') : tx('Close shift')}
                {session.cashRegister?.name ? <span className="font-normal text-slate-500"> · {session.cashRegister.name}</span> : null}
              </DialogTitle>
              <DialogDescription>
                {step === 'check' && tx('First, a quick look for anything still open on this shift.')}
                {step === 'count' && tx('Count the cash in the drawer and enter what you find.')}
                {step === 'confirm' && tx('Last look before the drawer is sealed for the day.')}
                {step === 'done' && tx('The drawer is sealed and the Z-report is stored.')}
              </DialogDescription>
            </div>
          </div>

          {/* Step rail */}
          {step !== 'done' ? (
            <ol className="!mt-4 grid grid-cols-3 gap-2">
              {STEPS.map((s, i) => (
                <li
                  key={s.key}
                  aria-current={i === stepIndex ? 'step' : undefined}
                  className={
                    'flex items-center gap-2 border-t-4 pt-2 text-sm font-semibold ' +
                    (i < stepIndex ? 'border-emerald-500 text-emerald-700'
                      : i === stepIndex ? 'border-slate-900 text-slate-900' : 'border-slate-200 text-slate-400')
                  }
                >
                  <span
                    className={
                      'flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-[11px] font-bold text-white ' +
                      (i < stepIndex ? 'bg-emerald-500' : i === stepIndex ? 'bg-slate-900' : 'bg-slate-300')
                    }
                  >
                    {i < stepIndex ? <Check className="h-3 w-3" /> : i + 1}
                  </span>
                  {s.label}
                </li>
              ))}
            </ol>
          ) : null}
        </DialogHeader>

        <div className="flex-1 space-y-4 overflow-y-auto px-6 py-4">
          {/* Shift facts — always visible so the cashier knows what they are sealing */}
          {step !== 'done' ? (
            <div className="grid grid-cols-1 gap-y-2 rounded-lg bg-slate-100 px-4 py-3 sm:grid-cols-3 sm:divide-x sm:divide-slate-200 rtl:sm:divide-x-reverse [&>div]:flex [&>div]:items-baseline [&>div]:justify-between [&>div]:gap-3 sm:[&>div]:block sm:[&>div:not(:first-child)]:ps-4">
              <div>
                <p className="text-xs text-slate-500">
                  {currencyDrawers.length > 0 ? tx('Opening balance') : tx('Opening float')}
                </p>
                {/* ADR-S106: each drawer opened with its own money; a till with one drawer shows its float as always. */}
                <div className="font-mono text-sm font-bold text-slate-900">
                  {currencyDrawers.length > 0 ? <PerCurrency figures={openingBalances} className="w-fit" /> : fmt(session.openingFloat)}
                </div>
              </div>
              <div>
                <p className="text-xs text-slate-500">{tx('Sales this shift')}</p>
                {/* On a cash-only shift the takings plus the float are the expected cash: hidden on a blind close,
                    unless POS Settings show them. */}
                <div className="text-end sm:text-start">
                <p className={`text-sm font-bold text-slate-900 ${shiftSales == null ? '' : 'font-mono'}`}>
                  {!recon ? '—' : shiftSales == null ? tx('Hidden until the count') : fmt(shiftSales)}
                </p>
                {recon ? (
                  <p className="text-xs text-slate-500">
                    {plain(recon.report?.totals?.saleCount)} {tx('sale')}{Number(recon.report?.totals?.saleCount) === 1 ? '' : 's'} {tx('· all payment methods')}
                  </p>
                ) : null}
                </div>
              </div>
              <div>
                <p className="text-xs text-slate-500">{tx('Open since')}</p>
                <p className="text-sm font-bold text-slate-900">
                  {!session.openedAt ? '—' : localDayOf(session.openedAt) === localDay()
                    ? dateAs(session.openedAt, { timeStyle: 'medium' })
                    : dateAs(session.openedAt, { dateStyle: 'medium', timeStyle: 'short' })}
                </p>
              </div>
            </div>
          ) : null}

          {/* The question why the drawer is out has the notice next to it (below) */}
          {problem?.focusReason && step === 'confirm' ? null : notice}

          {/* ---------------------------------------------------------- check */}
          {step === 'check' ? (
            <>
              {/* Closing amounts — shown up front so the cashier can see what the
                  shift should finish with before anything is sealed. The drawer
                  expected figure is exposed here by design, so the count is a
                  verification against a known target rather than a blind guess.
                  POS Settings can turn this off for a blind close. */}
              {recon && session && resolveCapabilities(posSettings as any).tips ? (
                <TipsPayoutPanel
                  sessionId={session.id}
                  totals={recon.report?.totals}
                  fmt={fmt}
                  onPaid={() => { void recheck(); }}
                />
              ) : null}
              {recon && showClosingAmounts ? (
                <div className="rounded-lg border border-slate-200 bg-white" data-testid="closing-amounts">
                  <p className="border-b border-slate-100 px-4 py-2.5 text-sm font-bold text-slate-800">{tx('Closing amounts')}</p>
                  <dl className="divide-y divide-slate-100 px-4">
                    {[
                      { key: 'cash', label: currencyDrawers.length > 0 ? `${tx('Cash (drawer)')} · ${orgCur()}` : tx('Cash (drawer)'), amount: fmt(recon.report?.totals?.expectedCash) },
                      // Each drawer of another currency is counted in the next step, so what it should hold is said here too.
                      ...currencyDrawers.map((d) => ({
                        key: d.currency, label: `${tx('Cash (drawer)')} · ${d.currency}`,
                        amount: d.expected === null ? '—' : ccyAmount(d.expected, d.currency, d.decimals),
                      })),
                      ...accountRows.map((row) => ({ key: row.accountId, label: row.label, amount: fmt(row.expected) })),
                    ].map((line) => (
                      <div key={line.key} className="flex items-center justify-between gap-3 py-2 text-sm">
                        <dt className="min-w-0 truncate text-slate-600">{line.label}</dt>
                        <dd className="whitespace-nowrap font-mono font-bold tabular-nums text-slate-900" dir="ltr">{line.amount}</dd>
                      </div>
                    ))}
                  </dl>
                </div>
              ) : null}

              {/* Device-local payments bound to this shift — informational
                  only: they sync under any sign-in and never block closing. */}
              {deviceOps.length ? (
                <Notice tone="warn" title={tx('{{length}} payment{{v2}} on this device still need{{v3}} syncing', { length: deviceOps.length, v2: deviceOps.length === 1 ? '' : 's', v3: deviceOps.length === 1 ? 's' : '' })}>
                  <p>
                    {needsSyncOverride
                      ? tx('These were taken at the till but not confirmed by the server, so their cash is in the drawer and not in the books. Sync each one first — a payment the server already recorded clears itself. A supervisor can close the shift anyway by giving a reason below.')
                      : tx('These were taken at the till but not confirmed by the server. They sync under any sign-in — a payment the server already recorded clears itself. This does not stop you closing the shift; anything still queued keeps syncing after the shift is sealed.')}
                  </p>
                  <ul className="mt-2 space-y-2">
                    {deviceOps.map((op) => (
                      <DeviceOpRow
                        key={op.idempotencyKey}
                        op={op}
                        busy={busyOp === op.idempotencyKey}
                        confirmingDiscard={confirmDiscard === op.idempotencyKey}
                        onStartDiscard={() => setConfirmDiscard(op.idempotencyKey)}
                        onCancelDiscard={() => setConfirmDiscard(null)}
                        onSync={() => void syncOne(op as QueuedSale)}
                        onRetry={() => void retryOne(op as FailedSale)}
                        onDiscard={() => void discardOne(op as FailedSale)}
                      />
                    ))}
                  </ul>
                  {needsSyncOverride ? (
                    <div className="mt-3">
                      <Label htmlFor="sync-override-reason">{tx('Supervisor: reason for closing with these still waiting')}</Label>
                      <Textarea
                        id="sync-override-reason"
                        rows={2}
                        value={syncOverrideReason}
                        onChange={(e) => setSyncOverrideReason(e.target.value)}
                        placeholder={tx('e.g. card slip kept, sale re-entered on the next shift')}
                      />
                    </div>
                  ) : null}
                </Notice>
              ) : null}

              {!recon ? (
                <Notice tone="info" title={tx('Checking this shift...')}>
                  <p>{tx('Looking for open orders, unpaid sales and stock still posting.')}</p>
                </Notice>
              ) : ready ? (
                <Notice tone="ok" title={tx('All clear — nothing is left open')}>
                  <p>{tx('Every order is settled and the books agree with the drawer. You can count now.')}</p>
                </Notice>
              ) : (
                <Notice tone="warn" title={tx('{{problemCount}} thing{{v2}} to sort out first', { problemCount, v2: problemCount === 1 ? '' : 's' })}>
                  <ul className="space-y-2">
                    {blockers.map((b) => (
                      <li key={b.text}>
                        <span className="font-semibold">{b.text}</span>
                        <br />
                        <span className="opacity-80">{b.hint}</span>
                        {b.items?.length ? (
                          <ul className="mt-1 list-disc space-y-0.5 pl-4 text-[12px] opacity-70">
                            {b.items.slice(0, b.count ? 50 : 4).map((item) => (
                              <li key={item}>{item}</li>
                            ))}
                            {!b.count && b.items.length > 4 ? <li>{tx('and')} {b.items.length - 4} {tx('more like this')}</li> : null}
                          </ul>
                        ) : null}
                      </li>
                    ))}
                  </ul>
                </Notice>
              )}

              {recon?.pendingPostings ? (
                <Notice tone="info" title={tx('{{pendingPostings}} stock deduction{{v2}} still posting', { pendingPostings: recon.pendingPostings, v2: recon.pendingPostings === 1 ? '' : 's' })}>
                  <p>
                    {tx('This does not stop you closing — your sales and money are final. Stock catches up on its own; anything that cannot post shows on the Posting Monitor for a manager.')}
                  </p>
                </Notice>
              ) : null}

              <button
                type="button"
                className="flex items-center gap-1.5 text-xs font-semibold text-slate-500 hover:text-slate-900 disabled:opacity-50"
                onClick={() => recheck()}
                disabled={checking}
              >
                {checking ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <RefreshCw className="h-3.5 w-3.5" />}
                {checking ? tx('Checking…') : tx('Check again')}
              </button>
            </>
          ) : null}

          {/* ---------------------------------------------------------- count */}
          {step === 'count' ? (
            <>
              {showClosingAmounts ? (
                <Notice tone="info" title={tx('Count to the expected figures')}>
                  <p>
                    {tx('The expected closing amounts were shown on the previous screen. Count what is actually there and enter it — the difference is shown when you confirm.')}
                  </p>
                </Notice>
              ) : (
                <Notice tone="info" title={tx('Blind count')}>
                  <p>
                    {tx('The expected closing amounts are not shown on this terminal. Count what is actually there and enter it — the difference is shown after the shift is closed.')}
                  </p>
                </Notice>
              )}

              <div className="space-y-2">
                <div>
                  <Label htmlFor="closing-counted" className="block text-sm font-bold leading-5 text-slate-800">{tx('Cash in the drawer (')}{orgCur()})</Label>
                  <p className="text-xs text-slate-500">
                    {tx('Everything in the drawer, including the opening float.')}
                  </p>
                </div>
                <CurrencyCard
                  currency={orgCur()}
                  action={(
                    <button type="button" className={COUNT_SWITCH} onClick={() => setByDenom((v) => !v)}>
                      <Calculator className="h-3 w-3" /> {byDenom ? tx('Type one total instead') : tx('Count note by note')}
                    </button>
                  )}
                >
                  {byDenom ? (
                    <div className="mx-auto max-w-md space-y-1.5">
                      {DENOMS.map((face) => {
                        const count = parseInt(denom[face] || '0', 10) || 0;
                        return (
                          <div key={face} className="flex items-center gap-2">
                            <span className="w-16 shrink-0 text-right font-mono text-xs font-bold text-slate-500">
                              {face.toLocaleString()}
                            </span>
                            <span className="text-slate-300">×</span>
                            <Input
                              type="number"
                              min={0}
                              inputMode="numeric"
                              value={denom[face] ?? ''}
                              onChange={(e) => setDenom((d) => ({ ...d, [face]: e.target.value }))}
                              placeholder="0"
                              className="h-9 w-24 text-right font-mono"
                            />
                            <span className="flex-1 text-right font-mono text-sm tabular-nums text-slate-500">
                              {count > 0 ? plain(face * count) : <span className="text-slate-300">—</span>}
                            </span>
                          </div>
                        );
                      })}
                      <div className="flex items-center justify-between rounded-lg bg-slate-900 px-3 py-2.5 text-white">
                        <span className="text-sm font-semibold">
                          {tx('Counted total')}
                          <span className="ml-2 text-xs font-normal opacity-70">
                            {denomPieces} {tx('note')}{denomPieces === 1 ? '' : 's'}{tx('/coin')}{denomPieces === 1 ? '' : 's'}
                          </span>
                        </span>
                        <span className="font-mono text-lg font-extrabold tabular-nums">{fmt(denomTotal)}</span>
                      </div>
                      {denomPieces > 0 ? (
                        <button
                          type="button"
                          className="flex items-center gap-1 text-xs font-semibold text-slate-400 hover:text-rose-600"
                          onClick={() => setDenom({})}
                        >
                          <Trash2 className="h-3 w-3" /> {tx('Start the count over')}
                        </button>
                      ) : null}
                    </div>
                  ) : (
                    <Input
                      id="closing-counted"
                      type="number"
                      inputMode="decimal"
                      value={counted}
                      onChange={(e) => setCounted(e.target.value)}
                      placeholder="0"
                      className="h-12 text-right font-mono text-xl font-bold"
                      autoFocus
                    />
                  )}
                </CurrencyCard>
              </div>
              <CurrencyDrawerCounts drawers={currencyDrawers} value={ccyCounts} onChange={setCcyCounts} stage="closing"
                hideExpected={!showClosingAmounts} />
            </>
          ) : null}

          {/* -------------------------------------------------------- confirm */}
          {step === 'confirm' ? (
            <>
              {/* The cash of every drawer in one list, the company's own first. A blind close shows only the count. */}
              <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white" data-testid="currency-counts-summary">
                <p className="border-b border-slate-100 px-4 py-2.5 text-sm font-bold text-slate-800">{tx('Cash counted')}</p>
                <table className="w-full text-sm">
                  <thead>
                    <tr className="text-xs text-slate-500">
                      <th className="px-4 py-2 text-start font-medium">{tx('Currency')}</th>
                      {showClosingAmounts ? <th className="px-2 py-2 text-end font-medium">{tx('Should hold')}</th> : null}
                      <th className={`${showClosingAmounts ? 'px-2' : 'px-4'} py-2 text-end font-medium`}>{tx('You counted')}</th>
                      {showClosingAmounts ? <th className="px-4 py-2 text-end font-medium">{tx('Difference')}</th> : null}
                    </tr>
                  </thead>
                  <tbody>
                    {[
                      { currency: orgCur(), decimals: currencyDecimals(orgCur()), expected: expectedCash, counted: countedNum as number | null, difference: cashVariance },
                      ...currencyDrawers.map((d) => ({
                        currency: d.currency, decimals: d.decimals, expected: d.expected,
                        counted: countedOf(d, ccyCounts), difference: drawerDifference(d, ccyCounts),
                      })),
                    ].map((d) => {
                      const kind = differenceKind(d.difference);
                      return (
                        <tr key={d.currency} className="border-t border-slate-100 font-mono tabular-nums">
                          <td className="px-4 py-2.5 font-sans font-bold text-slate-700">{d.currency}</td>
                          {showClosingAmounts ? (
                            <td className="whitespace-nowrap px-2 py-2.5 text-end text-slate-500">
                              <span dir="ltr">{d.expected === null ? '—' : ccyAmount(d.expected, '', d.decimals)}</span>
                            </td>
                          ) : null}
                          <td className={`whitespace-nowrap ${showClosingAmounts ? 'px-2' : 'px-4'} py-2.5 text-end text-lg font-extrabold text-slate-900`}>
                            <span dir="ltr">{d.counted === null ? '—' : ccyAmount(d.counted, '', d.decimals)}</span>
                          </td>
                          {showClosingAmounts ? (
                            <td className={`whitespace-nowrap px-4 py-2.5 text-end font-bold ${
                              kind === 'shortage' ? 'text-rose-600' : kind === 'overage' ? 'text-blue-700' : 'text-emerald-600'}`}>
                              {d.difference === null ? <span className="text-slate-300">—</span>
                                : kind === null ? <span className="font-sans">{tx('Balanced')}</span>
                                  : <span dir="ltr">{d.difference > 0 ? '+' : '−'}{ccyAmount(Math.abs(d.difference), '', d.decimals)}</span>}
                            </td>
                          ) : null}
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>

              {/* Wallet and bank accounts: what the POS took in, and what the
                  provider says it holds. A blind close hides the takings, the
                  expected figure and the variance: any of them gives the answer. */}
              {accountRows.length ? (
                <div className="overflow-x-auto rounded-lg border border-slate-200 bg-white">
                  <p className="border-b border-slate-100 px-4 py-2.5 text-sm font-bold text-slate-800">
                    {posSettings?.tillBanking === false ? tx('Mobile money and card') : tx('Wallet and bank accounts')}
                  </p>
                  <table className="w-full text-sm">
                    <thead>
                      <tr className="text-xs text-slate-500">
                        <th className="px-4 py-2 text-start font-medium">{tx('Account')}</th>
                        <th className="px-2 py-2 text-end font-medium">{tx('Opening')}</th>
                        {showClosingAmounts ? <th className="px-2 py-2 text-end font-medium">{tx('Received')}</th> : null}
                        {showClosingAmounts ? <th className="px-2 py-2 text-end font-medium">{tx('Refunds')}</th> : null}
                        {anyOtherMovements ? (
                          <th
                            className="px-2 py-2 text-end font-medium"
                            title={tx('Cash banked from the drawer, settlements and transfers during this shift')}
                          >
                            {tx('Banked / moved')}
                          </th>
                        ) : null}
                        {showClosingAmounts ? <th className="px-2 py-2 text-end font-medium">{tx('Expected')}</th> : null}
                        <th className="px-2 py-2 text-end font-medium">{tx('Provider shows')}</th>
                        {showClosingAmounts ? <th className="px-4 py-2 text-end font-medium">{tx('Variance')}</th> : null}
                      </tr>
                    </thead>
                    <tbody>
                      {accountRows.map((row) => (
                        <tr key={row.accountId} className="border-t border-slate-100">
                          <td
                            className="whitespace-nowrap px-4 py-2 font-semibold text-slate-700"
                            title={row.openingKnown ? undefined : tx('No opening balance recorded')}
                          >
                            {row.accountName || row.label}
                          </td>
                          <td className="px-2 py-2 text-end font-mono tabular-nums text-slate-500">{plain(row.opening)}</td>
                          {showClosingAmounts ? <td className="px-2 py-2 text-end font-mono tabular-nums text-slate-700">{plain(row.received)}</td> : null}
                          {showClosingAmounts ? <td className="px-2 py-2 text-end font-mono tabular-nums text-slate-500">{plain(row.refunds)}</td> : null}
                          {anyOtherMovements ? (
                            <td className="px-2 py-2 text-end font-mono tabular-nums text-slate-700">
                              {row.otherMovements ? `${row.otherMovements > 0 ? '+' : '−'}${plain(Math.abs(row.otherMovements))}` : plain(0)}
                            </td>
                          ) : null}
                          {showClosingAmounts ? (
                            <td
                              className="px-2 py-2 text-end font-mono tabular-nums font-bold text-slate-900"
                              title={tx('Opening {{v1}} + received {{v2}} − refunds {{v3}}{{v4}}', { v1: plain(row.opening), v2: plain(row.received), v3: plain(row.refunds), v4: row.otherMovements ? ` ${row.otherMovements > 0 ? '+' : '−'} settlements/transfers ${plain(Math.abs(row.otherMovements))}` : '' })}
                            >
                              {plain(row.expected)}
                            </td>
                          ) : null}
                          <td className="px-2 py-2 text-end">
                            {row.accountId in uncounted ? (
                              <div className="flex items-center justify-end gap-2">
                                <input
                                  aria-label={tx('Why {{label}} was not counted', { label: row.label })}
                                  className="h-8 w-40 rounded-md border border-amber-300 bg-amber-50 px-2 text-sm"
                                  placeholder={tx('Why not counted?')}
                                  value={uncounted[row.accountId]}
                                  onChange={(e) => setUncounted((u) => ({ ...u, [row.accountId]: e.target.value }))}
                                />
                                <button
                                  type="button"
                                  className="whitespace-nowrap text-xs font-semibold text-slate-500 hover:text-slate-900"
                                  onClick={() => setUncounted((u) => { const next = { ...u }; delete next[row.accountId]; return next; })}
                                >
                                  {tx('Enter balance instead')}
                                </button>
                              </div>
                            ) : (
                              <div className="flex items-center justify-end gap-2">
                                <input
                                  aria-label={tx('Closing balance {{label}}', { label: row.label })}
                                  type="number"
                                  min="0"
                                  step="any"
                                  placeholder="—"
                                  className="h-8 w-32 rounded-md border border-slate-200 px-2 text-right font-mono text-sm"
                                  value={balances[row.accountId] ?? ''}
                                  onChange={(e) => {
                                    const next = { ...accountCounts };
                                    if (e.target.value === '') delete next[row.accountId];
                                    else next[row.accountId] = Number(e.target.value);
                                    setAccountCounts(next);
                                  }}
                                />
                                <button
                                  type="button"
                                  className="whitespace-nowrap text-xs font-semibold text-slate-500 hover:text-slate-900"
                                  onClick={() => {
                                    setAccountCounts((c) => { const next = { ...c }; delete next[row.accountId]; return next; });
                                    setUncounted((u) => ({ ...u, [row.accountId]: '' }));
                                    setShowManager(true);
                                  }}
                                >
                                  {tx('Could not check')}
                                </button>
                              </div>
                            )}
                          </td>
                          {showClosingAmounts ? <td className="px-4 py-2 text-end font-mono tabular-nums font-bold">
                            {row.variance == null ? (
                              <span className="text-slate-300">—</span>
                            ) : Math.abs(row.variance) < 0.005 ? (
                              <span className="text-emerald-600">0 ✓</span>
                            ) : (
                              <span className="text-rose-600">{row.variance > 0 ? '+' : ''}{plain(row.variance)}</span>
                            )}
                          </td> : null}
                        </tr>
                      ))}
                    </tbody>
                  </table>
                  <p className="border-t border-slate-100 px-4 py-2 text-xs text-slate-500">
                    {banking === false ? tx('Enter what each provider shows. If you cannot check an account, choose "Could not check", give the reason and get a manager to approve.')
                      : tx('Enter what each provider shows. If you cannot check an account, choose "Could not check", give the reason and get a manager to approve. Money still sitting with a provider is swept to the bank separately, under Cash and Banks → Settlements.')}{' '}
                    {banking !== false && tillUserCan('cash_session:reconcile') ? (
                      <a href="/accounts/cash-accounts/settlements" target="_blank" rel="noopener" className="font-semibold underline">{tx('Open Settlements')}</a>
                    ) : null}
                  </p>
                </div>
              ) : null}

              {problem?.focusReason ? notice : null}
              {/* A close is marked as a shortage or an overage, and the reason is kept with the shift. A blind close
                  does not say which before the shift is closed: the plain field asks for the reason then. */}
              <div className={differences.length > 0 ? `rounded-lg border px-3 py-2.5 ${DIFFERENCE_BOX[differenceTone]}` : undefined}
                data-testid="cash-difference">
                {differences.map((d) => (
                  <p key={d.currency} className="flex items-center justify-between text-sm font-bold" data-testid={`difference-${d.currency}`}>
                    <span>{d.kind === 'shortage' ? tx('Shortage') : tx('Overage')}</span>
                    <span className="font-mono text-base tabular-nums" dir="ltr">{ccyAmount(d.amount, d.currency, placesOf(d.currency))}</span>
                  </p>
                ))}
                <Label htmlFor="variance-reason" className={`text-sm font-bold ${differences.length > 0 ? 'mt-2 block' : ''}`}>
                  {differences.length > 0 ? tx('Why? Write the reason (required)') : (
                    <>
                      {tx('If the drawer or a wallet doesn’t balance, why?')}{' '}
                      <span className="font-normal text-slate-400">{tx('(only needed if it does not balance)')}</span>
                    </>
                  )}
                </Label>
                <Textarea
                  id="variance-reason"
                  ref={reasonRef}
                  rows={2}
                  value={varianceReason}
                  onChange={(e) => setVarianceReason(e.target.value)}
                  placeholder={shop ? tx('e.g. {{v1}} 5,000 short — gave wrong change', { v1: orgCur() })
                    : tx('e.g. {{v1}} 5,000 short — gave wrong change on table 4', { v1: orgCur() })}
                  className="mt-1 resize-none bg-white"
                />
              </div>

              <div>
                <Label className="text-sm font-bold">
                  {tx('Anything else worth noting?')} <span className="font-normal text-slate-400">{tx('(optional)')}</span>
                </Label>
                <Input
                  value={notes}
                  onChange={(e) => setNotes(e.target.value)}
                  placeholder={shop ? tx('e.g. The card machine was off from 3 to 4 pm')
                    : tx('e.g. Took {{v1}} 20,000 for the bread run', { v1: orgCur() })}
                  className="mt-1"
                />
              </div>

              <div className="rounded-lg border border-slate-200 bg-white p-3">
                <button
                  type="button"
                  aria-expanded={showManager}
                  className="flex w-full items-center gap-2 text-start text-sm font-semibold text-slate-600 hover:text-slate-900"
                  onClick={() => setShowManager((v) => !v)}
                >
                  <ShieldCheck className="h-4 w-4 text-slate-400" />
                  {tx('Manager sign-off')}
                  <span className="ms-auto text-xs font-normal text-slate-400">
                    {showManager ? tx('Hide') : tx('For a big difference or an unchecked account')}
                  </span>
                  <ChevronDown className={`h-4 w-4 shrink-0 text-slate-400 transition-transform ${showManager ? 'rotate-180' : ''}`} />
                </button>
                {showManager ? (
                  <div className="mt-2 space-y-2">
                    <p className="text-xs text-slate-500">
                      {tx('A manager (not you) signs off with their PIN. We ask when the cash difference is large, when a wallet/bank balance differs, or when an account could not be checked.')}
                    </p>
                    <div className="grid grid-cols-2 gap-2">
                      {approvers.length > 0 ? (
                        <select
                          aria-label={tx('Approving manager')}
                          className="h-10 rounded-md border border-input bg-background px-3 text-sm"
                          value={approverId}
                          onChange={(e) => setApproverId(e.target.value)}
                        >
                          <option value="">{tx('Select…')}</option>
                          {approvers.map((u) => <option key={u.id} value={u.id}>{[u.firstName, u.lastName].filter(Boolean).join(' ')}</option>)}
                        </select>
                      ) : (
                        <Input
                          value={approverEmail}
                          onChange={(e) => setApproverEmail(e.target.value)}
                          placeholder={tx('Manager email')}
                          autoComplete="off"
                        />
                      )}
                      <Input
                        type="password"
                        value={managerPin}
                        onChange={(e) => setManagerPin(e.target.value)}
                        placeholder={tx('Manager PIN')}
                        autoComplete="one-time-code"
                      />
                    </div>
                  </div>
                ) : null}
              </div>
            </>
          ) : null}

          {/* ----------------------------------------------------------- done */}
          {step === 'done' && result ? (
            <>
              <div
                className={
                  'rounded-xl border-2 p-4 text-center ' +
                  (variance === 0
                    ? (currencyOff ? 'border-amber-300 bg-amber-50' : 'border-emerald-300 bg-emerald-50')
                    : variance > 0
                      ? 'border-blue-300 bg-blue-50'
                      : 'border-rose-300 bg-rose-50')
                }
              >
                <p className="text-xs font-bold uppercase tracking-wide text-slate-500">
                  {/* ADR-S106: with another currency over or short, say which cash it is that balanced. */}
                  {variance === 0
                    ? (currencyOff ? tx('{{ccy}} cash balanced', { ccy: orgCur() }) : tx('The drawer balanced'))
                    : variance > 0 ? tx('Overage') : tx('Shortage')}
                </p>
                <p
                  className={
                    'mt-1 font-mono text-3xl font-extrabold ' +
                    (variance === 0 ? (currencyOff ? 'text-amber-700' : 'text-emerald-700') : variance > 0 ? 'text-blue-700' : 'text-rose-700')
                  }
                >
                  {fmt(Math.abs(variance))}
                </p>
              </div>

              <div className="space-y-1 rounded-lg border border-slate-200 bg-white p-3 text-sm">
                <div className="flex justify-between">
                  <span className="text-slate-500">{tx('You counted')}</span>
                  <span className="font-mono font-bold">{fmt(result.closingCounted)}</span>
                </div>
                <div className="flex justify-between">
                  <span className="text-slate-500">{tx('System expected')}</span>
                  <span className="font-mono font-bold">{fmt(result.closingExpected)}</span>
                </div>
              </div>
              {/* ADR-S106: each other currency as it was counted, with what it should have held. */}
              {Array.isArray((result as any).currencies) && (result as any).currencies.length > 0 ? (
                <div className="space-y-1 rounded-lg border border-slate-200 bg-white p-3 text-sm" data-testid="currency-close-result">
                  {((result as any).currencies as Array<Record<string, any>>).map((c) => {
                    const diff = Number(c.difference ?? 0);
                    const places = currencyDrawers.find((d) => d.currency === c.currency)?.decimals ?? 2;
                    return (
                      <div key={c.currency} className="flex justify-between" dir="ltr">
                        <span className="text-slate-500">
                          {c.currency} · {tx('expected')} {ccyAmount(c.expected ?? 0, '', places)}
                        </span>
                        <span className="font-mono font-bold">
                          {ccyAmount(c.counted ?? 0, c.currency, places)}
                          {Math.abs(diff) > 1e-9 ? (
                            <span className={`ms-2 text-xs ${diff < 0 ? 'text-rose-600' : 'text-blue-700'}`}>
                              {differenceKind(diff) === 'shortage' ? tx('Shortage') : tx('Overage')} {ccyAmount(Math.abs(diff), '', places)}
                            </span>
                          ) : null}
                        </span>
                      </div>
                    );
                  })}
                </div>
              ) : null}

              {result.varianceReason ? (
                <p className="rounded-lg border border-slate-200 p-3 text-sm break-words" data-testid="close-reason">
                  <span className="text-slate-500">{tx('Reason')}:</span> <span className="font-semibold">{result.varianceReason}</span>
                </p>
              ) : null}

              {result.varianceStatus === 'pending_review' ? (
                <Notice tone="warn" title={tx('A manager will review this difference')}>
                  <p>{tx('Nothing more for you to do — the shift is closed and flagged for review.')}</p>
                </Notice>
              ) : null}
              {variance === 0 && !currencyOff ? (
                <Notice tone="ok" title={tx('Nice count')}>
                  <p>{tx('Cash on hand matched the books exactly.')}</p>
                </Notice>
              ) : null}

              {/* Closing summary — shown, not printed. The cashier decides. */}
              {paper ? (
                <div className="rounded-xl border border-slate-200">
                  <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-100 px-3 py-2.5">
                    <p className="flex items-center gap-2 text-sm font-bold text-slate-800">
                      <Printer className="h-4 w-4 text-slate-500" /> {tx('Print the closing summary?')}
                    </p>
                    <div className="flex items-center gap-2">
                      {printed ? (
                        <span className="text-[11px] font-bold uppercase tracking-wide text-emerald-600">{tx('Printed')}</span>
                      ) : null}
                      <Button
                        size="sm"
                        onClick={printSummary}
                        disabled={printing}
                        style={{ background: '#16a34a' }}
                      >
                        <Printer className="mr-1 h-4 w-4" />
                        {printing ? tx('Sending…') : printed ? tx('Print again') : tx('Print summary')}
                      </Button>
                    </div>
                  </div>
                  <div className="flex justify-center bg-slate-200 p-4">
                    <iframe
                      ref={paperRef}
                      srcDoc={paper.html}
                      title={tx('Closing summary preview')}
                      className="bg-white shadow-md"
                      style={{ width: 340, height: paperH }}
                      onLoad={fitPaper}
                    />
                  </div>
                </div>
              ) : null}
            </>
          ) : null}
        </div>

        {/* ---------------------------------------------------------- footer */}
        <DialogFooter className="border-t border-slate-100 px-6 py-4">
          {step === 'check' ? (
            <>
              <Button variant="ghost" onClick={onClose}>{tx('Not yet')}</Button>
              <Button onClick={() => { setProblem(null); setStep('count'); }} disabled={!ready}>
                {tx('Count the drawer')} <ArrowRight className="ml-1 h-4 w-4" />
              </Button>
            </>
          ) : null}

          {step === 'count' ? (
            <>
              <Button variant="ghost" onClick={() => setStep('check')}>
                <ArrowLeft className="mr-1 h-4 w-4" /> {tx('Back')}
              </Button>
              <Button onClick={() => { setProblem(null); if (!currencyCountProblem()) setStep('confirm'); }} disabled={!countedValid}>
                {tx('Review')} <ArrowRight className="ml-1 h-4 w-4" />
              </Button>
            </>
          ) : null}

          {step === 'confirm' ? (
            <>
              <Button variant="ghost" onClick={() => setStep('count')}>
                <ArrowLeft className="mr-1 h-4 w-4" /> {tx('Change the count')}
              </Button>
              <Button onClick={submit} disabled={closeShift.isPending} style={{ background: '#dc2626' }}>
                {closeShift.isPending ? (
                  <><Loader2 className="mr-1 h-4 w-4 animate-spin" /> {tx('Closing…')}</>
                ) : (
                  tx('Close shift')
                )}
              </Button>
            </>
          ) : null}

          {step === 'done' ? (
            <>
              {/* The summary builds itself on this step; this is the retry path
                  for the rare case where it did not. */}
              {!paper ? (
                <Button variant="ghost" onClick={showSummary}>
                  <Printer className="mr-1 h-4 w-4" /> {tx('Closing summary')}
                </Button>
              ) : null}
              <Button onClick={finish}>{printed ? tx('Done') : tx('Done — skip printing')}</Button>
            </>
          ) : null}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
