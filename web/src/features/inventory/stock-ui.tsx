import { type ReactNode, useCallback } from 'react';
import { AlertTriangle, ArrowDownToLine, ArrowUpFromLine, type LucideIcon, Inbox } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { StatusPill, type Tone } from '@/components/list';
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog';
import { Skeleton } from '@/components/ui/skeleton';
import { lastLocation, type StockLocation, useStockLocations } from '@/features/inventory/locations';
import { useStaffOptions } from '@/features/inventory/staff-options';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';

/** The shared look of the inventory screens: tiles, status pills, empty states, document dialogs and facts. */

const tileTone: Record<Tone, string> = {
  neutral: 'bg-slate-100 text-slate-600 dark:bg-slate-500/15 dark:text-slate-300',
  info: 'bg-sky-100 text-sky-700 dark:bg-sky-500/15 dark:text-sky-300',
  success: 'bg-emerald-100 text-emerald-700 dark:bg-emerald-500/15 dark:text-emerald-300',
  warning: 'bg-amber-100 text-amber-700 dark:bg-amber-500/15 dark:text-amber-300',
  danger: 'bg-rose-100 text-rose-700 dark:bg-rose-500/15 dark:text-rose-300',
  accent: 'bg-violet-100 text-violet-700 dark:bg-violet-500/15 dark:text-violet-300',
};

/** A figure with its icon. With `onClick` it is a button that filters the list below it. */
export function StatTile({ icon: Icon, label, value, hint, tone = 'neutral', active, onClick, loading }: {
  icon: LucideIcon; label: string; value: ReactNode; hint?: ReactNode; tone?: Tone; active?: boolean;
  onClick?: () => void; loading?: boolean;
}) {
  const body = (
    <>
      <span className={cn('flex h-10 w-10 shrink-0 items-center justify-center rounded-xl', tileTone[tone])}>
        <Icon className="h-5 w-5" aria-hidden="true" />
      </span>
      <span className="min-w-0">
        <span className="block truncate text-xs font-medium text-muted-foreground">{label}</span>
        {loading ? <Skeleton className="mt-1 h-6 w-16" /> : <span className="block truncate text-xl font-bold tabular-nums">{value}</span>}
        {hint && <span className="block truncate text-xs text-muted-foreground">{hint}</span>}
      </span>
    </>
  );
  const look = 'flex w-full items-center gap-3 rounded-xl border bg-card p-3 text-start shadow-sm';
  if (!onClick) return <div className={look}>{body}</div>;
  return (
    <button type="button" aria-pressed={!!active} onClick={onClick}
      className={cn(look, 'transition-colors hover:border-primary/50 hover:bg-primary/5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
        active && 'border-primary bg-primary/5 ring-1 ring-primary')}>
      {body}
    </button>
  );
}

export function StatTiles({ children }: { children: ReactNode }) {
  return <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">{children}</div>;
}

const STATUS: Record<string, { label: string; tone: Tone }> = {
  draft: { label: tx('Draft'), tone: 'neutral' },
  pending: { label: tx('Pending'), tone: 'warning' },
  approved: { label: tx('Approved'), tone: 'info' },
  in_transit: { label: tx('In transit'), tone: 'accent' },
  partially_received: { label: tx('Partly received'), tone: 'warning' },
  completed: { label: tx('Posted'), tone: 'success' },
  submitted: { label: tx('Submitted'), tone: 'success' },
  rejected: { label: tx('Rejected'), tone: 'danger' },
  cancelled: { label: tx('Cancelled'), tone: 'danger' },
  reversed: { label: tx('Reversed'), tone: 'neutral' },
};

/** The words of a stock document's status, the same on every inventory screen. */
export const stockStatusLabel = (status: string) => STATUS[status]?.label ?? status.replace(/_/g, ' ');

export function StockStatus({ status }: { status: string }) {
  return <StatusPill tone={STATUS[status]?.tone}>{stockStatusLabel(status)}</StatusPill>;
}

export function EmptyState({ icon: Icon = Inbox, title, hint, action }: {
  icon?: LucideIcon; title: string; hint?: string; action?: ReactNode;
}) {
  return (
    <div className="flex flex-col items-center gap-2 rounded-xl border border-dashed bg-card px-6 py-12 text-center">
      <span className="flex h-12 w-12 items-center justify-center rounded-full bg-muted text-muted-foreground"><Icon className="h-6 w-6" /></span>
      <p className="font-medium">{title}</p>
      {hint && <p className="max-w-md text-sm text-muted-foreground">{hint}</p>}
      {action && <div className="mt-2">{action}</div>}
    </div>
  );
}

export function LoadProblem({ children }: { children: ReactNode }) {
  return (
    <div role="alert" className="flex items-start gap-2 rounded-xl border border-destructive/40 bg-destructive/5 px-4 py-3 text-sm text-destructive">
      <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
      <div className="min-w-0">{children}</div>
    </div>
  );
}

export function ListSkeleton({ rows = 6 }: { rows?: number }) {
  return (
    <div className="space-y-3 rounded-xl border bg-card p-4" aria-busy="true">
      {Array.from({ length: rows }, (_, i) => <Skeleton key={i} className="h-7 w-full" />)}
    </div>
  );
}

const dialogWidth = { md: 'max-w-2xl', lg: 'max-w-4xl', xl: 'max-w-[1120px]' } as const;

/** A document dialog: title with its icon on top, the content scrolls, the buttons stay in view at the bottom. */
export function StockDialog({ open, onOpenChange, icon: Icon, title, description, badge, tone = 'info', size = 'lg', footer, children }: {
  open: boolean; onOpenChange: (open: boolean) => void; icon: LucideIcon; title: ReactNode; description?: ReactNode;
  badge?: ReactNode; tone?: Tone; size?: keyof typeof dialogWidth; footer?: ReactNode; children: ReactNode;
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className={cn('flex max-h-[94dvh] w-[calc(100vw-1rem)] flex-col gap-0 overflow-hidden rounded-xl p-0 sm:rounded-xl', dialogWidth[size])}
        {...(description ? {} : { 'aria-describedby': undefined })}>
        <div className="flex items-start gap-3 border-b bg-muted/40 py-4 pe-12 ps-4 sm:ps-6">
          <span className={cn('flex h-10 w-10 shrink-0 items-center justify-center rounded-xl', tileTone[tone])}><Icon className="h-5 w-5" aria-hidden="true" /></span>
          <div className="min-w-0 space-y-1">
            <div className="flex flex-wrap items-center gap-2">
              <DialogTitle className="leading-tight">{title}</DialogTitle>
              {badge}
            </div>
            {description && <DialogDescription>{description}</DialogDescription>}
          </div>
        </div>
        <div className="min-h-0 flex-1 space-y-5 overflow-y-auto p-4 sm:p-6">{children}</div>
        {footer && <div className="flex flex-wrap items-center justify-end gap-2 border-t bg-muted/40 px-4 py-3 sm:px-6">{footer}</div>}
      </DialogContent>
    </Dialog>
  );
}

/** Label above its value, in a grid: the head of a document. */
export function Facts({ children }: { children: ReactNode }) {
  return <dl className="grid grid-cols-1 gap-x-6 gap-y-3 rounded-xl border bg-muted/20 p-4 text-sm min-[420px]:grid-cols-2 lg:grid-cols-3">{children}</dl>;
}

export function Fact({ label, wide, children }: { label: string; wide?: boolean; children: ReactNode }) {
  return (
    <div className={cn('min-w-0', wide && 'min-[420px]:col-span-2 lg:col-span-3')}>
      <dt className="text-xs text-muted-foreground">{label}</dt>
      <dd className="break-words font-medium">{children}</dd>
    </div>
  );
}

export function FormField({ label, required, hint, htmlFor, className, children }: {
  label: string; required?: boolean; hint?: ReactNode; htmlFor?: string; className?: string; children: ReactNode;
}) {
  return (
    <div className={cn('min-w-0 space-y-1.5', className)}>
      <label htmlFor={htmlFor} className="block text-sm font-medium">
        {label} {required && <span className="text-destructive" aria-hidden="true">*</span>}
      </label>
      {children}
      {hint && <p className="text-xs text-muted-foreground">{hint}</p>}
    </div>
  );
}

/** Frame of the line table inside a dialog; wide tables scroll sideways on a phone. */
export function LineTable({ children }: { children: ReactNode }) {
  return (
    <div className="overflow-x-auto rounded-xl border [&_thead_th]:text-xs [&_thead_th]:font-semibold [&_thead_th]:text-muted-foreground [&_thead_tr]:bg-muted/40">
      {children}
    </div>
  );
}

/** A quantity that went up (green, arrow in) or down (red, arrow out). */
export function QtyChange({ value, text }: { value: number; text: string }) {
  if (value === 0) return <span className="tabular-nums text-muted-foreground">{text}</span>;
  const Icon = value > 0 ? ArrowDownToLine : ArrowUpFromLine;
  return (
    <span className={cn('inline-flex items-center gap-1 font-semibold tabular-nums', value > 0 ? 'text-emerald-600 dark:text-emerald-400' : 'text-destructive')}>
      <Icon className="h-3.5 w-3.5" aria-hidden="true" />{value > 0 ? '+' : ''}{text}
    </span>
  );
}

/**
 * What a new stock document starts with: the signed-in user as responsible person, also as approver when they may
 * approve, and the location used last (or the only one). All of it can be changed on the form.
 */
export function useStockDefaults() {
  const myId = useAuthStore((s) => s.user?.id) ?? '';
  const mayApprove = useAuthStore((s) => s.hasPermission)(PERMISSIONS.inventoryDoc.approve);
  const staff = useStaffOptions().data;
  const { openLocations } = useStockLocations();
  return useCallback(() => {
    const me = staff?.some((s) => s.value === myId) ? myId : '';
    const usable = (openLocations ?? []).filter((l: StockLocation) => l.type !== 'transit');
    return { responsibleId: me, approverId: mayApprove ? me : '', locationId: (usable.length === 1 ? usable[0] : lastLocation(usable))?.id ?? '' };
  }, [staff, myId, mayApprove, openLocations]);
}
