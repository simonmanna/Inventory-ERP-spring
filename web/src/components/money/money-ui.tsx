import type { ReactNode } from 'react';
import { Link, useLocation } from 'react-router';
import {
  AlertTriangle, ArrowDownLeft, ArrowLeftRight, ArrowUpRight, Banknote, BriefcaseBusiness, ChevronLeft, ChevronRight, CircleDashed, CreditCard,
  HandCoins, Landmark, LayoutDashboard, Receipt, RotateCcw, ScrollText, ShoppingBag, Smartphone, SlidersHorizontal,
  Truck, Users, Vault, Wallet, KeyRound, type LucideIcon,
} from 'lucide-react';
import { cn } from '@/lib/utils';
import { money, useOrgCurrency } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { tx } from '@/lib/i18n/tx';
import { MONEY_SECTIONS, moneySectionOf } from '@/lib/money-sections';
import { addDays, useOrgTimezone, ymdInZone } from '@/lib/dates';

// ───────────────────────────── Amounts ─────────────────────────────

/** Formats an amount with an explicit currency code; never guesses one. */
export function formatAmount(value: string | number | null | undefined, currency?: string | null): string {
  if (value === null || value === undefined || value === '') return '—';
  const n = Number(value);
  if (!Number.isFinite(n)) return '—';
  const digits = Number.isInteger(n) ? 0 : 2;
  const num = new Intl.NumberFormat(undefined, { minimumFractionDigits: digits, maximumFractionDigits: 2 }).format(Math.abs(n));
  return `${n < 0 ? '−' : ''}${currency ? `${currency} ` : ''}${num}`;
}

/** Currency for an amount: the amount's own code → org base currency → none. */
export function useAmountCurrency(code?: string | null): string | null {
  const org = useOrgCurrency();
  return code || org || null;
}

export function MoneyAmount({
  value, currency, sign, className, muted,
}: {
  value: string | number | null | undefined;
  currency?: string | null;
  /** `in` prefixes "+", `out` prefixes "−"; omit to show the value as-is. */
  sign?: 'in' | 'out' | 'none';
  className?: string;
  muted?: boolean;
}) {
  const code = useAmountCurrency(currency);
  const n = Math.abs(Number(value ?? 0));
  const prefix = sign === 'in' ? '+ ' : sign === 'out' ? '− ' : '';
  const text = sign && sign !== 'none' ? `${prefix}${formatAmount(n, code)}` : formatAmount(value, code);
  return (
    <span className={cn('tabular-nums whitespace-nowrap', muted && 'text-muted-foreground', className)}>
      {text}
      {!code ? <span className="ml-1 text-[10px] font-normal text-amber-700">{tx('(currency unavailable)')}</span> : null}
    </span>
  );
}

export { money };

// ───────────────────────────── Organisation calendar ─────────────────────────────

export { addDays, useOrgTimezone };

/**
 * Today in the organisation's calendar. "Today" everywhere in Cash and Banks
 * means this date, so a 01:30 Kampala sale is today's sale in Kampala even when
 * the browser or the server clock is on UTC.
 */
export function useOrgToday(): string {
  return ymdInZone(useOrgTimezone());
}

// ───────────────────────────── Account types ─────────────────────────────

const ACCOUNT_TYPE_META: Record<string, { label: string; icon: LucideIcon; tone: string }> = {
  drawers: { label: tx('Register drawers'), icon: Banknote, tone: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-300' },
  cash: { label: tx('Cash & safe'), icon: Vault, tone: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-300' },
  bank: { label: tx('Bank'), icon: Landmark, tone: 'bg-sky-100 text-sky-800 dark:bg-sky-950 dark:text-sky-300' },
  mobile_money: { label: tx('Mobile money'), icon: Smartphone, tone: 'bg-amber-100 text-amber-800 dark:bg-amber-950 dark:text-amber-300' },
  petty_cash: { label: tx('Petty cash'), icon: Wallet, tone: 'bg-violet-100 text-violet-800 dark:bg-violet-950 dark:text-violet-300' },
  current_asset: { label: tx('Card clearing'), icon: CreditCard, tone: 'bg-slate-100 text-slate-700 dark:bg-slate-800 dark:text-slate-300' },
};

export const accountTypeLabel = (key?: string | null) => ACCOUNT_TYPE_META[key ?? '']?.label ?? (key ? key.replace(/_/g, ' ') : 'Other');

export function AccountTypeIcon({ type, className }: { type?: string | null; className?: string }) {
  const meta = ACCOUNT_TYPE_META[type ?? ''] ?? { icon: Wallet, tone: 'bg-muted text-muted-foreground' };
  const Icon = meta.icon;
  return (
    <span className={cn('inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-lg', meta.tone, className)} aria-hidden>
      <Icon className="h-4 w-4" />
    </span>
  );
}

// ───────────────────────────── Categories & direction ─────────────────────────────

const CATEGORY_ICON: Record<string, LucideIcon> = {
  pos_sales: ShoppingBag,
  customer_receipts: HandCoins,
  refunds: RotateCcw,
  supplier_payments: Truck,
  expenses: Receipt,
  payroll: Users,
  transfers: ArrowLeftRight,
  deposits: ArrowDownLeft,
  withdrawals: ArrowUpRight,
  cash_drawer: Banknote,
  tender_settlement: Landmark,
  rental: KeyRound,
  adjustments: SlidersHorizontal,
  other: CircleDashed,
};

export function CategoryBadge({ category, label }: { category: string; label: string }) {
  const Icon = CATEGORY_ICON[category] ?? ScrollText;
  return (
    <span className="inline-flex items-center gap-1.5 rounded-md border bg-background px-2 py-0.5 text-xs font-medium text-foreground">
      <Icon className="h-3.5 w-3.5 text-muted-foreground" aria-hidden />
      {label}
    </span>
  );
}

export const DIRECTION_META: Record<string, { label: string; className: string; icon: LucideIcon }> = {
  in: { label: tx('Money in'), className: 'text-emerald-700 dark:text-emerald-400', icon: ArrowDownLeft },
  out: { label: tx('Money out'), className: 'text-rose-700 dark:text-rose-400', icon: ArrowUpRight },
  internal: { label: tx('Moved between accounts'), className: 'text-sky-700 dark:text-sky-400', icon: ArrowLeftRight },
  adjustment: { label: tx('Adjustment'), className: 'text-amber-700 dark:text-amber-400', icon: SlidersHorizontal },
};

export function DirectionLabel({ direction }: { direction: string }) {
  const meta = DIRECTION_META[direction] ?? DIRECTION_META.adjustment;
  const Icon = meta.icon;
  return (
    <span className={cn('inline-flex items-center gap-1 text-xs font-medium', meta.className)}>
      <Icon className="h-3.5 w-3.5" aria-hidden /> {meta.label}
    </span>
  );
}

// ───────────────────────────── Layout ─────────────────────────────

export function StatCard({
  label, value, hint, icon: Icon, onClick, tone = 'default', children,
}: {
  label: string;
  value: ReactNode;
  hint?: ReactNode;
  icon?: LucideIcon;
  onClick?: () => void;
  tone?: 'default' | 'primary';
  children?: ReactNode;
}) {
  const Comp = onClick ? 'button' : 'div';
  return (
    <Comp
      type={onClick ? 'button' : undefined}
      onClick={onClick}
      className={cn(
        'flex min-h-[44px] w-full flex-col gap-1 rounded-xl border bg-card p-4 text-left shadow-sm transition-colors',
        onClick && 'hover:border-primary/50 hover:bg-accent/40 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
        tone === 'primary' && 'border-primary/30 bg-primary/5',
      )}
    >
      <span className="flex items-center gap-2 text-xs font-medium text-muted-foreground">
        {Icon ? <Icon className="h-4 w-4" aria-hidden /> : null}
        {label}
      </span>
      <span className="text-lg font-semibold text-foreground">{value}</span>
      {hint ? <span className="text-xs text-muted-foreground">{hint}</span> : null}
      {children}
    </Comp>
  );
}

export function MoneyPageHeader({ title, description, actions }: { title: string; description?: string; actions?: ReactNode }) {
  return (
    <div className="flex flex-col gap-3 md:flex-row md:items-end md:justify-between">
      <div className="min-w-0">
        <h1 className="text-2xl font-semibold tracking-tight text-foreground">{title}</h1>
        {description ? <p className="mt-1 text-sm text-muted-foreground">{description}</p> : null}
      </div>
      {actions ? <div className="flex flex-wrap items-center gap-2 xl:shrink-0">{actions}</div> : null}
    </div>
  );
}

/** Each section says in a few words what it is for, so nobody has to open it to find out. */
const SECTION_TABS: { to: string; label: string; hint: string; icon: LucideIcon; permission: string }[] = [
  { to: MONEY_SECTIONS.overview, label: tx('Overview'), hint: tx('How much money we have now'), icon: LayoutDashboard, permission: PERMISSIONS.account.read },
  { to: MONEY_SECTIONS.accounts, label: tx('Accounts'), hint: tx('Each cash, bank and mobile-money account'), icon: Wallet, permission: PERMISSIONS.account.read },
  { to: MONEY_SECTIONS.activity, label: tx('Money Activity'), hint: tx('Money in, out and moved'), icon: ArrowLeftRight, permission: PERMISSIONS.account.read },
  { to: MONEY_SECTIONS.settlements, label: tx('Settlements'), hint: tx('Card and mobile money paid to the bank'), icon: Landmark, permission: PERMISSIONS.cashSession.reconcile },
];

/** Routed section navigation: real links (history, reload, deep links), styled as tabs. */
export function MoneySectionNav() {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const current = moneySectionOf(useLocation().pathname);
  return (
    <nav aria-label={tx('Cash and Banks sections')}>
      <ul className="grid grid-cols-2 gap-2 lg:grid-cols-4">
        {SECTION_TABS.filter((t) => hasPermission(t.permission)).map((t) => {
          const active = t.to === current;
          const Icon = t.icon;
          return (
            <li key={t.to}>
              <Link
                to={t.to}
                aria-current={active ? 'page' : undefined}
                className={cn(
                  'flex h-full min-h-[44px] items-center gap-3 rounded-xl border px-3 py-2.5 transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
                  active ? 'border-primary bg-primary/5' : 'bg-card hover:border-primary/50 hover:bg-accent/40',
                )}
              >
                <Icon className={cn('h-5 w-5 shrink-0', active ? 'text-primary' : 'text-muted-foreground')} aria-hidden />
                <span className="min-w-0">
                  <span className={cn('block text-sm font-semibold', active ? 'text-primary' : 'text-foreground')}>{t.label}</span>
                  <span className="hidden text-xs text-muted-foreground sm:block">{t.hint}</span>
                </span>
              </Link>
            </li>
          );
        })}
      </ul>
    </nav>
  );
}

/** One header for every section, so people always know where they are; the tabs say which section is open. */
export function MoneyPage({ description, actions, children }: { description?: string; actions?: ReactNode; children: ReactNode }) {
  return (
    <div className="mx-auto w-full max-w-7xl space-y-5 p-4 md:p-6">
      <MoneyPageHeader title={tx('Cash and Banks')} description={description} actions={actions} />
      <MoneySectionNav />
      {children}
    </div>
  );
}

/** A load failure with a way out — never an empty list or an endless spinner. */
export function LoadError({ message, onRetry, retrying }: { message: string; onRetry: () => void; retrying?: boolean }) {
  return (
    <div role="alert" className="flex flex-col gap-3 rounded-xl border border-destructive/40 bg-destructive/5 p-4 text-sm sm:flex-row sm:items-center sm:justify-between">
      <span className="flex items-start gap-2 text-destructive">
        <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />
        {message}
      </span>
      <Button variant="outline" className="min-h-[44px] self-start sm:self-auto" onClick={onRetry} disabled={retrying}>
        {retrying ? tx('Retrying…') : tx('Try again')}
      </Button>
    </div>
  );
}

export function Pager({ page, totalPages, onChange, summary }: { page: number; totalPages: number; onChange: (p: number) => void; summary?: ReactNode }) {
  return (
    <nav aria-label={tx('Pagination')} className="flex flex-col gap-2 text-sm sm:flex-row sm:items-center sm:justify-between">
      <span className="text-muted-foreground">{summary ?? tx('Page {{page}} of {{totalPages}}', { page, totalPages })}</span>
      <div className="grid grid-cols-2 gap-2 sm:flex">
        <Button variant="outline" className="min-h-[44px]" disabled={page <= 1} onClick={() => onChange(page - 1)}><ChevronLeft className="mr-1 h-4 w-4" aria-hidden /> {tx('Previous')}</Button>
        <Button variant="outline" className="min-h-[44px]" disabled={page >= totalPages} onClick={() => onChange(page + 1)}>{tx('Next')} <ChevronRight className="ml-1 h-4 w-4" aria-hidden /></Button>
      </div>
    </nav>
  );
}

export function EmptyState({ icon: Icon = BriefcaseBusiness, title, children }: { icon?: LucideIcon; title: string; children?: ReactNode }) {
  return (
    <div className="flex flex-col items-center justify-center gap-2 rounded-xl border border-dashed bg-card p-10 text-center">
      <Icon className="h-6 w-6 text-muted-foreground" aria-hidden />
      <p className="font-medium text-foreground">{title}</p>
      {children ? <div className="max-w-md text-sm text-muted-foreground">{children}</div> : null}
    </div>
  );
}
