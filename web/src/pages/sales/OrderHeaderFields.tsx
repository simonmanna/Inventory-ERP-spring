import { Fragment, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Input } from '@/components/ui/input';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { InlineField } from './sales-ui';

export interface OrderHeader { branchId: string; locationId: string; paymentTermId: string; currencyCode: string; exchangeRate: number; priority: number; paymentMode: 'credit' | 'cash' }
export const blankHeader: OrderHeader = { branchId: '', locationId: '', paymentTermId: '', currencyCode: '', exchangeRate: 1, priority: 0, paymentMode: 'credit' };

type Opt = { id: string; name?: string; code?: string };
const list = (d: unknown): Opt[] => (Array.isArray(d) ? d : ((d as { data?: Opt[] })?.data ?? []));

/** Options a sales document header picks from; a route the user cannot read leaves its list empty. */
export function useHeaderOptions() {
  const get = (path: string) => async () => { try { return list((await api.get(path)).data); } catch { return []; } };
  const opts = { staleTime: 300_000, retry: false } as const;
  return {
    branches: useQuery({ queryKey: ['header-options', 'branches'], queryFn: get('/branches'), ...opts }).data ?? [],
    locations: useQuery({ queryKey: ['header-options', 'locations'], queryFn: get('/inventory/locations?pageSize=500'), ...opts }).data ?? [],
    terms: useQuery({ queryKey: ['header-options', 'terms'], queryFn: get('/payment-terms'), ...opts }).data ?? [],
    currencies: useQuery({ queryKey: ['header-options', 'currencies'], queryFn: get('/currencies'), ...opts }).data ?? [],
  };
}

const cls = 'h-9 w-full rounded-md border bg-background px-2 text-sm';

export function HeaderSelect({ value, options, disabled, onChange, none }: { value: string; options: Opt[]; disabled?: boolean; onChange: (v: string) => void; none: string }) {
  return (
    <select className={cls} disabled={disabled} value={value} onChange={(e) => onChange(e.target.value)}>
      <option value="">{none}</option>
      {options.map((o) => <option key={o.id} value={o.id}>{o.name ?? o.code}</option>)}
    </select>
  );
}

export type OrderHeaderKey = 'customerRef' | 'branch' | 'warehouse' | 'terms' | 'currency' | 'payment' | 'priority';

/** PO number, branch, warehouse, terms, currency, rate and priority of a sales order; `only` picks rows and their order. */
export function OrderHeaderFields({ value, customerRef, disabled, onChange, onCustomerRef, only, cashOnly }: { value: OrderHeader; customerRef: string; disabled?: boolean; onChange: (h: OrderHeader) => void; onCustomerRef: (v: string) => void; only?: OrderHeaderKey[]; /** The walk-in customer buys for cash only. */ cashOnly?: boolean }) {
  const o = useHeaderOptions();
  const set = (p: Partial<OrderHeader>) => onChange({ ...value, ...p });
  const currencies = o.currencies.map((c) => ({ id: c.code ?? c.id, name: c.code ?? c.name }));
  const rows: Record<OrderHeaderKey, ReactNode> = {
    customerRef: <InlineField label={tx('Customer PO')}><Input disabled={disabled} value={customerRef} onChange={(e) => onCustomerRef(e.target.value)} /></InlineField>,
    branch: <InlineField label={tx('Branch')}><HeaderSelect value={value.branchId} options={o.branches} disabled={disabled} none={tx('From my scope')} onChange={(branchId) => set({ branchId })} /></InlineField>,
    warehouse: <InlineField label={tx('Warehouse')}><HeaderSelect value={value.locationId} options={o.locations.filter((x) => x.code !== 'SALES-QUARANTINE')} disabled={disabled} none={tx('Best available')} onChange={(locationId) => set({ locationId })} /></InlineField>,
    terms: <InlineField label={tx('Payment terms')}><HeaderSelect value={value.paymentTermId} options={o.terms} disabled={disabled} none={tx('Customer default')} onChange={(paymentTermId) => set({ paymentTermId })} /></InlineField>,
    currency: (
      <InlineField label={tx('Currency')}>
        <div className="flex gap-2">
          <HeaderSelect value={value.currencyCode} options={currencies} disabled={disabled} none={tx('Base currency')} onChange={(currencyCode) => set({ currencyCode, exchangeRate: 0 })} />
          {/* SF-14: a new currency takes the rate table's rate unless one is typed here */}
          <Input aria-label={tx('Exchange rate')} title={tx('Exchange rate')} placeholder={tx('Rate table')} disabled={disabled || !value.currencyCode} type="number" min={0} step="any" className="w-28" value={value.exchangeRate > 0 ? value.exchangeRate : ''} onChange={(e) => set({ exchangeRate: Number(e.target.value) })} />
        </div>
      </InlineField>
    ),
    payment: (
      <InlineField label={tx('Payment')}>
        <select className={cls} disabled={disabled} value={value.paymentMode} onChange={(e) => set({ paymentMode: e.target.value as 'credit' | 'cash' })}>
          <option value="credit" disabled={cashOnly}>{tx('On credit')}</option><option value="cash">{tx('Cash')}</option>
        </select>
        {cashOnly && <p className="mt-1 text-xs text-muted-foreground">{tx('The walk-in customer pays cash; select a named customer to sell on credit.')}</p>}
      </InlineField>
    ),
    priority: (
      <InlineField label={tx('Priority')}>
        <select className={cls} disabled={disabled} value={value.priority} onChange={(e) => set({ priority: Number(e.target.value) })}>
          <option value={0}>{tx('Normal')}</option><option value={1}>{tx('High')}</option><option value={2}>{tx('Urgent')}</option>
        </select>
      </InlineField>
    ),
  };
  const keys = only ?? (Object.keys(rows) as OrderHeaderKey[]);
  return <>{keys.map((k) => <Fragment key={k}>{rows[k]}</Fragment>)}</>;
}
