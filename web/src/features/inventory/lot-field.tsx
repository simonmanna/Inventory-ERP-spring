import { useId } from 'react';
import { Input } from '@/components/ui/input';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useInventoryItemDetail } from './api';
import { fmtQty } from './stock-levels';

/** A product's lots with stock at a location, earliest expiry first; undefined while they are not loaded. */
export function useLocationLots(productId: string | undefined, variantId: string | null | undefined, locationId: string) {
  const detail = useInventoryItemDetail(productId);
  const lots = detail.data?.batches
    .filter((b) => b.location?.id === locationId && (b.variantId ?? null) === (variantId ?? null) && Number(b.quantity) > 0)
    .sort((a, b) => (a.expiryDate ?? '9999').localeCompare(b.expiryDate ?? '9999') || a.batchNumber.localeCompare(b.batchNumber));
  return { lots, isError: detail.isError };
}

interface LotFieldProps {
  productId: string;
  variantId?: string | null;
  locationId: string;
  value: string;
  onChange: (batchNumber: string, onHand: number | undefined) => void;
  /** Also accept a lot that holds no stock here yet (an adjustment can find one). */
  allowNew?: boolean;
  placeholder?: string;
  className?: string;
}

/** Chooses a lot of a product at a location, showing each lot's expiry and quantity. */
export function LotField({ productId, variantId, locationId, value, onChange, allowNew, placeholder, className }: LotFieldProps) {
  const id = useId();
  const { lots, isError } = useLocationLots(productId, variantId, locationId);
  const pick = (v: string) => onChange(v, lots?.find((l) => l.batchNumber === v)?.quantity);
  const hint = (l: { expiryDate: string | null; quantity: number }) =>
    `${fmtQty(Number(l.quantity))}${l.expiryDate ? ` · ${tx('expires')} ${date(l.expiryDate)}` : ''}`;
  // The list could not be loaded: the lot can still be typed, and the server checks it.
  if (allowNew || isError) {
    return (
      <>
        <Input list={id} aria-label={tx('Lot')} className={cn('h-8', className)} value={value}
          placeholder={placeholder ?? tx('Lot')} onChange={(e) => pick(e.target.value)} />
        <datalist id={id}>
          {(lots ?? []).map((l) => <option key={l.id} value={l.batchNumber}>{hint(l)}</option>)}
        </datalist>
      </>
    );
  }
  return (
    <select aria-label={tx('Lot')} className={cn('h-8 w-full rounded-md border bg-background px-2 text-xs', className)}
      value={value} onChange={(e) => pick(e.target.value)}>
      <option value="">{lots && lots.length === 0 ? tx('No lots in stock here') : placeholder ?? tx('Choose a lot…')}</option>
      {(lots ?? []).map((l) => <option key={l.id} value={l.batchNumber}>{l.batchNumber} — {hint(l)}</option>)}
    </select>
  );
}
