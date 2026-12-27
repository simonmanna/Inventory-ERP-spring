/**
 * ADR-S106: the count of each drawer a till keeps in another currency, on the shift screens (open, close, handover).
 * One row per currency: the total, or a count note by note from the currency's own list of notes and coins. An opening
 * lists every drawer, the company's own too: they are stated side by side.
 */
import React from 'react';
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
    <div className="rounded-lg border border-slate-200 bg-white p-3 space-y-3" data-testid="currency-drawers">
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
          <div key={d.currency} className="space-y-1.5" data-testid={`currency-drawer-${d.currency}`}>
            <div className="flex items-center gap-2">
              <span className="w-12 text-sm font-extrabold text-slate-700">{d.currency}</span>
              {byPieces ? (
                <span className="flex-1 text-right font-mono text-lg font-bold text-slate-800" dir="ltr">
                  {ccyAmount(piecesTotal(value.pieces[d.currency], d.decimals), d.currency, d.decimals)}
                </span>
              ) : (
                <Input
                  type="number" min={0} inputMode="decimal" placeholder="0" autoFocus={autoFocus && i === 0}
                  className="flex-1 h-10 text-right font-mono text-lg font-bold"
                  aria-label={tx('{{ccy}} counted', { ccy: d.currency })}
                  value={value.totals[d.currency] ?? ''}
                  onChange={(e) => setTotal(d.currency, e.target.value)}
                />
              )}
              {d.faces.length > 0 ? (
                <button
                  type="button"
                  className="rounded-md border border-slate-200 px-2 py-1.5 text-[11px] font-bold text-slate-600 hover:bg-slate-50"
                  onClick={() => togglePieces(d)}
                >
                  {byPieces ? tx('Type the total') : tx('Count notes')}
                </button>
              ) : null}
            </div>
            {byPieces ? (
              <div className="grid grid-cols-3 gap-1.5 sm:grid-cols-4">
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
              <p className="text-xs text-slate-500" dir="ltr">
                {stage === 'opening' ? tx('The drawer holds') : tx('Should hold')}{' '}
                <span className="font-mono font-bold text-slate-700">{ccyAmount(d.expected, d.currency, d.decimals)}</span>
                {counted !== null && difference !== null && Math.abs(difference) > 1e-9 ? (
                  <span className={`ms-2 font-bold ${difference < 0 ? 'text-rose-600' : 'text-amber-600'}`}>
                    {difference < 0
                      ? tx('{{amount}} short', { amount: ccyAmount(Math.abs(difference), d.currency, d.decimals) })
                      : tx('{{amount}} over', { amount: ccyAmount(difference, d.currency, d.decimals) })}
                  </span>
                ) : null}
              </p>
            ) : null}
          </div>
        );
      })}
    </div>
  );
};
