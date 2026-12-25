import { useNavigate } from 'react-router';
import { toast } from 'sonner';
import { apiErrorMessage } from '@/lib/api-error';
import { useFieldArray, useForm } from 'react-hook-form';
import { Plus, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { money } from '@/lib/format';
import { usePartners } from '@/features/partners/api';
import { BY_VIEW_ORDER, useProducts } from '@/features/products/api';
import {
  useCreateCreditNote,
  useInvoices,
  usePostCreditNote,
  type CreateCreditNoteInput,
} from '@/features/invoicing/api';
import { tx } from '@/lib/i18n/tx';
import { UnitSelect } from '@/components/unit-select';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { defaultUnitId, unitPrice as priceForUnit } from '@/features/products/units';
import { VariantSelect } from '@/features/products/variant-select';
import type { VariantOption } from '@/features/products/variants-api';
import { localDay } from '@/lib/dates';

const selectClass =
  'flex h-10 w-full rounded-md border border-input bg-background px-3 py-2 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

interface LineForm {
  productId?: string;
  description?: string;
  quantity: number;
  unitPrice?: number;
  discountPercent?: number;
  /** Product unit (ADR-S003). */
  uomId?: string;
  /** Review M-8: the variant credited (an invoice may sell several variants of one product). */
  variantId?: string | null;
}
interface FormValues {
  partnerId: string;
  issueDate: string;
  reversedDocumentId?: string;
  reference?: string;
  lines: LineForm[];
}

export function CreditNoteCreatePage() {
  const navigate = useNavigate();
  const partners = usePartners({ page: 1, pageSize: 200 });
  const products = useProducts({ page: 1, pageSize: 200, ...BY_VIEW_ORDER });
  const invoices = useInvoices({ page: 1, pageSize: 200 });
  const createCreditNote = useCreateCreditNote();
  const postCreditNote = usePostCreditNote();

  const today = localDay();
  const { register, control, handleSubmit, watch, setValue, getValues } = useForm<FormValues>({
    defaultValues: { partnerId: '', issueDate: today, reversedDocumentId: '', reference: '', lines: [{ quantity: 1 }] },
  });
  const { fields, append, remove } = useFieldArray({ control, name: 'lines' });
  const lines = watch('lines');
  const partnerId = watch('partnerId');
  const productList = products.data?.data ?? [];

  const reversableInvoices = (invoices.data?.data ?? []).filter(
    (inv) => inv.partnerId === partnerId && (inv.status === 'posted' || inv.status === 'paid'),
  );

  const lineTotal = (l?: LineForm): number => {
    if (!l) return 0;
    const product = productList.find((p) => p.id === l.productId);
    const price = Number.isFinite(l.unitPrice)
      ? Number(l.unitPrice)
      : product?.salesPrice != null
        ? Number(product.salesPrice)
        : 0;
    const qty = Number.isFinite(l.quantity) ? Number(l.quantity) : 0;
    const disc = Number.isFinite(l.discountPercent) ? Number(l.discountPercent) : 0;
    return qty * price * (1 - disc / 100);
  };
  const subtotal = (lines ?? []).reduce((s, l) => s + lineTotal(l), 0);

  const onProductChange = (index: number, productId: string) => {
    setValue(`lines.${index}.productId`, productId);
    setValue(`lines.${index}.variantId`, null);
    const p = productList.find((x) => x.id === productId);
    if (p) {
      setValue(`lines.${index}.description`, p.name);
      setValue(`lines.${index}.uomId`, defaultUnitId(p, 'sales'));
      if (p.salesPrice != null) setValue(`lines.${index}.unitPrice`, Number(p.salesPrice));
    }
  };

  /** The variant's name, and its price when the line is in the product's sales unit. */
  const onVariantChange = (index: number, variantId: string | null, v: VariantOption | null) => {
    setValue(`lines.${index}.variantId`, variantId);
    if (!v) return;
    setValue(`lines.${index}.description`, v.description?.trim() || v.displayName || v.name);
    const p = productList.find((x) => x.id === getValues(`lines.${index}.productId`));
    if (p && v.salesPrice != null && v.salesPrice !== '' && getValues(`lines.${index}.uomId`) === defaultUnitId(p, 'sales')) {
      setValue(`lines.${index}.unitPrice`, Number(v.salesPrice));
    }
  };

  const onUnitChange = (index: number, uomId: string) => {
    setValue(`lines.${index}.uomId`, uomId);
    const p = productList.find((x) => x.id === getValues(`lines.${index}.productId`));
    const price = priceForUnit(p, uomId, 'sales');
    if (price !== null) setValue(`lines.${index}.unitPrice`, Number(price.toFixed(6)));
  };

  const onSubmit = handleSubmit(async (values, event) => {
    const submitter = (event?.nativeEvent as SubmitEvent | undefined)?.submitter as
      | HTMLButtonElement
      | undefined;
    const action = submitter?.value ?? 'save';

    const payload: CreateCreditNoteInput = {
      partnerId: values.partnerId,
      issueDate: values.issueDate,
      reference: values.reference || undefined,
      reversedDocumentId: values.reversedDocumentId || undefined,
      lines: values.lines.map((l) => ({
        productId: l.productId || undefined,
        description: l.description || undefined,
        quantity: Number.isFinite(l.quantity) ? Number(l.quantity) : 1,
        unitPrice: Number.isFinite(l.unitPrice) ? Number(l.unitPrice) : undefined,
        discountPercent: Number.isFinite(l.discountPercent) ? Number(l.discountPercent) : undefined,
        uomId: l.productId ? l.uomId || undefined : undefined,
        ...(l.productId && l.variantId ? { variantId: l.variantId } : {}),
      })),
    };

    let cn: Awaited<ReturnType<typeof createCreditNote.mutateAsync>>;
    try {
      cn = await createCreditNote.mutateAsync(payload);
    } catch (e) {
      toast.error(apiErrorMessage(e, tx('Could not save')));
      return;
    }
    if (action === 'post') {
      // The draft exists now: on a failed post go to it (retry the post there), never back to a submittable form.
      try { await postCreditNote.mutateAsync(cn.id); }
      catch (e) { toast.error(tx('Saved as a draft, but posting failed: {{error}}', { error: apiErrorMessage(e, tx('Posting failed')) })); }
    }
    navigate(`/credit-notes/${cn.id}`);
  });

  const busy = createCreditNote.isPending || postCreditNote.isPending;

  return (
    <form onSubmit={onSubmit} className="space-y-6">
      <div className="flex items-center justify-between">
        <h1 className="text-2xl font-semibold">{tx('New Credit Note')}</h1>
        <div className="flex gap-2">
          <Button type="submit" name="action" value="save" variant="outline" disabled={busy}>
            {tx('Save draft')}
          </Button>
          <Button type="submit" name="action" value="post" disabled={busy}>
            {tx('Save & Post')}
          </Button>
        </div>
      </div>

      <Card>
        <CardHeader>
          <CardTitle className="text-base">{tx('Details')}</CardTitle>
        </CardHeader>
        <CardContent className="grid gap-4 sm:grid-cols-2">
          <div className="space-y-2">
            <Label>{tx('Customer')}</Label>
            <input type="hidden" {...register('partnerId', { required: true })} />
            <SearchableSelect
              value={watch('partnerId') ?? ''}
              onValueChange={(v) => setValue('partnerId', v, { shouldValidate: true, shouldDirty: true })}
              options={(partners.data?.data ?? []).map((p) => ({ value: p.id, label: p.name, code: p.code ?? undefined }))}
              placeholder={tx('Select customer')}
              searchPlaceholder={tx('Search customers…')}
            />
          </div>
          <div className="space-y-2">
            <Label>{tx('Reverses invoice (optional)')}</Label>
            <select className={selectClass} {...register('reversedDocumentId')} disabled={!partnerId}>
              <option value="">{tx('— none —')}</option>
              {reversableInvoices.map((inv) => (
                <option key={inv.id} value={inv.id}>
                  {inv.documentNumber} {tx('· due')} {money(inv.amountResidual)}
                </option>
              ))}
            </select>
          </div>
          <div className="space-y-2">
            <Label htmlFor="issueDate">{tx('Issue date')}</Label>
            <Input id="issueDate" type="date" {...register('issueDate', { required: true })} />
          </div>
          <div className="space-y-2">
            <Label htmlFor="reference">{tx('Reference')}</Label>
            <Input id="reference" {...register('reference')} />
          </div>
        </CardContent>
      </Card>

      <Card>
        <CardHeader className="flex flex-row items-center justify-between space-y-0">
          <CardTitle className="text-base">{tx('Lines')}</CardTitle>
          <Button type="button" variant="outline" size="sm" onClick={() => append({ quantity: 1 })}>
            <Plus className="h-4 w-4" /> {tx('Add line')}
          </Button>
        </CardHeader>
        <CardContent className="space-y-3">
          {fields.map((field, index) => (
            <div key={field.id} className="grid grid-cols-12 items-end gap-2">
              <div className="col-span-3">
                <Label className="text-xs">{tx('Product')}</Label>
                <select
                  className={selectClass}
                  value={watch(`lines.${index}.productId`) ?? ''}
                  onChange={(e) => onProductChange(index, e.target.value)}
                >
                  <option value="">{tx('— none —')}</option>
                  {productList.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.name}
                    </option>
                  ))}
                </select>
                <VariantSelect
                  productId={watch(`lines.${index}.productId`) || null}
                  value={watch(`lines.${index}.variantId`)}
                  onChange={(id, v) => onVariantChange(index, id, v)}
                />
              </div>
              <div className="col-span-2">
                <Label className="text-xs">{tx('Description')}</Label>
                <Input {...register(`lines.${index}.description`)} />
              </div>
              <div className="col-span-1">
                <Label className="text-xs">{tx('Qty')}</Label>
                <Input type="number" step="any" {...register(`lines.${index}.quantity`, { valueAsNumber: true })} />
              </div>
              <div className="col-span-1 pb-1.5">
                <Label className="text-xs">{tx('Unit')}</Label>
                <UnitSelect
                  className={selectClass}
                  product={productList.find((p) => p.id === watch(`lines.${index}.productId`))}
                  role="sales"
                  value={watch(`lines.${index}.uomId`)}
                  onChange={(uomId) => onUnitChange(index, uomId)}
                />
              </div>
              <div className="col-span-2">
                <Label className="text-xs">{tx('Unit price')}</Label>
                <Input type="number" step="any" {...register(`lines.${index}.unitPrice`, { valueAsNumber: true })} />
              </div>
              <div className="col-span-1">
                <Label className="text-xs">{tx('Disc %')}</Label>
                <Input
                  type="number"
                  step="any"
                  {...register(`lines.${index}.discountPercent`, { valueAsNumber: true })}
                />
              </div>
              <div className="col-span-1 pb-2 text-right text-sm">{money(lineTotal(lines?.[index]))}</div>
              <div className="col-span-1">
                <Button
                  type="button"
                  variant="ghost"
                  size="icon"
                  onClick={() => remove(index)}
                  disabled={fields.length <= 1}
                >
                  <Trash2 className="h-4 w-4" />
                </Button>
              </div>
            </div>
          ))}

          <div className="flex justify-end border-t pt-3">
            <div className="w-64 space-y-1 text-sm">
              <div className="flex justify-between">
                <span className="text-muted-foreground">{tx('Subtotal (net of discount)')}</span>
                <span>{money(subtotal)}</span>
              </div>
              <p className="text-xs text-muted-foreground">
                {tx('Tax is applied from each product when the credit note is posted.')}
              </p>
            </div>
          </div>
        </CardContent>
      </Card>
    </form>
  );
}
