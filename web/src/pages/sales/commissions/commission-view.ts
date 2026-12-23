import { date } from '@/lib/format';
import { companyClock } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import type { ReportParams, ReportResult, ReportRow } from '@/features/sales/report-center-api';
import { col, localReport, sumOf, wants } from '../reports/local-report';
import { monthName } from '../reports/report-format';

/** Commission statements, rules and targets (ADR-S011 S9, SG-11, SG-12) as the server sends them. */
export interface Statement {
  id: string; number: string; salespersonId: string; salespersonName: string; periodStart: string; status: 'draft' | 'approved' | 'paid' | 'cancelled'; total: number; payrollInputId: string | null;
}
export interface Tier { from: number; rate: number }
export interface Rule {
  id: string; name: string; salespersonId: string | null; salespersonName: string | null; teamId: string | null; teamName: string | null;
  productCategoryId: string | null; productCategoryName: string | null; productName: string | null; partnerName: string | null; partnerCategoryName: string | null;
  basis: 'invoiced' | 'paid'; method: string; rate: number; priority: number; isActive: boolean; validFrom: string | null; validTo: string | null;
  tiers: Tier[] | null; splits: Array<{ salespersonId: string; percent: number }> | null;
}
export type TargetStatus = 'achieved' | 'on_track' | 'behind' | 'missed' | 'no_target';
export interface Target {
  id: string; month: string; periodEnd: string | null; periodEndDate: string; periodType: string; metric: string;
  salespersonId: string | null; salespersonName: string | null; teamId: string | null; teamName: string | null; branchId: string | null; branchName: string | null;
  productCategoryId: string | null; productCategoryName: string | null; amount: number; actualAmount: number; dueAmount: number; achievementPercent: number | null; status: TargetStatus;
}

export const METRICS: Array<[string, string]> = [
  ['revenue', tx('Revenue')], ['gross_profit', tx('Gross profit')], ['collection', tx('Collections')], ['new_customers', tx('New customers')], ['order_count', tx('Number of orders')], ['order_value', tx('Order value')],
];
/** Measures that count something instead of adding up money. */
const COUNTED = ['new_customers', 'order_count'];
export const PERIOD_TYPES: Array<[string, string]> = [['week', tx('Week')], ['month', tx('Month')], ['quarter', tx('Quarter')], ['year', tx('Year')], ['custom', tx('Own dates')]];
export const METHODS: Array<[string, string]> = [['percent_revenue', tx('% of revenue')], ['percent_margin', tx('% of margin')], ['per_unit', tx('per unit')]];
export const nameIn = (list: Array<[string, string]>, key: string) => list.find(([k]) => k === key)?.[1] ?? key;

// ------------------------------------------------------------------ months

const ym = (y: number, m: number) => { const d = new Date(y, m, 1); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`; };
export const thisMonth = () => { const t = companyClock(); return ym(t.getFullYear(), t.getMonth()); };
/** Months from `ahead` in the future back to `back` in the past, newest first. */
export function months(back: number, ahead: number): string[] {
  const t = companyClock();
  return Array.from({ length: back + ahead + 1 }, (_, i) => ym(t.getFullYear(), t.getMonth() + ahead - i));
}
/** A whole month, quarter or year by its name, any other days as they are. */
export function periodText(from: string, to: string): string {
  const [y, m] = from.split('-').map(Number);
  const ends = (month: number) => { const d = new Date(y, month, 0); return `${y}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` === to; };
  if (from.endsWith('-01') && ends(m)) return monthName(from.slice(0, 7));
  if (from.endsWith('-01') && m % 3 === 1 && ends(m + 2)) return `Q${(m + 2) / 3} ${y}`;
  return from.endsWith('-01-01') && ends(12) ? String(y) : `${date(from)} – ${date(to)}`;
}
/** The first day of the week, month, quarter or year `day` is in; a period with its own dates starts on the day itself. */
export function periodStart(type: string, day: string): string {
  const [y, m, d] = day.split('-').map(Number);
  const at = (x: Date) => `${x.getFullYear()}-${String(x.getMonth() + 1).padStart(2, '0')}-${String(x.getDate()).padStart(2, '0')}`;
  switch (type) {
    case 'week': return at(new Date(y, m - 1, d - ((new Date(y, m - 1, d).getDay() + 6) % 7)));
    case 'month': return at(new Date(y, m - 1, 1));
    case 'quarter': return at(new Date(y, Math.floor((m - 1) / 3) * 3, 1));
    case 'year': return at(new Date(y, 0, 1));
    default: return day;
  }
}

/** The last day of the week, month, quarter or year that starts on `start`. */
function periodEnd(type: string, start: string): string {
  const [y, m, d] = start.split('-').map(Number);
  const months = { month: 1, quarter: 3, year: 12 }[type] ?? 0;
  const x = type === 'week' ? new Date(y, m - 1, d + 6) : new Date(y, m - 1 + months, 0);
  return `${x.getFullYear()}-${String(x.getMonth() + 1).padStart(2, '0')}-${String(x.getDate()).padStart(2, '0')}`;
}

/** What a target is set for. Days that are no whole week, month, quarter or year are dates of its own, whatever type is stored with them. */
export function kindOf({ month, periodEndDate, periodType = 'month' }: Partial<Target>): string {
  if (!month || !periodEndDate) return periodType;
  const from = month.slice(0, 10);
  return periodType !== 'custom' && periodStart(periodType, from) === from && periodEnd(periodType, from) === periodEndDate.slice(0, 10) ? periodType : 'custom';
}

/** What is saved of the period in the form: nothing while it is the one the target has, so a new amount never moves it. */
export function periodPatch(target: Partial<Target>, form: { periodType: string; from: string; to: string }): Record<string, unknown> {
  const own = form.periodType === 'custom';
  const start = periodStart(form.periodType, form.from);
  const same = !!target.id && form.periodType === kindOf(target) && start === target.month?.slice(0, 10) && (!own || form.to === target.periodEndDate?.slice(0, 10));
  return same ? {} : { periodType: form.periodType, periodStart: start, periodEnd: own ? form.to : null };
}

// ------------------------------------------------------------------ filters

export const pickStatements = (rows: Statement[], s: ReportParams) => rows.filter((r) =>
  (!s.month || r.periodStart.startsWith(s.month)) && wants(s.salespersonId, r.salespersonId) && wants(s.status, r.status));

export const pickTargets = (rows: Target[], s: ReportParams) => rows.filter((t) =>
  wants(s.metric, t.metric) && wants(s.salespersonId, t.salespersonId) && wants(s.teamId, t.teamId) && wants(s.branchId, t.branchId) && wants(s.status, t.status));

export const pickRules = (rows: Rule[], s: ReportParams) => rows.filter((r) =>
  wants(s.salespersonId, r.salespersonId) && wants(s.basis, r.basis) && (!s.status || (s.status === 'active') === r.isActive));

// ------------------------------------------------------------------ tables

const total = (rows: Statement[]) => sumOf(rows, (r) => r.total);
const counted = (n: number) => `${n} ${n === 1 ? tx('statement') : tx('statements')}`;

/** Statements with what they add up to; a cancelled one is listed and not counted. */
export function statementsReport(rows: Statement[], applied: ReportResult['applied'] = []): ReportResult {
  const live = rows.filter((r) => r.status !== 'cancelled');
  const draft = live.filter((r) => r.status === 'draft');
  const approved = live.filter((r) => r.status === 'approved');
  const paid = live.filter((r) => r.status === 'paid');
  return localReport('commission-statements', 'Commission statements', {
    applied,
    columns: [col('number', 'Number', 'text'), col('salesperson', 'Salesperson', 'text'), col('month', 'Month', 'month'), col('total', 'Total', 'money'), col('status', 'Status', 'status'), col('payroll', 'Payroll', 'text')],
    rows: rows.map((s) => ({ id: s.id, number: s.number, salesperson: s.salespersonName, month: s.periodStart.slice(0, 7), total: Number(s.total), status: s.status, payroll: s.payrollInputId ? tx('in payroll') : '' })),
    totals: rows.length ? { number: 'Total', total: total(live) } : {},
    kpis: [
      { key: 'statements', label: 'Statements', value: live.length, type: 'count', hint: null },
      { key: 'total', label: 'Total', value: total(live), type: 'money', hint: null },
      { key: 'draft', label: 'Waiting for approval', value: total(draft), type: 'money', hint: counted(draft.length) },
      { key: 'approved', label: 'Approved, not marked paid', value: total(approved), type: 'money', hint: counted(approved.length) },
      { key: 'paid', label: 'Paid', value: total(paid), type: 'money', hint: counted(paid.length) },
    ],
    notes: rows.length > live.length ? ['Cancelled statements are listed and not counted.'] : [],
  });
}

export const scopeOf = (t: Pick<Target, 'salespersonName' | 'teamName' | 'branchName' | 'productCategoryName'>) =>
  [t.salespersonName, t.teamName, t.branchName, t.productCategoryName].filter(Boolean).join(' · ') || tx('Whole company');

/** Targets with their actuals. They overlap (a salesperson's is part of the company's), so nothing is added up. */
export function targetsReport(rows: Target[], applied: ReportResult['applied'] = []): ReportResult {
  const n = (s: TargetStatus) => rows.filter((t) => t.status === s).length;
  return localReport('sales-targets', 'Sales targets', {
    applied,
    columns: [
      col('scope', 'For', 'text'), col('measure', 'Measure', 'text'), col('period', 'Period', 'text'), col('target', 'Target', 'auto'), col('due', 'Target to date', 'auto'), col('actual', 'Actual', 'auto'),
      col('remaining', 'Remaining', 'auto'), col('achievement', 'Achieved %', 'percent'), col('status', 'Status', 'status'),
    ],
    rows: rows.map((t): ReportRow => ({
      id: t.id, type: COUNTED.includes(t.metric) ? 'count' : 'money', scope: scopeOf(t), measure: nameIn(METRICS, t.metric), period: periodText(t.month, t.periodEndDate),
      target: Number(t.amount), due: Number(t.dueAmount), actual: Number(t.actualAmount), remaining: Math.max(0, Number(t.amount) - Number(t.actualAmount)), achievement: t.achievementPercent, status: t.status,
    })),
    kpis: [
      { key: 'targets', label: 'Targets', value: rows.length, type: 'count', hint: null }, { key: 'achieved', label: 'Targets met', value: n('achieved'), type: 'count', hint: null },
      { key: 'on_track', label: 'On track', value: n('on_track'), type: 'count', hint: null }, { key: 'behind', label: 'Behind', value: n('behind'), type: 'count', hint: null },
      { key: 'missed', label: 'Missed', value: n('missed'), type: 'count', hint: null },
    ],
    notes: ['Actuals cover the whole period of a target, up to today. Target to date is the part of it that the days so far should have brought.'],
  });
}

/** Tiers as they are typed: "0:1, 1000000:2". */
export const tierText = (tiers: Tier[] | null) => (tiers ?? []).map((t) => `${t.from}:${t.rate}`).join(', ');
/** "0:1, 1000000:2" as tiers; null when it does not read as such. */
export function parseTiers(text: string): Tier[] | null {
  const out: Tier[] = [];
  for (const part of text.split(',').map((x) => x.trim()).filter(Boolean)) {
    const m = /^(\d+(?:\.\d+)?)\s*:\s*(\d+(?:\.\d+)?)$/.exec(part);
    if (!m) return null;
    out.push({ from: Number(m[1]), rate: Number(m[2]) });
  }
  return out;
}

export function rulesReport(rows: Rule[], applied: ReportResult['applied'] = []): ReportResult {
  return localReport('commission-rules', 'Commission rules', {
    applied,
    columns: [
      col('name', 'Name', 'text'), col('who', 'Salesperson', 'text'), col('what', 'Applies to', 'text'), col('basis', 'Basis', 'text'), col('rate', 'Rate', 'text'), col('tiers', 'Tiers', 'text'),
      col('valid', 'Valid', 'text'), col('priority', 'Priority', 'count'), col('status', 'Status', 'status'),
    ],
    rows: rows.map((r) => ({
      id: r.id, name: r.name, who: ([r.salespersonName, r.teamName].filter(Boolean).join(' · ') || tx('Everyone')) + (r.splits?.length ? ` · ${tx('split')}` : ''),
      what: [r.productName, r.productCategoryName, r.partnerName, r.partnerCategoryName].filter(Boolean).join(' · ') || tx('All sales'), basis: r.basis === 'paid' ? tx('Paid') : tx('Invoiced'),
      rate: `${Number(r.rate)} ${nameIn(METHODS, r.method)}`, tiers: (r.tiers ?? []).map((t) => tx('from {{amount}}: {{rate}}', { amount: Number(t.from).toLocaleString(), rate: Number(t.rate) })).join(' · '), valid: r.validFrom && r.validTo ? periodText(r.validFrom.slice(0, 10), r.validTo.slice(0, 10)) : r.validFrom || r.validTo ? `${r.validFrom ? date(r.validFrom) : '…'} – ${r.validTo ? date(r.validTo) : '…'}` : tx('Always'),
      priority: r.priority, status: r.isActive ? 'active' : 'inactive',
    })),
  });
}

/** Words of the tables above, for the translators. */
export const COMMISSION_WORDS = [
  tx('Commission statements'), tx('Statements'), tx('Approved, not marked paid'), tx('Waiting for approval'), tx('Cancelled statements are listed and not counted.'), tx('Payroll'), tx('Sales targets'),
  tx('Targets'), tx('Targets met'), tx('On track'), tx('Behind'), tx('Missed'), tx('Target to date'), tx('Remaining'), tx('Achieved %'), tx('Achieved'), tx('For'), tx('Applies to'), tx('Tiers'), tx('Valid'), tx('Commission rules'),
  tx('Actuals cover the whole period of a target, up to today. Target to date is the part of it that the days so far should have brought.'), tx('Draft'), tx('Approved'), tx('Paid'), tx('Cancelled'), tx('Inactive'),
];
