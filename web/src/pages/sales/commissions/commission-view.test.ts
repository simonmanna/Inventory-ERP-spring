import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import { kindOf, months, parseTiers, periodPatch, periodStart, periodText, pickRules, pickStatements, pickTargets, rulesReport, statementsReport, targetsReport, thisMonth, type Rule, type Statement, type Target } from './commission-view';

beforeEach(() => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date('2026-12-31T22:30:00Z'));
  useAuthStore.setState({ organization: { id: 'o', code: 'DEMO', name: 'Demo', currencyCode: 'UGX', timezone: 'Africa/Kampala' } });
});
afterEach(() => { vi.useRealTimers(); });

const st = (id: string, status: Statement['status'], total: number, salespersonId = 'u1', periodStart = '2026-12-01'): Statement =>
  ({ id, number: `CS-${id}`, salespersonId, salespersonName: salespersonId, periodStart, status, total, payrollInputId: null });
const value = (r: ReturnType<typeof statementsReport>, key: string) => r.kpis.find((k) => k.key === key)?.value;

describe('months', () => {
  it('are the company\'s: it is January in Kampala while it is December in London', () => {
    expect(thisMonth()).toBe('2027-01');
    expect(months(2, 1)).toEqual(['2027-02', '2027-01', '2026-12', '2026-11']);
  });

  it.each([['week', '2026-12-20', '2026-12-14'], ['month', '2026-12-20', '2026-12-01'], ['quarter', '2026-12-20', '2026-10-01'], ['year', '2026-12-20', '2026-01-01'], ['custom', '2026-12-20', '2026-12-20']])('a %s target starts on its own first day', (type, day, start) => {
    expect(periodStart(type, day)).toBe(start);
  });
});

describe('the period of a target', () => {
  it('is named when it is a whole month, quarter or year', () => {
    expect(periodText('2026-12-01', '2026-12-31')).toBe(new Date(2026, 11, 1).toLocaleDateString(undefined, { month: 'long', year: 'numeric' }));
    expect(periodText('2028-02-01', '2028-02-29')).toContain('2028');
    expect(periodText('2026-10-01', '2026-12-31')).toBe('Q4 2026');
    expect(periodText('2026-01-01', '2026-12-31')).toBe('2026');
  });
  it('is its two days otherwise', () => {
    for (const [from, to] of [['2026-12-01', '2026-12-30'], ['2026-11-01', '2027-01-31'], ['2026-12-21', '2026-12-27'], ['2026-02-01', '2026-04-30']]) expect(periodText(from, to)).toContain(' – ');
  });
});

describe('the period of a target that is edited', () => {
  const of = (periodType: string, month: string, periodEndDate: string) => ({ id: 't', periodType, month, periodEndDate });

  it('is of the type its days make', () => {
    expect([of('month', '2026-12-01', '2026-12-31'), of('month', '2028-02-01', '2028-02-29'), of('quarter', '2026-10-01', '2026-12-31'), of('year', '2026-01-01', '2026-12-31'), of('week', '2026-12-14', '2026-12-20')].map(kindOf))
      .toEqual(['month', 'month', 'quarter', 'year', 'week']);
    expect([of('month', '2026-12-10', '2027-01-09'), of('month', '2026-12-01', '2026-12-24'), of('week', '2026-12-16', '2026-12-22'), of('custom', '2026-12-01', '2026-12-31')].map(kindOf)).toEqual(['custom', 'custom', 'custom', 'custom']);
    expect(kindOf({ month: '2026-12-01', periodType: 'month' })).toBe('month');
  });

  it('stays as it is when only something else is changed', () => {
    for (const t of [of('month', '2026-12-01T00:00:00.000Z', '2026-12-31'), of('month', '2026-12-10', '2027-01-09'), of('week', '2026-12-16', '2026-12-22')]) {
      expect(periodPatch(t, { periodType: kindOf(t), from: t.month.slice(0, 10), to: t.periodEndDate })).toEqual({});
    }
  });

  it('is saved whole when it is changed, and for a new target', () => {
    const t = of('month', '2026-12-01', '2026-12-31');
    expect(periodPatch(t, { periodType: 'quarter', from: '2026-12-01', to: '2026-12-31' })).toEqual({ periodType: 'quarter', periodStart: '2026-10-01', periodEnd: null });
    expect(periodPatch(t, { periodType: 'custom', from: '2026-12-01', to: '2026-12-24' })).toEqual({ periodType: 'custom', periodStart: '2026-12-01', periodEnd: '2026-12-24' });
    expect(periodPatch({ month: '2026-12-01', periodType: 'month' }, { periodType: 'month', from: '2026-12-09', to: '' })).toEqual({ periodType: 'month', periodStart: '2026-12-01', periodEnd: null });
  });
});

describe('commission statements', () => {
  const rows = [st('1', 'draft', 100), st('2', 'approved', 50.5), st('3', 'paid', 25), st('4', 'cancelled', 1000), st('5', 'draft', 7, 'u2', '2026-11-01')];

  it('lists a cancelled statement and does not count it', () => {
    const r = statementsReport(rows);
    expect(r.rows).toHaveLength(5);
    expect(r.totals.total).toBe(182.5);
    expect([value(r, 'statements'), value(r, 'draft'), value(r, 'approved'), value(r, 'paid')]).toEqual([4, 107, 50.5, 25]);
    expect(r.notes).toEqual(['Cancelled statements are listed and not counted.']);
    expect(statementsReport(rows.slice(0, 3)).notes).toEqual([]);
    expect(r.kpis.filter((k) => k.hint).map((k) => k.hint)).toEqual(['2 statements', '1 statement', '1 statement']);
  });

  it('has no totals line without a statement', () => {
    expect(statementsReport([]).totals).toEqual({});
  });

  it('filters by month, salesperson and status together', () => {
    expect(pickStatements(rows, { month: '2026-12', salespersonId: 'u1,u2', status: 'draft' }).map((r) => r.id)).toEqual(['1']);
    expect(pickStatements(rows, {})).toHaveLength(5);
  });
});

describe('sales targets', () => {
  const t = (id: string, o: Partial<Target>): Target => ({
    id, month: '2026-12-01', periodEnd: null, periodEndDate: '2026-12-31', periodType: 'month', metric: 'revenue', salespersonId: null, salespersonName: null, teamId: null, teamName: null,
    branchId: null, branchName: null, productCategoryId: null, productCategoryName: null, amount: 1000, actualAmount: 400, dueAmount: 700, achievementPercent: 40, status: 'behind', ...o,
  });

  it('counts them by status and adds nothing up, because they overlap', () => {
    const r = targetsReport([t('1', {}), t('2', { status: 'achieved', actualAmount: 1200 }), t('3', { metric: 'new_customers', amount: 5, actualAmount: 2, status: 'on_track' })]);
    expect(r.totals).toEqual({});
    expect(Object.fromEntries(r.kpis.map((k) => [k.key, k.value]))).toEqual({ targets: 3, achieved: 1, on_track: 1, behind: 1, missed: 0 });
    expect(r.rows.map((x) => [x.type, x.remaining])).toEqual([['money', 600], ['money', 0], ['count', 3]]);
  });

  it('says whose target it is', () => {
    expect(targetsReport([t('1', {}), t('2', { salespersonName: 'Asha', productCategoryName: 'Tiles' })]).rows.map((r) => r.scope)).toEqual(['Whole company', 'Asha · Tiles']);
  });

  it('filters by measure, person and status together', () => {
    const rows = [t('1', { salespersonId: 'u1' }), t('2', { salespersonId: 'u1', metric: 'collection' }), t('3', { salespersonId: 'u2' })];
    expect(pickTargets(rows, { salespersonId: 'u1', metric: 'revenue' }).map((r) => r.id)).toEqual(['1']);
    expect(pickTargets(rows, { status: 'missed' })).toEqual([]);
  });
});

describe('commission rules', () => {
  const rule = (o: Partial<Rule>): Rule => ({
    id: 'r', name: 'Rule', salespersonId: null, salespersonName: null, teamId: null, teamName: null, productCategoryId: null, productCategoryName: null, productName: null, partnerName: null,
    partnerCategoryName: null, basis: 'invoiced', method: 'percent_revenue', rate: 2, priority: 0, isActive: true, validFrom: null, validTo: null, tiers: null, splits: null, ...o,
  });

  it('reads tiers and refuses what is not one', () => {
    expect(parseTiers('0:1, 1000000 : 2.5')).toEqual([{ from: 0, rate: 1 }, { from: 1000000, rate: 2.5 }]);
    expect(parseTiers('')).toEqual([]);
    for (const bad of ['1000', '0:1;5:2', 'a:b', '-1:2']) expect(parseTiers(bad)).toBeNull();
  });

  it('says who and what a rule is about', () => {
    const [a, b] = rulesReport([rule({}), rule({ salespersonName: 'Asha', partnerCategoryName: 'Hotels', tiers: [{ from: 0, rate: 1 }, { from: 1000000, rate: 2.5 }], isActive: false })]).rows;
    expect([a.who, a.what, a.valid, a.status]).toEqual(['Everyone', 'All sales', 'Always', 'active']);
    expect([b.who, b.what, b.tiers, b.status]).toEqual(['Asha', 'Hotels', `from 0: 1 · from ${(1000000).toLocaleString()}: 2.5`, 'inactive']);
  });

  it('filters the active ones', () => {
    const rows = [rule({ id: 'on' }), rule({ id: 'off', isActive: false })];
    expect(pickRules(rows, { status: 'active' }).map((r) => r.id)).toEqual(['on']);
    expect(pickRules(rows, { status: 'inactive' }).map((r) => r.id)).toEqual(['off']);
  });
});
