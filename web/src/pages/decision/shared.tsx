import type { ReactNode } from 'react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { PERMISSIONS } from '@erp/shared';
import type { DriverType, ScenarioStatus } from '@/features/decision/api';

/** "Nov 2026" from "2026-11", in the reader's language. */
export function monthLabel(ym: string | null | undefined): string {
  if (!ym) return '—';
  const [y, m] = ym.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, 1)).toLocaleDateString(undefined, { month: 'short', year: 'numeric', timeZone: 'UTC' });
}

export const num = (v: unknown): number => {
  const x = Number(v ?? 0);
  return Number.isFinite(x) ? x : 0;
};

export function amount(v: unknown, currency?: string | null, digits = 0): string {
  if (v == null || v === '') return '—';
  const n = num(v);
  try {
    return new Intl.NumberFormat(undefined, currency ? { style: 'currency', currency, currencyDisplay: 'code', maximumFractionDigits: digits, minimumFractionDigits: digits } : { maximumFractionDigits: digits, minimumFractionDigits: digits }).format(n);
  } catch {
    return n.toLocaleString(undefined, { maximumFractionDigits: digits });
  }
}

export function signed(v: unknown, currency?: string | null, digits = 0): string {
  const n = num(v);
  return `${n > 0 ? '+' : ''}${amount(n, currency, digits)}`;
}

export function pct(v: unknown, digits = 1): string {
  if (v == null || v === '') return '—';
  return `${num(v).toLocaleString(undefined, { maximumFractionDigits: digits })}%`;
}

/** Tone class of a change: up is good unless {@code lowerIsBetter}. */
export function changeTone(v: unknown, lowerIsBetter = false): string {
  const n = num(v);
  if (n === 0) return 'text-muted-foreground';
  return (n > 0) !== lowerIsBetter ? 'text-emerald-600 dark:text-emerald-400' : 'text-rose-600 dark:text-rose-400';
}

export const DRIVER_TYPES: DriverType[] = [
  'volume_pct', 'price_pct', 'deductions_pts', 'unit_cost_pct', 'fixed_cost_pct', 'account_pct', 'account_amount', 'new_fixed_cost', 'new_income',
];

export function driverLabel(t: DriverType): string {
  switch (t) {
    case 'volume_pct': return tx('Sales volume (%)');
    case 'price_pct': return tx('Selling prices (%)');
    case 'deductions_pts': return tx('Discounts and returns (points of revenue)');
    case 'unit_cost_pct': return tx('Purchase cost per unit (%)');
    case 'fixed_cost_pct': return tx('Fixed costs (%)');
    case 'account_pct': return tx('One account (%)');
    case 'account_amount': return tx('One account (amount a month)');
    case 'new_fixed_cost': return tx('New fixed cost (a month)');
    case 'new_income': return tx('New income (a month)');
  }
}

export function warningText(code: string): string {
  switch (code) {
    case 'FEW_BASE_MONTHS': return tx('Fewer complete months than asked for: the base is the average of the months there are.');
    case 'PROFILE_FALLBACK': return tx('Fewer than 12 complete months: the average is used instead of last year\'s months.');
    case 'CROSS_EFFECTS_ENTERED': return tx('Cross effects between products are your own estimates.');
    default: return code;
  }
}

export function flagText(code: string): string {
  switch (code) {
    case 'NO_SALES': return tx('No sales in the period: list and cost price used');
    case 'ESTIMATED_COST': return tx('Cost partly from the product\'s cost price');
    case 'VOLUME_HELD': return tx('Volume held: no elasticity given');
    case 'BELOW_MINIMUM_PRICE': return tx('Below the minimum profitable price');
    case 'TARGET_NOT_REACHABLE': return tx('The target margin cannot be reached');
    case 'ABOVE_COMPETITOR': return tx('Above the competitor\'s price');
    default: return code;
  }
}

export function elasticityReason(code: string | null): string {
  switch (code) {
    case 'TOO_FEW_MONTHS': return tx('Too few months with sales to estimate');
    case 'PRICE_TOO_STABLE': return tx('The price hardly changed, so there is nothing to learn from');
    case 'POOR_FIT': return tx('Price explains too little of the changes in volume');
    case 'NOT_NEGATIVE': return tx('Volume did not fall when the price rose');
    default: return tx('Estimate accepted');
  }
}

export function kindLabel(k: string): string {
  switch (k) {
    case 'business': return tx('Business');
    case 'pricing': return tx('Pricing');
    case 'cashflow': return tx('Cash flow');
    case 'working_capital': return tx('Working capital');
    case 'expansion': return tx('Expansion');
    default: return k;
  }
}

export function statusLabel(s: ScenarioStatus): string {
  return s === 'draft' ? tx('Draft') : s === 'final' ? tx('Final') : tx('Archived');
}

export function Pill({ tone, children }: { tone: 'muted' | 'info' | 'good' | 'warn' | 'bad'; children: ReactNode }) {
  const cls = {
    muted: 'bg-muted text-muted-foreground',
    info: 'bg-sky-100 text-sky-800 dark:bg-sky-500/15 dark:text-sky-300',
    good: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-500/15 dark:text-emerald-300',
    warn: 'bg-amber-100 text-amber-800 dark:bg-amber-500/15 dark:text-amber-300',
    bad: 'bg-rose-100 text-rose-800 dark:bg-rose-500/15 dark:text-rose-300',
  }[tone];
  return <span className={cn('inline-flex items-center rounded-full px-2 py-0.5 text-[11px] font-medium', cls)}>{children}</span>;
}

export function statusTone(s: ScenarioStatus): 'muted' | 'good' | 'info' {
  return s === 'final' ? 'good' : s === 'draft' ? 'info' : 'muted';
}

/** The caller's Decision Center rights. */
export function useDecisionRights() {
  const has = useAuthStore((s) => s.hasPermission);
  const finance = has(PERMISSIONS.decision.finance);
  return {
    finance,
    simulate: finance && has(PERMISSIONS.decision.simulate),
    approve: finance && has(PERMISSIONS.decision.approve),
    configure: has(PERMISSIONS.decision.configure),
    budget: has(PERMISSIONS.budget.create),
    customers: has(PERMISSIONS.decision.customers),
    scores: has(PERMISSIONS.decision.view) && has(PERMISSIONS.decision.simulate),
    requisition: has(PERMISSIONS.decision.approve) && has(PERMISSIONS.procurement.purchaseRequest.create),
    act: has(PERMISSIONS.decision.view) && has(PERMISSIONS.decision.simulate),
    decide: has(PERMISSIONS.decision.approve),
    advisor: has(PERMISSIONS.decision.view) && has(PERMISSIONS.decision.advisor),
  };
}

/** A native select, which follows the page direction in every language. */
export function NativeSelect({ value, onChange, children, label, className, disabled }: { value: string; onChange: (v: string) => void; children: ReactNode; label: string; className?: string; disabled?: boolean }) {
  return (
    <select aria-label={label} className={cn('h-9 rounded-md border bg-background px-2 text-sm', className)} value={value} disabled={disabled}
      onChange={(e) => onChange(e.target.value)}>
      {children}
    </select>
  );
}

/** A baseline's note; the one a new scenario writes ("For scenario …") is shown in the reader's language. */
export function baselineNote(note: string | null | undefined): string {
  if (!note) return '';
  return note.startsWith('For scenario ') ? `${tx('For scenario')} ${note.slice('For scenario '.length)}` : note;
}
