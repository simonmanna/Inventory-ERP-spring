import type { ReactNode } from 'react';
import { Link } from 'react-router';
import type { UseQueryResult } from '@tanstack/react-query';
import { AlertTriangle, Loader2, RefreshCw } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { dateTime, timeOfDay } from '@/lib/format';
import { apiMessage } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';

/** When the figures were read, and a button to read them again. */
export function Freshness({ at, busy, onRefresh, className }: { at?: string | Date | null; busy: boolean; onRefresh: () => void; className?: string }) {
  return (
    <span className={cn('inline-flex items-center gap-2 text-xs text-muted-foreground print:hidden', className)}>
      <span aria-live="polite" title={at ? dateTime(at) : undefined}>{busy ? tx('Updating…') : at ? `${tx('Updated')} ${timeOfDay(at)}` : ''}</span>
      <Button variant="outline" size="sm" className="h-8 px-2" disabled={busy} onClick={onRefresh} aria-label={tx('Refresh')} title={tx('Refresh')}>
        {busy ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <RefreshCw className="h-3.5 w-3.5" />}
      </Button>
    </span>
  );
}

/**
 * The figures of a page. While a changed filter loads (`stale`) they stay in place but are dimmed, cannot be clicked and carry a
 * running bar, so nobody reads the old figures as the answer to the new question.
 */
export function Figures({ stale, className, children }: { stale: boolean; className?: string; children: ReactNode }) {
  return (
    <div className="relative" aria-busy={stale}>
      {stale && (
        <div className="absolute inset-x-0 -top-2 z-20 h-1 overflow-hidden rounded-full bg-primary/15" role="progressbar" aria-label={tx('Updating…')}>
          <div className="figures-loading-bar h-full rounded-full bg-primary" />
        </div>
      )}
      <div className={cn('transition-opacity duration-150', className, stale && 'pointer-events-none select-none opacity-40')}>{children}</div>
    </div>
  );
}

/** A failed load says so, with the server's reason, and can be tried again; no old figures are left behind it. */
export function LoadFailed({ error, onRetry, children }: { error: unknown; onRetry: () => void; children?: ReactNode }) {
  return (
    <div role="alert" className="flex flex-wrap items-center gap-3 rounded-xl border border-rose-200 bg-rose-50 p-4 text-sm text-rose-800 dark:border-rose-900 dark:bg-rose-950/40 dark:text-rose-300">
      <AlertTriangle className="h-5 w-5 shrink-0" />
      <span className="min-w-0 flex-1">{children ?? tx('Could not load this report.')} {apiMessage(error, tx('Try again in a moment.'))}</span>
      <Button size="sm" variant="outline" onClick={onRetry}><RefreshCw className="me-1.5 h-3.5 w-3.5" />{tx('Try again')}</Button>
    </div>
  );
}

/** Somebody limited to some branches is refused the figures of the whole company; the reports have theirs. */
function WholeCompany() {
  return (
    <div role="status" className="rounded-xl border bg-card p-6 text-sm shadow-sm">
      <p className="font-medium">{tx('These figures cover the whole company.')}</p>
      <p className="mt-1 text-muted-foreground">{tx('Your account shows some branches only. The sales reports give you the same figures for your branches.')}</p>
      <Button asChild size="sm" className="mt-3"><Link to="/sales/reports">{tx('Open the sales reports')}</Link></Button>
    </div>
  );
}

const refused = (error: unknown) => (error as { response?: { status?: number } })?.response?.status === 403;

/** What a page shows for a question it asked: a wait, the figures, or why there are none. */
export function Answer({ query, failed, children }: {
  query: Pick<UseQueryResult, 'data' | 'error' | 'isPlaceholderData' | 'refetch'>; failed?: string; children: ReactNode;
}) {
  if (!query.data && !query.error) return <LoadingFigures />;
  if (!query.data && refused(query.error)) return <WholeCompany />;
  return (
    <div className="space-y-4">
      {!!query.error && <LoadFailed error={query.error} onRetry={() => { void query.refetch(); }}>{failed}</LoadFailed>}
      {!!query.data && <Figures stale={query.isPlaceholderData} className="space-y-4">{children}</Figures>}
    </div>
  );
}

function LoadingFigures({ className }: { className?: string }) {
  return (
    <div className={cn('space-y-4', className)} aria-busy aria-label={tx('Loading…')}>
      <div className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-5">{[0, 1, 2, 3, 4].map((i) => <div key={i} className="h-20 animate-pulse rounded-xl border bg-muted/40" />)}</div>
      <div className="h-64 animate-pulse rounded-xl border bg-muted/40" />
    </div>
  );
}
