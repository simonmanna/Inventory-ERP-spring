import { useEffect, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { toast } from 'sonner';
import { Trash2 } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { useAuthStore } from '@/stores/auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { useAsk } from '@/components/ask-dialog';
import { useCategoryOptions } from '@/features/crm/suite-api';
import { pricingApi, usePricelist, useSalesMutation, type PricelistItem, type PricelistType } from '@/features/sales/api';
import { tillOffer } from '@/features/sales/till-offer';
import { localDay } from '@/lib/dates';
import { useOrgCurrency } from '@/lib/format';
import { Field } from '@/pages/crm/crm-ui';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { COMPUTE_LABEL, PriceRuleDialog, blankRule } from '@/features/sales/price-rule-dialog';
import { PRICELIST_TYPE_LABEL } from './PricelistsPage';

/** Pricelist editor: header, price rules, assigned customers / categories. */
export function PricelistPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const { data: p, isLoading } = usePricelist(id);
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.pricingManage));
  const productCats = useCategoryOptions('product');
  const partnerCats = useCategoryOptions('partner');
  const [name, setName] = useState('');
  const [type, setType] = useState<PricelistType>('wholesale');
  const [currency, setCurrency] = useState('');
  const [isDefault, setIsDefault] = useState(false);
  const [isActive, setIsActive] = useState(true);
  const [atTill, setAtTill] = useState(false);
  const ownCurrency = useOrgCurrency();
  const [edit, setEdit] = useState<PricelistItem | null>(null);
  const [assignCat, setAssignCat] = useState('');
  const save = useSalesMutation(pricingApi.savePricelist);
  const delItem = useSalesMutation(pricingApi.deleteItem);
  const assign = useSalesMutation(pricingApi.assign);
  const del = useSalesMutation(pricingApi.deletePricelist);
  const { ask, dialog } = useAsk();

  useEffect(() => { if (p) { setName(p.name); setType(p.type); setCurrency(p.currencyCode ?? ''); setIsDefault(p.isDefault); setIsActive(p.isActive); setAtTill(!!p.tillSelectable); } }, [p]);
  if (isLoading || !p) return <Skeleton className="h-96 w-full" />;
  const offer = tillOffer({ ...p, currencyCode: currency, isDefault, isActive }, ownCurrency, localDay());
  const err = (e: unknown) => toast.error(apiErrorMessage(e, tx('Could not save')));

  return (
    <div className="space-y-4">
      {dialog}
      <div className="text-sm"><Link to="/sales/pricelists" className="font-medium text-primary hover:underline">{tx('Pricelists')}</Link><span className="mx-1.5 text-muted-foreground">/</span><span className="font-semibold">{p.code}</span></div>
      <div className="grid gap-3 rounded-xl border bg-card p-4 shadow-sm sm:grid-cols-2 lg:grid-cols-5">
        <Field label={tx('Name')} className="lg:col-span-2"><Input disabled={!canManage} value={name} onChange={(e) => setName(e.target.value)} /></Field>
        <Field label={tx('Type')}>
          <select disabled={!canManage} className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={type} onChange={(e) => setType(e.target.value as PricelistType)}>
            {Object.entries(PRICELIST_TYPE_LABEL).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
        </Field>
        <Field label={tx('Currency')} hint={tx('Empty = any currency')}><Input disabled={!canManage} value={currency} onChange={(e) => setCurrency(e.target.value.toUpperCase())} /></Field>
        <div className="flex flex-col justify-end gap-1 text-sm">
          <label className="flex items-center gap-2"><input type="checkbox" disabled={!canManage} checked={isDefault} onChange={(e) => setIsDefault(e.target.checked)} />{tx('Organization default')}</label>
          <label className="flex items-center gap-2"><input type="checkbox" disabled={!canManage} checked={isActive} onChange={(e) => setIsActive(e.target.checked)} />{tx('Active')}</label>
          <label className="flex items-center gap-2"><input type="checkbox" aria-describedby="till-offer" disabled={!canManage || (!offer.possible && !atTill)} checked={atTill} onChange={(e) => setAtTill(e.target.checked)} />{tx('Offer at the till')}</label>
        </div>
        <p id="till-offer" className="text-xs text-muted-foreground sm:col-span-2 lg:col-span-5"><span className="font-medium">{tx('Offer at the till')}:</span> {offer.hint}</p>
        {canManage && <div className="flex gap-2 lg:col-span-5">
          <Button onClick={() => save.mutate({ id: p.id, name, type, currencyCode: currency || null, isDefault, isActive, tillSelectable: atTill }, { onSuccess: () => toast.success(tx('Saved')), onError: err })}>{tx('Save')}</Button>
          <Button variant="ghost" className="text-destructive" onClick={async () => { if (await ask({ title: tx('Delete this pricelist?'), description: tx('Customers and categories using it fall back to the default prices.'), confirmLabel: tx('Delete'), destructive: true }) !== null) del.mutate(p.id, { onSuccess: () => navigate('/sales/pricelists'), onError: err }); }}><Trash2 className="h-4 w-4" /></Button>
        </div>}
      </div>

      <div className="rounded-xl border bg-card p-4 shadow-sm">
        <div className="mb-2 flex items-center justify-between"><h2 className="font-semibold">{tx('Price rules')}</h2>
          {canManage && <Button size="sm" onClick={() => setEdit(blankRule())}><AddIcon className="mr-1 h-4 w-4" />{tx('Add rule')}</Button>}</div>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[820px] text-sm">
            <thead className="text-left text-xs font-semibold uppercase text-muted-foreground"><tr>
              <th className="py-1.5">{tx('Applies to')}</th><th>{tx('Customer')}</th><th className="text-right">{tx('Min qty')}</th><th>{tx('Zone')}</th>
              <th>{tx('Price')}</th><th>{tx('Valid')}</th><th className="text-right">{tx('Priority')}</th><th /></tr></thead>
            <tbody>
              {(p.items ?? []).map((it) => (
                <tr key={it.id} className="cursor-pointer border-t hover:bg-muted/30" onClick={() => canManage && setEdit({ ...it })}>
                  <td className="py-1.5">{it.scope === 'product' ? (it.variantName ? `${it.productName} · ${it.variantName}` : it.productName) : it.scope === 'category' ? productCats.data?.find((c) => c.id === it.productCategoryId)?.name : tx('All products')}</td>
                  <td>{it.partnerName ?? (it.partnerCategoryId ? partnerCats.data?.find((c) => c.id === it.partnerCategoryId)?.name : '—')}</td>
                  <td className="text-right tabular-nums">{Number(it.minQuantity)}</td>
                  <td>{it.siteZone ?? '—'}</td>
                  <td>{COMPUTE_LABEL[it.compute]} {Number(it.value)}{it.uomCode ? ` / ${it.uomCode}` : ''}</td>
                  <td className="text-xs">{it.validFrom ?? '…'} → {it.validTo ?? '…'}</td>
                  <td className="text-right">{it.priority}</td>
                  <td>{canManage && <button className="rounded p-1 text-muted-foreground hover:bg-muted" onClick={(e) => { e.stopPropagation(); delItem.mutate({ pricelistId: p.id, id: it.id! }, { onError: err }); }}><Trash2 className="h-4 w-4" /></button>}</td>
                </tr>
              ))}
              {(p.items ?? []).length === 0 && <tr><td colSpan={8} className="py-4 text-center text-muted-foreground">{tx('No rules: this pricelist charges the base price.')}</td></tr>}
            </tbody>
          </table>
        </div>
      </div>

      <div className="grid gap-4 md:grid-cols-2">
        <div className="rounded-xl border bg-card p-4 text-sm shadow-sm">
          <h2 className="mb-2 font-semibold">{tx('Customers on this pricelist')}</h2>
          <ul className="mb-2 space-y-1">{(p.customers ?? []).map((c) => <li key={c.id}>{c.name}</li>)}</ul>
          {canManage && <PartnerPicker value="" placeholder={tx('Add a customer…')} onPick={(pid) => assign.mutate({ pricelistId: p.id, partnerIds: [pid] }, { onError: err })} />}
        </div>
        <div className="rounded-xl border bg-card p-4 text-sm shadow-sm">
          <h2 className="mb-2 font-semibold">{tx('Customer categories on this pricelist')}</h2>
          <ul className="mb-2 space-y-1">{(p.categories ?? []).map((c) => <li key={c.id}>{c.name}</li>)}</ul>
          {canManage && <div className="flex gap-2">
            <select className="h-9 flex-1 rounded-md border bg-background px-2" value={assignCat} onChange={(e) => setAssignCat(e.target.value)}>
              <option value="">{tx('Choose a category…')}</option>{(partnerCats.data ?? []).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
            </select>
            <Button size="sm" disabled={!assignCat} onClick={() => assign.mutate({ pricelistId: p.id, partnerCategoryIds: [assignCat] }, { onSuccess: () => setAssignCat(''), onError: err })}>{tx('Assign')}</Button>
          </div>}
        </div>
      </div>

      {edit && <PriceRuleDialog pricelistId={p.id} rule={edit} onClose={() => setEdit(null)} />}
    </div>
  );
}
