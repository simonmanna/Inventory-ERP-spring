/**
 * The till's "More" window: one row per subject (the picked item, the sale, the cash drawer, returns, the till itself), its
 * actions side by side. It used to be a list two cards wide: with a sale on the counter that was taller than the screen of a
 * till, and the first and the last cards could not be reached.
 */
import React from 'react';
import { DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { tx } from '@/lib/i18n/tx';

/** One card of the window. The host terminal hands in its own ones, with the row they belong to. */
export interface MoreAction {
  key: string;
  icon: React.ComponentType<{ className?: string }>;
  label: string;
  title?: string;
  tone?: 'danger';
  disabled?: boolean;
  /** The row of a card the host terminal adds; without one it stands with the till's own actions. */
  row?: 'sale' | 'cash' | 'returns' | 'till';
  onClick: () => void;
}

export interface MoreRow {
  key: string;
  title: string;
  /** What the row acts on, under its title: the name of the picked item. */
  note?: string;
  actions: MoreAction[];
}

/** The rows in their fixed order, each with the order panel's own cards first and the host terminal's after them. */
export function moreRows(own: { item: MoreAction[]; itemName?: string; sale: MoreAction[]; till: MoreAction[]; cafe: boolean }, host: MoreAction[] = []): MoreRow[] {
  const from = (row: NonNullable<MoreAction['row']>) => host.filter((a) => (a.row ?? 'till') === row);
  return [
    { key: 'item', title: tx('Item'), note: own.itemName, actions: own.item },
    { key: 'sale', title: own.cafe ? tx('Order') : tx('Sale'), actions: [...own.sale, ...from('sale')] },
    { key: 'cash', title: tx('Cash drawer'), actions: from('cash') },
    { key: 'returns', title: tx('Returns'), actions: from('returns') },
    { key: 'till', title: tx('Till'), actions: [...own.till, ...from('till')] },
  ].filter((r) => r.actions.length > 0);
}

export const MoreRows: React.FC<{ rows: MoreRow[]; onPicked: () => void }> = ({ rows, onPicked }) => (
  <div className="pos-more-rows">
    {rows.map((r) => (
      <section key={r.key} className="pos-more-row" aria-label={r.title}>
        <h3 className="pos-more-head">
          {r.title}
          {r.note ? <span className="pos-more-note" title={r.note}>{r.note}</span> : null}
        </h3>
        <div className="pos-more-cards">
          {r.actions.map(({ key, icon: Icon, label, title, tone, disabled, onClick }) => (
            <button key={key} type="button" className={`pos-more-card${tone ? ` ${tone}` : ''}`} disabled={disabled}
              title={title ?? label} onClick={() => { onPicked(); onClick(); }}>
              <Icon className="h-5 w-5" />
              <span>{label}</span>
            </button>
          ))}
        </div>
      </section>
    ))}
  </div>
);

/** The window itself: as wide as the screen allows, never taller than it; on a small screen the rows scroll inside. */
export const MoreActionsDialog: React.FC<{ rows: MoreRow[]; onPicked: () => void }> = ({ rows, onPicked }) => (
  <DialogContent className="pos-more-dialog flex w-[calc(100vw-1rem)] max-w-[58rem] flex-col gap-3 p-4 sm:px-6 sm:py-5" aria-describedby={undefined}>
    <DialogHeader>
      <DialogTitle>{tx('More Actions')}</DialogTitle>
    </DialogHeader>
    <MoreRows rows={rows} onPicked={onPicked} />
  </DialogContent>
);
