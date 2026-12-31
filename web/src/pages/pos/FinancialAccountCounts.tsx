import { useId, useState } from 'react';
import { ChevronDown, Wallet } from 'lucide-react';
import { Link } from 'react-router';
import { useTillBanking } from '@/features/pos/api';
import { shiftTrackedAccounts, usePosPaymentMethods } from '@/features/pos/payment-accounts';
import { tx } from '@/lib/i18n/tx';

/**
 * Wallet / bank / card-clearing balances observed at shift open or close.
 *
 * Rows come from the configured POS payment methods, deduped by account — two
 * tiles pointed at one wallet are counted once — so the cashier only ever sees
 * accounts this till actually collects into. Physical drawer cash is counted
 * separately and never appears here.
 *
 * Folded until the cashier opens it: every balance here is optional. Folded, its line still says how many are filled in.
 */
export function FinancialAccountCounts({ value, onChange, stage }: { value: Record<string, number>; onChange: (value: Record<string, number>) => void; stage: 'opening' | 'closing' }) {
  const { data: methods = [] } = usePosPaymentMethods();
  const accounts = shiftTrackedAccounts(methods);
  const what = useTillBanking() === false ? tx('mobile money and card balances') : tx('bank and wallet balances');
  const [unfolded, setUnfolded] = useState(false);
  const bodyId = useId();
  const filled = accounts.filter((a) => value[a.accountId] !== undefined).length;
  return <section className="rounded-lg border border-slate-200 bg-white">
    <button
      type="button"
      aria-expanded={unfolded}
      aria-controls={bodyId}
      className="flex w-full items-center gap-2 rounded-lg px-3 py-2.5 text-start hover:bg-slate-50"
      onClick={() => setUnfolded((v) => !v)}
    >
      <Wallet className="h-4 w-4 shrink-0 text-slate-400" />
      <span className="min-w-0 flex-1 text-sm font-semibold text-slate-700">{stage === 'opening' ? tx('Opening') : tx('Closing')} {what}</span>
      <span className={`text-xs ${filled > 0 ? 'font-bold text-emerald-700' : 'text-slate-400'}`}>
        {filled > 0 ? tx('{{count}} filled in', { count: filled }) : tx('Optional')}
      </span>
      <ChevronDown className={`h-4 w-4 shrink-0 text-slate-400 transition-transform ${unfolded ? 'rotate-180' : ''}`} />
    </button>
    {unfolded ? <div id={bodyId} className="space-y-3 border-t border-slate-100 px-3 py-3">
      <p className="text-xs text-slate-500">{tx('Record the balances shown by each provider. These are separate from physical cash. Leave accounts you did not check blank.')}</p>
      {accounts.map((a) => <label key={a.accountId} className="flex items-center justify-between gap-3 text-sm">
        <span className="min-w-0">
          <span className="font-semibold">{a.label}</span>
          <span className="block text-xs text-slate-500">{a.accountName}{a.accountCode ? ` · ${a.accountCode}` : ''}</span>
        </span>
        <input aria-label={`${stage} balance ${a.label}`} type="number" min="0" step="any" placeholder="—" className="h-9 w-36 shrink-0 rounded-md border border-slate-200 px-2 text-right font-mono" value={value[a.accountId] ?? ''} onChange={(e) => { const next = { ...value }; if (e.target.value === '') delete next[a.accountId]; else next[a.accountId] = Number(e.target.value); onChange(next); }} />
      </label>)}
      {!accounts.length && <p className="text-xs">
        {tx('No wallet or bank accounts are bound to a POS payment method yet.')}{' '}
        <Link to="/settings/payment-methods" className="font-semibold text-sky-700 underline">{tx('Connect them in Settings → Payment methods.')}</Link>
      </p>}
    </div> : null}
  </section>;
}
