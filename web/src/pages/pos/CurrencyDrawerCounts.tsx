/**
 * ADR-S106: the count of each drawer a till keeps in another currency, on the shift screens (open, close, handover).
 * One row per currency: the total, or a count note by note from the currency's own list of notes and coins. An opening
 * lists every drawer, the company's own too: they are stated side by side.
 */
import React from 'react';
import { Calculator } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { tx } from '@/lib/i18n/tx';
import { ccyAmount } from '@/features/pos/till-currency';
import {
  countedOf, drawerDifference, piecesTotal, type CurrencyDrawer, type DrawerCountState,
} from '@/features/pos/currency-drawers';

interface Props {
  drawers: CurrencyDrawer[];
  value: DrawerCountState;
  onChange: (next: DrawerCountState) => void;
  /** Opening: the figure shown is what the ledger holds. Closing: what the drawer should hold. */
  stage: 'opening' | 'closing';
  /** Do not show what a drawer should hold, nor the difference (a blind count). */
  hideExpected?: boolean;
  /** The cursor starts in the first box. */
  autoFocus?: boolean;
}

/** One currency to count: its code, what it is called, a way to switch how it is counted, and the boxes below. */
export const CurrencyCard: React.FC<{
  currency: string; title?: string; action?: React.ReactNode; children: React.ReactNode; testId?: string;
}> = ({ currency, title, action, children, testId }) => (
  <div className="rounded-lg border border-slate-200 bg-white p-3" data-testid={testId}>
    <div className="mb-2 flex min-h-7 items-center gap-2">
      <span className="rounded-md bg-slate-900 px-2 py-0.5 text-xs font-extrabold text-white" dir="ltr">{currency}</span>
      {title ? <span className="min-w-0 text-sm font-semibold text-slate-700">{title}</span> : null}
      {action ? <span className="ms-auto shrink-0">{action}</span> : null}
    </div>
    {children}
  </div>
);

/** The small button of a card that switches between one total and a count note by note. */
export const COUNT_SWITCH = 'flex items-center gap-1 rounded-md border border-slate-200 px-2 py-1 text-xs font-semibold text-slate-600 hover:bg-slate-50';

export const CurrencyDrawerCounts: React.FC<Props> = ({ drawers, value, onChange, stage, hideExpected = false, autoFocus = false }) => {
  if (drawers.length === 0) return null;
  const setTotal = (currency: string, text: string) => onChange({ ...value, totals: { ...value.totals, [currency]: text } });
  const togglePieces = (d: CurrencyDrawer) => {
    const pieces = { ...value.pieces };
    if (pieces[d.currency]) delete pieces[d.currency];
    else pieces[d.currency] = {};
    onChange({ ...value, pieces });
  };
  const setPiece = (d: CurrencyDrawer, face: number, count: string) => onChange({
    ...value, pieces: { ...value.pieces, [d.currency]: { ...(value.pieces[d.currency] ?? {}), [String(face)]: count.replace(/[^\d]/g, '') } },
  });

  return (
    <div className="space-y-2" data-testid="currency-drawers">
      <div>
        <div className="text-sm font-bold text-slate-800">{stage === 'opening' ? tx('Opening balance') : tx('Other currencies in the drawer')}</div>
        <p className="text-xs text-slate-500">
          {stage === 'opening'
            ? tx('Count the cash of each currency on its own. Each box starts with what the drawer should hold.')
            : tx('Count each currency on its own. It is never added to the cash in your own currency.')}
        </p>
      </div>
      {drawers.map((d, i) => {
        const byPieces = !!value.pieces[d.currency];
        const counted = countedOf(d, value);
        const difference = hideExpected ? null : drawerDifference(d, value);
        return (
          <CurrencyCard
            key={d.currency}
            currency={d.currency}
            testId={`currency-drawer-${d.currency}`}
            action={d.faces.length > 0 ? (
              <button type="button" className={COUNT_SWITCH} onClick={() => togglePieces(d)}>
                <Calculator className="h-3 w-3" /> {byPieces ? tx('Type the total') : tx('Count notes')}
              </button>
            ) : null}
          >
            {byPieces ? (
              <div className="mb-2 text-right font-mono text-xl font-bold text-slate-800" dir="ltr">
                {ccyAmount(piecesTotal(value.pieces[d.currency], d.decimals), d.currency, d.decimals)}
              </div>
            ) : (
              <Input
                type="number" min={0} inputMode="decimal" placeholder="0" autoFocus={autoFocus && i === 0}
                className="h-12 text-right font-mono text-xl font-bold"
                aria-label={tx('{{ccy}} counted', { ccy: d.currency })}
                value={value.totals[d.currency] ?? ''}
                onChange={(e) => setTotal(d.currency, e.target.value)}
              />
            )}
            {byPieces ? (
              <div className="grid grid-cols-2 gap-1.5 sm:grid-cols-3">
                {d.faces.map((face) => (
                  <label key={face} className="flex items-center gap-1 rounded border border-slate-200 bg-slate-50 px-1.5 py-1 text-xs">
                    <span className="flex-1 font-mono font-bold text-slate-700" dir="ltr">{face.toLocaleString()}</span>
                    <span className="text-slate-400">×</span>
                    <input
                      inputMode="numeric"
                      className="w-12 rounded border border-slate-200 bg-white px-1 py-0.5 text-right font-mono"
                      aria-label={tx('{{ccy}} {{face}} pieces', { ccy: d.currency, face: face.toLocaleString() })}
                      value={value.pieces[d.currency]?.[String(face)] ?? ''}
                      onChange={(e) => setPiece(d, face, e.target.value)}
                    />
                  </label>
                ))}
              </div>
            ) : null}
            {!hideExpected && d.expected !== null ? (
              <p className="mt-1.5 flex flex-wrap items-center gap-x-2 text-xs text-slate-500">
                {stage === 'opening' ? tx('The drawer holds') : tx('Should hold')}{' '}
                <span className="font-mono font-bold text-slate-700" dir="ltr">{ccyAmount(d.expected, d.currency, d.decimals)}</span>
                {counted !== null && difference !== null && Math.abs(difference) > 1e-9 ? (
                  <span className={`ms-auto font-bold ${difference < 0 ? 'text-rose-600' : 'text-amber-600'}`}>
                    {difference < 0
                      ? tx('{{amount}} short', { amount: ccyAmount(Math.abs(difference), d.currency, d.decimals) })
                      : tx('{{amount}} over', { amount: ccyAmount(difference, d.currency, d.decimals) })}
                  </span>
                ) : null}
              </p>
            ) : null}
          </CurrencyCard>
        );
      })}
    </div>
  );
};
