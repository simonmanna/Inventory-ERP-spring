/**
 * POS terminals readiness W3: the variant of a recipe ingredient or combo component. Shown only for a product that
 * has variants; "No variant" keeps the product itself (stock kept without a variant).
 */
import React from 'react';
import { useProductVariantOptions } from '@/features/products/variants-api';
import { tx } from '@/lib/i18n/tx';

export const ComponentVariantSelect: React.FC<{
  productId: string;
  value: string | null | undefined;
  onChange: (variantId: string | null) => void;
  className?: string;
}> = ({ productId, value, onChange, className }) => {
  const { data: variants = [] } = useProductVariantOptions(productId || undefined, !!productId);
  if (!productId || variants.length === 0) return null;
  return (
    <select
      aria-label={tx('Variant')}
      title={tx('The variant whose stock this line uses')}
      className={className ?? 'h-10 w-40 rounded-md border border-slate-200 bg-white px-2 text-sm'}
      value={value ?? ''}
      onChange={(e) => onChange(e.target.value || null)}
    >
      <option value="">{tx('No variant')}</option>
      {variants.map((v) => <option key={v.id} value={v.id}>{v.name}</option>)}
    </select>
  );
};

export default ComponentVariantSelect;
