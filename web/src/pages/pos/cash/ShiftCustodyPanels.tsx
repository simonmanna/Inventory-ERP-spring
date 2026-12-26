/**
 * Manager-side shift custody controls on the Cash Register page.
 *
 *  - Force-close: a shift left open by another cashier is closed by a manager
 *    with a blind count and a reason. Closed shifts are never reopened.
 *  - Bank closed-shift cash: after the Z-read the counted cash still sits on the
 *    drawer ledger. Banking it posts drawer → bank without touching the frozen
 *    shift, and only while no shift is open on the register.
 */
import React, { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { Landmark, ShieldAlert } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { apiErrorMessage } from '@/lib/api-error';
import { useAuthStore } from '@/stores/auth.store';
import { useCashAccounts } from '@/features/accounting/api';
import { useForceCloseShift, useRecordBankDeposit } from '../api';
import type { CashSession, SessionHistoryItem } from '../types';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';
import { CurrencyDrawerCounts } from '../CurrencyDrawerCounts';
import { closingCounts, drawersOfShift, EMPTY_DRAWER_COUNTS, type DrawerCountState } from '@/features/pos/currency-drawers';
import { useSessionReconciliation, type ReconCurrency } from '@/features/pos/session-reconciliation';
import { ccyAmount } from '@/features/pos/till-currency';
import { useTillCurrencies } from '@/features/pos/till-currency-api';

const cur = () => useAuthStore.getState().organization?.currencyCode ?? 'UGX';
const fmt = (n: number | string | null | undefined) => `${cur()} ${Number(n ?? 0).toLocaleString()}`;

export const ForceCloseCard: React.FC<{ session: CashSession; onDone: () => void }> = ({ session, onDone }) => {
  const canForce = useAuthStore((s) => s.hasPermission('cash_session:force_close'));
  const forceClose = useForceCloseShift();
  const [open, setOpen] = useState(false);
  const [counted, setCounted] = useState('');
  const [reason, setReason] = useState('');
  const [varianceReason, setVarianceReason] = useState('');
  // ADR-S106: the shift's drawers of other currencies are counted too (blind, like the cash).
  const { data: recon } = useSessionReconciliation(open ? session.id : undefined, 60_000);
  const { data: tillData } = useTillCurrencies(session.cashRegisterId, session.id, open);
  const currencyDrawers = useMemo(() => drawersOfShift(recon?.currencies, tillData), [recon, tillData]);
  const [ccyCounts, setCcyCounts] = useState<DrawerCountState>(EMPTY_DRAWER_COUNTS);

  const submit = async () => {
    const amount = Number(counted);
    if (counted.trim() === '' || !(amount >= 0)) { toast.error(tx('Enter the cash counted in the drawer')); return; }
    if (!reason.trim()) { toast.error(tx('Say why this shift is being force-closed')); return; }
    const drawerCounts = closingCounts(currencyDrawers, ccyCounts);
    if (drawerCounts.missing.length > 0) {
      toast.error(tx('Enter what the drawer holds in {{list}}. Enter 0 when it is empty.', { list: drawerCounts.missing.join(', ') }));
      return;
    }
    if (drawerCounts.invalid.length > 0) { toast.error(tx('Check the amount entered for {{list}}.', { list: drawerCounts.invalid.join(', ') })); return; }
    try {
      await forceClose.mutateAsync({
        sessionId: session.id,
        closingCounted: amount,
        notes: reason.trim(),
        varianceReason: varianceReason.trim() || undefined,
        closingCurrencies: drawerCounts.counts.length > 0 ? drawerCounts.counts : undefined,
      });
      toast.success(tx('Shift force-closed and Z-report stored'));
      setOpen(false);
      onDone();
    } catch (err) {
      toast.error(apiErrorMessage(err, 'Force-close failed'));
    }
  };

  return (
    <div className="rounded-lg border border-amber-200 bg-amber-50 p-4">
      <div className="flex items-start justify-between gap-3">
        <div className="text-sm text-amber-900">
          <p className="flex items-center gap-2 font-semibold"><ShieldAlert className="h-4 w-4" /> {tx('This register is open under another cashier')}</p>
          <p className="text-amber-800">
            {tx('Open since')} {session.openedAt ? dateTime(session.openedAt) : '—'}{tx('. You can close it with the ordinary count above — the shift records who closed it. Force-close is the blind-count route: you count without seeing the expected figure and become the approver of any variance.')}
          </p>
        </div>
        {canForce && (
          <Button variant="outline" className="border-amber-400 text-amber-900" onClick={() => { setCounted(''); setReason(''); setVarianceReason(''); setCcyCounts(EMPTY_DRAWER_COUNTS); setOpen(true); }}>
            {tx('Force close')}
          </Button>
        )}
      </div>

      <Dialog open={open} onOpenChange={(o) => { if (!forceClose.isPending) setOpen(o); }}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>{tx('Force-close shift')}</DialogTitle>
            <DialogDescription>
              {tx('Count the drawer without looking at the expected figure. You approve any variance, so you cannot be the cashier of this shift. Wallet and bank balances must still be entered by the cashier\'s normal close; if they cannot be, close from the POS with "Could not check".')}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-3">
            <div>
              <Label>{tx('Cash counted (')}{cur()})</Label>
              <Input type="number" min={0} value={counted} onChange={(e) => setCounted(e.target.value)} className="text-right font-mono" autoFocus />
            </div>
            <CurrencyDrawerCounts drawers={currencyDrawers} value={ccyCounts} onChange={setCcyCounts} stage="closing" hideExpected />
            <div>
              <Label>{tx('Why is this shift being force-closed?')}</Label>
              <Textarea rows={2} value={reason} onChange={(e) => setReason(e.target.value)} placeholder={tx('e.g. Cashier left at end of day without closing')} />
            </div>
            <div>
              <Label>{tx('Variance explanation')} <span className="font-normal text-slate-400">{tx('(if the count differs)')}</span></Label>
              <Input value={varianceReason} onChange={(e) => setVarianceReason(e.target.value)} />
            </div>
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={() => setOpen(false)} disabled={forceClose.isPending}>{tx('Cancel')}</Button>
            <Button onClick={submit} disabled={forceClose.isPending}>{forceClose.isPending ? tx('Closing…') : tx('Force close')}</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
};

export const BankClosedShiftCard: React.FC<{ registerId: string; lastClosed: SessionHistoryItem | null; onDone: () => void }> = ({ registerId, lastClosed, onDone }) => {
  const canBank = useAuthStore((s) => s.hasPermission('cash_session:reconcile'));
  const { data: cashAccounts = [], refetch } = useCashAccounts(canBank);
  const bankDeposit = useRecordBankDeposit();
  const [open, setOpen] = useState(false);
  const [amount, setAmount] = useState('');
  const [destinationAccountId, setDestinationAccountId] = useState('');
  const [reference, setReference] = useState('');
  const [exchangeRate, setExchangeRate] = useState('');
  // ADR-S106: '' banks the company's own drawer; a code banks that drawer of the closed shift.
  const [ccy, setCcy] = useState('');
  const [receivedAmount, setReceivedAmount] = useState('');
  const { data: closedDetail, refetch: refetchDetail } = useQuery({
    queryKey: ['cash-session', 'detail', lastClosed?.id],
    enabled: !!lastClosed?.id && canBank,
    queryFn: async () => (await api.get<{ currencies?: ReconCurrency[] }>(`/cash-sessions/${lastClosed?.id}`)).data,
    staleTime: 30_000,
  });
  const otherDrawers = (closedDetail?.currencies ?? []).filter((c) => Number(c.ledgerBalance ?? 0) > 0);
  const banked = otherDrawers.find((c) => c.currency === ccy);

  const drawer = useMemo(() => (cashAccounts as any[]).find((a) => a.cashRegister?.id === registerId), [cashAccounts, registerId]);
  const allBanks = useMemo(() => (cashAccounts as any[]).filter((a) => a.accountType === 'bank' && !a.cashRegister), [cashAccounts]);
  const currencyOf = (a: any): string => {
    const code = (a?.currencyCode || a?.currencyId || '').toString().toUpperCase();
    return code && code !== cur().toUpperCase() ? code : '';
  };
  const banks = ccy ? allBanks.filter((b) => ['', ccy].includes(currencyOf(b))) : allBanks;
  const inDrawer = ccy ? Number(banked?.ledgerBalance ?? 0) : Number(drawer?.balance ?? 0);
  const baseInDrawer = Number(drawer?.balance ?? 0);
  // FX-4: banking into a bank account held in a foreign currency takes an optional rate (blank = the rate table).
  const base = cur();
  const chosenBank = banks.find((b) => b.id === destinationAccountId);
  const bankCurrency: string = (chosenBank?.currencyCode || chosenBank?.currencyId || '').toString().toUpperCase();
  const foreignBank = !ccy && !!bankCurrency && bankCurrency !== base.toUpperCase();
  /** Cash of another currency into a bank in the company's currency: an exchange. */
  const exchanged = !!ccy && !!chosenBank && currencyOf(chosenBank) === '';

  if (!lastClosed || !(baseInDrawer > 0 || otherDrawers.length > 0)) return null;

  const start = (code: string, holds: number) => {
    setCcy(code); setAmount(String(holds)); setDestinationAccountId(''); setReference(''); setExchangeRate('');
    setReceivedAmount(''); setOpen(true);
  };

  const submit = async () => {
    const amt = Number(amount);
    if (!(amt > 0) || amt > inDrawer) {
      toast.error(tx('Enter an amount up to {{v1}}', { v1: ccy ? ccyAmount(inDrawer, ccy, banked?.decimals ?? 2) : fmt(inDrawer) }));
      return;
    }
    const bank = banks.find((b) => b.id === destinationAccountId);
    if (!bank) { toast.error(tx('Choose the bank account')); return; }
    if (exchanged && !(Number(receivedAmount) > 0)) { toast.error(tx('Enter what the bank credited in {{ccy}}', { ccy: base })); return; }
    try {
      await bankDeposit.mutateAsync({ sessionId: lastClosed.id, amount: amt, destinationAccountId: bank.id, bankName: bank.bankName || bank.name, reference: reference.trim() || undefined, currency: ccy || undefined, receivedAmount: exchanged ? Number(receivedAmount) : undefined, exchangeRate: foreignBank && Number(exchangeRate) > 0 ? Number(exchangeRate) : undefined });
      toast.success(tx('Deposit recorded'));
      setOpen(false);
      await Promise.all([refetch(), refetchDetail()]);
      onDone();
    } catch (err) {
      toast.error(apiErrorMessage(err, tx('Deposit failed')));
    }
  };

  return (
    <div className="rounded-lg border border-amber-200 bg-amber-50 p-4 space-y-3">
      {baseInDrawer > 0 ? (
        <div className="flex items-center justify-between gap-3">
          <div className="text-sm text-amber-900">
            <p className="font-semibold">{fmt(baseInDrawer)} {tx('is still on this drawer\'s books')}</p>
            <p className="text-amber-800">{tx('Bank it before opening with a smaller float: the opening count cannot be below the drawer ledger.')}</p>
          </div>
          {canBank && (
            <Button variant="outline" className="border-amber-400 text-amber-900" onClick={() => start('', baseInDrawer)}>
              <Landmark className="h-4 w-4 mr-1" /> {tx('Bank it')}
            </Button>
          )}
        </div>
      ) : null}
      {/* ADR-S106: what the closed shift's drawers of other currencies still hold. The next shift opens with it. */}
      {otherDrawers.map((d) => (
        <div key={d.currency} className="flex items-center justify-between gap-3" data-testid={`bank-drawer-${d.currency}`}>
          <p className="text-sm font-semibold text-amber-900" dir="ltr">
            {ccyAmount(d.ledgerBalance ?? 0, d.currency, d.decimals)} <span className="font-normal">{tx('is still in the drawer')}</span>
          </p>
          <Button variant="outline" className="border-amber-400 text-amber-900" onClick={() => start(d.currency, Number(d.ledgerBalance ?? 0))}>
            <Landmark className="h-4 w-4 mr-1" /> {tx('Bank it')}
          </Button>
        </div>
      ))}

      <Dialog open={open} onOpenChange={(o) => { if (!bankDeposit.isPending) setOpen(o); }}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>{tx('Bank drawer cash')}</DialogTitle>
            <DialogDescription>{tx('The closed shift and its Z-report are not changed; this posts the deposit from the drawer to the bank.')}</DialogDescription>
          </DialogHeader>
          <div className="space-y-3">
            <div>
              <Label>{tx('Amount (')}{ccy || cur()})</Label>
              <Input type="number" min={0} max={inDrawer} value={amount} onChange={(e) => setAmount(e.target.value)} className="text-right font-mono" />
            </div>
            <div>
              <Label>{tx('Bank account')}</Label>
              <select className="w-full h-10 rounded-md border border-slate-200 bg-white px-3 text-sm" value={destinationAccountId} onChange={(e) => setDestinationAccountId(e.target.value)}>
                <option value="">{tx('Choose…')}</option>
                {banks.map((b) => <option key={b.id} value={b.id}>{b.code} · {b.name}</option>)}
              </select>
            </div>
            {foreignBank && (
              <div>
                <Label>{tx('Exchange rate (optional)')} <span className="font-normal text-slate-400">1 {bankCurrency} = ? {base}</span></Label>
                <Input type="number" min={0} step="any" value={exchangeRate} onChange={(e) => setExchangeRate(e.target.value)} placeholder={tx('rate table')} className="text-right font-mono" />
              </div>
            )}
            {exchanged && (
              <div>
                <Label>{tx('Amount the bank credited ({{ccy}})', { ccy: base })}</Label>
                <Input type="number" min={0} step="any" value={receivedAmount} onChange={(e) => setReceivedAmount(e.target.value)} className="text-right font-mono" />
                <p className="mt-1 text-xs text-slate-500">{tx('The bank exchanged the {{ccy}}. Enter the amount on the deposit slip.', { ccy })}</p>
              </div>
            )}
            <div>
              <Label>{tx('Deposit slip reference')} <span className="font-normal text-slate-400">{tx('(optional)')}</span></Label>
              <Input value={reference} onChange={(e) => setReference(e.target.value)} />
            </div>
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={() => setOpen(false)} disabled={bankDeposit.isPending}>{tx('Cancel')}</Button>
            <Button onClick={submit} disabled={bankDeposit.isPending}>{bankDeposit.isPending ? tx('Recording…') : tx('Record deposit')}</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
};
