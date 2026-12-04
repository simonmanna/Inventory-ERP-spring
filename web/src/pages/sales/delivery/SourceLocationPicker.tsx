import { useState } from 'react';
import { CheckCircle2, CircleSlash, Warehouse } from 'lucide-react';
import { Skeleton } from '@/components/ui/skeleton';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import type { SummaryLine } from '@/features/sales/delivery-api';
import type { SourceOption } from './source-location';
import { qtyUnit } from './delivery-ui';

const VISIBLE = 6;

/**
 * Pick the yard / warehouse the goods leave from. Every location is a card showing whether it holds what this
 * delivery carries, so the right one is a single click; the best ones come first.
 */
export function SourceLocationPicker({ options, value, onChange, lines, need, disabled, loading, stockKnown }: {
  options: SourceOption[]; value: string; onChange: (id: string) => void; lines: SummaryLine[];
  /** Quantities this delivery carries, per line (line unit). */
  need: Record<string, number>;
  disabled?: boolean; loading?: boolean;
  /** False when the stock could not be read: cards then show no stock status. */
  stockKnown: boolean;
}) {
  const [all, setAll] = useState(false);
  if (loading) {
    return <div className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3">{Array.from({ length: 3 }, (_, i) => <Skeleton key={i} className="h-[68px] rounded-lg" />)}</div>;
  }
  if (!options.length) {
    return <p className="rounded-lg border border-dashed px-3 py-3 text-sm text-muted-foreground">{tx('No warehouse or yard is set up yet. Add one under Inventory → Locations.')}</p>;
  }
  const shown = all || options.length <= VISIBLE + 1 ? options
    : options.filter((o, i) => i < VISIBLE || o.id === value);
  const hidden = options.length - shown.length;
  const line = (id: string) => lines.find((l) => l.lineId === id);
  const tracked = Object.entries(need).filter(([id, q]) => q > 0 && options.some((o) => id in o.stock));
  const single = tracked.length === 1 ? tracked[0][0] : null;

  return (
    <div className="space-y-2">
      <div role="radiogroup" aria-label={tx('Goods leave from')} className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3">
        {shown.map((o) => {
          const on = o.id === value;
          const status = !stockKnown ? null : statusOf(o, single, line);
          return (
            <button key={o.id} type="button" role="radio" aria-checked={on} disabled={disabled} onClick={() => onChange(o.id)}
              className={cn('flex items-start gap-2.5 rounded-lg border px-3 py-2.5 text-left transition-colors disabled:cursor-not-allowed',
                on ? 'border-primary bg-primary/5 ring-1 ring-primary' : 'hover:bg-muted', disabled && !on && 'opacity-50')}>
              <Warehouse className={cn('mt-0.5 h-4 w-4 shrink-0', on ? 'text-primary' : 'text-muted-foreground')} />
              <span className="min-w-0 flex-1">
                <span className="flex items-center gap-1.5">
                  <span className="truncate text-sm font-medium">{o.name}</span>
                  {o.code && <span className="shrink-0 text-[11px] text-muted-foreground">{o.code}</span>}
                </span>
                {status && <span className={cn('mt-0.5 flex items-center gap-1 text-xs', status.className)}>{status.icon}{status.text}</span>}
                {o.preferred && <span className="mt-0.5 block text-[11px] text-muted-foreground">{tx("Order's location")}</span>}
              </span>
            </button>
          );
        })}
      </div>
      {(hidden > 0 || all) && options.length > VISIBLE + 1 && (
        <button type="button" className="text-xs font-medium text-primary hover:underline" onClick={() => setAll((v) => !v)}>
          {all ? tx('Show fewer locations') : `${tx('Show all locations')} (${options.length})`}
        </button>
      )}
    </div>
  );
}

function statusOf(o: SourceOption, single: string | null, line: (id: string) => SummaryLine | undefined) {
  if (o.coverage === 'untracked') return null;
  const ok = <CheckCircle2 className="h-3 w-3" />;
  const no = <CircleSlash className="h-3 w-3" />;
  if (single) {
    const l = line(single);
    const have = o.stock[single] ?? 0;
    const text = `${qtyUnit(have, l?.uomCode)} ${tx('available')}`;
    if (o.coverage === 'all') return { className: 'text-emerald-700 dark:text-emerald-400', icon: ok, text };
    return { className: have > 0 ? 'text-amber-700 dark:text-amber-400' : 'text-muted-foreground', icon: no, text: have > 0 ? `${tx('Only')} ${text}` : tx('No stock') };
  }
  if (o.coverage === 'all') return { className: 'text-emerald-700 dark:text-emerald-400', icon: ok, text: tx('Has every item') };
  if (o.coverage === 'none') return { className: 'text-muted-foreground', icon: no, text: tx('No stock of these items') };
  return { className: 'text-amber-700 dark:text-amber-400', icon: no, text: `${tx('Short on')} ${o.short.length} ${tx('of')} ${o.tracked} ${tx('items')}` };
}
