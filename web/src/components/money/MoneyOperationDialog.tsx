import { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router';
import { ArrowDownLeft, ArrowLeftRight, ArrowUpRight, ChevronRight, ExternalLink, Info, Loader2 } from 'lucide-react';
import { toast } from 'sonner';
import {
  useCashAccounts, useCashFlowDeposit, useCashFlowOperationTypes, useCashFlowWithdraw, useTreasuryTransfer,
  type CashAccount,
} from '@/features/accounting/api';
import { apiErrorMessage } from '@/lib/api-error';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { formatAmount, useAmountCurrency, useOrgToday } from './money-ui';
import { tx } from '@/lib/i18n/tx';

export type MoneyOperationMode = 'in' | 'out' | 'transfer';

const TITLES: Record<MoneyOperationMode, { title: string; icon: typeof ArrowDownLeft }> = {
  in: { title: tx('Record other money in'), icon: ArrowDownLeft },
  out: { title: tx('Record other money out'), icon: ArrowUpRight },
  transfer: { title: tx('Transfer between accounts'), icon: ArrowLeftRight },
};

/** Money that has its own workflow — send people there instead of posting a manual entry. */
const ELSEWHERE: Record<'in' | 'out', { label: string; hint: string; href: string }[]> = {
  in: [
    { label: tx('A POS sale'), hint: tx('Recorded automatically when the cashier charges the order'), href: '/pos/terminal' },
    { label: tx('A customer paying an invoice'), hint: tx('Use Receipts so the invoice is marked paid'), href: '/payments' },
    { label: tx('Card or mobile-money payout to the bank'), hint: tx('Use Settlements so fees are recorded'), href: '/accounts/cash-accounts/settlements' },
  ],
  out: [
    { label: tx('Pay a supplier invoice'), hint: tx('Use Supplier Payments so the bill is cleared'), href: '/supplier-payments' },
    { label: tx('Record a business expense'), hint: tx('Use Expenses for approvals and receipts'), href: '/expenses' },
    { label: tx('Pay salaries'), hint: tx('Use Payroll'), href: '/hr/payroll' },
    { label: tx('Bank cash from a register'), hint: tx('Use the register page so the shift is updated'), href: '/pos/cash-registers' },
  ],
};

/** Operation types that duplicate a dedicated workflow above. */
const HIDDEN_OPERATIONS = new Set(['expense']);

export function MoneyOperationDialog({
  mode, open, onClose, defaultAccountId,
}: {
  mode: MoneyOperationMode;
  open: boolean;
  onClose: () => void;
  defaultAccountId?: string;
}) {
  const navigate = useNavigate();
  const { data: accounts = [] } = useCashAccounts();
  const { data: operationTypes } = useCashFlowOperationTypes(open && mode !== 'transfer');
  const deposit = useCashFlowDeposit();
  const withdraw = useCashFlowWithdraw();
  const transfer = useTreasuryTransfer();
  const currency = useAmountCurrency();
  // Default and latest allowed date are the organisation's today, not UTC's.
  const today = useOrgToday();

  const [step, setStep] = useState<'purpose' | 'details' | 'review'>('details');
  const [operation, setOperation] = useState('');
  const [accountId, setAccountId] = useState('');
  const [toAccountId, setToAccountId] = useState('');
  const [counterpartId, setCounterpartId] = useState('');
  const [amount, setAmount] = useState('');
  const [date, setDate] = useState(today);
  const [reference, setReference] = useState('');
  const [note, setNote] = useState('');
  const [rate, setRate] = useState('');
  const [received, setReceived] = useState('');

  useEffect(() => {
    if (!open) return;
    setStep(mode === 'transfer' ? 'details' : 'purpose');
    setOperation(''); setCounterpartId(''); setAmount(''); setDate(today); setReference(''); setNote(''); setRate(''); setReceived('');
    setAccountId(defaultAccountId ?? '');
    setToAccountId('');
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, mode, defaultAccountId]);

  // Register drawers move only through their shift; never offered here.
  const eligible = useMemo(
    () => (accounts as CashAccount[]).filter((a) => !(a.restrictions ?? []).includes('drawer') && !a.cashRegister),
    [accounts],
  );
  const byId = (id: string) => eligible.find((a) => a.id === id);
  const source = byId(accountId);
  const destination = byId(toAccountId);
  const ops = (mode === 'in' ? operationTypes?.deposit : operationTypes?.withdrawal)?.filter((o) => !HIDDEN_OPERATIONS.has(o.key)) ?? [];
  const op = ops.find((o) => o.key === operation);
  const counterpart = op?.accounts.find((a) => a.id === counterpartId);
  const n = Number(amount);
  // ADR-S076: a foreign-currency account moves money in its own currency; its balance is shown in that currency.
  const foreign = (a?: CashAccount) => !!a && !!a.currencyState && a.currencyState !== 'functional';
  const ccyOf = (a?: CashAccount) => (foreign(a) ? a!.currencyCode ?? currency : currency);
  // null: the drawer of an open shift, whose cash is not told to someone who counts blind
  const available = (a: CashAccount) => (a.balance === null || !foreign(a) ? a.balance : a.foreignBalance ?? '0');
  const sourceCcy = ccyOf(source);
  const destCcy = ccyOf(destination);
  const crossCurrency = mode === 'transfer' && !!source && !!destination && sourceCcy !== destCcy;
  const undesignated = [source, mode === 'transfer' ? destination : undefined].find((a) => a?.currencyState === 'undesignated');
  const r = Number(rate);
  const got = Number(received);
  const needsFunds = mode === 'out' || mode === 'transfer';
  const insufficient = needsFunds && source && available(source) !== null && n > Number(available(source));
  const pending = deposit.isPending || withdraw.isPending || transfer.isPending;
  const fmt = (v: string | number, ccy: string | null | undefined = currency) => formatAmount(v, ccy ?? currency);
  const fmtAcct = (a: CashAccount) => { const held = available(a); return held === null ? '—' : fmt(held, ccyOf(a)); };

  const detailsValid = n > 0 && !!accountId && !!date && !insufficient && !undesignated && (!rate || r > 0) && (
    mode === 'transfer'
      ? !!toAccountId && toAccountId !== accountId && (!crossCurrency || got > 0)
      : !!operation && !!counterpartId && !!note.trim()
  );

  const summary = (() => {
    if (!source) return '';
    if (mode === 'transfer') {
      return destination
        ? crossCurrency
          ? `Send ${fmt(n, sourceCcy)} from ${source.name} and receive ${fmt(got, destCcy)} in ${destination.name}. Any difference from the books' value is recorded as an exchange gain or loss.`
          : `Transfer ${fmt(n, sourceCcy)} from ${source.name} to ${destination.name}. ${source.name} goes down, ${destination.name} goes up. Total money is unchanged.`
        : '';
    }
    const label = op?.label ?? 'Operation';
    return mode === 'in'
      ? `Record ${fmt(n, sourceCcy)} coming into ${source.name} as “${label}” (booked against ${counterpart?.name ?? 'the selected account'}). Total money goes up.`
      : `Record ${fmt(n, sourceCcy)} leaving ${source.name} as “${label}” (booked against ${counterpart?.name ?? 'the selected account'}). Total money goes down.`;
  })();

  const submit = async () => {
    if (pending) return;
    try {
      if (mode === 'transfer') {
        await transfer.mutateAsync({
          fromAccountId: accountId, toAccountId, amount: n, date, reference: reference.trim() || undefined,
          receivedAmount: crossCurrency ? got : undefined,
          exchangeRate: crossCurrency && foreign(destination) && rate ? r : undefined,
        });
        toast.success(tx('Transfer recorded'));
      } else {
        const description = [note.trim(), reference.trim() ? `ref ${reference.trim()}` : ''].filter(Boolean).join(' · ');
        const input = {
          accountId, counterpartAccountId: counterpartId, operationType: operation, amount: n, description, date,
          exchangeRate: foreign(source) && rate ? r : undefined,
        };
        if (mode === 'in') await deposit.mutateAsync(input); else await withdraw.mutateAsync(input);
        toast.success(mode === 'in' ? tx('Money in recorded') : tx('Money out recorded'));
      }
      onClose();
    } catch (err) {
      toast.error(apiErrorMessage(err, tx('The operation was not recorded')));
    }
  };

  const Icon = TITLES[mode].icon;

  return (
    <Dialog open={open} onOpenChange={(v) => { if (!v && !pending) onClose(); }}>
      <DialogContent className="max-h-[92vh] overflow-y-auto sm:max-w-lg">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><Icon className="h-5 w-5" aria-hidden /> {TITLES[mode].title}</DialogTitle>
          <DialogDescription>
            {mode === 'transfer'
              ? tx('Move money between your own cash, bank and mobile-money accounts. Register drawers move only through their shifts.')
              : tx('Use this only for money not already recorded through POS sales, customer receipts, supplier payments, expenses, payroll or settlements.')}
          </DialogDescription>
        </DialogHeader>

        {step === 'purpose' && mode !== 'transfer' ? (
          <div className="space-y-4">
            <div>
              <p className="mb-2 text-xs font-medium text-muted-foreground">{tx('Is this one of these? They have their own screen:')}</p>
              <ul className="space-y-1.5">
                {ELSEWHERE[mode].map((e) => (
                  <li key={e.href}>
                    <button
                      type="button"
                      onClick={() => { onClose(); navigate(e.href); }}
                      className="flex min-h-[44px] w-full items-center justify-between gap-3 rounded-lg border px-3 py-2 text-left text-sm hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    >
                      <span>
                        <span className="font-medium text-foreground">{e.label}</span>
                        <span className="block text-xs text-muted-foreground">{e.hint}</span>
                      </span>
                      <ExternalLink className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden />
                    </button>
                  </li>
                ))}
              </ul>
            </div>
            <div>
              <p className="mb-2 text-xs font-medium text-muted-foreground">{tx('Otherwise, continue here:')}</p>
              {!operationTypes ? (
                <div className="flex items-center gap-2 text-sm text-muted-foreground"><Loader2 className="h-4 w-4 animate-spin" /> {tx('Loading…')}</div>
              ) : (
                <ul className="space-y-1.5">
                  {ops.map((o) => (
                    <li key={o.key}>
                      <button
                        type="button"
                        onClick={() => { setOperation(o.key); setCounterpartId(o.accounts.length === 1 ? o.accounts[0].id : ''); setStep('details'); }}
                        className="flex min-h-[44px] w-full items-center justify-between gap-3 rounded-lg border px-3 py-2 text-left text-sm font-medium hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                      >
                        {o.label}
                        <ChevronRight className="h-4 w-4 text-muted-foreground" aria-hidden />
                      </button>
                    </li>
                  ))}
                </ul>
              )}
            </div>
          </div>
        ) : null}

        {step === 'details' ? (
          <form
            className="space-y-4"
            onSubmit={(e) => { e.preventDefault(); if (detailsValid) setStep('review'); }}
          >
            {mode !== 'transfer' && op ? (
              <p className="flex items-center justify-between rounded-lg bg-muted px-3 py-2 text-sm">
                <span><span className="text-muted-foreground">{tx('Purpose:')}</span> <strong>{op.label}</strong></span>
                <Button type="button" variant="ghost" size="sm" onClick={() => setStep('purpose')}>{tx('Change')}</Button>
              </p>
            ) : null}

            <div className="space-y-1.5">
              <Label htmlFor="money-op-account">{mode === 'in' ? tx('Receive into') : mode === 'out' ? tx('Pay from') : tx('From')}</Label>
              <select id="money-op-account" required className="min-h-[44px] w-full rounded-md border bg-background px-3 text-sm" value={accountId} onChange={(e) => setAccountId(e.target.value)}>
                <option value="">{tx('Choose account')}</option>
                {eligible.map((a) => <option key={a.id} value={a.id}>{a.name} — {fmtAcct(a)}</option>)}
              </select>
            </div>

            {mode === 'transfer' ? (
              <div className="space-y-1.5">
                <Label htmlFor="money-op-to">{tx('To')}</Label>
                <select id="money-op-to" required className="min-h-[44px] w-full rounded-md border bg-background px-3 text-sm" value={toAccountId} onChange={(e) => setToAccountId(e.target.value)}>
                  <option value="">{tx('Choose account')}</option>
                  {eligible.filter((a) => a.id !== accountId).map((a) => <option key={a.id} value={a.id}>{a.name} — {fmtAcct(a)}</option>)}
                </select>
              </div>
            ) : op ? (
              <div className="space-y-1.5">
                <Label htmlFor="money-op-counterpart">{tx('Accounting account')}</Label>
                <select id="money-op-counterpart" required className="min-h-[44px] w-full rounded-md border bg-background px-3 text-sm" value={counterpartId} onChange={(e) => setCounterpartId(e.target.value)}>
                  <option value="">{op.accounts.length ? tx('Choose account') : tx('No eligible account — add one to the chart of accounts')}</option>
                  {op.accounts.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}
                </select>
                <p className="text-xs text-muted-foreground">{tx('Where this is recorded in the books (')}{op.accounts[0]?.classification ?? 'ledger'} {tx('account).')}</p>
              </div>
            ) : null}

            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="money-op-amount">{crossCurrency ? tx('Amount sent') : tx('Amount')}{sourceCcy ? ` (${sourceCcy})` : ''}</Label>
                <Input id="money-op-amount" type="number" inputMode="decimal" step="0.01" min="0.01" required value={amount} onChange={(e) => setAmount(e.target.value)} />
                {source && needsFunds ? (
                  <p className={insufficient ? 'text-xs font-medium text-destructive' : 'text-xs text-muted-foreground'}>
                    {insufficient ? tx('More than is available: ') : tx('Available: ')}{fmtAcct(source)}
                  </p>
                ) : null}
              </div>
              <div className="space-y-1.5">
                <Label htmlFor="money-op-date">{tx('Date')}</Label>
                <Input id="money-op-date" type="date" required value={date} max={today} onChange={(e) => setDate(e.target.value)} />
              </div>
            </div>

            {undesignated ? (
              <p className="rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive">
                {undesignated.name}{tx(' holds balances of unknown currency. Designate its ')}{undesignated.currencyCode}{tx(' balance under Accounting → Foreign-currency accounts first.')}
              </p>
            ) : null}

            {crossCurrency || (mode !== 'transfer' && foreign(source)) ? (
              <div className="grid gap-4 sm:grid-cols-2">
                {crossCurrency ? (
                  <div className="space-y-1.5">
                    <Label htmlFor="money-op-received">{tx('Amount received')} ({destCcy})</Label>
                    <Input id="money-op-received" type="number" inputMode="decimal" step="0.01" min="0.01" required value={received} onChange={(e) => setReceived(e.target.value)} />
                  </div>
                ) : null}
                {mode !== 'transfer' || foreign(destination) ? (
                  <div className="space-y-1.5">
                    <Label htmlFor="money-op-rate">
                      {tx('Exchange rate')} <span className="font-normal text-muted-foreground">{tx('(optional)')}</span>
                    </Label>
                    <Input id="money-op-rate" type="number" inputMode="decimal" step="any" min="0" value={rate} onChange={(e) => setRate(e.target.value)} placeholder={`1 ${mode === 'transfer' ? destCcy : sourceCcy} = ? ${currency ?? ''}`} />
                    <p className="text-xs text-muted-foreground">{tx('Leave blank to use the rate table.')}</p>
                  </div>
                ) : null}
              </div>
            ) : null}

            <div className="space-y-1.5">
              <Label htmlFor="money-op-ref">{tx('Reference')} <span className="font-normal text-muted-foreground">{tx('(optional)')}</span></Label>
              <Input id="money-op-ref" value={reference} onChange={(e) => setReference(e.target.value)} placeholder={tx('Bank slip, transaction ID…')} />
            </div>

            {mode !== 'transfer' ? (
              <div className="space-y-1.5">
                <Label htmlFor="money-op-note">{tx('Description')}</Label>
                <Input id="money-op-note" required value={note} onChange={(e) => setNote(e.target.value)} placeholder={mode === 'in' ? tx('e.g. Capital from owner') : tx('e.g. Monthly bank charges')} />
              </div>
            ) : null}

            <DialogFooter className="gap-2">
              <Button type="button" variant="ghost" className="min-h-[44px]" onClick={onClose}>{tx('Cancel')}</Button>
              <Button type="submit" className="min-h-[44px]" disabled={!detailsValid}>{tx('Review')}</Button>
            </DialogFooter>
          </form>
        ) : null}

        {step === 'review' ? (
          <div className="space-y-4">
            <div className="flex gap-3 rounded-lg border bg-muted/40 p-4 text-sm">
              <Info className="mt-0.5 h-4 w-4 shrink-0 text-primary" aria-hidden />
              <p className="text-foreground">{summary}</p>
            </div>
            <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm">
              <dt className="text-muted-foreground">{tx('Date')}</dt><dd>{date}</dd>
              {reference ? (<><dt className="text-muted-foreground">{tx('Reference')}</dt><dd>{reference}</dd></>) : null}
              {note ? (<><dt className="text-muted-foreground">{tx('Description')}</dt><dd>{note}</dd></>) : null}
            </dl>
            <DialogFooter className="gap-2">
              <Button type="button" variant="ghost" className="min-h-[44px]" onClick={() => setStep('details')} disabled={pending}>{tx('Back')}</Button>
              <Button type="button" className="min-h-[44px]" onClick={submit} disabled={pending}>
                {pending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : null}
                {tx('Confirm and record')}
              </Button>
            </DialogFooter>
          </div>
        ) : null}
      </DialogContent>
    </Dialog>
  );
}
