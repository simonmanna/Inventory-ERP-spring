import { describe, expect, it } from 'vitest';
import type { DashboardKpi, ReportDashboard } from '@/features/sales/report-center-api';
import { buildInsights } from './insights';

const kpi = (key: string, value: number | null, sub: DashboardKpi['sub'] = null): DashboardKpi => ({ key, label: key, value, type: 'money', sub, report: '' });
const dash = (kpis: DashboardKpi[], topCustomers: unknown[] = []) => ({ kpis, topCustomers }) as unknown as ReportDashboard;
const read = (d: ReportDashboard) => buildInsights(d, undefined, (v) => `UGX ${v}`);

describe('the dashboard in words', () => {
  it('starts with what needs attention', () => {
    const lines = read(dash([kpi('revenue', 1000, 12), kpi('overdue', 300, 4), kpi('outstanding', 500), kpi('target', 80), kpi('margin', 400, 40)]));
    expect(lines.map((l) => l.key)).toEqual(['overdue', 'target', 'revenue', 'margin']);
    expect(lines[0].text).toBe('UGX 300 is overdue across 4 invoices.');
  });

  it('says which way sales went', () => {
    expect(read(dash([kpi('revenue', 1000, -5)]))[0]).toMatchObject({ tone: 'warn', text: 'Net sales are down 5% on the previous period.' });
    expect(read(dash([kpi('revenue', 1000, 5)]))[0]).toMatchObject({ tone: 'good', text: 'Net sales are up 5% on the previous period.' });
  });

  it('says nothing about a figure that is missing', () => {
    expect(read(dash([kpi('revenue', 1000), kpi('target', null)]))).toEqual([]);
    expect(read(dash([kpi('revenue', 0)])).map((l) => l.text)).toEqual(['No sales recorded in this period.']);
  });

  it('names the biggest customer and leaves out sales without one', () => {
    const top = [{ id: null, label: '(none)', revenue: 900 }, { id: 'c1', label: 'Acme', revenue: 250 }];
    expect(read(dash([kpi('revenue', 1000)], top))[0].text).toBe('Acme is the biggest customer, at 25% of net sales.');
  });
});
