import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  BadgeDollarSign, Banknote, BarChart3, BookOpen, Boxes, Building2, Calculator, ClipboardCheck, ClipboardList, Clock,
  FileMinus, FileText, GitCompareArrows, HandCoins, Landmark, LineChart, PackageCheck, Receipt, ReceiptText, RefreshCw,
  ScrollText, ShoppingCart, Store, Tag, Truck, Undo2, Users, Wallet, Workflow, type LucideIcon,
} from 'lucide-react';
import { Link } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { useApAging, useArAging } from '@/features/invoicing/api';
import { useLicense } from '@/features/license/api';
import { api } from '@/lib/api';
import { sectionEnabled } from '@/lib/features';
import { formatMoney } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useModuleCatalog } from '@/lib/use-module-catalog';
import { useOrgFeatures } from '@/lib/use-org-features';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import {
  SECTIONS, edgePath, visibleEdges, visibleTiles, type Box, type CountKey, type FlowTile, type SectionId, type Tone,
} from './flow-map';

const ICONS: Record<string, LucideIcon> = {
  BadgeDollarSign, Banknote, BarChart3, BookOpen, Boxes, Building2, Calculator, ClipboardCheck, ClipboardList, Clock,
  FileMinus, FileText, GitCompareArrows, HandCoins, Landmark, LineChart, PackageCheck, Receipt, ReceiptText,
  ScrollText, ShoppingCart, Store, Tag, Truck, Undo2, Users, Wallet,
};

const TONES: Record<Tone, string> = {
  sky: 'bg-sky-100 text-sky-600 dark:bg-sky-950 dark:text-sky-300',
  violet: 'bg-violet-100 text-violet-600 dark:bg-violet-950 dark:text-violet-300',
  amber: 'bg-amber-100 text-amber-600 dark:bg-amber-950 dark:text-amber-300',
  emerald: 'bg-emerald-100 text-emerald-600 dark:bg-emerald-950 dark:text-emerald-300',
  rose: 'bg-rose-100 text-rose-600 dark:bg-rose-950 dark:text-rose-300',
  orange: 'bg-orange-100 text-orange-600 dark:bg-orange-950 dark:text-orange-300',
  teal: 'bg-teal-100 text-teal-600 dark:bg-teal-950 dark:text-teal-300',
  indigo: 'bg-indigo-100 text-indigo-600 dark:bg-indigo-950 dark:text-indigo-300',
  slate: 'bg-slate-100 text-slate-600 dark:bg-slate-800 dark:text-slate-300',
};

/** Every list a count needs: holding one of them is enough to ask for the counts. */
const COUNT_PERMISSIONS = [
  PERMISSIONS.procurement.purchaseOrder.read, PERMISSIONS.procurement.goodsReceipt.read, PERMISSIONS.expense.read,
  PERMISSIONS.payment.read, PERMISSIONS.sales.quotationRead, PERMISSIONS.sales.orderRead, PERMISSIONS.sales.deliveryRead,
  PERMISSIONS.invoice.read, PERMISSIONS.sales.returnRead, PERMISSIONS.hr.timesheet, PERMISSIONS.hr.payroll,
  PERMISSIONS.hr.payslip, PERMISSIONS.inventoryCount.read, PERMISSIONS.bankAccount.read,
];

interface FlowSummary {
  counts: Partial<Record<CountKey, number>>;
  receiptsToday?: { count: number; amount: string };
}

const HR_BUILD = (import.meta.env as Record<string, string | undefined>).VITE_ENABLE_HR === 'true';

/** Wide enough for the flow chart with arrows; narrower screens get the same tiles as plain lists. */
function useWide() {
  const query = '(min-width: 1024px)';
  const [wide, setWide] = useState(() => typeof window !== 'undefined' && window.matchMedia(query).matches);
  useEffect(() => {
    const m = window.matchMedia(query);
    const on = () => setWide(m.matches);
    m.addEventListener('change', on);
    return () => m.removeEventListener('change', on);
  }, []);
  return wide;
}

export function BusinessFlowPage() {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const org = useAuthStore((s) => s.organization);
  const currency = org?.currencyCode;
  const { data: orgFeatures } = useOrgFeatures();
  const { data: license } = useLicense();
  const { data: catalog } = useModuleCatalog();
  const wide = useWide();

  const sectionOn = useCallback((s: SectionId) => s !== 'employees'
    || (HR_BUILD && sectionEnabled(orgFeatures, 'Human Resources', license?.features, undefined, catalog)),
  [orgFeatures, license?.features, catalog]);
  const tiles = useMemo(() => visibleTiles(hasPermission, sectionOn), [hasPermission, sectionOn]);
  const edges = useMemo(() => visibleEdges(tiles), [tiles]);

  const canCount = COUNT_PERMISSIONS.some((p) => hasPermission(p));
  const canAging = hasPermission(PERMISSIONS.report.ar);
  const summary = useQuery({
    queryKey: ['dashboard-flow'],
    queryFn: async () => (await api.get<FlowSummary>('/reports/flow-summary')).data,
    enabled: canCount,
    refetchOnWindowFocus: true,
  });
  const ar = useArAging(undefined, canAging);
  const ap = useApAging(undefined, canAging);
  const refreshing = summary.isFetching || ar.isFetching || ap.isFetching;
  const refresh = () => {
    void summary.refetch();
    if (canAging) {
      void ar.refetch();
      void ap.refetch();
    }
  };

  // Arrows: measured from the icons on screen, redrawn whenever the board changes size.
  const board = useRef<HTMLDivElement>(null);
  const [paths, setPaths] = useState<Array<{ key: string; d: string }>>([]);
  const measure = useCallback(() => {
    const el = board.current;
    if (!el || !wide) {
      setPaths([]);
      return;
    }
    const origin = el.getBoundingClientRect();
    const box = (id: string): Box | null => {
      const icon = el.querySelector<HTMLElement>(`[data-flow-icon="${id}"]`);
      const tile = icon?.closest<HTMLElement>('[data-flow-cell]');
      if (!icon || !tile) return null;
      const i = icon.getBoundingClientRect(), t = tile.getBoundingClientRect();
      return { x: i.left - origin.left, w: i.width, y: t.top - origin.top, h: t.height, cy: i.top - origin.top + i.height / 2 };
    };
    setPaths(edges.flatMap((e) => {
      const a = box(e.from), b = box(e.to);
      return a && b ? [{ key: `${e.from}>${e.to}`, d: edgePath(a, b, e.route) }] : [];
    }));
  }, [edges, wide]);
  useLayoutEffect(() => {
    measure();
    const el = board.current;
    if (!el) return;
    const ro = new ResizeObserver(() => measure());
    ro.observe(el);
    return () => ro.disconnect();
  }, [measure]);

  const sections = SECTIONS.filter((s) => tiles.some((t) => t.section === s.id));
  const left = sections.filter((s) => ['vendors', 'customers', 'employees'].includes(s.id));
  const right = sections.filter((s) => ['company', 'banking'].includes(s.id));
  const receipts = summary.data?.receiptsToday;
  const showSnapshot = !!receipts || canAging;

  const renderSection = (s: (typeof SECTIONS)[number]) => (
    <section key={s.id} data-flow-section={s.id} className="relative rounded-2xl border bg-card px-3 pb-3 pt-6 shadow-sm">
      <h2 className="absolute -top-2.5 left-1/2 -translate-x-1/2 whitespace-nowrap rounded-md border bg-card px-2 text-[10px] font-semibold uppercase tracking-[0.14em] text-muted-foreground">
        {s.label}
      </h2>
      <div
        className={cn('grid gap-y-3', !wide && 'grid-cols-3 gap-x-2 sm:grid-cols-5')}
        style={wide ? { gridTemplateColumns: `repeat(${s.cols}, minmax(0, 1fr))`, columnGap: '0.75rem', rowGap: '2rem' } : undefined}
      >
        {tiles.filter((t) => t.section === s.id).map((t) => (
          <FlowTileView key={t.id} tile={t} wide={wide} allowed={hasPermission(t.permission)}
            count={t.count ? summary.data?.counts[t.count] : undefined} />
        ))}
      </div>
    </section>
  );

  return (
    <div className="page-wrap space-y-4">
      <div className="page-hero hero-sky !mb-0">
        <div className="page-hero-inner !py-4">
          <div className="flex min-w-0 items-center gap-3">
            <div className="flex h-11 w-11 shrink-0 items-center justify-center rounded-2xl border border-white/30 bg-white/15 backdrop-blur-md">
              <Workflow className="h-5 w-5" />
            </div>
            <div className="min-w-0">
              <h1 className="truncate text-xl font-bold tracking-tight md:text-2xl">{tx('Business Flow')}</h1>
              <div className="truncate text-sm text-white/85">
                {tx('Every step of buying, selling, payroll and banking. Red numbers are waiting for you.')}
              </div>
            </div>
          </div>
          {canCount && (
            <Button variant="outline" onClick={refresh} className="border-white/35 bg-white/10 text-white hover:bg-white/20 hover:text-white">
              <RefreshCw className={cn('mr-2 h-4 w-4', refreshing && 'animate-spin')} /> {tx('Refresh')}
            </Button>
          )}
        </div>
      </div>

      {sections.length === 0 ? (
        <div className="rounded-2xl border bg-card p-8 text-center text-sm text-muted-foreground">
          {tx('You have no access to any step of the business flow. Ask an administrator for the screens you need.')}
        </div>
      ) : (
        <div ref={board} data-testid="flow-board" className="relative grid gap-5 lg:grid-cols-[minmax(0,3fr)_minmax(0,1.1fr)]">
          {/* above the boxes (they are opaque); clicks pass through to the tiles */}
          {wide && (
            <svg className="pointer-events-none absolute inset-0 z-20 h-full w-full overflow-visible text-muted-foreground/70" aria-hidden>
              <defs>
                <marker id="flow-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
                  <path d="M0,0 L10,5 L0,10 z" fill="currentColor" />
                </marker>
              </defs>
              {paths.map((p) => (
                <path key={p.key} data-flow-edge={p.key} d={p.d} fill="none" stroke="currentColor" strokeWidth={1.5} strokeLinejoin="round" markerEnd="url(#flow-arrow)" />
              ))}
            </svg>
          )}
          <div className="relative z-10 space-y-5">{left.map(renderSection)}</div>
          <div className="relative z-10 space-y-5">
            {right.map(renderSection)}
            {showSnapshot && (
              <section data-flow-section="snapshot" className="relative rounded-2xl border bg-card px-4 pb-3 pt-6 shadow-sm">
                <h2 className="absolute -top-2.5 left-1/2 -translate-x-1/2 rounded-md border bg-card px-2 text-[10px] font-semibold uppercase tracking-[0.14em] text-muted-foreground">
                  {tx('Snapshot')}
                </h2>
                <div className="mb-2 flex items-center justify-between text-xs text-muted-foreground">
                  <span className="truncate">{org?.name}</span>
                  <span>{tx('Today')}</span>
                </div>
                <div className="divide-y">
                  {receipts && (
                    <SnapshotRow to="/payments" label={tx('Customer receipts today')} value={formatMoney(receipts.amount, currency)}
                      sub={`${receipts.count} ${tx('receipts')}`} />
                  )}
                  {canAging && (
                    <SnapshotRow to="/ar-aging" label={tx('Receivables (A/R)')} value={ar.data ? formatMoney(ar.data.total, currency) : '…'}
                      sub={ar.data ? `${ar.data.rows.length} ${tx('open invoices')}` : undefined} />
                  )}
                  {canAging && (
                    <SnapshotRow to="/ap-aging" label={tx('Payables (A/P)')} value={ap.data ? formatMoney(ap.data.total, currency) : '…'}
                      sub={ap.data ? `${ap.data.partners.length} ${tx('suppliers')}` : undefined} />
                  )}
                </div>
              </section>
            )}
          </div>
        </div>
      )}
    </div>
  );
}

function FlowTileView({ tile, wide, allowed, count }: { tile: FlowTile; wide: boolean; allowed: boolean; count?: number }) {
  const Icon = ICONS[tile.icon] ?? FileText;
  const style = wide ? { gridColumn: tile.col, gridRow: tile.row } : undefined;
  const body = (
    <>
      <span data-flow-icon={tile.id} className={cn('relative grid h-12 w-12 place-items-center rounded-2xl shadow-sm transition-transform group-hover:-translate-y-0.5', TONES[tile.tone])}>
        <Icon className="h-6 w-6" />
        {allowed && !!count && count > 0 && (
          <span title={tile.countHint} data-flow-count={tile.id}
            className="absolute -right-2 -top-2 flex h-5 min-w-5 items-center justify-center rounded-full bg-rose-500 px-1.5 text-[11px] font-semibold leading-none text-white ring-2 ring-card">
            {count > 99 ? '99+' : count}
          </span>
        )}
      </span>
      <span className="text-[11px] font-medium leading-tight sm:text-xs">{tile.label}</span>
    </>
  );
  const cls = 'group relative mx-auto flex w-full max-w-[7.5rem] flex-col items-center gap-1.5 rounded-xl px-1 py-1.5 text-center';
  if (!allowed) {
    return (
      <div style={style} data-flow-cell className={cn(cls, 'cursor-not-allowed opacity-40')} title={tx('You have no access to this screen')} aria-disabled>
        {body}
      </div>
    );
  }
  return (
    <Link to={tile.to} style={style} data-flow-cell data-flow-tile={tile.id}
      className={cn(cls, 'hover:bg-muted/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring')}>
      {body}
    </Link>
  );
}

function SnapshotRow({ to, label, value, sub }: { to: string; label: string; value: string; sub?: string }) {
  return (
    <Link to={to} className="flex items-baseline justify-between gap-3 py-2 hover:bg-muted/40">
      <span className="min-w-0">
        <span className="block truncate text-xs font-medium">{label}</span>
        {sub && <span className="block text-[11px] text-muted-foreground">{sub}</span>}
      </span>
      <span className="shrink-0 text-sm font-semibold tabular-nums">{value}</span>
    </Link>
  );
}
