import { Input } from '@/components/ui/input';
import { formatMoney } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { amountCovering } from '@/features/pos/till-currency';
import type { PaymentCurrencies, PaymentCurrency } from '@/features/procurement/api';
import { rateText, type CashFigures, type CashTyped } from '@/features/procurement/cash-in-currency';

/**
 * A purchase paid with cash of another currency: what is handed over, the rate and what the supplier gives back, and what
 * that means for the two drawers and for the order. The rate and the money given back follow each other: whichever is
 * typed last holds.
 */
export function CashInCurrencyFields({ currency, base, payable, typed, figures, onChange }: {
  currency: PaymentCurrency;
  base: PaymentCurrencies['baseCurrency'];
  /** What the order has left to pay, in the company's currency. */
  payable: number;
  typed: CashTyped;
  figures: CashFigures | null;
  onChange: (next: CashTyped) => void;
}) {
  const code = currency.currencyCode;
  const own = base.currencyCode;
  const usual = Number(currency.rate ?? 0);
  const all = usual > 0 ? amountCovering(payable, usual, currency.decimals, base.decimals) : 0;
  const short = currency.holds !== null && Number(typed.handed) > Number(currency.holds);
  const rate = typed.rate ?? (figures ? rateText(figures.rate) : usual > 0 ? rateText(usual) : '');
  const summary = figures && figures.change !== null && [
    { label: tx('Out of the {{v1}} drawer', { v1: code }), value: formatMoney(figures.handed, code) },
    ...(figures.change > 0 ? [{ label: tx('Back into the {{v1}} drawer', { v1: own }), value: formatMoney(figures.change, own) }] : []),
    { label: tx('Paid on this order'), value: formatMoney(figures.settles, own) },
    { label: tx('Left to pay'), value: formatMoney(figures.left, own) },
  ];

  return (
    <>
      <div>
        <label className="text-sm font-medium" htmlFor="po-pay-handed">{tx('{{v1}} you hand over', { v1: code })}</label>
        <Input
          id="po-pay-handed"
          type="number"
          min={0}
          step="any"
          className="mt-1"
          value={typed.handed}
          onChange={(e) => onChange({ ...typed, handed: e.target.value, change: null, settlesAll: false })}
        />
        {short ? (
          <p className="mt-1 text-xs text-amber-700">
            {tx('The {{v1}} drawer should hold {{v2}} only.', { v1: code, v2: formatMoney(Number(currency.holds), code) })}
          </p>
        ) : all > 0 && (
          <p className="mt-1 text-xs text-muted-foreground">
            {tx('{{v1}} is {{v2}} at the till rate.', { v1: formatMoney(payable, own), v2: formatMoney(all, code) })}
          </p>
        )}
      </div>
      <div>
        <label className="text-sm font-medium" htmlFor="po-pay-agreed-rate">
          {tx('Rate agreed with the supplier')} <span dir="ltr" className="text-muted-foreground">1 {code} = ? {own}</span>
        </label>
        <Input
          id="po-pay-agreed-rate"
          type="number"
          min={0}
          step="any"
          className="mt-1"
          value={rate}
          onChange={(e) => onChange({ ...typed, rate: e.target.value, change: null, settlesAll: false })}
        />
      </div>
      {figures?.over && (
        <div>
          <label className="text-sm font-medium" htmlFor="po-pay-change">{tx('{{v1}} the supplier gives back', { v1: own })}</label>
          <Input
            id="po-pay-change"
            type="number"
            min={0}
            step="any"
            className="mt-1"
            value={typed.change ?? String(figures.change)}
            onChange={(e) => onChange({ ...typed, rate: null, change: e.target.value })}
          />
        </div>
      )}
      {figures?.under && (
        <label className="flex items-center gap-2 self-end pb-2 text-sm">
          <input
            type="checkbox"
            className="h-4 w-4"
            checked={typed.settlesAll}
            onChange={(e) => onChange({ ...typed, settlesAll: e.target.checked })}
          />
          {tx('The supplier accepts this as full payment')}
        </label>
      )}
      {summary && (
        <dl className="grid gap-x-6 gap-y-1 rounded-lg border bg-muted/40 p-3 text-sm sm:grid-cols-2 md:col-span-2">
          {summary.map((s) => (
            <div key={s.label} className="flex items-baseline justify-between gap-3">
              <dt className="text-muted-foreground">{s.label}</dt>
              <dd className="font-semibold tabular-nums">{s.value}</dd>
            </div>
          ))}
        </dl>
      )}
    </>
  );
}
