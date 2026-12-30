import { useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { apiErrorMessage } from '@/lib/api-error';
import { localDay } from '@/lib/dates';
import { useOrgCurrency } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useBranchOptions } from '@/features/finance/api';
import { pricingApi } from '@/features/sales/api';
import { Field } from '@/pages/crm/crm-ui';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { madeOfText, priceText, type PriceLevel, type PriceRow } from './price-table-model';

const SOURCE: Record<string, string> = {
  list: tx('Normal price'), pack_price: tx('Normal price with full packs'), pricelist: tx('Price list'), promotion: tx('Promotion'), agreement: tx('Customer agreement'),
  customer: tx('Standing discount of the customer'),
};

/** Asks the pricing engine what a customer pays, with the saved prices. */
export function PriceCheck({ productId, variantId, rows, levels, unsaved }: { productId: string; variantId: string | null; rows: PriceRow[]; levels: PriceLevel[]; unsaved: boolean }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="rounded-lg border">
      <button type="button" aria-expanded={open} className="w-full px-3 py-2 text-start text-sm font-medium hover:bg-muted/40" onClick={() => setOpen(!open)}>{tx('Check a price')}</button>
      {open && <CheckForm productId={productId} variantId={variantId} rows={rows} levels={levels} unsaved={unsaved} />}
    </div>
  );
}

function CheckForm({ productId, variantId, rows, levels, unsaved }: { productId: string; variantId: string | null; rows: PriceRow[]; levels: PriceLevel[]; unsaved: boolean }) {
  const currency = useOrgCurrency();
  const { data: branches = [] } = useBranchOptions();
  const [f, setF] = useState({ partnerId: '', partnerName: '', pricelistId: '', branchId: '', uomId: '', quantity: '1', date: localDay() });
  const set = (patch: Partial<typeof f>) => { setF({ ...f, ...patch }); check.reset(); };
  const quantity = Number(f.quantity.replace(',', '.'));
  const check = useMutation({
    mutationFn: async () => (await pricingApi.resolve({
      partnerId: f.partnerId || undefined, pricelistId: f.pricelistId || undefined, branchId: f.branchId || undefined, date: f.date || undefined,
      lines: [{ productId, variantId: variantId ?? undefined, quantity, uomId: f.uomId || rows[0]?.uomId || undefined }],
    })).lines[0],
  });
  const r = check.data;
  const select = 'h-9 w-full rounded-md border bg-background px-2 text-sm';
  return (
    <div className="space-y-3 border-t p-3">
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
        <Field label={tx('Customer')}><PartnerPicker type="customer" value={f.partnerId} label={f.partnerName} placeholder={tx('No particular customer')} onPick={(id, name) => set({ partnerId: id, partnerName: name })} /></Field>
        <Field label={tx('Price list chosen at the till')}><select className={select} value={f.pricelistId} onChange={(e) => set({ pricelistId: e.target.value })}>
          <option value="">{tx('None')}</option>{levels.map((l) => <option key={l.id} value={l.id}>{l.name}</option>)}</select></Field>
        <Field label={tx('Branch')}><select className={select} value={f.branchId} onChange={(e) => set({ branchId: e.target.value })}>
          <option value="">{tx('Any')}</option>{branches.map((b) => <option key={b.id} value={b.id}>{b.name}</option>)}</select></Field>
        <Field label={tx('Unit')}><select className={select} value={f.uomId || rows[0]?.uomId || ''} onChange={(e) => set({ uomId: e.target.value })}>
          {rows.map((u) => <option key={u.uomId ?? 'one'} value={u.uomId ?? ''}>{u.code || tx('One')}</option>)}</select></Field>
        <Field label={tx('Quantity')}><Input inputMode="decimal" value={f.quantity} onChange={(e) => set({ quantity: e.target.value })} /></Field>
        <Field label={tx('Date')}><Input type="date" value={f.date} onChange={(e) => set({ date: e.target.value })} /></Field>
      </div>
      {unsaved && <p className="text-xs text-amber-700 dark:text-amber-500">{tx('This asks with the saved prices. What you typed counts after saving.')}</p>}
      <Button type="button" size="sm" disabled={!(quantity > 0) || check.isPending} onClick={() => check.mutate()}>{tx('Check')}</Button>
      {check.isError && <p role="alert" className="text-sm text-destructive">{apiErrorMessage(check.error, tx('Could not work out the price'))}</p>}
      {r && (
        <dl className="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 rounded-md bg-muted/40 p-3 text-sm">
          <dt className="text-muted-foreground">{tx('Total')}</dt><dd className="font-semibold tabular-nums">{currency} {priceText(Math.round(Number(r.net) * quantity * 100) / 100)}</dd>
          <dt className="text-muted-foreground">{tx('Price of one')}</dt><dd className="tabular-nums">{priceText(Number(r.net))}{Number(r.discountPercent) > 0 && ` (${priceText(Number(r.unitPrice))} − ${Number(r.discountPercent)}%)`}</dd>
          <dt className="text-muted-foreground">{tx('From')}</dt><dd>{[SOURCE[r.source] ?? r.source, r.pricelistName].filter(Boolean).join(': ')}</dd>
          {!!r.madeOf?.length && <><dt className="text-muted-foreground">{tx('Made of')}</dt><dd className="tabular-nums">{madeOfText(r.madeOf, rows)}</dd></>}
          <dt className="text-muted-foreground">{tx('Normal price')}</dt><dd className="tabular-nums">{priceText(Number(r.listPrice))}</dd>
          {r.floorPrice !== null && <><dt className="text-muted-foreground">{tx('Lowest price allowed')}</dt><dd className="tabular-nums">{priceText(Number(r.floorPrice))}</dd></>}
        </dl>)}
    </div>
  );
}
