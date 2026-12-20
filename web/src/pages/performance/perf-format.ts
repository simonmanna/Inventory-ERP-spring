import type { Tone } from '@/components/list';
import type {
  ApprovalDocument, Approver, ExistingTarget, FilterKey, Goal, Level, Measured, Method, PeriodType, Progress, ScorecardRow,
  ScorecardStatus, TargetVersion, Unit,
} from '@/features/performance/api';
import { dateAs, money, wallDate, wallDay } from '@/lib/format';
import { currentLang, tx } from '@/lib/i18n/tx';

/** Names and figures of the performance screens. */

export const LEVEL_LABEL: Record<Level, string> = {
  company: tx('Company'), department: tx('Department'), team: tx('Team'), employee: tx('Employee'),
};

export const PERIOD_LABEL: Record<PeriodType, string> = {
  week: tx('Week'), month: tx('Month'), quarter: tx('Quarter'), year: tx('Year'),
};

export const STATUS_LABEL: Record<ScorecardStatus, string> = {
  draft: tx('Draft'), submitted: tx('Waiting for approval'), active: tx('Active'), review: tx('To be evaluated'),
  evaluated: tx('Evaluation waits for approval'), closed: tx('Closed'), cancelled: tx('Cancelled'),
};

export const STATUS_TONE: Record<ScorecardStatus, Tone> = {
  draft: 'neutral', submitted: 'warning', active: 'info', review: 'accent', evaluated: 'warning', closed: 'success', cancelled: 'neutral',
};

export const PROGRESS_LABEL: Record<Progress, string> = {
  ahead: tx('Ahead'), on_track: tx('On track'), at_risk: tx('At risk'), behind: tx('Behind'), no_data: tx('No data'),
  too_early: tx('Too early'),
};

export const PROGRESS_TONE: Record<Progress, Tone> = {
  ahead: 'success', on_track: 'success', at_risk: 'warning', behind: 'danger', no_data: 'neutral', too_early: 'neutral',
};

/** Colour of the bar; the word beside it always says the same. */
export const PROGRESS_BAR: Record<Progress, string> = {
  ahead: 'bg-emerald-500', on_track: 'bg-emerald-500', at_risk: 'bg-amber-500', behind: 'bg-rose-500', no_data: 'bg-muted-foreground/40',
  too_early: 'bg-sky-500',
};

export const METHOD_LABEL: Record<Method, string> = {
  sum: tx('Sum'), count: tx('Count'), average: tx('Average'), ratio: tx('Ratio'), difference: tx('Difference'), closing: tx('Closing balance'),
};

export const METHOD_HINT: Record<Method, string> = {
  sum: tx('Adds up, like net sales'),
  count: tx('Number of records, like new customers'),
  average: tx('First part ÷ second part, like days per order'),
  ratio: tx('First part ÷ second part in percent, like days present ÷ days expected'),
  difference: tx('First part − second part, like sales − cost'),
  closing: tx('The value on the last day, like overdue debt'),
};

export const UNIT_LABEL: Record<Unit, string> = {
  money: tx('Money'), number: tx('Number'), percent: tx('Percent'), days: tx('Days'), times: tx('Times (×)'), other: tx('Your own unit'),
};

export const FILTER_LABEL: Record<FilterKey, string> = {
  branchId: tx('Branch'), productCategoryId: tx('Product category'), costCenterId: tx('Cost centre'), projectId: tx('Project'),
  departmentId: tx('Department'), budgetId: tx('Budget'),
};

export const AREA_LABEL: Record<string, string> = {
  sales: tx('Sales'), finance: tx('Finance'), stock: tx('Stock'), purchasing: tx('Purchasing'), staff: tx('Staff'), projects: tx('Projects'),
};

export const areaLabel = (area: string) => AREA_LABEL[area] ?? area;

export const DOCUMENT_LABEL: Record<ApprovalDocument, string> = {
  performance_targets: tx('Targets'), performance_target_change: tx('Target changes'), performance_evaluation: tx('Evaluation'),
};

/** A target that exists already (LIF-11). */
export const SOURCE_LABEL: Record<ExistingTarget['kind'], string> = { sales_target: tx('Sales target'), budget: tx('Approved budget') };

export const APPROVER_LABEL: Record<Approver, string> = {
  department_manager: tx('Department manager'), line_manager: tx('Line manager of the person who asks'), role: tx('Role'), user: tx('Named people'),
  permission: tx('Anybody with the permission to approve'),
};

export const TARGET_STATE: Record<TargetVersion['state'], { label: string; tone: Tone }> = {
  proposed: { label: tx('Waiting for approval'), tone: 'warning' },
  in_force: { label: tx('In force'), tone: 'success' },
  replaced: { label: tx('Replaced'), tone: 'neutral' },
  rejected: { label: tx('Rejected'), tone: 'danger' },
  withdrawn: { label: tx('Withdrawn'), tone: 'neutral' },
};

/** "November 2026", "Week of 2 Nov 2026", "Jan – Mar 2026", "2026/27" in the reader's language. */
export function periodLabel(type: PeriodType, start: string, end: string): string {
  const from = wallDay(start);
  const to = wallDay(end);
  const lang = currentLang();
  if (type === 'week') {
    return tx('Week of {{day}}', { day: dateAs(from, { day: 'numeric', month: 'short', year: 'numeric' }, lang) });
  }
  if (type === 'month') return dateAs(from, { month: 'long', year: 'numeric' }, lang);
  if (type === 'quarter') {
    return `${dateAs(from, { month: 'short' }, lang)} – ${dateAs(to, { month: 'short', year: 'numeric' }, lang)}`;
  }
  return from.getFullYear() === to.getFullYear() ? String(from.getFullYear())
    : `${from.getFullYear()}/${String(to.getFullYear() % 100).padStart(2, '0')}`;
}

/** The same for the head of a column: "2 Nov", "Nov 26", "Oct – Dec 26", "2026/27". */
export function shortPeriod(type: PeriodType, start: string, end: string): string {
  const from = wallDay(start);
  const lang = currentLang();
  if (type === 'week') return dateAs(from, { day: 'numeric', month: 'short' }, lang);
  if (type === 'month') return dateAs(from, { month: 'short', year: '2-digit' }, lang);
  if (type === 'quarter') {
    return `${dateAs(from, { month: 'short' }, lang)} – ${dateAs(wallDay(end), { month: 'short', year: '2-digit' }, lang)}`;
  }
  return periodLabel(type, start, end);
}

/** While the period runs, the rating only says where things stand today. */
export const ratingNow = (card: Pick<ScorecardRow, 'rating' | 'status'>) =>
  card.rating && (card.status === 'active' ? tx('So far: {{rating}}', { rating: tx(card.rating) }) : tx(card.rating));

export const percent = (v: number | null | undefined, digits = 1) =>
  v === null || v === undefined ? '—' : `${v.toLocaleString(undefined, { minimumFractionDigits: digits, maximumFractionDigits: digits })}%`;

/** A figure in the unit of its KPI: money in the company's currency, "88.9%", "3 days", "4.2×", "12 kg". */
export function figure(v: number | null | undefined, m: Measured): string {
  if (v === null || v === undefined) return '—';
  const plain = v.toLocaleString(undefined, { maximumFractionDigits: 2 });
  switch (m.unit) {
    case 'money': return money(v);
    case 'percent': return percent(v);
    case 'days': return tx('{{n}} days', { n: plain });
    case 'times': return `${plain}×`;
    case 'other': return m.unitLabel ? `${plain} ${m.unitLabel}` : plain;
    default: return plain;
  }
}

/** The same with its sign, for a difference. The mark in front keeps the sign before the number in Arabic too. */
export const signed = (v: number | null | undefined, m: Measured) =>
  v === null || v === undefined ? '—' : `\u200e${v > 0 ? '+' : ''}${figure(v, m)}`;

/** Average, ratio and difference are made of two parts. */
export const twoParts = (m: Method) => m === 'average' || m === 'ratio' || m === 'difference';

/** Grows during the period, so it is compared with the part of the target expected by now. A ratio in times does too. */
export const buildsUp = ({ method: m, unit }: { method: Method; unit: string }) => m === 'sum' || m === 'count' || m === 'difference' || (m === 'ratio' && unit === 'times');

/** What one goal measures: whose results, and limited to what. */
export function measures(g: Pick<Goal, 'scope' | 'filters'>): string {
  const whose = g.scope === 'company' ? tx('Whole company') : tx('Own people');
  return [whose, ...g.filters.map((f) => `${FILTER_LABEL[f.key]}: ${f.name ?? '—'}`)].join(' · ');
}

export const dayRange = (start: string, end: string) => `${wallDate(start)} – ${wallDate(end)}`;
