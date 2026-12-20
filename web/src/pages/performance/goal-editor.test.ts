import { describe, expect, it } from 'vitest';
import type { ExistingTarget, Kpi } from '@/features/performance/api';
import { copied, draftOf, equalWeights, fits, formOf, isNumber, numberText, openPoints, totalWeight, typedTarget } from './goal-editor';

const kpi = (over: Partial<Kpi> = {}): Kpi => ({
  id: 'k', code: 'K', name: 'Net sales', description: null, area: 'sales', method: 'sum', unit: 'money', unitLabel: null,
  lowerIsBetter: false, minPeriod: 'week', defaultTarget: null, defaultWeight: null, aheadLimit: 110, onTrackLimit: 90,
  atRiskLimit: 70, isActive: true, used: false, owner: null, automatic: true, scopes: ['people', 'company'],
  filters: ['branchId'], requiredFilters: [], report: null, reportRoute: null, allowed: true, closed: null, ...over,
});

describe('goal editor', () => {
  it('gives equal weights that total exactly 100, the last one taking the remainder (CAL-4)', () => {
    expect(equalWeights(3)).toEqual(['33.33', '33.33', '33.34']);
    for (let n = 1; n <= 12; n++) {
      expect(totalWeight(equalWeights(n).map((weight) => ({ weight })))).toBe(100);
    }
  });

  it('reads numbers the way people type them', () => {
    expect(numberText(' 1,250.5 ')).toBe('1250.5');
    expect(numberText('1 250,5')).toBe('1250.5');
    expect(numberText('50,000')).toBe('50000');
    expect(numberText('-10000')).toBe('-10000');
    expect(numberText('')).toBeNull();
    expect(numberText('abc')).toBe('abc'); // sent as typed, so the server's answer names it
    expect(isNumber('abc')).toBe(false);
  });

  it('refuses a KPI on a period shorter than its own (KPI-11)', () => {
    expect(fits(kpi({ minPeriod: 'month' }), 'week')).toBe(false);
    expect(fits(kpi({ minPeriod: 'month' }), 'quarter')).toBe(true);
  });

  it('measures the own people where the KPI can, and always the company on a company scorecard (KPI-8)', () => {
    expect(draftOf(kpi(), 'team').scope).toBe('people');
    expect(draftOf(kpi(), 'company').scope).toBe('company');
    expect(draftOf(kpi({ scopes: ['company'] }), 'department').scope).toBe('company');
  });

  it('sends ids only and leaves empty fields out of the figures', () => {
    const g = { ...draftOf(kpi(), 'team'), filters: { branchId: { id: 'b1', name: 'Main' } }, target: '50,000', expectation: ' ' };
    expect(formOf(g)).toEqual({
      kpiId: 'k', scope: 'people', filters: { branchId: 'b1' }, expectation: null, target: '50000', weight: null, rollUp: false, source: null,
    });
  });

  it('keeps the source of a copied target until another number is typed (LIF-11)', () => {
    const from: ExistingTarget = { kind: 'budget', id: 'b1', name: 'Budget 2027', amount: 50000 };
    const g = { ...draftOf(kpi(), 'department'), ...copied(from) };
    expect(formOf(g)).toMatchObject({ target: '50000', source: { kind: 'budget', id: 'b1' } });
    expect(typedTarget(g, '50,000').source).toBe(from); // the same number in another spelling
    expect(typedTarget(g, '51000')).toEqual({ target: '51000', source: null });
    expect(typedTarget(g, '').source).toBeNull();
  });

  it('says when a goal adds up the goals below it (LIF-10)', () => {
    expect(formOf({ ...draftOf(kpi({ automatic: false }), 'company'), rollUp: true }).rollUp).toBe(true);
  });

  it('names what is missing before submitting', () => {
    const a = { ...draftOf(kpi(), 'team'), target: '10', weight: '60' };
    const b = { ...draftOf(kpi({ name: 'Units' }), 'team'), target: '', weight: '' };
    expect(openPoints([a, b])).toEqual({ noGoals: false, noTarget: ['Units'], noWeight: ['Units'], total: 60 });
    expect(openPoints([]).noGoals).toBe(true);
  });
});
