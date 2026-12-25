import { useMemo, useState } from 'react';
import { Link, Navigate, useParams } from 'react-router';
import { ChevronLeft, Search } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { ListPageHeader } from '@/components/list';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useReportCatalog, type ReportDef } from '@/features/sales/report-center-api';
import { findReport, switched } from './report-filters';
import { REPORT_PAGES, reportHref } from './report-pages';
import { LoadFailed } from './ReportStatus';
import { ReportViewer } from './ReportViewer';
import { useAddress } from './use-address';

const matches = (r: ReportDef, needle: string) => !needle || `${r.title} ${r.description} ${tx(r.title)}`.toLowerCase().includes(needle);

/**
 * A report center page (Sales → Reporting → …): its reports listed as tabs (side rail on desktop, picker on phones),
 * the selected one rendered by the shared viewer. Report and filters live in the URL so links and drill-downs are
 * shareable.
 */
export function SalesReportPage() {
  const { page: slug } = useParams();
  const page = REPORT_PAGES.find((p) => p.slug === slug);
  const catalogQuery = useReportCatalog();
  const { data: catalog, isLoading, isError } = catalogQuery;
  const { state, write, change, reset } = useAddress();
  // what was looked for on one page means nothing on the next
  const [find, setFind] = useState({ slug, q: '' });
  const q = find.slug === slug ? find.q : '';

  const groups = useMemo(() => (catalog?.categories ?? []).filter((c) => page?.categories.includes(c.key)), [catalog, page]);
  const all = groups.flatMap((g) => g.reports);
  const asked = all.find((r) => r.key === state.r);
  const current = asked ?? all[0];

  if (!page) return <Navigate to="/sales/reports" replace />;
  // a report of another page: an old link, or one whose category moved
  if (state.r && catalog && !asked && findReport(catalog, state.r)) {
    const { r, ...rest } = state;
    return <Navigate to={reportHref(catalog, r, rest)} replace />;
  }

  const select = (key: string) => { if (key !== current?.key) write((now) => switched(now, key), true); };
  const needle = q.trim().toLowerCase();

  return (
    <div className="space-y-4">
      <div className="flex items-center gap-2 text-sm text-muted-foreground print:hidden">
        <Link to="/sales/reports" className="inline-flex items-center gap-1 hover:text-foreground"><ChevronLeft className="h-4 w-4 rtl:rotate-180" />{tx('Sales reports')}</Link>
      </div>
      <ListPageHeader icon={page.icon} title={page.title} description={page.description} />

      {isLoading && <div className="h-40 animate-pulse rounded-xl border bg-muted/30" />}
      {isError && !catalog && <LoadFailed error={catalogQuery.error} onRetry={() => catalogQuery.refetch()}>{tx('Could not load the report list.')}</LoadFailed>}
      {catalog && all.length === 0 && <p className="text-sm text-muted-foreground">{tx('You do not have access to any report on this page.')}</p>}
      {catalog && state.r && !asked && current && (
        <p role="status" className="rounded-xl border border-amber-200 bg-amber-50 p-3 text-sm text-amber-900 dark:border-amber-900 dark:bg-amber-950/40 dark:text-amber-200">
          {tx('The report in this link does not exist, or your account may not open it. The first report of this page is shown instead.')}
        </p>
      )}

      {current && (
        <div className="grid gap-4 lg:grid-cols-[250px_minmax(0,1fr)]">
          {/* phones / tablets: report picker */}
          <select aria-label={tx('Report')} className="h-10 min-w-0 rounded-md border bg-background px-3 text-sm lg:hidden print:hidden" value={current.key} onChange={(e) => select(e.target.value)}>
            {groups.map((g) => (
              <optgroup key={g.key} label={tx(g.title)}>
                {g.reports.map((r) => <option key={r.key} value={r.key}>{tx(r.title)}</option>)}
              </optgroup>
            ))}
          </select>

          {/* desktop: report tabs as a side rail */}
          <aside data-tour="sales.report.rail" className="hidden lg:block print:hidden">
            <div className="sticky top-4 space-y-3 rounded-xl border bg-card p-2 shadow-sm">
              <div className="relative">
                <Search className="pointer-events-none absolute start-2.5 top-2.5 h-4 w-4 text-muted-foreground" />
                <Input type="search" className="h-9 ps-8" aria-label={tx('Find a report…')} placeholder={tx('Find a report…')} value={q} onChange={(e) => setFind({ slug, q: e.target.value })} />
              </div>
              <nav className="max-h-[calc(100vh-12rem)] space-y-3 overflow-y-auto pe-1" aria-label={page.title}>
                {groups.map((g) => {
                  const items = g.reports.filter((r) => matches(r, needle));
                  if (items.length === 0) return null;
                  return (
                    <div key={g.key}>
                      {groups.length > 1 && <p className="px-2 pb-1 text-[11px] font-semibold uppercase tracking-wide text-muted-foreground">{tx(g.title)}</p>}
                      {items.map((r) => (
                        <button key={r.key} type="button" aria-current={r.key === current.key ? 'page' : undefined} onClick={() => select(r.key)} title={tx(r.description)}
                          className={cn('block w-full truncate rounded-md px-2.5 py-1.5 text-start text-sm transition-colors',
                            r.key === current.key ? 'bg-primary text-primary-foreground' : 'text-foreground/80 hover:bg-muted')}>
                          {tx(r.title)}
                        </button>
                      ))}
                    </div>
                  );
                })}
                {needle && !all.some((r) => matches(r, needle)) && <p className="px-2 py-4 text-center text-xs text-muted-foreground">{tx('No matches found')}</p>}
              </nav>
            </div>
          </aside>

          <ReportViewer key={current.key} def={current} state={state} onChange={change} onReset={reset} />
        </div>
      )}
    </div>
  );
}
