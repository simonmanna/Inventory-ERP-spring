import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router';
import { toast } from 'sonner';
import { AlertTriangle, Trash2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { useAsk } from '@/components/ask-dialog';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { useOrgCurrency } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { pricingApi, useSalesMutation, type PricelistItem } from '@/features/sales/api';
import { priceTermsText } from '@/features/sales/price-history';
import { PriceRuleDialog, blankRule } from '@/features/sales/price-rule-dialog';
import { useAuthStore } from '@/stores/auth.store';
import {
  cellKey, cellView, marginOf, priceOf, priceRows, priceText, retailOf,
  type PriceDrafts, type PriceLevel, type PriceRow, type PriceTableData,
} from './price-table-model';
import { PriceCheck } from './price-check';
import type { UnitAwareProduct, UomRef } from './units';
import { RuleVariantSelect } from './variant-select';

type Rule = PricelistItem & { uomCode?: string | null };

/** The pricelists against the units of a product; read anew whenever the page opens. Null data for a user without the right. */
function useProductPrices(productId: string | undefined, variantId: string | null) {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.pricingRead));
  return useQuery({
    queryKey: ['sales', 'product-prices', productId ?? 'new', variantId],
    queryFn: async () => (await api.get<PriceTableData<Rule>>('/sales/pricing/product-prices', { params: { productId, variantId: variantId ?? undefined } })).data,
    enabled: canRead,
    staleTime: 0,
  });
}

const cellInput = 'h-8 w-24 rounded-md border bg-background px-2 text-end text-sm font-semibold tabular-nums placeholder:font-normal placeholder:text-muted-foreground';

/**
 * Every selling price of a product in one table (ADR-S115): units are the rows, price levels the columns. Bold is the
 * product's own price; grey is worked out, with where it is from. Nothing is saved here: the page sends it with the product.
 */
export function PriceTable({ productId, product, uoms, drafts, onDrafts, onRetail, retailEdited }: {
  productId?: string;
  /** The product as it stands in the form. */
  product: UnitAwareProduct;
  uoms: UomRef[];
  drafts: PriceDrafts;
  onDrafts: (next: PriceDrafts) => void;
  /** The normal price of the product was typed: of the sales unit (`product`) or of a pack. */
  onRetail: (field: 'product' | 'pack', uomId: string | null, text: string) => void;
  /** The normal prices in the form differ from the saved ones. */
  retailEdited: boolean;
}) {
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.pricingManage));
  const currency = useOrgCurrency();
  const [variantId, setVariantId] = useState<string | null>(null);
  const { data, isError, error } = useProductPrices(productId, variantId);
  const [special, setSpecial] = useState<string | null>(null);
  const levels = data?.levels ?? [];
  // While another variant is being read, the rows of the one before are not its own.
  const variant = variantId ? (data?.variantId === variantId ? data.variant : undefined) : null;
  const variantText = (uomId: string | null) => (variantId ? drafts[cellKey(null, variantId, uomId)]?.value : undefined);
  const rows = variant === undefined ? [] : priceRows(product, uoms, variant, variantText, data?.packPricing);
  const type = (level: string | null, uomId: string | null, value: string, saved: number | null) => {
    const key = cellKey(level, variantId, uomId);
    const next = { ...drafts };
    if (priceOf(value) === saved) delete next[key]; // typed back to what is saved
    else next[key] = { value, was: saved };
    onDrafts(next);
  };
  const savedVariantPrice = (uomId: string | null): number | null => {
    const p = uomId === null ? variant?.salesPrice : variant?.packs.find((x) => x.uomId === uomId)?.salePrice;
    return p === null || p === undefined ? null : Number(p);
  };
  const typeRetail = (row: PriceRow, text: string) => {
    if (row.field === 'product' || row.field === 'pack') onRetail(row.field, row.uomId, text);
    else if (row.field === 'variant') type(null, null, text, savedVariantPrice(null));
    else if (row.field === 'variant-pack') type(null, row.uomId, text, savedVariantPrice(row.uomId));
  };
  const open = levels.find((l) => l.id === special);

  return (
    <div className="space-y-3">
      {productId && data && <div className="max-w-xs"><RuleVariantSelect productId={productId} value={variantId} onChange={setVariantId} /></div>}
      <p className="text-xs text-muted-foreground">{tx('Prices of one unit today, for no particular customer or branch. Bold: the own price of this product. Grey: worked out.')}</p>
      {isError && <p role="alert" className="text-sm text-destructive">{apiErrorMessage(error, tx('Could not load the price lists'))}</p>}
      <div className="overflow-x-auto rounded-lg border">
        <table className="w-full text-sm">
          <thead className="bg-muted/40 text-xs font-semibold text-muted-foreground"><tr>
            <th className="px-3 py-2 text-start">{tx('Unit')}</th>
            <th className="px-3 py-2 text-end">{tx('Cost')}</th>
            <th className="px-3 py-2 text-end">{tx('Retail')}<span className="block font-normal">{currency}</span></th>
            {levels.map((l) => (
              <th key={l.id} className="px-3 py-2 text-end">
                <Link to={`/sales/pricelists/${l.id}`} className="hover:underline">{l.name}</Link>
                <span className="block font-normal">{[l.currencyCode, l.branchName].filter(Boolean).join(' · ') || currency}</span>
                {productId && (canManage || !!l.special?.length) && (
                  <button type="button" className="block w-full text-end font-normal text-primary hover:underline" onClick={() => setSpecial(l.id)}>
                    {l.special?.length ? tx('+ {{n}} special rule(s)', { n: l.special.length }) : tx('+ special rule')}
                  </button>)}
              </th>))}
          </tr></thead>
          <tbody>{rows.map((r) => {
            const retail = retailOf(r);
            return (
              <tr key={r.uomId ?? 'one'} className="border-t align-top">
                <td className="px-3 py-2 font-medium">{r.code || tx('One')}{r.factor !== 1 && <span className="block text-xs font-normal text-muted-foreground">= {Number(r.factor.toFixed(6))} {rows[0]?.code}</span>}</td>
                <td className="px-3 py-2 text-end tabular-nums text-muted-foreground">{r.cost === null ? '—' : priceText(r.cost)}</td>
                <td className="px-3 py-2 text-end">
                  {r.field
                    ? <input className={cn(cellInput, priceOf(r.retail) === undefined && 'border-destructive')} inputMode="decimal" aria-label={`${tx('Retail')} ${r.code}`}
                        value={r.retail} placeholder={r.worked === null ? '' : priceText(r.worked)} onChange={(e) => typeRetail(r, e.target.value)} />
                    : <span className="tabular-nums text-muted-foreground">{retail === null ? '—' : priceText(retail)}</span>}
                  <Margin price={retail} cost={r.cost} />
                </td>
                {levels.map((l) => (
                  <Cell key={l.id} level={l} row={r} rows={rows} drafts={drafts} variantId={variantId} retail={retail} retailEdited={retailEdited}
                    ownCurrency={!l.currencyCode || l.currencyCode === currency} canManage={canManage}
                    onType={(text) => type(l.id, r.uomId, text, l.cells?.find((c) => c.uomId === r.uomId)?.own ?? null)}
                    onForget={() => { const next = { ...drafts }; delete next[cellKey(l.id, variantId, r.uomId)]; onDrafts(next); }} />))}
              </tr>);
          })}
          {rows.length === 0 && <tr><td colSpan={3 + levels.length} className="p-4 text-center text-muted-foreground">{tx('Loading…')}</td></tr>}</tbody>
        </table>
      </div>
      {!!variantId && data?.packPricing === false && <p className="text-xs text-muted-foreground">{tx('Full packs have no price of their own in this company, so a variant has one price. This is set under Pricing Tools → Precedence.')}</p>}
      {productId && data && <PriceCheck productId={productId} variantId={variantId} rows={rows} levels={levels} unsaved={retailEdited || Object.keys(drafts).length > 0} />}
      {open && productId && <SpecialRules level={open} productId={productId} product={product} canManage={canManage} onClose={() => setSpecial(null)} />}
    </div>
  );
}

function Margin({ price, cost }: { price: number | null; cost: number | null }) {
  const m = marginOf(price, cost);
  return m === null ? null : <span className={cn('block text-xs tabular-nums', m < 0 ? 'text-destructive' : 'text-muted-foreground')}>{tx('{{v}}% margin', { v: Math.round(m) })}</span>;
}

function Cell({ level, row, rows, drafts, variantId, retail, retailEdited, ownCurrency, canManage, onType, onForget }: {
  level: PriceLevel; row: PriceRow; rows: PriceRow[]; drafts: PriceDrafts; variantId: string | null; retail: number | null; retailEdited: boolean;
  /** Compared with the normal price and the cost only in the company's own currency. */
  ownCurrency: boolean; canManage: boolean; onType: (text: string) => void; onForget: () => void;
}) {
  const v = cellView(level, row, rows, drafts, variantId, retailEdited);
  const bad = priceOf(v.text) === undefined;
  const dearer = ownCurrency && v.price !== null && retail !== null && v.price > retail + 0.00001;
  return (
    <td className="px-3 py-2 text-end">
      {canManage
        ? <input className={cn(cellInput, bad && 'border-destructive')} inputMode="decimal" aria-label={`${level.name} ${row.code}`} value={v.text}
            placeholder={v.price === null ? '—' : priceText(v.price)} onChange={(e) => onType(e.target.value)} />
        : <span className={cn('tabular-nums', v.text ? 'font-semibold' : 'text-muted-foreground')}>{v.price === null ? '—' : priceText(v.price)}</span>}
      {ownCurrency && <Margin price={v.price} cost={row.cost} />}
      {v.from && <span className="block text-xs text-muted-foreground">{v.from}</span>}
      {v.beatenBy !== null && <Warn text={tx('Not used: another rule of this list gives {{price}}', { price: priceText(v.beatenBy) })} />}
      {dearer && <Warn text={tx('Dearer than retail')} />}
      {v.changedTo !== undefined && (
        <span className="block text-xs text-destructive">
          {v.changedTo === null ? tx('Somebody took this price away meanwhile.') : tx('Somebody changed it to {{price}} meanwhile.', { price: priceText(v.changedTo) })}{' '}
          <button type="button" className="underline" onClick={() => onType(v.text)}>{tx('Keep mine')}</button>{' · '}
          <button type="button" className="underline" onClick={onForget}>{tx('Take theirs')}</button>
        </span>)}
    </td>
  );
}

const Warn = ({ text }: { text: string }) => <span className="flex items-center justify-end gap-1 text-xs text-amber-700 dark:text-amber-500"><AlertTriangle className="h-3 w-3 shrink-0" />{text}</span>;

/** What a list says about this product besides its plain prices; these rules are saved at once. */
function SpecialRules({ level, productId, product, canManage, onClose }: { level: PriceLevel<Rule>; productId: string; product: UnitAwareProduct; canManage: boolean; onClose: () => void }) {
  const [edit, setEdit] = useState<PricelistItem | null>(null);
  const del = useSalesMutation(pricingApi.deleteItem);
  const { ask, dialog } = useAsk();
  if (edit) return <PriceRuleDialog pricelistId={level.id} rule={edit} forProduct={product} onClose={() => setEdit(null)} />;
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-w-xl">
        {dialog}
        <DialogHeader><DialogTitle>{tx('Special rules on {{list}}', { list: level.name })}</DialogTitle></DialogHeader>
        <p className="text-sm text-muted-foreground">{tx('For one customer, a quantity, a branch or some dates. They are saved at once, not with the product.')}</p>
        <ul className="divide-y rounded-lg border text-sm">
          {(level.special ?? []).map((r) => (
            <li key={r.id} className="flex items-center justify-between gap-2 px-3 py-2">
              <button type="button" disabled={!canManage} className="text-start enabled:hover:underline" onClick={() => setEdit({ ...r })}>
                {priceTermsText({ compute: r.compute, value: Number(r.value), minQuantity: Number(r.minQuantity), validFrom: r.validFrom ?? undefined, validTo: r.validTo ?? undefined }, level.currencyCode)}
                <span className="block text-xs text-muted-foreground">{[r.uomCode, r.variantName, r.partnerName, r.siteZone].filter(Boolean).join(' · ')}</span>
              </button>
              {canManage && <Button type="button" size="icon" variant="ghost" aria-label={tx('Delete')} disabled={del.isPending}
                onClick={async () => { if (await ask({ title: tx('Delete this rule?'), confirmLabel: tx('Delete'), destructive: true }) !== null) del.mutate({ pricelistId: level.id, id: r.id! }, { onError: (e) => toast.error(apiErrorMessage(e, tx('Could not save'))) }); }}>
                <Trash2 className="h-4 w-4 text-destructive/70" /></Button>}
            </li>))}
          {!level.special?.length && <li className="px-3 py-4 text-center text-muted-foreground">{tx('No special rules for this product.')}</li>}
        </ul>
        {canManage && <div><Button type="button" size="sm" variant="outline" onClick={() => setEdit(blankRule(productId))}>{tx('Add rule')}</Button></div>}
      </DialogContent>
    </Dialog>
  );
}
