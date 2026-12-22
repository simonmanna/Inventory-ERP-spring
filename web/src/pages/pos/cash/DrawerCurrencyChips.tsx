/**
 * ADR-S106: which drawer of the shift a cash movement is of — the company's own, or one of another currency. Shown
 * only on a shift that keeps a drawer in another currency.
 */
import React from 'react';
import { orgCur } from '@/features/pos/currency';
import { tx } from '@/lib/i18n/tx';

export interface ShiftCurrency { currency: string; decimals: number }

/** True when an account's currency is another one than the company's (an empty currency is the company's). */
export function heldIn(accountCurrency: string | null | undefined): string {
  const code = (accountCurrency ?? '').toString().toUpperCase();
  return code && code !== orgCur().toUpperCase() ? code : '';
}

export const DrawerCurrencyChips: React.FC<{
  currencies: ShiftCurrency[] | undefined;
  /** '' is the company's own drawer. */
  value: string;
  onChange: (currency: string) => void;
}> = ({ currencies, value, onChange }) => {
  if (!currencies || currencies.length === 0) return null;
  const options = ['', ...currencies.map((c) => c.currency)];
  return (
    <div data-testid="drawer-currencies">
      <div className="mb-1 text-sm font-medium text-slate-700">{tx('Drawer')}</div>
      <div className="flex flex-wrap gap-1.5">
        {options.map((code) => (
          <button
            key={code || 'base'}
            type="button"
            aria-pressed={value === code}
            className={`rounded-md border px-3 py-1.5 text-sm font-bold ${value === code
              ? 'border-slate-900 bg-slate-900 text-white' : 'border-slate-200 bg-white text-slate-700 hover:bg-slate-50'}`}
            onClick={() => onChange(code)}
          >
            {code || orgCur()}
          </button>
        ))}
      </div>
    </div>
  );
};
