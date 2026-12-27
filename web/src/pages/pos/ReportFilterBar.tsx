/**
 * One filter bar for every POS report tab.
 *
 * Before this existed each tab hand-rolled its own controls, and most of them
 * only wired up From/To — the waiter, cashier, tender and status filters the API
 * had always supported were passed as a hard-coded `undefined`, so the report
 * silently ignored them. Declaring the fields a tab supports here means a filter
 * either appears and works, or does not appear at all.
 */
import React from 'react';
import { Clock, RefreshCw, X } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import type { ReportFilterOptions } from './types';
import { todayIso, weekStartFromDay, monthStart, humanise } from './report-utils';
import { tx } from '@/lib/i18n/tx';
import { addDays } from '@/lib/dates';

/** Every filter the report suite understands. Tabs opt in by name. */
export interface ReportFilterState {
  fromDate: string;
  toDate: string;
  waiterId?: string;
  categoryId?: string;
  paymentMethod?: string;
  orderType?: string;
  status?: string;
  search?: string;
  itemSearch?: string;
  itemKey?: string;
  registerId?: string;
  includeCancelled?: boolean;
}

export type ReportFilterField =
  | 'waiter'
  | 'cashier'
  | 'category'
  | 'payment'
  | 'orderType'
  | 'orderStatus'
  | 'sessionStatus'
  | 'search'
  | 'itemSearch'
  | 'item'
  | 'register'
  | 'includeCancelled';

export const emptyFilters = (): ReportFilterState => ({ fromDate: todayIso(), toDate: todayIso() });

const SELECT_CLASS =
  'flex h-10 w-full rounded-md border border-input bg-background px-3 py-1 text-sm focus:outline-none focus:ring-2 focus:ring-ring';

const sessionStatuses = () => [
  { id: 'open', name: tx('Open') },
  { id: 'closed', name: tx('Closed') },
  { id: 'reconciled', name: tx('Reconciled') },
];

/**
 * Filter keys a tab does NOT declare are dropped before the request, so a
 * selection left over from another tab can never narrow a report that shows no
 * control for it.
 */
export function scopedFilters(state: ReportFilterState, fields: readonly ReportFilterField[]) {
  const has = (f: ReportFilterField) => fields.includes(f);
  return {
    waiterId: has('waiter') || has('cashier') ? state.waiterId : undefined,
    categoryId: has('category') ? state.categoryId : undefined,
    paymentMethod: has('payment') ? state.paymentMethod : undefined,
    orderType: has('orderType') ? state.orderType : undefined,
    status: has('orderStatus') || has('sessionStatus') ? state.status : undefined,
    search: has('search') ? state.search : undefined,
    itemSearch: has('itemSearch') ? state.itemSearch : undefined,
    itemKey: has('item') ? state.itemKey : undefined,
    registerId: has('register') ? state.registerId : undefined,
  };
}

interface Props {
  state: ReportFilterState;
  onChange: (next: ReportFilterState) => void;
  fields: readonly ReportFilterField[];
  options?: ReportFilterOptions;
  /** Item options come from the item-sales report response, not filter-options. */
  itemOptions?: Array<{ key: string; name: string }>;
  onRefresh?: () => void;
  isFetching?: boolean;
  /** A shop: whoever sold is a cashier, not a waiter, and sells items, not dishes. */
  retail?: boolean;
  /** Rows currently rendered — shown so an empty table reads as data, not error. */
  resultCount?: number;
}

const ReportFilterBar: React.FC<Props> = ({ state, onChange, fields, options, itemOptions, onRefresh, isFetching, resultCount, retail = false }) => {
  const has = (f: ReportFilterField) => fields.includes(f);
  const set = (patch: Partial<ReportFilterState>) => onChange({ ...state, ...patch });
  const person = has('cashier') ? tx('Cashier') : retail ? tx('Sold by') : tx('Waiter');

  const presets = [
    { label: tx('Today'), get: () => ({ f: todayIso(), t: todayIso() }) },
    { label: tx('Yesterday'), get: () => ({ f: addDays(todayIso(), -1), t: addDays(todayIso(), -1) }) },
    { label: tx('This Week'), get: () => ({ f: weekStartFromDay(todayIso()), t: todayIso() }) },
    { label: tx('Last 7 Days'), get: () => ({ f: addDays(todayIso(), -6), t: todayIso() }) },
    { label: tx('This Month'), get: () => ({ f: monthStart(todayIso().slice(0, 7)), t: todayIso() }) },
    { label: tx('Last 30 Days'), get: () => ({ f: addDays(todayIso(), -29), t: todayIso() }) },
    { label: tx('This Year'), get: () => ({ f: todayIso().slice(0, 4) + '-01-01', t: todayIso() }) },
  ];

  // Which non-date filters are actually narrowing the current view. Rendered as
  // removable chips so a forgotten selection can never masquerade as "no data".
  const chips: Array<{ key: keyof ReportFilterState; label: string; clear: Partial<ReportFilterState> }> = [];
  const nameOf = (list: Array<{ id: string; name: string }> | undefined, id?: string) =>
    list?.find((o) => o.id === id)?.name ?? humanise(id);
  if (state.waiterId && (has('waiter') || has('cashier'))) {
    chips.push({ key: 'waiterId', label: `${person}: ${nameOf(options?.waiters, state.waiterId)}`, clear: { waiterId: undefined } });
  }
  if (state.categoryId && has('category')) chips.push({ key: 'categoryId', label: tx('Category: {{v1}}', { v1: nameOf(options?.categories, state.categoryId) }), clear: { categoryId: undefined } });
  if (state.paymentMethod && has('payment')) chips.push({ key: 'paymentMethod', label: tx('Tender: {{v1}}', { v1: humanise(state.paymentMethod) }), clear: { paymentMethod: undefined } });
  if (state.orderType && has('orderType')) chips.push({ key: 'orderType', label: tx('Type: {{v1}}', { v1: humanise(state.orderType) }), clear: { orderType: undefined } });
  if (state.status && (has('orderStatus') || has('sessionStatus'))) chips.push({ key: 'status', label: tx('Status: {{v1}}', { v1: humanise(state.status) }), clear: { status: undefined } });
  if (state.registerId && has('register')) chips.push({ key: 'registerId', label: tx('Register: {{v1}}', { v1: nameOf(options?.registers, state.registerId) }), clear: { registerId: undefined } });
  if (state.search && has('search')) chips.push({ key: 'search', label: tx('Search: {{search}}', { search: state.search }), clear: { search: undefined } });
  if (state.itemSearch && has('itemSearch')) chips.push({ key: 'itemSearch', label: tx('Item: {{itemSearch}}', { itemSearch: state.itemSearch }), clear: { itemSearch: undefined } });
  if (state.itemKey && has('item')) chips.push({ key: 'itemKey', label: tx('Item selected'), clear: { itemKey: undefined } });
  if (state.includeCancelled && has('includeCancelled')) chips.push({ key: 'includeCancelled', label: tx('Incl. cancelled'), clear: { includeCancelled: false } });

  const clearAll = () =>
    onChange({ fromDate: state.fromDate, toDate: state.toDate });

  const rangeInvalid = Boolean(state.fromDate && state.toDate && state.fromDate > state.toDate);

  return (
    <div className="pos-report-card space-y-3 pos-report-filters">
      <div className="no-print flex flex-wrap items-center justify-between gap-2">
        <div className="pos-report-pills" role="group" aria-label={tx('Period')}>
          {presets.map((p) => {
            const { f, t } = p.get();
            const active = state.fromDate === f && state.toDate === t;
            return (
              <button key={p.label} type="button" aria-pressed={active} className={'pos-report-pill' + (active ? ' active' : '')}
                onClick={() => set({ fromDate: f, toDate: t })}>
                {p.label}
              </button>
            );
          })}
        </div>
        <span className="inline-flex items-center gap-1.5 text-xs text-muted-foreground">
          <Clock className="h-3.5 w-3.5" aria-hidden="true" /> {tx('A day runs from 06:00 to 06:00 the next morning.')}
        </span>
      </div>

      <div className="pos-report-fields no-print">
        <div>
          <Label htmlFor="report-fromDate">{tx('From')}</Label>
          <Input id="report-fromDate" type="date" value={state.fromDate} max={state.toDate || undefined} onChange={(e) => set({ fromDate: e.target.value })} />
        </div>
        <div>
          <Label htmlFor="report-toDate">{tx('To')}</Label>
          <Input id="report-toDate" type="date" value={state.toDate} min={state.fromDate || undefined} onChange={(e) => set({ toDate: e.target.value })} />
        </div>

        {(has('waiter') || has('cashier')) && (
          <div>
            <Label>{person}</Label>
            <select className={SELECT_CLASS} value={state.waiterId ?? ''} onChange={(e) => set({ waiterId: e.target.value || undefined })}>
              <option value="">{has('cashier') || retail ? tx('All cashiers') : tx('All waiters')}</option>
              {(options?.waiters ?? []).map((w) => (
                <option key={w.id} value={w.id}>{w.name}</option>
              ))}
            </select>
          </div>
        )}

        {has('category') && (
          <div>
            <Label>{tx('Category')}</Label>
            <select className={SELECT_CLASS} value={state.categoryId ?? ''} onChange={(e) => set({ categoryId: e.target.value || undefined })}>
              <option value="">{tx('All categories')}</option>
              {(options?.categories ?? []).map((c) => (
                <option key={c.id} value={c.id}>{c.name}</option>
              ))}
            </select>
          </div>
        )}

        {has('orderType') && (
          <div>
            <Label>{tx('Order type')}</Label>
            <select className={SELECT_CLASS} value={state.orderType ?? ''} onChange={(e) => set({ orderType: e.target.value || undefined })}>
              <option value="">{tx('All types')}</option>
              {(options?.orderTypes ?? [{ id: 'dine_in', name: 'dine in' }, { id: 'takeaway', name: 'takeaway' }, { id: 'delivery', name: 'delivery' }]).map((t) => (
                <option key={t.id} value={t.id}>{humanise(t.id)}</option>
              ))}
            </select>
          </div>
        )}

        {has('payment') && (
          <div>
            <Label>{tx('Payment method')}</Label>
            <select className={SELECT_CLASS} value={state.paymentMethod ?? ''} onChange={(e) => set({ paymentMethod: e.target.value || undefined })}>
              <option value="">{tx('All tenders')}</option>
              {(options?.paymentMethods ?? []).map((m) => (
                // Tenders with no sales in the range stay selectable but are
                // marked, so "no card sales today" is a visible answer.
                <option key={m.id} value={m.id}>{humanise(m.id)}{m.seen ? '' : tx(' (none)')}</option>
              ))}
            </select>
          </div>
        )}

        {has('orderStatus') && (
          <div>
            <Label>{tx('Order status')}</Label>
            <select className={SELECT_CLASS} value={state.status ?? ''} onChange={(e) => set({ status: e.target.value || undefined })}>
              <option value="">{tx('All statuses')}</option>
              {(options?.orderStatuses ?? []).map((s) => (
                <option key={s.id} value={s.id}>{humanise(s.id)}</option>
              ))}
            </select>
          </div>
        )}

        {has('sessionStatus') && (
          <div>
            <Label>{tx('Shift status')}</Label>
            <select className={SELECT_CLASS} value={state.status ?? ''} onChange={(e) => set({ status: e.target.value || undefined })}>
              <option value="">{tx('All shifts')}</option>
              {sessionStatuses().map((s) => (
                <option key={s.id} value={s.id}>{s.name}</option>
              ))}
            </select>
          </div>
        )}

        {has('register') && (
          <div>
            <Label>{tx('Register')}</Label>
            <select className={SELECT_CLASS} value={state.registerId ?? ''} onChange={(e) => set({ registerId: e.target.value || undefined })}>
              <option value="">{tx('All registers')}</option>
              {(options?.registers ?? []).map((r) => (
                <option key={r.id} value={r.id}>{r.name}</option>
              ))}
            </select>
          </div>
        )}

        {has('item') && (
          <div>
            <Label>{retail ? tx('Item') : tx('Menu item')}</Label>
            <select className={SELECT_CLASS} value={state.itemKey ?? ''} onChange={(e) => set({ itemKey: e.target.value || undefined })}>
              <option value="">{tx('All items')}</option>
              {(itemOptions ?? []).map((i) => (
                <option key={i.key} value={i.key}>{i.name}</option>
              ))}
            </select>
          </div>
        )}

        {has('search') && (
          <div>
            <Label>{tx('Order / invoice #')}</Label>
            <Input
              placeholder={tx('e.g. INV-1042')}
              value={state.search ?? ''}
              onChange={(e) => set({ search: e.target.value || undefined })}
            />
          </div>
        )}

        {has('itemSearch') && (
          <div>
            <Label>{tx('Item name')}</Label>
            <Input
              placeholder={retail ? tx('Part of the name') : tx('e.g. latte')}
              value={state.itemSearch ?? ''}
              onChange={(e) => set({ itemSearch: e.target.value || undefined })}
            />
          </div>
        )}

        {has('includeCancelled') && (
          <label className="flex h-10 items-center gap-2 text-sm">
            <input
              type="checkbox"
              checked={Boolean(state.includeCancelled)}
              onChange={(e) => set({ includeCancelled: e.target.checked, status: e.target.checked ? state.status : state.status })}
            />
            {tx('Include cancelled')}
          </label>
        )}

        <div className="pos-report-refresh">
          {onRefresh ? (
            <Button variant="outline" onClick={onRefresh} disabled={isFetching}>
              <RefreshCw className={'h-4 w-4 me-1' + (isFetching ? ' animate-spin' : '')} /> {tx('Refresh')}
            </Button>
          ) : null}
        </div>
      </div>

      {(chips.length > 0 || rangeInvalid || typeof resultCount === 'number') && (
        <div className="flex flex-wrap items-center gap-2 text-sm">
          {rangeInvalid ? (
            <span className="rounded-full bg-amber-50 px-2.5 py-1 text-amber-700 border border-amber-200">
              {tx('From is after To — the range is read in date order.')}
            </span>
          ) : null}
          {chips.map((c) => (
            <button
              key={String(c.key)}
              className="inline-flex items-center gap-1 rounded-full border border-sky-200 bg-sky-50 px-2.5 py-1 text-sky-700 hover:bg-sky-100"
              onClick={() => set(c.clear)}
              title={tx('Remove this filter')}
            >
              {c.label}
              <X className="no-print h-3.5 w-3.5" />
            </button>
          ))}
          {chips.length > 0 ? (
            <button className="no-print text-muted-foreground underline hover:text-foreground" onClick={clearAll}>
              {tx('Clear all filters')}
            </button>
          ) : null}
          {typeof resultCount === 'number' ? (
            <span className="ms-auto text-muted-foreground">
              {resultCount === 1 ? tx('1 row') : tx('{{n}} rows', { n: resultCount })}
              {chips.length > 0 ? tx(' (filtered)') : ''}
            </span>
          ) : null}
        </div>
      )}
    </div>
  );
};

export default ReportFilterBar;
