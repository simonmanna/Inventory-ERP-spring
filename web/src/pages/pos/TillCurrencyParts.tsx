/**
 * ADR-S106: what the payment window and the window for an old credit bill have in common: the buttons for the currency
 * of the cash, what an amount is worth and since when its rate holds, and the ways to give the change.
 */
import { useMemo, useState } from 'react';
import { AlertTriangle } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { orgCur } from '@/features/pos/currency';
import type { CashRule } from '@/features/pos/retail-money';
import {
  canGiveChangeIn, ccyAmount, changeFromAmounts, changeGiven, changePayload, changeShortIn, quotedRate, rateIsOld,
  smallestWhenNotPayable, suggestChange, type ChangeLeg, type ChangeSuggestion, type TillCurrencies, type TillCurrency,
} from '@/features/pos/till-currency';
import { localDayOf } from '@/lib/dates';
import { currencyDecimals, dateAs, timeOfDay } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import type { ChangeLegInput } from './types';

/** An amount in the company's currency, with no more decimals than it has. */
export const fmt = (n: number | string) =>
  `${orgCur()} ${Number(n || 0).toLocaleString(undefined, { maximumFractionDigits: currencyDecimals(orgCur()) })}`;
/** The same amount for running text: it stays in one piece where the line wraps ("UGX -25"). */
export const fmtWhole = (n: number | string) => fmt(n).replace(/\s/g, '\u00a0');

/** The currencies cash may be taken in: each one this register has a drawer for. */
export const cashCurrenciesOf = (till: TillCurrencies | null): TillCurrency[] =>
  (till ? till.currencies.filter((c) => c.hasDrawer !== false && !!c.buy?.rateId) : []);

/** Since when a rate holds: the time for one of today, else the day and the time. */
const rateSince = (at: string): string => (localDayOf(at) === localDayOf(new Date().toISOString()) ? timeOfDay(at)
  : dateAs(at, { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }));

/** The currency of the cash, the company's own ('') first. One tap; no rate to type. */
export function CashCurrencyButtons({ baseCode, currencies, picked, onPick }: {
  baseCode: string; currencies: TillCurrency[]; picked: string; onPick: (code: string) => void;
}) {
  return (
    <div className="flex flex-wrap items-center gap-1.5" data-testid="tender-currencies" role="group" aria-label={tx('Currency of the cash')}>
      {[{ code: '', label: baseCode }, ...currencies.map((c) => ({ code: c.currencyCode, label: c.currencyCode }))].map((c) => (
        <button
          key={c.label}
          type="button"
          aria-pressed={picked === c.code}
          onClick={() => onPick(c.code)}
          className={`min-w-[64px] rounded-lg border-2 px-3 py-2 text-sm font-extrabold transition-all ${picked === c.code
            ? 'border-emerald-600 bg-emerald-50 text-emerald-700' : 'border-slate-200 bg-white text-slate-600 hover:border-slate-300'}`}
        >
          {c.label}
        </button>
      ))}
    </div>
  );
}

/** Says that no notes make this amount up. It is not refused: the cashier types what was really handed over. */
export function NotesHint({ amount, currency }: { amount: number; currency: TillCurrency }) {
  const smallest = smallestWhenNotPayable(amount, currency);
  if (smallest === null) return null;
  return (
    <p className="mt-1 flex items-center gap-1 text-xs font-semibold text-amber-700" data-testid="notes-hint">
      <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
      {tx('No notes make {{amount}}: the smallest is {{smallest}}. Enter what really changes hands.', {
        amount: ccyAmount(amount, currency.currencyCode, currency.decimals), smallest: ccyAmount(smallest, currency.currencyCode, currency.decimals),
      })}
    </p>
  );
}

/**
 * What `amount` of another currency is worth, at which rate, and since when that holds. An old rate is said, never
 * refused: the drawer takes what the manager set. `cash`: the amount is notes, so one that no notes make up is said too.
 */
export function TenderRateLines({ currency, amount, value, baseCode, rateOldAfterHours, cash = false }: {
  currency: TillCurrency; amount: number; value: number; baseCode: string; rateOldAfterHours?: number; cash?: boolean;
}) {
  const since = currency.buy?.inForceSince;
  const quote = quotedRate(currency.buy!.rate, currency.currencyCode, baseCode);
  return (
    <>
      <p className="mt-1 text-xs font-semibold text-slate-600" data-testid="tender-rate-line" dir="ltr">
        {ccyAmount(amount, currency.currencyCode, currency.decimals)} = {fmt(value)}
        <span className="font-normal text-slate-500"> · 1 {quote.one} = {quote.other} {quote.rate}</span>
      </p>
      {cash ? <NotesHint amount={amount} currency={currency} /> : null}
      {!since ? null : rateIsOld(since, rateOldAfterHours) ? (
        <p className="mt-1 flex items-center gap-1 text-xs font-semibold text-amber-700" data-testid="tender-rate-old">
          <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
          {tx('This rate is from {{when}}. Ask a manager whether it still holds.', { when: rateSince(since) })}
        </p>
      ) : (
        <p className="mt-0.5 text-[11px] text-slate-500" data-testid="tender-rate-since">
          {tx('Rate since {{when}}', { when: rateSince(since) })}
        </p>
      )}
    </>
  );
}

/** How the change of a payment is given: the ways offered, the one picked, and what comes of it. */
export interface ChangeChoice {
  options: ChangeSuggestion[];
  /** The way in use; undefined while the cashier types the amounts. */
  option?: ChangeSuggestion;
  typing: boolean;
  /** '' = all in the company's currency, a currency code = that suggestion, 'other' = typed. */
  pick: (key: string) => void;
  amounts: Record<string, string>;
  setAmount: (code: string, text: string) => void;
  legs: ChangeLeg[];
  /** What is handed over as change, and by how much that is more (or less) than the change due. */
  given: number;
  rounding: number;
  /** Why it cannot be given like this, in the cashier's words. */
  error: string | null;
  /** `change` of the request; undefined when the whole sale is in the company's currency. */
  out?: ChangeLegInput[];
  reset: () => void;
  till: TillCurrencies | null;
  /** The other currencies change may be given in. */
  currencies: TillCurrency[];
  baseCode: string;
  baseDecimals: number;
}

export function useChangeChoice(p: {
  /** The change due in the company's currency (0: none). */
  changeDue: number;
  till: TillCurrencies | null;
  /** The currency of the cash that was too much. */
  overCurrency?: string;
  /** Cash of each other currency this payment puts in the drawer: it can be given back. */
  cashIn: Record<string, number>;
  /** The same with the company's own cash, for what each drawer can give. */
  cashInAll: Record<string, number>;
  rule?: CashRule;
  /** Part of it is paid in another currency: its change in the company's own is given in round amounts. */
  paidInOther: boolean;
  baseCode: string;
  baseDecimals: number;
}): ChangeChoice {
  const { changeDue, till, overCurrency, cashIn, cashInAll, rule, paidInOther, baseCode, baseDecimals } = p;
  const [key, setKey] = useState('');
  const [amounts, setAmounts] = useState<Record<string, string>>({});
  const currencies = useMemo(() => (till ? till.currencies.filter(canGiveChangeIn) : []), [till]);
  const options = useMemo(
    () => (till && changeDue > 0 && (currencies.length > 0 || paidInOther)
      ? suggestChange({ changeDue, till, overCurrency, cashIn, rule, paidInOther }) : []),
    [till, changeDue, currencies, overCurrency, cashIn, rule, paidInOther],
  );
  const typed = till && changeDue > 0 && key === 'other'
    ? changeFromAmounts({ changeDue, till, amounts, cashIn, rule, paidInOther }) : null;
  const option = options.find((o) => o.key === key) ?? options[0];
  const legs: ChangeLeg[] = typed ? typed.legs : option?.legs ?? [];
  const given = options.length === 0 || typed?.error ? changeDue : changeGiven(legs, baseDecimals);
  /** The till knows a drawer cannot give this change: said before the server has to refuse the sale. */
  const short = paidInOther || legs.some((l) => l.currency !== baseCode) ? changeShortIn(legs, till, cashInAll) : null;
  const error = !typed?.error
    ? (short ? tx('The {{ccy}} drawer does not hold that much.', { ccy: short }) : null)
    : typed.error.code === 'over' ? tx('This is worth more than the change due.')
      : typed.error.code === 'short' ? tx('The {{ccy}} drawer does not hold that much.', { ccy: typed.error.currency })
        : tx('{{ccy}} amounts take at most {{n}} decimals.', {
          ccy: typed.error.currency, n: till?.currencies.find((c) => c.currencyCode === typed.error!.currency)?.decimals ?? 0,
        });
  return {
    options, option: key === 'other' ? undefined : option, typing: key === 'other', pick: setKey,
    amounts, setAmount: (code, text) => setAmounts((prev) => ({ ...prev, [code]: text })),
    legs, given, rounding: Number((given - changeDue).toFixed(baseDecimals)), error,
    out: changeDue > 0 ? changePayload(legs, baseCode, paidInOther) : undefined,
    reset: () => { setKey(''); setAmounts({}); },
    till, currencies, baseCode, baseDecimals,
  };
}

/** The ways to give the change, to pick from or to type. Nothing where there is no choice. */
export function ChangeOptions({ choice }: { choice: ChangeChoice }) {
  const { options, option, typing, pick, amounts, setAmount, legs, error, till, currencies, baseCode, baseDecimals } = choice;
  if (currencies.length === 0 || !options.some((o) => o.legs.length > 0)) return null;
  const look = (on: boolean) => `rounded-md border-2 px-2 py-1.5 text-xs font-bold ${on
    ? 'border-amber-600 bg-white text-amber-800' : 'border-amber-200 bg-amber-50 text-amber-700 hover:border-amber-400'}`;
  return (
    <div className="mt-2 rounded border border-amber-200 bg-amber-50 p-2 space-y-1.5" data-testid="change-options">
      <div className="text-[11px] font-bold uppercase tracking-wide text-amber-800">{tx('Give the change as')}</div>
      <div className="flex flex-wrap gap-1.5">
        {options.map((o) => (
          <button
            key={o.key}
            type="button"
            dir="ltr"
            aria-pressed={option?.key === o.key}
            onClick={() => pick(o.key === baseCode ? '' : o.key)}
            className={look(option?.key === o.key)}
          >
            {o.legs.map((l) => ccyAmount(l.amount, l.currency, l.currency === baseCode ? baseDecimals
              : till?.currencies.find((c) => c.currencyCode === l.currency)?.decimals ?? 2)).join(' + ')}
          </button>
        ))}
        <button type="button" aria-pressed={typing} onClick={() => pick('other')} className={look(typing)}>
          {tx('Other')}
        </button>
      </div>
      {typing ? (
        <div className="space-y-1">
          {currencies.map((c) => (
            <div key={c.currencyCode} className="flex items-center gap-1.5">
              <span className="w-10 text-xs font-bold text-amber-800">{c.currencyCode}</span>
              <Input
                type="number" min={0} inputMode="decimal" className="h-8 text-sm text-right font-mono" placeholder="0"
                aria-label={tx('Change in {{ccy}}', { ccy: c.currencyCode })}
                value={amounts[c.currencyCode] ?? ''}
                onChange={(e) => setAmount(c.currencyCode, e.target.value)}
              />
            </div>
          ))}
          {currencies.map((c) => <NotesHint key={c.currencyCode} amount={Number(amounts[c.currencyCode] ?? 0)} currency={c} />)}
          {!error ? (
            <div className="flex justify-between text-xs font-semibold text-amber-800" dir="ltr">
              <span>{tx('Rest in {{ccy}}', { ccy: baseCode })}</span>
              <span className="font-mono">{fmt(legs.find((l) => l.currency === baseCode)?.amount ?? 0)}</span>
            </div>
          ) : null}
        </div>
      ) : null}
      {error ? <p className="text-xs font-semibold text-rose-600">{error}</p> : null}
    </div>
  );
}
