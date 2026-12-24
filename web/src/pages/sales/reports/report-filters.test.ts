import { describe, expect, it } from 'vitest';
import type { ReportDef, ReportLookups } from '@/features/sales/report-center-api';
import { choicesOf, cleared, controlLabel, countActive, drillState, listOf, NONE, patched, PICKERS, reportRequest, switched, unused, usedBy } from './report-filters';

const def = (filters: string[], params: ReportDef['params'] = {}): ReportDef => ({ key: 'x', category: 'c', title: '', description: '', permission: '', filters, params });
const choice = (...ids: string[]) => ({ label: null, default: null, options: ids.map((id) => ({ id, name: id })), max: null });
const address = (q: string) => new URLSearchParams(q);
const picker = (filter: string) => PICKERS.find((p) => p.filter === filter)!;

describe('what is sent for a report', () => {
  it('is its own filters only: the server refuses a parameter it does not know', () => {
    const sent = reportRequest(def(['period', 'branch', 'status']), { from: '2026-03-01', to: '2026-03-31', branchId: 'b1,b2', status: 'open', teamId: 't1', limit: '50', view: 'chart' });
    expect(sent).toEqual({ from: '2026-03-01', to: '2026-03-31', branchId: 'b1,b2', status: 'open' });
  });

  it('says what the chosen period stands for, a custom range only when the address does', () => {
    expect(reportRequest(def(['period']), { period: 'this_quarter' }).span).toBe('quarter');
    expect(reportRequest(def(['period']), { from: '2027-01-01', to: '2027-01-20', span: 'year' }).span).toBe('year');
    expect(reportRequest(def(['period']), { from: '2027-01-01', to: '2027-01-20' })).not.toHaveProperty('span');
  });

  it('has no dates for a report without a period', () => {
    expect(reportRequest(def(['asOf', 'customer']), { from: '2026-03-01', to: '2026-03-31', span: 'month', asOf: '2026-02-01', partnerId: 'c' })).toEqual({ asOf: '2026-02-01', partnerId: 'c' });
    expect(reportRequest(def(['asOf']), { period: 'this_month' })).toEqual({});
  });

  it('leaves out a choice carried over from another report that this one does not offer', () => {
    const receipts = def(['paymentMode', 'channel', 'groupBy'], { paymentMode: choice('cash', 'bank'), channel: choice('order', 'direct_sale'), groupBy: choice('day', 'month') });
    expect(usedBy(receipts, { paymentMode: 'credit', channel: 'pos', groupBy: 'hour' })).toEqual({});
    expect(usedBy(receipts, { paymentMode: 'credit,cash', channel: 'order', groupBy: 'day' })).toEqual({ paymentMode: 'cash', channel: 'order', groupBy: 'day' });
    expect(reportRequest(receipts, { paymentMode: 'credit,cash', from: '2026-01-01', to: '2026-01-31' })).toEqual({ paymentMode: 'cash' });
  });

  it('reads the choices of links saved earlier', () => {
    expect(usedBy(def(['channel', 'compare'], { channel: choice('order', 'pos'), compare: choice('previous', 'previous_year') }), { channel: 'sales_order', compare: 'previous_period' }))
      .toEqual({ channel: 'order', compare: 'previous' });
  });
});

describe('the address after a change', () => {
  it('keeps the other filters and drops an emptied one', () => {
    expect(patched(address('r=a&branchId=b1&teamId=t1'), { branchId: '', channel: 'pos,order' }).toString()).toBe('r=a&teamId=t1&channel=pos%2Corder');
  });

  it('drops the custom dates when a preset is chosen, and keeps them for a custom range', () => {
    expect(patched(address('period=custom&from=2026-01-01&to=2026-01-31'), { period: 'this_month' }).toString()).toBe('period=this_month');
    expect(patched(address('period=this_month'), { period: 'custom', from: '2026-01-01', to: '2026-01-31' }).toString()).toBe('period=custom&from=2026-01-01&to=2026-01-31');
  });

  it('forgets what the last days stood for once others are chosen, not when another filter is', () => {
    const year = 'period=custom&from=2027-01-01&to=2027-01-20&span=year';
    expect(patched(address(year), { period: 'custom', from: '2027-01-01', to: '2027-01-10' }).get('span')).toBeNull();
    expect(patched(address(year), { period: 'this_month' }).toString()).toBe('period=this_month');
    expect(patched(address(year), { branchId: 'b1' }).get('span')).toBe('year');
    expect(switched(address(`r=a&${year}`), 'b').get('span')).toBe('year');
  });

  it('does not change the address it was given', () => {
    const before = address('branchId=b1');
    patched(before, { branchId: 'b2' });
    expect(before.get('branchId')).toBe('b1');
  });

  it('brings the shared filters to another report and leaves the settings of the last one', () => {
    const next = switched(address('r=a&period=last_month&branchId=b1&search=milk&status=open&limit=10&groupBy=day'), 'b');
    expect(Object.fromEntries(next)).toEqual({ r: 'b', period: 'last_month', branchId: 'b1' });
  });

  it('is empty after a reset but for the report, the tab and the view', () => {
    expect(Object.fromEntries(cleared(address('r=a&view=chart&tab=rules&branchId=b1&search=milk&from=2026-01-01')))).toEqual({ r: 'a', view: 'chart', tab: 'rules' });
  });
});

describe('opening the report behind a row', () => {
  it('takes the shared filters along and adds what the row says', () => {
    expect(drillState({ r: 'a', period: 'last_month', branchId: 'b1', search: 'x', status: 'open' }, { r: 'b', partnerId: 'c1' })).toEqual({ period: 'last_month', branchId: 'b1', r: 'b', partnerId: 'c1' });
  });

  it('uses the days of the row, as a custom range', () => {
    expect(drillState({ period: 'this_year' }, { from: '2026-03-01', to: '2026-03-31' })).toEqual({ period: 'custom', from: '2026-03-01', to: '2026-03-31' });
  });

  it('drops the custom days when the row names a period', () => {
    expect(drillState({ period: 'custom', from: '2026-01-01', to: '2026-01-02', span: 'week' }, { period: 'last_month' })).toEqual({ period: 'last_month' });
    expect(drillState({ period: 'custom', from: '2026-01-01', to: '2026-01-20', span: 'year' }, { from: '2026-01-05', to: '2026-01-11' })).toEqual({ period: 'custom', from: '2026-01-05', to: '2026-01-11' });
    expect(drillState({ period: 'custom', from: '2026-01-01', to: '2026-01-20', span: 'year' }, { partnerId: 'c1' }).span).toBe('year');
  });
});

describe('what the page says about the filters', () => {
  it('names the chosen ones a report has no use for', () => {
    expect(unused(def(['period', 'branch']), { branchId: 'b1', teamId: 't1', status: 'open' }).map((p) => p.filter)).toEqual(['team']);
    expect(unused(def(['paymentMode', 'channel'], { paymentMode: choice('cash'), channel: choice('pos') }), { paymentMode: 'credit', channel: 'pos,order' }).map((p) => p.filter)).toEqual(['paymentMode']);
  });

  it('counts the chosen ones, the period and the search aside', () => {
    expect(countActive(def(['period', 'branch', 'team', 'search', 'limit']), { from: '2026-01-01', to: '2026-01-31', branchId: 'b1,b2', limit: '5', search: 'milk', channel: 'pos' })).toBe(2);
  });

  it('reads a list whatever the spaces', () => {
    expect(listOf(' a, b ,,c')).toEqual(['a', 'b', 'c']);
    expect(listOf(undefined)).toEqual([]);
  });
});

describe('the choices of a picker', () => {
  const lookups = { branches: [{ id: 'b1', name: 'Kampala' }], channels: [{ id: 'pos', name: 'Point of sale' }] } as unknown as ReportLookups;

  it('offers "not set" where a document may lack the value', () => {
    expect(choicesOf(picker('branch'), def(['branch']), lookups)).toEqual([{ id: 'b1', name: 'Kampala' }, { id: NONE, name: 'No branch' }]);
    expect(choicesOf(picker('channel'), def(['channel']), lookups)).toEqual([{ id: 'pos', name: 'Point of sale' }]);
  });

  it('prefers the choices of the report itself', () => {
    const own = def(['status'], { status: { label: null, default: null, options: [{ id: 'open', name: 'Open' }], max: null } });
    expect(choicesOf(picker('status'), own, lookups)).toEqual([{ id: 'open', name: 'Open' }]);
  });

  it('is empty while the lists are loading', () => {
    expect(choicesOf(picker('channel'), def(['channel']), undefined)).toEqual([]);
  });

  it('calls a number what the report calls it', () => {
    expect(controlLabel(def(['days'], { days: { label: 'Late from (days)', default: '7', options: [], max: null } }), 'days', 'Days')).toBe('Late from (days)');
    expect(controlLabel(def(['days']), 'days', 'Days')).toBe('Days');
  });
});
