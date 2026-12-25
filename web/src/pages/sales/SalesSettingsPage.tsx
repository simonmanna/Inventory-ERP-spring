import { useEffect, useState } from 'react';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { Settings2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { ListPageHeader } from '@/components/list';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { useSalesSettings } from '@/features/sales/api';
import { Field } from '@/pages/crm/crm-ui';
import { QuoteLayoutSettings, type QuoteLayout } from './QuoteLayoutSettings';
import { DepositReceiptSettings, type DepositReceiptLayout } from './DepositReceiptSettings';
import { RoleDiscountLimits, type RoleDiscountLimit } from './RoleDiscountLimits';

/** Display labels of choice values (the stored value is shown when none is given). */
const CHOICE_LABEL: Record<string, string> = {
  lines: 'By lines (average of the line percentages)',
  value: 'By value (lines weighted by their value after discount)',
  wait: 'Wait for approval (completed once approved)',
  refuse: 'Refuse the sale',
  skip: 'No such approval on direct sales',
  allow: 'Let the sale through (flagged in the audit)',
  cash: 'Cash',
  credit: 'Credit',
};

/** `fiscal`: the providers the API offers (`fiscalProviders` on GET /sales/settings). */
type Kind = 'bool' | 'num' | 'text' | 'fiscal' | string[];
const GROUPS: Array<[string, Array<[string, string, Kind]>]> = [
  ['Order confirmation', [
    ['stockCheckPolicy', 'When stock is short', ['none', 'warn', 'block']],
    ['allowAlternativeWarehouse', 'Allow picking another warehouse', 'bool'],
    ['orderApprovalAlways', 'Every order needs approval', 'bool'],
    ['orderApprovalAmount', 'Approval above this amount (0 = off)', 'num'],
    ['confirmOnApproval', 'Confirm an order as soon as it is approved', 'bool'],
    ['allowSelfApproval', 'Sales administrators may approve their own orders', 'bool'],
    ['orderMaxDiscountPercent', 'Approval above this discount %', 'num'],
    ['marginCheck', 'Check margin floors', 'bool'],
    ['notifyOnHold', 'Alert the owner when an order is held', 'bool'],
    ['notifyOnShortage', 'Alert the owner on a stock shortage', 'bool'],
  ]],
  // Sales Order settings (V833, owner decision 2026-12-07)
  ['Sales order screen', [
    ['orderDeliveryProgressBasis', 'Delivery progress counts', ['lines', 'value']],
    ['orderLineNoTaxOption', 'Offer "No tax (exempt)" on order lines (a 0 % Exempt tax; a tax-inclusive price is not reduced)', 'bool'],
    ['orderFleetDeliveryButton', 'Show the fleet "Create delivery order" button on the Deliveries tab', 'bool'],
    ['orderUnsavedGuard', 'Ask before leaving an order with unsaved changes', 'bool'],
  ]],
  ['Quotations', [
    ['quoteValidityDays', 'Validity (days)', 'num'],
    ['quoteMaxDiscountPercent', 'Approval above this discount %', 'num'],
    ['quoteApprovalAmount', 'Approval above this amount (0 = off)', 'num'],
    ['defaultQuoteTerms', 'Default terms', 'text'],
    ['quoteLineImages', 'Product images on quotations (optional Image column, print and PDF)', 'bool'],
    ['quoteExpiryReminderDays', 'Remind the owner this many days before an offer expires (0 = off)', 'num'],
    ['quoteOnlineAcceptAction', 'When the customer accepts online', ['none', 'sales_order', 'proforma']],
    ['quoteEmailSubject', 'Email subject ({number} {customer} {validUntil} {total} {company})', 'text'],
    ['quoteEmailBody', 'Email message (also {link}: the online link)', 'text'],
  ]],
  [tx('Site measurements'), [
    ['measurementOfflineDays', tx('Days the field app works without a connection (1–60)'), 'num'],
  ]],
  ['Proforma invoices', [
    ['proformaAdvancePercent', 'Default advance %', 'num'],
    ['proformaBankDetails', 'Bank details', 'text'],
    ['proformaMobileDetails', 'Mobile money details', 'text'],
  ]],
  ['Delivery and invoicing', [
    ['deliveryPostingApproval', 'Deliveries need approval before stock is issued', 'bool'],
    ['requireLineTax', 'Every product line needs a tax before invoicing', 'bool'],
    ['requireTaxNumberAbove', 'Customer tax number required above this amount (0 = off)', 'num'],
    ['fiscalProvider', 'Fiscal provider: register every sale invoice and credit note with', 'fiscal'],
    ['numberingScope', 'Order numbers run per', ['organization', 'branch']],
    ['salesReturnsAccountId', 'Sales Returns account ID (empty = reverse revenue)', 'text'],
    ['badDebtAccountId', 'Bad debt account ID, for write-offs', 'text'],
    ['deliveryLossPosting', 'Book damaged or missing goods at delivery as a delivery loss (not cost of goods sold)', 'bool'],
    ['deliveryLossAccountId', 'Delivery losses account ID (empty = 5190 Delivery Losses)', 'text'],
    ['rejectedToQuarantine', 'Goods the customer rejects go to quarantine, not back to saleable stock', 'bool'],
    ['rejectedQuarantineLocationId', 'Quarantine location ID (empty = SALES-QUARANTINE)', 'text'],
  ]],
  ['Accounting policies (accountant sign-off)', [
    ['depositTaxPoint', 'VAT on order advances is due at', ['delivery', 'receipt']],
    ['depositApplication', 'Apply order deposits to invoices', ['manual', 'oldest_first']],
    ['overOrderExcess', 'Loads above the ordered quantity (within tolerance) are', ['bill', 'absorb']],
    ['rebateTaxId', 'Tax ID that rebate credit notes reverse (empty = rebates carry no VAT)', 'text'],
  ]],
  ['Credit', [
    ['overLimitPolicy', 'Order over the credit limit', ['flag', 'approve', 'block']],
    ['cashBypassesCredit', 'Cash orders skip the credit check', 'bool'],
    ['cashPaidBeforeDelivery', 'Cash orders must be paid before dispatch', 'bool'],
    ['commissionDefaultBasis', 'New commission rules pay on', ['paid', 'invoiced']],
  ]],
  // V852 (docs/spec/sales-direct.md): Sales → Direct Sales, a sale registered in one step
  ['Direct sales', [
    ['directSaleApproval', 'A direct sale that needs approval (discount, amount, margin)', ['wait', 'refuse', 'skip']],
    ['directSaleCreditLimit', 'A credit direct sale over the credit limit', ['wait', 'refuse', 'allow']],
    ['directSaleDefaultMode', 'New direct sales start as', ['cash', 'credit']],
    ['directSaleDeliverLater', 'Offer "Deliver later" (goods leave through a delivery later)', 'bool'],
  ]],
];

/** Sales policies of this organization. */
export function SalesSettingsPage() {
  const { data } = useSalesSettings();
  const [form, setForm] = useState<Record<string, unknown>>({});
  const qc = useQueryClient();
  useEffect(() => { if (data) setForm(data); }, [data]);
  const save = useMutation({
    mutationFn: async () => {
      const body: Record<string, unknown> = {};
      GROUPS.forEach(([, fs]) => fs.forEach(([k]) => { if (k in form) body[k] = form[k]; }));
      if (Array.isArray(form.roleDiscountLimits)) {
        body.roleDiscountLimits = (form.roleDiscountLimits as RoleDiscountLimit[]).map((l) => ({ roleId: l.roleId, maxDiscountPercent: Number(l.maxDiscountPercent) }));
      }
      return (await api.put('/sales/settings', body)).data;
    },
    onSuccess: () => { toast.success(tx('Saved')); qc.invalidateQueries({ queryKey: ['sales', 'settings'] }); },
    onError: (e) => toast.error(apiErrorMessage(e, tx('Could not save'))),
  });
  const set = (k: string, v: unknown) => setForm((f) => ({ ...f, [k]: v }));
  const fiscalProviders = Array.isArray(form.fiscalProviders) && form.fiscalProviders.length ? (form.fiscalProviders as string[]) : ['none'];
  return (
    <div className="space-y-4">
      <ListPageHeader icon={Settings2} title={tx('Sales Settings')} description={tx('Policies that apply to every sales document in this organization.')} actions={<Button disabled={save.isPending} onClick={() => save.mutate()}>{tx('Save')}</Button>} />
      {GROUPS.filter(([, fs]) => fs.some(([k]) => k in form)).map(([title, fields]) => (
        <section key={title} className="rounded-xl border bg-card p-5 shadow-sm">
          <h2 className="mb-3 font-semibold">{tx(title)}</h2>
          <div className="grid gap-4 sm:grid-cols-2">
            {fields.filter(([k]) => k in form).map(([k, label, kind]) => (
              <Field key={k} label={tx(label)}>
                {kind === 'bool' ? <input type="checkbox" className="mt-2 h-4 w-4" checked={form[k] === true} onChange={(e) => set(k, e.target.checked)} />
                  : kind === 'num' ? <Input type="number" min={0} step="any" value={String(form[k] ?? 0)} onChange={(e) => set(k, Number(e.target.value))} />
                    : kind === 'text' ? <Textarea rows={2} value={String(form[k] ?? '')} onChange={(e) => set(k, e.target.value)} />
                      : <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={String(form[k] ?? '')} onChange={(e) => set(k, e.target.value)}>{(kind === 'fiscal' ? fiscalProviders : kind as string[]).map((o) => <option key={o} value={o}>{tx(CHOICE_LABEL[o] ?? o)}</option>)}</select>}
              </Field>
            ))}
          </div>
        </section>
      ))}
      {Array.isArray(form.roleDiscountLimits) && (
        <RoleDiscountLimits value={form.roleDiscountLimits as RoleDiscountLimit[]} onChange={(v) => set('roleDiscountLimits', v)} />
      )}
      <QuoteLayoutSettings saved={data?.quoteLayout as QuoteLayout | undefined} />
      <DepositReceiptSettings saved={data?.depositReceiptLayout as DepositReceiptLayout | undefined} />
    </div>
  );
}
