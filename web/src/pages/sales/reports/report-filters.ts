import { tx } from '@/lib/i18n/tx';
import type { Lookup, ReportCatalog, ReportDef, ReportLookups, ReportParams } from '@/features/sales/report-center-api';
import { requestParams } from './report-period';

/**
 * The filters of the sales pages. The address holds them, so a link, a reload and the back button give the same figures;
 * the catalog says which of them a report has, with their names, choices and defaults.
 */

/** A picked value for "not set": documents without a branch, sales without a salesperson. */
export const NONE = 'none';

export type Picker = {
  filter: string; param: string; label: string;
  list?: Exclude<keyof ReportLookups, 'more'>;
  /** Searched on the server when the list is too long to load whole. */
  search?: 'customers' | 'products';
  /** The value may be missing on a document, so "not set" is a choice. */
  none?: string;
};

export const PICKERS: Picker[] = [
  { filter: 'branch', param: 'branchId', label: tx('Branch'), list: 'branches', none: tx('No branch') },
  { filter: 'salesperson', param: 'salespersonId', label: tx('Salesperson'), list: 'salespeople', none: tx('No salesperson') },
  { filter: 'customer', param: 'partnerId', label: tx('Customer'), list: 'customers', search: 'customers', none: tx('No customer') },
  { filter: 'product', param: 'productId', label: tx('Product'), list: 'products', search: 'products' },
  { filter: 'category', param: 'categoryId', label: tx('Product category'), list: 'categories', none: tx('No category') },
  { filter: 'channel', param: 'channel', label: tx('Sales channel'), list: 'channels' },
  { filter: 'team', param: 'teamId', label: tx('Sales team'), list: 'teams', none: tx('No team') },
  { filter: 'customerCategory', param: 'customerCategoryId', label: tx('Customer type'), list: 'customerCategories', none: tx('No type') },
  { filter: 'paymentMode', param: 'paymentMode', label: tx('Payment mode'), list: 'paymentModes', none: tx('Not recorded') },
  { filter: 'itemType', param: 'itemType', label: tx('Item type'), list: 'itemTypes' },
  { filter: 'status', param: 'status', label: tx('Status') },
];

/** Controls whose values mean something else in another report, so they do not follow the user there. */
const OWN = ['status', 'groupBy', 'dimension', 'compare', 'measure', 'threshold', 'days', 'limit', 'asOf', 'search'];
/** The period of an address: a choice, or the days of a custom range and what they stand for. */
const PERIOD = ['period', 'from', 'to', 'span'];
const PAGE = ['r', 'view', ...PERIOD];
/** Filters that mean the same everywhere. */
const SHARED = [...PERIOD, ...PICKERS.map((p) => p.param).filter((k) => !OWN.includes(k))];

/** The overview figures with the two filters every page of theirs has. */
export const PERIOD_AND_BRANCH: ReportDef = { key: 'overview', category: 'overview', title: '', description: '', permission: '', filters: ['period', 'branch'], params: {} };

type Filters = Pick<ReportDef, 'filters' | 'params'>;

const paramOf = (filter: string) => PICKERS.find((p) => p.filter === filter)?.param ?? filter;
/** What links saved earlier call a choice. */
const RENAMED: Record<string, string> = { sales_order: 'order', previous_period: 'previous' };

/**
 * The part of the address a report uses: its own filters and, where it has a fixed list of choices, only those on it ("On
 * credit" is a way to sell, and no way to receive money). The rest stays in the address for the next report.
 */
export function usedBy(def: Filters, state: ReportParams): ReportParams {
  const out: ReportParams = {};
  for (const f of def.filters) {
    const own = def.params?.[f]?.options ?? [];
    for (const param of f === 'period' ? PERIOD : [paramOf(f)]) {
      const value = own.length === 0 ? state[param] : listOf(state[param]).map((v) => RENAMED[v] ?? v).filter((v) => own.some((o) => o.id === v)).join(',');
      if (value) out[param] = value;
    }
  }
  return out;
}

/** What is sent for a report: the filters it uses, with the period as dates. The server refuses what it does not know. */
export function reportRequest(def: Filters, state: ReportParams): ReportParams {
  const sent = requestParams(usedBy(def, state));
  return def.filters.includes('period') ? sent : Object.fromEntries(Object.entries(sent).filter(([k]) => !PERIOD.includes(k)));
}

/** The address after `patch`; an empty value removes its parameter. Another period drops the days of the last one. */
export function patched(current: URLSearchParams, patch: ReportParams): URLSearchParams {
  const next = new URLSearchParams(current);
  if (PERIOD.some((k) => k in patch)) next.delete('span');
  for (const [k, v] of Object.entries(patch)) {
    if (v) next.set(k, v); else next.delete(k);
  }
  if (patch.period && patch.period !== 'custom') {
    next.delete('from');
    next.delete('to');
  }
  return next;
}

/** The address of another report: the shared filters come along, the settings of the last report do not. */
export function switched(current: URLSearchParams, key: string): URLSearchParams {
  const next = new URLSearchParams(current);
  OWN.forEach((k) => next.delete(k));
  next.set('r', key);
  return next;
}

/** What the page shows, as opposed to what it is filtered by. */
const VIEW = ['r', 'view', 'tab', 'trend'];

/** The address without any filter; the report, the tab and the view stay. */
export function cleared(current: URLSearchParams): URLSearchParams {
  const next = new URLSearchParams();
  for (const k of VIEW) {
    const v = current.get(k);
    if (v) next.set(k, v);
  }
  return next;
}

/** The filters to take from one report into the one a row opens: shared ones, then what the row says. */
export function drillState(state: ReportParams, params: ReportParams): ReportParams {
  const out: ReportParams = {};
  for (const k of SHARED) {
    if (state[k]) out[k] = state[k];
  }
  if (params.from || params.to) {
    out.period = 'custom';
    delete out.span;
  } else if (params.period && params.period !== 'custom') {
    delete out.from;
    delete out.to;
    delete out.span;
  }
  return { ...out, ...params };
}

export const listOf = (v: string | undefined): string[] => (v ? v.split(',').map((x) => x.trim()).filter(Boolean) : []);

/** Chosen pickers of the address that this report has no use for; the page names them instead of hiding them. */
export function unused(def: Filters, state: ReportParams): Picker[] {
  const used = usedBy(def, state);
  return PICKERS.filter((p) => state[p.param] && !used[p.param] && (def.filters.includes(p.filter) || !OWN.includes(p.param)));
}

/** How many of a report's filters are set, the period and the search box aside. */
export function countActive(def: Filters, state: ReportParams): number {
  return Object.keys(usedBy(def, state)).filter((k) => !PAGE.includes(k) && k !== 'search').length;
}

/** The report's definition wherever it is in the catalog. */
export function findReport(catalog: ReportCatalog | undefined, key: string | undefined): ReportDef | undefined {
  return key ? catalog?.categories.flatMap((c) => c.reports).find((r) => r.key === key) : undefined;
}

/** Choices of a picker: the report's own, else the list it shares with the other reports. */
export function choicesOf(p: Picker, def: ReportDef, lookups: ReportLookups | undefined): Lookup[] {
  const own = def.params?.[p.filter]?.options ?? [];
  const list = own.length > 0 ? own.map((o) => ({ id: o.id, name: tx(o.name) })) : (p.list && lookups?.[p.list]) || [];
  const named = p.list && ['channels', 'paymentModes', 'itemTypes'].includes(p.list) ? list.map((o) => ({ ...o, name: tx(o.name) })) : list;
  return p.none && own.length === 0 ? [...named, { id: NONE, name: p.none }] : named;
}

/** Name of a number control: the report's own ("Late from (days)"), else its usual one. */
export function controlLabel(def: ReportDef, filter: string, usual: string): string {
  const own = def.params?.[filter]?.label;
  return own ? tx(own) : usual;
}
