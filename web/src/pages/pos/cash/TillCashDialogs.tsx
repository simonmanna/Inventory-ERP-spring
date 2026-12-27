/**
 * POS terminals readiness W3: safe drop and bank deposit from the till, for both terminals.
 *
 *  - Safe drop: drawer cash moved to a safe (a cash account that is no register's drawer). It is a pay-out, so the
 *    server asks for a manager's approval (their PIN), as for every cash-out.
 *  - Bank deposit: drawer cash banked from the open shift. The server lets the shift's cashier do it alone.
 *
 * The accounts come from `/cash-sessions/{id}/drop-targets`: a cashier holds no `account:read`, so the till cannot
 * list accounts itself. No balance is shown; the server refuses an amount above the cash in the drawer.
 */
import React, { useEffect, useMemo, useState } from 'react';
import { Banknote, Landmark, Minus, Plus, Vault } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { apiErrorMessage } from '@/lib/api-error';
import { orgCur } from '@/features/pos/currency';
import { cashAmountProblem, dropReason } from '@/features/pos/till-cash';
import { useTillBanking } from '@/features/pos/api';
import { tx } from '@/lib/i18n/tx';
import { useDropTargets, useRecordBankDeposit, useRecordMovement, type DropTarget } from '../api';
import type { MoreAction } from '../MoreActions';
import { CashInOutButton, NoSaleButton } from './CashRegistersPage';
import { OverrideDialog } from '../OverrideDialog';
import { DrawerCurrencyChips, heldIn } from './DrawerCurrencyChips';

const selectClass = 'w-full h-10 rounded-md border border-slate-200 bg-white px-3 text-sm';

interface DialogProps {
  sessionId: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onDone: () => void;
}

const AccountSelect: React.FC<{
  label: string; accounts: DropTarget[]; value: string; onChange: (id: string) => void; loading: boolean; empty: string;
}> = ({ label, accounts, value, onChange, loading, empty }) => (
  <div>
    <Label>{label}</Label>
    {loading ? (
      <p className="text-sm text-slate-500">{tx('Loading…')}</p>
    ) : accounts.length === 0 ? (
      <p className="rounded-md border border-amber-200 bg-amber-50 p-2 text-sm text-amber-900">{empty}</p>
    ) : (
      <select className={selectClass} value={value} onChange={(e) => onChange(e.target.value)}>
        {accounts.length > 1 && <option value="">{tx('Choose…')}</option>}
        {accounts.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}
      </select>
    )}
  </div>
);

/** Drawer cash to a safe. */
export const SafeDropDialog: React.FC<DialogProps> = ({ sessionId, open, onOpenChange, onDone }) => {
  const targets = useDropTargets(sessionId, open);
  const record = useRecordMovement();
  // ADR-S106: a drawer of another currency drops into a safe held in that currency.
  const [ccy, setCcy] = useState('');
  const safes = useMemo(
    () => (targets.data?.safes ?? []).filter((s) => heldIn(s.currencyId) === ccy),
    [targets.data, ccy],
  );
  const [amount, setAmount] = useState('');
  const [safeId, setSafeId] = useState('');
  const [note, setNote] = useState('');
  const [asking, setAsking] = useState(false);

  useEffect(() => {
    if (!open) { setAmount(''); setSafeId(''); setNote(''); setCcy(''); setAsking(false); }
  }, [open]);
  // One safe: nothing to choose.
  useEffect(() => { if (open && safes.length === 1) setSafeId(safes[0].id); }, [open, safes]);

  const submit = () => {
    const problem = cashAmountProblem(amount);
    if (problem) { toast.error(problem); return; }
    if (!safeId) { toast.error(tx('Choose the safe')); return; }
    setAsking(true);
  };
  const save = async (approval: { managerId: string; pin: string }) => {
    try {
      await record.mutateAsync({
        sessionId, movementType: 'pay_out', amount: Number(amount), reason: dropReason(note),
        currency: ccy || undefined,
        counterpartAccountId: safeId, approvedById: approval.managerId, managerPin: approval.pin,
      });
      toast.success(tx('Safe drop recorded'));
      onOpenChange(false);
      onDone();
    } catch (e) {
      toast.error(apiErrorMessage(e, tx('Safe drop failed')));
    }
  };

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!record.isPending) onOpenChange(o); }}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><Vault className="h-4 w-4" /> {tx('Safe drop')}</DialogTitle>
          <DialogDescription>{tx('Move cash from the drawer to the safe. The shift\'s expected cash goes down by this amount.')}</DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <DrawerCurrencyChips currencies={targets.data?.currencies} value={ccy} onChange={(c) => { setCcy(c); setSafeId(''); }} />
          <div>
            <Label>{tx('Amount (')}{ccy || orgCur()})</Label>
            <Input type="number" min={0} value={amount} onChange={(e) => setAmount(e.target.value)} className="text-right font-mono" autoFocus />
          </div>
          <AccountSelect label={tx('Safe')} accounts={safes} value={safeId} onChange={setSafeId} loading={targets.isLoading}
            empty={targets.isError ? apiErrorMessage(targets.error, tx('The safe accounts could not be loaded.'))
              : ccy ? tx('No safe account is held in {{ccy}}. Add a cash account in {{ccy}} under Accounting → Cash & bank accounts.', { ccy })
              : tx('No safe account is set up. Add a cash account under Accounting → Cash & bank accounts.')} />
          <div>
            <Label>{tx('Note')} <span className="font-normal text-slate-400">{tx('(optional)')}</span></Label>
            <Input value={note} onChange={(e) => setNote(e.target.value)} placeholder={tx('e.g. Midday drop, bag 14')} />
          </div>
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={() => onOpenChange(false)} disabled={record.isPending}>{tx('Cancel')}</Button>
          <Button onClick={submit} disabled={record.isPending || safes.length === 0}>
            {record.isPending ? tx('Recording…') : tx('Record safe drop')}
          </Button>
        </DialogFooter>
      </DialogContent>
      <OverrideDialog open={asking} kind="cash_out" title={tx('Manager approval: safe drop {{amount}}', { amount: `${ccy || orgCur()} ${Number(amount || 0).toLocaleString()}` })}
        onClose={() => setAsking(false)}
        onVerified={(result) => { setAsking(false); if (result) void save(result); }} />
    </Dialog>
  );
};

/** Drawer cash banked from the open shift. */
export const TillBankDepositDialog: React.FC<DialogProps> = ({ sessionId, open, onOpenChange, onDone }) => {
  const targets = useDropTargets(sessionId, open);
  const deposit = useRecordBankDeposit();
  // ADR-S106: a drawer of another currency is banked into an account held in that currency (a plain move) or into
  // one in the company's currency (an exchange: the amount the bank credited is stated).
  const [ccy, setCcy] = useState('');
  const [receivedAmount, setReceivedAmount] = useState('');
  const banks = useMemo(
    () => (targets.data?.banks ?? []).filter((b) => (ccy ? ['', ccy].includes(heldIn(b.currencyId)) : true)),
    [targets.data, ccy],
  );
  const [amount, setAmount] = useState('');
  const [bankId, setBankId] = useState('');
  const [reference, setReference] = useState('');
  const [exchangeRate, setExchangeRate] = useState('');

  useEffect(() => {
    if (!open) { setAmount(''); setBankId(''); setReference(''); setExchangeRate(''); setCcy(''); setReceivedAmount(''); }
  }, [open]);
  useEffect(() => { if (open && banks.length === 1) setBankId(banks[0].id); }, [open, banks]);

  const base = orgCur().toUpperCase();
  const bank = banks.find((b) => b.id === bankId);
  const bankCurrency = (bank?.currencyId ?? '').toString().toUpperCase();
  const foreignBank = !ccy && !!bankCurrency && bankCurrency !== base;
  /** Cash of another currency into a bank in the company's currency: an exchange. */
  const exchanged = !!ccy && !!bank && heldIn(bank.currencyId) === '';

  const submit = async () => {
    const problem = cashAmountProblem(amount);
    if (problem) { toast.error(problem); return; }
    if (!bank) { toast.error(tx('Choose the bank account')); return; }
    if (exchanged && !(Number(receivedAmount) > 0)) { toast.error(tx('Enter what the bank credited in {{ccy}}', { ccy: base })); return; }
    try {
      await deposit.mutateAsync({
        sessionId, amount: Number(amount), destinationAccountId: bank.id, bankName: bank.bankName || bank.name,
        reference: reference.trim() || undefined,
        exchangeRate: foreignBank && Number(exchangeRate) > 0 ? Number(exchangeRate) : undefined,
        currency: ccy || undefined,
        receivedAmount: exchanged ? Number(receivedAmount) : undefined,
      });
      toast.success(tx('Deposit recorded'));
      onOpenChange(false);
      onDone();
    } catch (e) {
      toast.error(apiErrorMessage(e, tx('Deposit failed')));
    }
  };

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!deposit.isPending) onOpenChange(o); }}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><Landmark className="h-4 w-4" /> {tx('Bank deposit')}</DialogTitle>
          <DialogDescription>{tx('Bank cash from the drawer of this shift. The shift\'s expected cash goes down by this amount.')}</DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <DrawerCurrencyChips currencies={targets.data?.currencies} value={ccy} onChange={(c) => { setCcy(c); setBankId(''); setReceivedAmount(''); }} />
          <div>
            <Label>{tx('Amount (')}{ccy || orgCur()})</Label>
            <Input type="number" min={0} value={amount} onChange={(e) => setAmount(e.target.value)} className="text-right font-mono" autoFocus />
          </div>
          <AccountSelect label={tx('Bank account')} accounts={banks} value={bankId} onChange={setBankId} loading={targets.isLoading}
            empty={targets.isError ? apiErrorMessage(targets.error, tx('The bank accounts could not be loaded.'))
              : tx('No bank account is set up. Add one under Accounting → Cash & bank accounts.')} />
          {exchanged && (
            <div>
              <Label>{tx('Amount the bank credited ({{ccy}})', { ccy: base })}</Label>
              <Input type="number" min={0} step="any" value={receivedAmount} onChange={(e) => setReceivedAmount(e.target.value)} className="text-right font-mono" />
              <p className="mt-1 text-xs text-slate-500">{tx('The bank exchanged the {{ccy}}. Enter the amount on the deposit slip.', { ccy })}</p>
            </div>
          )}
          {foreignBank && (
            <div>
              <Label>{tx('Exchange rate (optional)')} <span className="font-normal text-slate-400">1 {bankCurrency} = ? {base}</span></Label>
              <Input type="number" min={0} step="any" value={exchangeRate} onChange={(e) => setExchangeRate(e.target.value)} placeholder={tx('rate table')} className="text-right font-mono" />
            </div>
          )}
          <div>
            <Label>{tx('Deposit slip reference')} <span className="font-normal text-slate-400">{tx('(optional)')}</span></Label>
            <Input value={reference} onChange={(e) => setReference(e.target.value)} />
          </div>
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={() => onOpenChange(false)} disabled={deposit.isPending}>{tx('Cancel')}</Button>
          <Button onClick={submit} disabled={deposit.isPending || banks.length === 0}>
            {deposit.isPending ? tx('Recording…') : tx('Record deposit')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};

type CashDialog = 'cash-in' | 'cash-out' | 'no-sale' | 'safe-drop' | 'bank-deposit' | null;

/**
 * The till's cash actions for the order panel's More dialog, with their dialogs. `basics` adds Cash In, Cash Out and
 * No sale (the cafe till had none; the retail till keeps its own three and takes only the two new ones). A company whose
 * tills keep no bank (POS Settings) is not offered a bank deposit.
 */
export function useTillCashActions(sessionId: string | undefined, opts: { onDone: () => void; basics?: boolean; offline?: boolean }) {
  const [openDialog, setOpenDialog] = useState<CashDialog>(null);
  const { onDone, basics = false, offline = false } = opts;
  const banking = useTillBanking() !== false;

  const actions: MoreAction[] = !sessionId ? [] : [
    ...(basics ? [
      { key: 'cash-in', row: 'cash' as const, icon: Plus, label: tx('Cash In'), title: tx('Put cash into the drawer'), onClick: () => setOpenDialog('cash-in') },
      { key: 'cash-out', row: 'cash' as const, icon: Minus, label: tx('Cash Out'), title: tx('Take cash out of the drawer'), onClick: () => setOpenDialog('cash-out') },
      { key: 'no-sale', row: 'cash' as const, icon: Banknote, label: tx('No sale'), title: tx('No sale (open drawer)'), onClick: () => setOpenDialog('no-sale') },
    ] : []),
    { key: 'safe-drop', row: 'cash', icon: Vault, label: tx('Safe drop'), disabled: offline,
      title: offline ? tx('A safe drop needs a connection to the server.') : tx('Move drawer cash to the safe'),
      onClick: () => setOpenDialog('safe-drop') },
    ...(banking ? [
      { key: 'bank-deposit', row: 'cash' as const, icon: Landmark, label: tx('Bank deposit'), disabled: offline,
        title: offline ? tx('A bank deposit needs a connection to the server.') : tx('Bank cash from the drawer'),
        onClick: () => setOpenDialog('bank-deposit') },
    ] : []),
  ];

  const toggle = (which: CashDialog) => (o: boolean) => setOpenDialog(o ? which : null);
  const dialogs = !sessionId ? null : (
    <>
      {basics ? (
        <>
          <CashInOutButton sessionId={sessionId} direction="pay_in" open={openDialog === 'cash-in'} onOpenChange={toggle('cash-in')} onDone={onDone} />
          <CashInOutButton sessionId={sessionId} direction="pay_out" open={openDialog === 'cash-out'} onOpenChange={toggle('cash-out')} onDone={onDone} />
          <NoSaleButton sessionId={sessionId} open={openDialog === 'no-sale'} onOpenChange={toggle('no-sale')} />
        </>
      ) : null}
      <SafeDropDialog sessionId={sessionId} open={openDialog === 'safe-drop'} onOpenChange={toggle('safe-drop')} onDone={onDone} />
      <TillBankDepositDialog sessionId={sessionId} open={openDialog === 'bank-deposit'} onOpenChange={toggle('bank-deposit')} onDone={onDone} />
    </>
  );
  return { actions, dialogs };
}
