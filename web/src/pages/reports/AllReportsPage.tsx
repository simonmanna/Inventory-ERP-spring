import { useMemo, useState } from 'react';
import { Link } from 'react-router';
import { ArrowRight, FileSearch, Star } from 'lucide-react';
import { ListPageHeader, SearchInput } from '@/components/list';
import { EmptyState, ListSkeleton, LoadProblem } from '@/features/inventory/stock-ui';
import { searchReports, useReportDirectory, type ReportEntry } from '@/features/reports/report-directory';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';

/** Shown on top until the user has stars of their own: the questions asked most. */
const COMMON = ['sales:sales-summary', 'inventory:valuation', 'inventory:movements', '/profit-and-loss', '/ar-aging', '/pos/reports'];
const PREVIEW = 6;

/** Report ids kept on this device per user (stars, recently opened). */
function useKept(name: string, limit: number) {
  const user = useAuthStore((s) => s.user?.id) ?? '';
  const key = `erp-reports-${name}:${user}`;
  const [ids, setIds] = useState<string[]>(() => {
    try {
      const v: unknown = JSON.parse(localStorage.getItem(key) ?? '[]');
      return Array.isArray(v) ? v.filter((x): x is string => typeof x === 'string') : [];
    } catch {
      return [];
    }
  });
  const save = (next: string[]) => {
    const kept = next.slice(0, limit);
    setIds(kept);
    try { localStorage.setItem(key, JSON.stringify(kept)); } catch { /* private mode: kept for this visit only */ }
  };
  return [ids, save] as const;
}

/** Reports → All reports: one place to find any report of the company by name, area or question. */
export function AllReportsPage() {
  const { areas, isLoading, failed } = useReportDirectory();
  const [q, setQ] = useState('');
  const [area, setArea] = useState('');
  const [open, setOpen] = useState<Record<string, boolean>>({});
  const [stars, setStars] = useKept('stars', 24);
  const [recent, setRecent] = useKept('recent', 6);

  const all = useMemo(() => areas.flatMap((a) => a.reports), [areas]);
  const pick = (ids: string[]) => ids.map((id) => all.find((r) => r.id === id)).filter((r): r is ReportEntry => !!r);
  const searching = q.trim().length > 0;
  const found = searching ? searchReports(area ? all.filter((r) => r.area === area) : all, q) : [];
  const titleOf = (key: string) => areas.find((a) => a.key === key)?.title ?? '';

  const row = (r: ReportEntry, withArea = false) => {
    const starred = stars.includes(r.id);
    return (
      <li key={r.id} className="group flex items-start gap-1 rounded-lg hover:bg-muted/60">
        <Link to={r.href} onClick={() => setRecent([r.id, ...recent.filter((x) => x !== r.id)])}
          className="min-w-0 flex-1 rounded-lg px-3 py-2 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
          <span className="block text-sm font-medium group-hover:text-primary">{r.title}</span>
          <span className="line-clamp-2 text-xs text-muted-foreground">{withArea && `${titleOf(r.area)} · `}{r.description}</span>
        </Link>
        <button type="button" aria-pressed={starred} aria-label={starred ? tx('Remove {{name}} from favourites', { name: r.title }) : tx('Add {{name}} to favourites', { name: r.title })}
          onClick={() => setStars(starred ? stars.filter((x) => x !== r.id) : [...stars, r.id])}
          className="m-1 rounded-md p-1.5 text-muted-foreground hover:text-amber-500 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
          <Star className={cn('h-4 w-4', starred && 'fill-amber-400 text-amber-500')} />
        </button>
      </li>
    );
  };
  const quick = (title: string, reports: ReportEntry[]) => reports.length > 0 && (
    <section className="space-y-2">
      <h2 className="text-sm font-semibold">{title}</h2>
      <ul className="grid gap-2 sm:grid-cols-2 xl:grid-cols-3 [&>li]:border [&>li]:bg-card [&>li]:shadow-sm">{reports.map((r) => row(r, true))}</ul>
    </section>
  );

  const starred = pick(stars);
  return (
    <div className="space-y-5">
      <ListPageHeader icon={FileSearch} title={tx('All Reports')}
        description={tx('Type what you want to know, for example “stock value” or “who owes money”.')} />

      <div className="space-y-3 rounded-xl border bg-card p-3 shadow-sm sm:p-4">
        <SearchInput value={q} onChange={setQ} placeholder={tx('Search every report…')} className="sm:max-w-none [&_input]:h-11 [&_input]:text-base" />
        <div className="flex flex-wrap gap-1.5" role="group" aria-label={tx('Area')}>
          {[{ key: '', title: tx('All'), n: all.length }, ...areas.map((a) => ({ key: a.key, title: a.title, n: a.reports.length }))].map((a) => (
            <button key={a.key} type="button" aria-pressed={area === a.key} onClick={() => setArea(a.key)}
              className={cn('rounded-full border px-3 py-1 text-sm hover:border-primary/50', area === a.key && 'border-primary bg-primary text-primary-foreground')}>
              {a.title} <span className="text-xs opacity-70">{a.n}</span>
            </button>
          ))}
        </div>
      </div>

      {failed && <LoadProblem>{tx('Some reports could not be listed. Reload the page to try again.')}</LoadProblem>}

      {searching ? (
        found.length === 0
          ? (isLoading ? <ListSkeleton /> : <EmptyState icon={FileSearch} title={tx('No report found')} hint={tx('Try another word, or choose “All”.')} />)
          : <ul aria-live="polite" className="grid gap-1 rounded-xl border bg-card p-2 shadow-sm md:grid-cols-2">{found.map((r) => row(r, true))}</ul>
      ) : (
        <>
          {!area && quick(starred.length ? tx('Your favourites') : tx('Often used'), starred.length ? starred : pick(COMMON))}
          {!area && quick(tx('Opened recently'), pick(recent).filter((r) => !stars.includes(r.id)).slice(0, 3))}
          {isLoading && <ListSkeleton />}
          <div className={cn('grid items-start gap-4', !area && 'lg:grid-cols-2')}>
            {areas.filter((a) => !area || a.key === area).map((a) => {
              const everything = !!area || open[a.key] || a.reports.length <= PREVIEW + 1;
              return (
                <section key={a.key} className="rounded-xl border bg-card p-3 shadow-sm">
                  <h2 className="mb-1 flex items-center gap-2 px-2 py-1 font-semibold">
                    <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-primary/10 text-primary"><a.icon className="h-4 w-4" /></span>
                    {a.title} <span className="text-sm font-normal text-muted-foreground">{a.reports.length}</span>
                  </h2>
                  <ul className={cn(area && 'grid gap-1 md:grid-cols-2')}>{(everything ? a.reports : a.reports.slice(0, PREVIEW)).map((r) => row(r))}</ul>
                  {!everything && (
                    <button type="button" onClick={() => setOpen((o) => ({ ...o, [a.key]: true }))}
                      className="mt-1 flex items-center gap-1 rounded-md px-3 py-1.5 text-sm font-medium text-primary hover:underline">
                      {tx('Show all {{n}}', { n: a.reports.length })} <ArrowRight className="h-3.5 w-3.5 rtl:rotate-180" />
                    </button>
                  )}
                </section>
              );
            })}
          </div>
        </>
      )}
    </div>
  );
}
