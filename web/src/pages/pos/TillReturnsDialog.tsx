/**
 * A return on a receipt, taken at the till. It used to open the back-office page in a new tab: the person who signed in
 * at the till with a PIN was no longer known there, and the return was refused or recorded under someone else.
 */
import React, { useState } from 'react';
import { Undo2 } from 'lucide-react';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { useReturnableInvoice } from '@/features/returns/api';
import { InvoicePicker, ReturnForm } from '@/pages/returns/NewReturnPage';

interface Props {
  open: boolean;
  /** The shift the cash goes back out of. */
  sessionId: string;
  onClose: () => void;
  onDone: () => void;
}

export const TillReturnsDialog: React.FC<Props> = ({ open, onClose, ...rest }) => (
  <Dialog open={open} onOpenChange={(o) => { if (!o) onClose(); }}>
    <DialogContent className="max-h-[92vh] overflow-y-auto sm:max-w-3xl">
      <DialogHeader>
        <DialogTitle className="flex items-center gap-2"><Undo2 className="h-4 w-4 text-amber-600" /> {tx('Return')}</DialogTitle>
        <DialogDescription>{tx('Find the sale, enter what comes back, and a manager approves it.')}</DialogDescription>
      </DialogHeader>
      {open ? <TillReturn onClose={onClose} {...rest} /> : null}
    </DialogContent>
  </Dialog>
);

const TillReturn: React.FC<Omit<Props, 'open'>> = ({ sessionId, onClose, onDone }) => {
  const [invoiceId, setInvoiceId] = useState<string | undefined>(undefined);
  const { data: invoice, isError, error } = useReturnableInvoice(invoiceId);
  if (!invoiceId) return <InvoicePicker onPick={setInvoiceId} />;
  if (isError) {
    return (
      <div className="space-y-2 text-sm text-slate-600">
        <p>{apiErrorMessage(error, tx('Sale not found.'))}</p>
        <Button variant="outline" size="sm" onClick={() => setInvoiceId(undefined)}>{tx('Find another sale')}</Button>
      </div>
    );
  }
  if (!invoice) return <p className="text-sm text-slate-500">{tx('Loading...')}</p>;
  return (
    <ReturnForm key={invoice.id} invoice={invoice} tillSessionId={sessionId} onChangeSale={() => setInvoiceId(undefined)}
      onDone={() => { onDone(); onClose(); }} />
  );
};
