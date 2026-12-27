/**
 * The currency the POS reports are read in. The server answers in the company's own money; what is shown, printed and
 * exported is converted here, everything at one rate, so that the rows still add up to the total.
 */
import { orgCur } from '@/features/pos/currency';
import { currencyDecimals } from '@/lib/format';
import type { ReportCurrency } from './types';

let chosen: ReportCurrency | null = null;

/** Set by the reports page while it draws, before what it holds; `null`: the company's own currency. */
export const showReportsIn = (currency: ReportCurrency | null) => { chosen = currency; };

/** The currency the amounts are converted to, or null when they are the company's own. */
export const convertedTo = (): ReportCurrency | null => chosen;

/** An amount of the company's money in the currency of the report. */
export const converted = (n: number | string | null | undefined): number => Number(n || 0) / (chosen ? Number(chosen.rate) : 1);

export const reportCur = () => chosen?.code ?? orgCur();

/** `amount` (already in `code`) with the decimals its currency has. */
export function moneyText(amount: number, code: string, digits = currencyDecimals(code)): string {
  const shown = Number(amount.toFixed(digits)) || 0; // `|| 0`: never "-0"
  return `${code} ${shown.toLocaleString(undefined, { minimumFractionDigits: digits, maximumFractionDigits: digits })}`;
}

/** "USD 1 = SSP 7,600"; for a currency worth less than the company's, the other way round: "UGX 1 = SSP 1.39". */
export function rateLine(c: ReportCurrency, base: string): string {
  const rate = Number(c.rate);
  const n = (v: number) => v.toLocaleString(undefined, { maximumSignificantDigits: Math.max(6, String(Math.trunc(v)).length) });
  return rate >= 1 ? `${c.code} 1 = ${base} ${n(rate)}` : `${base} 1 = ${c.code} ${n(1 / rate)}`;
}
