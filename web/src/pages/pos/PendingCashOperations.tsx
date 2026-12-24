import { useEffect, useState } from 'react';
import { pendingCashOperations, recoverCashOperation } from '@/features/pos/cash-operation';
import { useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { wasNotified } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { orgCur } from '@/features/pos/currency';

/** What the cashier was doing, in the words of the till. */
const what = (endpoint: string) => (/\/open$/.test(endpoint) ? tx('Open shift') : /\/close$/.test(endpoint) ? tx('Close shift')
  : /\/handover$/.test(endpoint) ? tx('Handover') : /\/movement$/.test(endpoint) ? tx('Cash in or out') : endpoint.split('/').pop());

const amountOf = (p: any) => {
  const amount = p.amount ?? p.grossAmount ?? p.closingCounted ?? p.openingFloat;
  return amount == null ? '' : `${p.currency ?? orgCur()} ${Number(amount).toLocaleString()}`;
};

export function PendingCashOperations() {
  const [rows, setRows] = useState<ReturnType<typeof pendingCashOperations>>([]);
  const [busy, setBusy] = useState(false);
  const qc = useQueryClient();
  useEffect(() => { const refresh = () => setRows(pendingCashOperations()); refresh(); const timer = setInterval(refresh, 3000); return () => clearInterval(timer); }, []);
  if (!rows.length) return null;
  return <aside role="alert" className="fixed right-3 top-16 z-[110] max-w-sm rounded border border-amber-400 bg-amber-50 p-3 text-sm text-slate-900 shadow-lg">
    <strong>{tx('Financial operation awaiting confirmation')}</strong>
    {rows.map(row => <div className="mt-2" key={row.slot}>
      <p>{[what(row.endpoint), row.payload.reason ?? row.payload.reference, amountOf(row.payload)].filter(Boolean).join(' · ')}</p>
      <button className="mt-1 rounded border px-2 py-1 disabled:opacity-50" disabled={busy} onClick={async () => {
        setBusy(true);
        try { await recoverCashOperation(row.slot); toast.success(tx('Original financial operation confirmed')); qc.invalidateQueries({ queryKey: ['cash-session'] }); qc.invalidateQueries({ queryKey: ['cash-accounts'] }); }
        catch (e: any) { if (!wasNotified(e)) toast.error(e?.response?.data?.message || e.message); }
        finally { setRows(pendingCashOperations()); setBusy(false); }
      }}>{tx('Check original result')}</button>
    </div>)}
  </aside>;
}
