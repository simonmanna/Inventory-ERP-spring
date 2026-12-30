import { useMemo, useState } from 'react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { useCategoryOptions, useProductOptions } from '@/features/crm/suite-api';
import { pricingApi, useSalesMutation, type PriceCompute, type PricelistItem } from '@/features/sales/api';
import { RuleVariantSelect } from '@/features/products/variant-select';
import { unitOptions, type UnitAwareProduct } from '@/features/products/units';
import { Field } from '@/pages/crm/crm-ui';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';

/* eslint-disable react-refresh/only-export-components */

export const COMPUTE_LABEL: Record<PriceCompute, string> = {
  fixed: tx('Fixed price'), discount: tx('% discount on base'), surcharge: tx('% surcharge on base'), cost_plus: tx('Cost + %'),
};

export const blankRule = (productId: string | null = null): PricelistItem => ({
  scope: 'product', productId, variantId: null, productCategoryId: null, partnerId: null, partnerCategoryId: null, uomId: null, minQuantity: 0,
  siteZone: null, branchId: null, validFrom: null, validTo: null, compute: 'fixed', value: 0, priority: 0,
});

/** One rule of a pricelist, new or changed; saved at once. `forProduct`: opened on a product, which then stays as it is. */
export function PriceRuleDialog({ pricelistId, rule, onClose, forProduct }: {
  pricelistId: string; rule: PricelistItem; onClose: () => void; forProduct?: UnitAwareProduct;
}) {
  const [edit, setEdit] = useState<PricelistItem>(rule);
  const products = useProductOptions();
  const productCats = useCategoryOptions('product');
  const partnerCats = useCategoryOptions('partner');
  const productOpts = useMemo(() => (products.data ?? []).map((x) => ({ value: x.id, label: x.name })), [products.data]);
  const product: UnitAwareProduct | undefined = forProduct ?? products.data?.find((x) => x.id === edit.productId);
  const unitOpts = unitOptions(product, 'sales');
  const save = useSalesMutation(pricingApi.saveItem);
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-w-2xl">
        <DialogHeader><DialogTitle>{edit.id ? tx('Edit rule') : tx('New rule')}</DialogTitle></DialogHeader>
        <div className="grid gap-3 sm:grid-cols-2">
          {!forProduct && <Field label={tx('Applies to')}>
            <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={edit.scope} onChange={(e) => setEdit({ ...edit, scope: e.target.value as PricelistItem['scope'], variantId: e.target.value === 'product' ? edit.variantId : null, uomId: e.target.value === 'product' ? edit.uomId : null })}>
              <option value="product">{tx('One product')}</option><option value="category">{tx('Product category')}</option><option value="all">{tx('All products')}</option>
            </select>
          </Field>}
          {edit.scope === 'product' && !forProduct && <Field label={tx('Product')}><SearchableSelect value={edit.productId ?? ''} onValueChange={(v) => setEdit({ ...edit, productId: v || null, variantId: v === edit.productId ? edit.variantId : null, variantName: v === edit.productId ? edit.variantName : null, uomId: v === edit.productId ? edit.uomId : null })} options={productOpts} /></Field>}
          {edit.scope === 'product' && edit.productId && <RuleVariantSelectField productId={edit.productId} value={edit.variantId} label={edit.variantName} onChange={(variantId, v) => setEdit({ ...edit, variantId, variantName: v?.name ?? null })} />}
          {edit.scope === 'category' && <Field label={tx('Product category')}>
            <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={edit.productCategoryId ?? ''} onChange={(e) => setEdit({ ...edit, productCategoryId: e.target.value || null })}>
              <option value="" />{(productCats.data ?? []).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
            </select></Field>}
          <Field label={tx('Only for customer')} hint={tx('Optional — customer-specific price')}><PartnerPicker value={edit.partnerId ?? ''} label={edit.partnerName} onPick={(pid, nm) => setEdit({ ...edit, partnerId: pid || null, partnerName: nm })} /></Field>
          <Field label={tx('Only for customer category')}>
            <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={edit.partnerCategoryId ?? ''} onChange={(e) => setEdit({ ...edit, partnerCategoryId: e.target.value || null })}>
              <option value="" />{(partnerCats.data ?? []).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
            </select></Field>
          <Field label={tx('Price method')}>
            <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={edit.compute} onChange={(e) => setEdit({ ...edit, compute: e.target.value as PriceCompute })}>
              {Object.entries(COMPUTE_LABEL).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
            </select></Field>
          {edit.scope === 'product' && (unitOpts.length > 1 || edit.uomId) && <Field label={tx('Unit')} hint={tx('The price and the minimum quantity are for this unit')}>
            <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={edit.uomId ?? ''} onChange={(e) => setEdit({ ...edit, uomId: e.target.value || null })}>
              {unitOpts.map((u) => <option key={u.uomId} value={u.uomId === product?.uomId ? '' : u.uomId}>{u.code}</option>)}
              {edit.uomId && !unitOpts.some((u) => u.uomId === edit.uomId) && <option value={edit.uomId}>{edit.uomCode ?? tx('Unknown')}</option>}
            </select></Field>}
          <Field label={edit.compute === 'fixed' ? tx('Price per unit') : tx('Percent')}><Input type="number" value={edit.value} onChange={(e) => setEdit({ ...edit, value: Number(e.target.value) })} /></Field>
          <Field label={tx('Minimum quantity')}><Input type="number" value={edit.minQuantity} onChange={(e) => setEdit({ ...edit, minQuantity: Number(e.target.value) })} /></Field>
          <Field label={tx('Delivery zone')} hint={tx('Customer site zone, optional')}><Input value={edit.siteZone ?? ''} onChange={(e) => setEdit({ ...edit, siteZone: e.target.value || null })} /></Field>
          <Field label={tx('Valid from')}><Input type="date" value={edit.validFrom ?? ''} onChange={(e) => setEdit({ ...edit, validFrom: e.target.value || null })} /></Field>
          <Field label={tx('Valid to')}><Input type="date" value={edit.validTo ?? ''} onChange={(e) => setEdit({ ...edit, validTo: e.target.value || null })} /></Field>
          <Field label={tx('Priority')}><Input type="number" value={edit.priority} onChange={(e) => setEdit({ ...edit, priority: Number(e.target.value) })} /></Field>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={save.isPending} onClick={() => save.mutate({ ...edit, pricelistId }, { onSuccess: onClose, onError: (e) => toast.error(apiErrorMessage(e, tx('Could not save'))) })}>{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** Variant field of a product rule; hidden when the product has no variants. */
function RuleVariantSelectField(props: Parameters<typeof RuleVariantSelect>[0]) {
  return <Field label={tx('Variant')} hint={tx('Optional — price one variant only')}><RuleVariantSelect {...props} /></Field>;
}
