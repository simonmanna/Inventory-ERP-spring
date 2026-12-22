import { useMemo, useState } from 'react';
import { Printer, Download, X, CheckCircle2 } from 'lucide-react';

import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { toast } from 'sonner';
import { useAuthStore } from '@/stores/auth.store';
import { usePosSettings } from '@/features/pos/api';
import { orgCur } from '@/features/pos/currency';
import { TENDER_KIND_LABEL } from '@/features/pos/payment-accounts';
import { currencyDecimals } from '@/lib/format';
import { printHtml } from '@/lib/print-html';
import { tx } from '@/lib/i18n/tx';
import { billText, type BillPaid, type ReceiptLine } from './bill-text';

export type { ReceiptLine } from './bill-text';

interface Props {
  open: boolean;
  onClose: () => void;
  type: 'bill' | 'kot';
  title: string;
  lines: ReceiptLine[];
  total: number;
  discountPercent?: number;
  discountAmount?: number;
  orderTypeLabel?: string;
  tableLabel?: string;
  customerName?: string;
  subtitle?: string;
  /** For additional bills: previous subtotal already billed */
  previousSubtotal?: number;
  /** For additional bills: grand total including all items */
  grandTotal?: number;
  /** ADR-S099: the bill's service charge (net of tax), printed as its own row. */
  serviceCharge?: { label: string; amount: number };
  /** Rows under the shop's head: receipt number, time, who served. */
  info?: string[];
  /** Tax added to the prices, and what cash rounding added or took off. */
  tax?: number;
  rounding?: number;
  /** A sale made without the server: what was paid and given back. */
  paid?: BillPaid;
  /** Prints through the server. Absent, or answered with false: the browser prints what the preview shows. */
  onPrint?: () => void | Promise<boolean | void>;
}

/** A standalone 80mm monospace document of the bill / KOT: printing the app's own page would pull in the whole UI. */
function thermalHtml(text: string): string {
  const esc = (s: string) =>
    s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  return `<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>Print</title>
<style>
  * { margin:0; padding:0; box-sizing:border-box; }
  html,body { margin:0; padding:0; width:72mm; height:auto; }
  body { font-family:'Courier New',Courier,monospace; font-size:10px; line-height:1.25; white-space:pre; padding:1mm 1mm 14mm; }
  @media print { @page { margin:0; size:72mm 297mm; } html,body { width:72mm; height:auto; } }
</style></head>
<body>${esc(text).replace(/\n/g, '<br>')}<script>
  // "size:80mm auto" is invalid CSS (dropped by browsers), which left the page
  // size to the driver's custom thermal paper — that broke print preview and
  // paginated long tickets so the cutter fired mid-receipt. Instead, size the
  // page to the exact content height: one continuous page, one cut at the end.
  // The 14mm bottom padding feeds the last lines past the tear bar/cutter.
  window.onload = function () {
    var mm = Math.max(40, Math.ceil(document.body.scrollHeight * 25.4 / 96) + 4);
    var s = document.createElement('style');
    s.textContent = '@page { size:72mm ' + mm + 'mm; margin:0; }';
    document.head.appendChild(s);
  };
</script></body></html>`;
}


export const ReceiptPreview: React.FC<Props> = ({
  open, onClose, type, title, lines, total,
  discountPercent, discountAmount, orderTypeLabel, tableLabel, customerName,
  subtitle, previousSubtotal, grandTotal, serviceCharge, info, tax, rounding, paid, onPrint,
}) => {
  const [printed, setPrinted] = useState(false);
  // The shop's own head and foot, kept on the device with the till settings.
  const { data: posSettings } = usePosSettings();
  const orgName = useAuthStore((st) => st.organization?.name);
  const shop = posSettings?.receipt;

  const html = useMemo(
    () => thermalHtml(billText({
      type, lines, total, discountPercent, discountAmount, tax, rounding, info, paid,
      orderTypeLabel, tableLabel, customerName, subtitle, previousSubtotal, grandTotal, serviceCharge,
      shop: { ...shop, businessName: shop?.businessName || orgName },
      currency: orgCur(), decimals: currencyDecimals(orgCur()),
      methodLabel: (m) => TENDER_KIND_LABEL[m] ?? m.replace(/_/g, ' '),
    })),
    [type, lines, total, discountPercent, discountAmount, tax, rounding, info, paid, orderTypeLabel, tableLabel, customerName, subtitle, previousSubtotal, grandTotal, serviceCharge, shop, orgName],
  );

  const doPrint = async () => {
    const byServer = onPrint ? await onPrint() : false;
    if (byServer === false && !(await printHtml(html))) {
      toast.error(tx('This browser could not print. Download the receipt and print it from there.'));
      return;
    }
    setPrinted(true);
  };

  const doDownload = () => {
    const blob = new Blob([html], { type: 'text/html' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${type}-${(title.replace(/\s+/g, '-').toLowerCase() || type)}.html`;
    a.click();
    URL.revokeObjectURL(url);
  };

  const handleClose = () => { setPrinted(false); onClose(); };

  return (
    <Dialog open={open} onOpenChange={(o) => !o && handleClose()}>
      <DialogContent className="sm:max-w-[420px] p-0 overflow-hidden" data-sale-receipt>
        <DialogHeader className="bg-gradient-to-r from-slate-700 to-slate-900 text-white p-4">
          <DialogTitle className="text-white text-base font-bold flex items-center gap-2">
            <Printer className="h-4 w-4" /> {title}
          </DialogTitle>
          <DialogDescription className="text-slate-300 text-xs">
            {subtitle ?? (type === 'kot' ? tx('Kitchen order ticket') : tx('Bill receipt'))}
          </DialogDescription>
        </DialogHeader>

        {printed ? (
          <div className="p-8 flex flex-col items-center justify-center min-h-[200px] text-center">
            <CheckCircle2 className="h-12 w-12 text-green-500 mb-3" />
            <p className="text-base font-semibold text-slate-800">{tx('Sent to printer')}</p>
          </div>
        ) : (
          <div className="bg-slate-200 p-4 flex justify-center">
            <iframe srcDoc={html} title={tx('Preview')} className="bg-white shadow-md" style={{ width: 340, height: 440 }} />
          </div>
        )}

        <DialogFooter className="border-t border-slate-200 p-3 bg-slate-50 flex gap-2 justify-between">
          <Button variant="ghost" onClick={handleClose}>
            <X className="h-4 w-4 mr-1" /> {tx('Close')}
          </Button>
          <div className="flex gap-2">
            <Button variant="outline" onClick={doDownload}>
              <Download className="h-4 w-4 mr-1" /> {tx('Download HTML')}
            </Button>
            {!printed && (
              <Button onClick={() => void doPrint()} style={{ background: '#16a34a' }}>
                <Printer className="h-4 w-4 mr-1" /> {tx('Print')} {type === 'kot' ? 'KOT' : tx('Bill')}
              </Button>
            )}
          </div>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
