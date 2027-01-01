/**
 * The till's cash actions for the order panel's More dialog, for both terminals: cash in and out, no sale, safe drop
 * and bank deposit (the last two: `SafeAndBankDialogs.tsx`).
 */
import { useState } from 'react';
import { Banknote, Landmark, Minus, Plus, Vault } from 'lucide-react';
import { useTillBanking } from '@/features/pos/api';
import { tx } from '@/lib/i18n/tx';
import type { MoreAction } from '../MoreActions';
import { CashInOutButton, NoSaleButton } from './CashRegistersPage';
import { SafeDropDialog, TillBankDepositDialog } from './SafeAndBankDialogs';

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
