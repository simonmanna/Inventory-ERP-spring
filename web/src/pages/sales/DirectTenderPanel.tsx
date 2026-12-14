import { Trash2 } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import type { SalePaymentMode } from '@/features/sales/api';
import { newTender, type DraftTender, type TenderCheck } from './direct-sale';


/**
 * Payment of a direct sale (docs/spec/sales-direct.md): one line per payment mode used. A cash sale is paid in full and
 * shows the change; a credit sale may take a part payment.
 */
export function DirectTenderPanel({ mode, total, currency, modes, tenders, onChange, check, disabled }: {
  mode: 'cash' | 'credit'; total: number | null; currency?: string; modes: SalePaymentMode[]; tenders: DraftTender[];
  onChange: (t: DraftTender[]) => void; check: TenderCheck; disabled?: boolean;
}) {
  const patch = (i: number, p: Partial<DraftTender>) => onChange(tenders.map((t, j) => (j === i ? { ...t, ...p } : t)));
  const rest = (i: number) => {
    if (total == null) return;
    const others = tenders.reduce((s, t, j) => s + (j === i ? 0 : Number(t.amount) || 0), 0);
    patch(i, { amount: Math.max(0, Math.round((total - others) * 100) / 100) });
  };
  return (
    <div className="space-y-2" data-testid="direct-tenders">
      <h2 className="font-semibold">{mode === 'cash' ? tx('Payment') : tx('Part payment (optional)')}</h2>
      {modes.length === 0 && <p className="text-xs text-amber-700">{tx('No payment modes are set up (Accounting → POS payment methods).')}</p>}
      {tenders.map((t, i) => {
        const m = modes.find((x) => x.id === t.paymentModeId);
        return (
          <div key={t.key} className="flex flex-wrap items-center gap-2">
            <select aria-label={tx('Payment mode')} disabled={disabled} className="h-8 min-w-[9rem] flex-1 rounded-md border bg-background px-2 text-sm"
              value={t.paymentModeId} onChange={(e) => patch(i, { paymentModeId: e.target.value })}>
              <option value="">{tx('Payment mode…')}</option>
              {modes.map((x) => <option key={x.id} value={x.id}>{x.label}</option>)}
            </select>
            <Input aria-label={tx('Amount')} disabled={disabled} type="number" min={0} step="0.01" className="h-8 w-28 text-right"
              value={t.amount} onChange={(e) => patch(i, { amount: e.target.value === '' ? '' : Number(e.target.value) })}
              onDoubleClick={() => rest(i)} title={tx('Double-click: the rest of the total')} />
            {m?.requiresReference || (m && m.kind !== 'cash') ? (
              <Input aria-label={tx('Reference')} disabled={disabled} className="h-8 w-32" placeholder={m.requiresReference ? tx('Reference (required)') : tx('Reference')}
                value={t.reference} onChange={(e) => patch(i, { reference: e.target.value })} />
            ) : null}
            <Button type="button" variant="ghost" size="icon" className="h-8 w-8" disabled={disabled || tenders.length === 1 && mode === 'cash'}
              aria-label={tx('Remove')} onClick={() => onChange(tenders.filter((_, j) => j !== i))}><Trash2 className="h-4 w-4" /></Button>
          </div>
        );
      })}
      <Button type="button" variant="outline" size="sm" className="h-7" disabled={disabled} onClick={() => onChange([...tenders, newTender()])}>
        <AddIcon className="mr-1 h-3.5 w-3.5" />{tx('Add payment')}
      </Button>
      <div className="space-y-0.5 border-t pt-2 text-sm">
        <div className="flex justify-between"><span className="text-muted-foreground">{tx('Paid')}</span><span className="tabular-nums">{money(check.paid, currency)}</span></div>
        {mode === 'cash'
          ? <div className="flex justify-between font-semibold"><span>{tx('Change')}</span><span className="tabular-nums">{money(check.change, currency)}</span></div>
          : <div className="flex justify-between font-semibold"><span>{tx('On credit')}</span><span className="tabular-nums">{money(check.due, currency)}</span></div>}
        {check.problem && total != null && <p className="text-xs text-rose-700" role="alert">{check.problem}</p>}
      </div>
    </div>
  );
}
