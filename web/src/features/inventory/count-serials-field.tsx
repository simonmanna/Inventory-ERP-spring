import { tx } from '@/lib/i18n/tx';
import { useProductSerials } from './serials';
import { parseSerials, serialDelta, serialProblem, type CountEdit, type SerialCountLine } from './count-serials';

interface Line extends SerialCountLine { productId: string; variantId?: string | null; lotLine?: boolean; batchNumber?: string | null }

/** Names the units of a serial-tracked count difference: ticks the missing ones, or lists the found ones. */
export function CountSerials({ line, edit, locationId, onChange }: {
  line: Line; edit: CountEdit; locationId: string; onChange: (patch: Partial<CountEdit>) => void;
}) {
  const delta = serialDelta(line, edit);
  const problem = serialProblem(line, edit);
  if (problem === 'whole') {
    return <p className="text-xs text-destructive">{tx('Serial-tracked item: count whole units.')}</p>;
  }
  if (delta > 0) {
    return (
      <label className="block text-xs">
        <span className={problem ? 'text-destructive' : 'text-muted-foreground'}>
          {tx('Serial numbers found: {{n}} of {{total}} (one per line; leave empty if unknown)', { n: parseSerials(edit.found).length, total: delta })}
        </span>
        <textarea className="mt-1 block h-20 w-full max-w-md rounded-md border bg-background p-2 font-mono text-xs"
          value={edit.found} onChange={(e) => onChange({ found: e.target.value })} />
      </label>
    );
  }
  return <MissingSerials line={line} edit={edit} locationId={locationId} needed={-delta} onChange={onChange} />;
}

function MissingSerials({ line, edit, locationId, needed, onChange }: {
  line: Line; edit: CountEdit; locationId: string; needed: number; onChange: (patch: Partial<CountEdit>) => void;
}) {
  return (
    <SerialPicker productId={line.productId} variantId={line.variantId} locationId={locationId}
      lot={line.lotLine ? line.batchNumber ?? null : undefined} value={edit.missing}
      legend={tx('Tick the missing serial numbers: {{n}} of {{total}}', { n: edit.missing.length, total: needed })}
      wrong={edit.missing.length !== needed} onChange={(missing) => onChange({ missing })} />
  );
}

/** Tick list of a product's serial numbers in stock at a location. */
export function SerialPicker({ productId, variantId, locationId, lot, value, legend, wrong, onChange }: {
  productId: string; variantId?: string | null; locationId: string;
  /** Only the units of this lot (null: units without one); undefined = every lot. */
  lot?: string | null;
  value: string[]; legend: string; wrong?: boolean; onChange: (value: string[]) => void;
}) {
  const serials = useProductSerials(productId, 'in_stock', locationId);
  const units = (serials.data ?? []).filter((s) => (s.variantId ?? null) === (variantId ?? null)
    && (lot === undefined || (s.batch?.batchNumber ?? null) === lot));
  const toggle = (sn: string) => onChange(value.includes(sn) ? value.filter((x) => x !== sn) : [...value, sn]);
  return (
    <fieldset className="text-xs">
      <legend className={wrong ? 'text-destructive' : 'text-muted-foreground'}>{legend}</legend>
      {serials.isLoading && <p className="text-muted-foreground">{tx('Loading…')}</p>}
      {serials.isError && (
        <p className="text-destructive">{tx('Could not load the serial numbers.')}{' '}
          <button type="button" className="underline" onClick={() => serials.refetch()}>{tx('Retry')}</button></p>
      )}
      {serials.data && units.length === 0 && <p className="text-muted-foreground">{tx('No serial numbers in stock here.')}</p>}
      <div className="mt-1 flex max-h-40 flex-wrap gap-x-4 gap-y-1 overflow-y-auto">
        {units.map((s) => (
          <label key={s.id} className="flex items-center gap-1 font-mono">
            <input type="checkbox" checked={value.includes(s.serialNumber)} onChange={() => toggle(s.serialNumber)} />
            {s.serialNumber}
          </label>
        ))}
      </div>
    </fieldset>
  );
}
