import React, { useEffect, useState } from 'react';
import { Minus, Package, Plus, X } from 'lucide-react';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import type { UnitChoice } from '@/features/pos/unit-choice';
import { tx } from '@/lib/i18n/tx';

interface Props {
  /** The product being sold and the units it is sold in; `null` closes the window. */
  ask: { name: string; choices: UnitChoice[] } | null;
  /** What so many of the product's sales unit cost on the price list of the sale, one text per currency of the till. */
  priceOf: (quantity: number) => string[];
  onPick: (quantity: number) => void;
  onClose: () => void;
}

/**
 * Asks which unit is sold: one piece, a packet, a carton. One tap adds it. The number is set with buttons and not in a
 * field: a scanner would type its code into a field.
 */
export const UnitChoiceDialog: React.FC<Props> = ({ ask, priceOf, onPick, onClose }) => {
  const [count, setCount] = useState(1);
  useEffect(() => { setCount(1); }, [ask]);

  return (
    <Dialog open={!!ask} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[460px]" onOpenAutoFocus={(e) => { e.preventDefault(); (e.currentTarget as HTMLElement).focus(); }}>
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Package className="h-4 w-4" />
            {ask?.name}
          </DialogTitle>
          <DialogDescription>{tx('How is it sold? Choose the unit.')}</DialogDescription>
        </DialogHeader>
        <div className="flex items-center justify-center gap-4 py-1">
          <Button type="button" variant="outline" size="icon" className="h-12 w-12" aria-label={tx('decrease quantity')}
            disabled={count <= 1} onClick={() => setCount((n) => Math.max(1, n - 1))}><Minus className="h-5 w-5" /></Button>
          <span className="w-12 text-center text-2xl font-bold tabular-nums" aria-live="polite" data-testid="unit-count">{count}</span>
          <Button type="button" variant="outline" size="icon" className="h-12 w-12" aria-label={tx('increase quantity')}
            onClick={() => setCount((n) => n + 1)}><Plus className="h-5 w-5" /></Button>
        </div>
        <div className="max-h-[55vh] space-y-2 overflow-y-auto py-2">
          {(ask?.choices ?? []).map((u) => {
            const [price, ...others] = priceOf(count * u.quantity);
            return (
              <button
                key={u.uomId}
                type="button"
                onClick={() => onPick(count * u.quantity)}
                className="flex min-h-[60px] w-full items-center justify-between gap-3 rounded-lg border-2 border-slate-200 bg-white px-4 py-3 text-start text-slate-700 transition-all duration-150 hover:border-amber-500 hover:bg-amber-50 active:scale-[0.99]"
              >
                <span className="min-w-0">
                  <span className="block truncate font-semibold">{count} × {u.name}</span>
                  {u.quantity > 1 ? (
                    <span className="block truncate text-xs text-slate-500">= {count * u.quantity} × {ask!.choices[0].name}</span>
                  ) : null}
                </span>
                <span className="shrink-0 text-end font-mono text-sm font-bold">
                  {price}
                  {others.map((o) => <span key={o} className="block text-xs font-normal text-slate-500">{o}</span>)}
                </span>
              </button>
            );
          })}
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={onClose}><X className="mr-1 h-4 w-4" /> {tx('Cancel')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
