import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import type { AtpLine } from '@/features/sales/api';

const fmt = (v: number) => Number(v ?? 0).toLocaleString(undefined, { maximumFractionDigits: 3 });

/** The Available cell: free quantity now, red when short; the popover splits on hand / reserved / free and incoming. */
export function AvailabilityCell({ atp, unit }: { atp: AtpLine | null | undefined; unit?: string | null }) {
  if (!atp) return <span className="text-muted-foreground">—</span>;
  const short = Number(atp.shortage) > 0;
  return (
    <Popover>
      <PopoverTrigger asChild>
        <button type="button" className={cn('w-full rounded px-1 text-right tabular-nums underline decoration-dotted underline-offset-2 hover:bg-muted', short ? 'text-rose-700' : 'text-emerald-700')}
          aria-label={tx('Stock availability')}>
          {fmt(atp.availableNow)}
          {short && <span className="block text-[11px] no-underline">{tx('short')} {fmt(atp.shortage)}</span>}
        </button>
      </PopoverTrigger>
      <PopoverContent align="end" className="w-80 text-sm">
        <p className="mb-2 font-semibold">{tx('Stock availability')}{unit ? ` (${unit})` : ''}</p>
        {atp.locations.length === 0 ? <p className="text-muted-foreground">{tx('No stock in any warehouse.')}</p> : (
          <table className="w-full text-xs">
            <thead className="text-muted-foreground"><tr><th className="text-left">{tx('Warehouse')}</th><th className="text-right">{tx('On hand')}</th><th className="text-right">{tx('Reserved')}</th><th className="text-right">{tx('Available')}</th></tr></thead>
            <tbody>{atp.locations.map((l) => (
              <tr key={l.locationId}><td>{l.name}</td><td className="text-right tabular-nums">{fmt(l.onHand)}</td><td className="text-right tabular-nums">{fmt(l.reserved)}</td><td className="text-right font-medium tabular-nums">{fmt(l.available)}</td></tr>
            ))}</tbody>
          </table>
        )}
        {atp.supply.length > 0 && (
          <>
            <p className="mb-1 mt-3 font-semibold">{tx('Incoming')}</p>
            <ul className="space-y-0.5 text-xs">{atp.supply.map((s) => <li key={s.id} className="flex justify-between"><span>{s.number} · {s.expectedDate ? date(s.expectedDate) : tx('no date')}</span><span className="tabular-nums">{fmt(s.available)}</span></li>)}</ul>
          </>
        )}
        <p className="mt-3 text-xs text-muted-foreground">
          {atp.canPromiseToday ? tx('Can be promised today.') : atp.earliestDate ? `${tx('Earliest full quantity')}: ${date(atp.earliestDate)}` : tx('Not enough stock or incoming supply for this quantity.')}
        </p>
      </PopoverContent>
    </Popover>
  );
}
