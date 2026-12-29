import React, { useRef } from 'react';
import { LockKeyhole, ShieldCheck } from 'lucide-react';
import type { ListChoice } from '@/features/pos/till-price-lists';
import { tx } from '@/lib/i18n/tx';

interface Props {
  /** The lists of this sale's customer and those offered at the till; fewer than two show nothing. */
  choices: ListChoice[];
  onChoose: (id: string | null) => void;
  /** Where it stands: on the coloured head of the sale, or on the light ground above the products (a phone). */
  tone: 'head' | 'light';
}

/** Up to this many lists are buttons; more of them are a drop-down. */
const BUTTONS = 3;

/**
 * ADR-S113: with which price list the sale is made. One tap changes it, and with it every price of the sale.
 *
 * A drop-down keeps the keyboard when it is closed without a change. A scanner types: its first key hands the keyboard
 * back, so that the scan reaches the sale (`data-scan`, see `scanTargetBlocked`) and picks no list by its first letter.
 */
export const PriceListSwitch: React.FC<Props> = ({ choices, onChoose, tone }) => {
  /** Changed with the arrow keys, which stay where they are for the next press. */
  const byKeys = useRef(false);
  if (choices.length < 2) return null;
  if (choices.length > BUTTONS) {
    return (
      <select className={'pos-pricelists-pick ' + tone} aria-label={tx('Price list')} title={tx('Price list')} data-scan="through"
        value={choices.find((c) => c.current)?.id ?? ''}
        onPointerDown={() => { byKeys.current = false; }}
        onKeyDown={(e) => {
          byKeys.current = true;
          if (e.key.length !== 1 || e.key === ' ' || e.ctrlKey || e.metaKey || e.altKey) return;
          e.preventDefault();
          e.currentTarget.blur();
        }}
        onChange={(e) => {
          onChoose(e.target.value || null);
          if (!byKeys.current) e.target.blur(); // the next scan belongs to the search box
        }}>
        {choices.map((c) => <option key={c.id ?? ''} value={c.id ?? ''}>{c.name}</option>)}
      </select>
    );
  }
  return (
    <div role="group" aria-label={tx('Price list')} className={'pos-pricelists ' + tone}>
      {choices.map((c) => (
        <button key={c.id ?? ''} type="button" aria-pressed={c.current} onClick={() => onChoose(c.id)}>{c.name}</button>
      ))}
    </div>
  );
};

/** What the chosen list still asks for: a manager's PIN on the way to the payment, or who has approved it. */
export const PriceListNote: React.FC<{ approved: boolean; managerName?: string }> = ({ approved, managerName }) => (
  <div className="pos-pricelist-note" role="status" data-testid="price-list-note">
    {approved ? <ShieldCheck className="h-3.5 w-3.5 shrink-0" /> : <LockKeyhole className="h-3.5 w-3.5 shrink-0" />}
    <span>{!approved ? tx('A manager\'s PIN is asked before payment')
      : managerName ? tx('Price list approved by {{name}}', { name: managerName }) : tx('Price list approved')}</span>
  </div>
);
