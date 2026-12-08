/**
 * Variant picker for a document line (ADR-S058). Renders nothing for a product without variants; for a product with
 * variants it shows a compact select, highlighted until a variant is chosen (the server refuses the line without one).
 * A saved variant archived since stays selected as a read-only "(Archived)" entry instead of being cleared; new choices
 * are active variants only.
 */
import { useEffect } from 'react';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import { cn } from '@/lib/utils';
import { money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useProductVariantOptions, useVariantConfig, type VariantOption } from './variants-api';
import type { VariantStockRow } from '@/features/inventory/variant-stock';

const fmtOnHand = (n: number) => Number(n.toFixed(4)).toLocaleString(undefined, { maximumFractionDigits: 4 });

/**
 * Value of the "No variant (existing stock)" choice ({@link VariantSelectProps.allowNoVariant}): the product's stock
 * held without a variant, from before it got variants. Callers send no variant for it.
 */
export const NO_VARIANT = '__no_variant__';

interface VariantSelectProps {
  productId: string | null | undefined;
  value: string | null | undefined;
  onChange: (variantId: string | null, variant: VariantOption | null) => void;
  disabled?: boolean;
  className?: string;
  /** Read-only label shown when disabled (e.g. the saved line's variant name). */
  label?: string | null;
  /**
   * Offer "No variant (existing stock)" ({@link NO_VARIANT}): for a document that takes existing stock, which the
   * server accepts without a variant while the location still holds stock without one.
   */
  allowNoVariant?: boolean;
  /**
   * The product's on-hand per variant at the line's location (`GET /inventory/items/:id/variant-stock`, 2026-12-08).
   * When given, each choice shows its on-hand instead of its price, an archived variant that still holds stock can be
   * chosen (to count or move it out), and stock held without a variant is offered as "No variant (existing stock)".
   */
  stock?: VariantStockRow[];
  /** Stock unit shown after the on-hand figures. */
  unit?: string | null;
}

export function VariantSelect({ productId, value, onChange, disabled, className, label, allowNoVariant, stock, unit }: VariantSelectProps) {
  const { data: options = [], isSuccess } = useProductVariantOptions(productId ?? undefined, !disabled);
  const onHand = stock ? new Map(stock.map((r) => [r.variantId ?? NO_VARIANT, Number(r.quantity)])) : undefined;
  // Archived variants still holding stock (only with `stock`): selectable, so their stock can be counted down.
  const stockArchived = (stock ?? []).filter((r) => r.variantId && !r.isActive && !options.some((o) => o.id === r.variantId));
  const noVariantStock = !!stock?.some((r) => r.variantId === null && Number(r.quantity) !== 0);
  const offerNoVariant = allowNoVariant || noVariantStock;
  // The saved variant is not among the active choices: either archived since (kept, shown read-only) or a variant of
  // another product (product changed on the line, cleared). Only then are the product's archived variants loaded.
  const missing = !disabled && !!productId && !!value && value !== NO_VARIANT && isSuccess
    && !options.some((o) => o.id === value) && !stockArchived.some((r) => r.variantId === value);
  const { data: cfg, isSuccess: cfgLoaded } = useVariantConfig(missing ? productId ?? undefined : undefined);
  const archived = missing ? cfg?.variants.find((v) => v.id === value) : undefined;

  useEffect(() => {
    if (missing && cfgLoaded && !archived) onChange(null, null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [missing, cfgLoaded, archived]);

  if (disabled) {
    return label ? <span className="mt-0.5 block text-xs text-muted-foreground">{label}</span> : null;
  }
  if (!productId || (options.length === 0 && !archived && stockArchived.length === 0 && !noVariantStock)) return null;
  const qty = (id: string) => onHand && (
    <span className="ml-1 text-muted-foreground tabular-nums">
      · {tx('on hand {{qty}}', { qty: fmtOnHand(onHand.get(id) ?? 0) })}{unit ? ` ${unit}` : ''}
    </span>
  );
  return (
    <Select value={value ?? ''} onValueChange={(v) => onChange(v, options.find((o) => o.id === v) ?? null)}>
      <SelectTrigger className={cn('mt-1 h-7 text-xs', (!value || archived) && 'border-amber-500 text-amber-700', className)}>
        <SelectValue placeholder={tx('Choose variant…')} />
      </SelectTrigger>
      <SelectContent className="max-h-72">
        {offerNoVariant && (
          <SelectItem key={NO_VARIANT} value={NO_VARIANT}>
            {tx('No variant (existing stock)')}
            {qty(NO_VARIANT)}
          </SelectItem>
        )}
        {archived && (
          <SelectItem key={archived.id} value={archived.id} disabled>
            {archived.name}
            {archived.sku ? <span className="ml-1 text-muted-foreground">· {archived.sku}</span> : null}
            <span className="ml-1 text-muted-foreground">({tx('Archived')})</span>
          </SelectItem>
        )}
        {options.map((o) => (
          <SelectItem key={o.id} value={o.id}>
            {o.name}
            {o.sku ? <span className="ml-1 text-muted-foreground">· {o.sku}</span> : null}
            {onHand ? qty(o.id) : <span className="ml-1 text-muted-foreground tabular-nums">· {money(o.salesPrice)}</span>}
          </SelectItem>
        ))}
        {stockArchived.map((r) => (
          <SelectItem key={r.variantId!} value={r.variantId!}>
            {r.name}
            {r.sku ? <span className="ml-1 text-muted-foreground">· {r.sku}</span> : null}
            <span className="ml-1 text-muted-foreground">({tx('Archived')})</span>
            {qty(r.variantId!)}
          </SelectItem>
        ))}
      </SelectContent>
    </Select>
  );
}

/**
 * Optional variant for a pricing rule (audit P-1, V488): pricelist items, promotions and agreement lines. Empty means
 * the rule covers every variant of the product; a chosen variant narrows it to that variant (and beats the same tier's
 * whole-product rule). Renders nothing for a product without variants.
 */
export function RuleVariantSelect({ productId, value, onChange, className, label }: {
  productId: string | null | undefined;
  value: string | null | undefined;
  onChange: (variantId: string | null, variant: VariantOption | null) => void;
  className?: string;
  /** Saved variant name, kept visible when the variant is no longer among the active options. */
  label?: string | null;
}) {
  const { data: options = [] } = useProductVariantOptions(productId ?? undefined);
  if (!productId || (options.length === 0 && !value)) return null;
  const savedMissing = !!value && !options.some((o) => o.id === value);
  return (
    <select
      aria-label={tx('Variant')}
      className={cn('h-9 w-full rounded-md border bg-background px-2 text-sm', className)}
      value={value ?? ''}
      onChange={(e) => onChange(e.target.value || null, options.find((o) => o.id === e.target.value) ?? null)}
    >
      <option value="">{tx('All variants')}</option>
      {savedMissing && <option value={value!}>{label ?? value} ({tx('Archived')})</option>}
      {options.map((o) => (
        <option key={o.id} value={o.id}>{o.name}{o.sku ? ` · ${o.sku}` : ''} · {money(o.salesPrice)}</option>
      ))}
    </select>
  );
}
