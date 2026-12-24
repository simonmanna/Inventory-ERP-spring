/**
 * The record of a shift handover on paper: shown when the till has been handed over, and printed again from
 * POS Reports → Shift Handovers. Both cashiers and the manager sign it.
 */
import React, { useMemo, useState } from 'react';
import { CheckCircle2, Printer } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { finishPrint, type PrintAnswer } from '@/features/pos/print-ticket';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { buildHandoverSlipText, ticketHtml, type HandoverSlipInput } from './closing-statement';

/** Prints on the shop's receipt printer, or on this computer's own; false when neither did. */
export async function printHandoverSlip(slip: HandoverSlipInput): Promise<boolean> {
  const text = buildHandoverSlipText(slip);
  try {
    const { data } = await api.post<PrintAnswer>('/pos/receipts/print-closing-statement', { sessionId: slip.outgoingSessionId, text });
    const by = await finishPrint(data, ticketHtml(text, tx('Shift handover')), tx('This browser could not print.'));
    if (by === 'server') toast.success(tx('Handover slip sent to the printer'));
    return !!by;
  } catch (e) {
    toast.error(apiErrorMessage(e, tx('Print failed')));
    return false;
  }
}

/** The till has been handed over: the slip as it will be printed, before the next cashier starts. */
export const HandoverDone: React.FC<{ slip: HandoverSlipInput; onClose: () => void }> = ({ slip, onClose }) => {
  const [printing, setPrinting] = useState(false);
  const [printed, setPrinted] = useState(false);
  const text = useMemo(() => buildHandoverSlipText(slip), [slip]);
  const print = async () => {
    setPrinting(true);
    if (await printHandoverSlip(slip)) setPrinted(true);
    setPrinting(false);
  };
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="flex max-h-[85vh] flex-col overflow-hidden sm:max-w-[460px]">
        <DialogHeader className="shrink-0">
          <DialogTitle className="flex items-center gap-2">
            <CheckCircle2 className="h-5 w-5 text-emerald-600" /> {tx('Shift handed over')}
          </DialogTitle>
          <DialogDescription>
            {tx('{{next}} now runs the till. Print the slip and have it signed; managers find it again under POS Reports → Shift Handovers.', { next: slip.incomingCashierName ?? tx('The incoming cashier') })}
          </DialogDescription>
        </DialogHeader>
        <pre dir="ltr" className="min-h-0 flex-1 overflow-auto rounded-md border border-slate-200 bg-white p-3 text-center font-mono text-[11px] leading-tight">
          <span className="inline-block text-start">{text}</span>
        </pre>
        <DialogFooter className="shrink-0">
          <Button variant="outline" onClick={print} disabled={printing}>
            <Printer className="me-1 h-4 w-4" /> {printing ? tx('Printing…') : printed ? tx('Print again') : tx('Print slip')}
          </Button>
          <Button onClick={onClose} style={{ background: '#4f46e5' }}>{tx('Done')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
