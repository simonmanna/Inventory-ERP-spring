import { useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, BarChart3, RefreshCw } from 'lucide-react';
import { Link } from 'react-router';
import { FilterSelect, ListPageHeader, SearchInput } from '@/components/list';
import { Button } from '@/components/ui/button';
import { EmptyState } from '@/features/inventory/stock-ui';
import { matchesReport } from '@/features/reports/report-directory';
import { tx } from '@/lib/i18n/tx';
import { AnalysisReport } from './inventory-reports/AnalysisReport';
import { INVENTORY_REPORTS, INVENTORY_REPORT_GROUPS, inventoryReportHref } from './inventory-reports/catalog';
import { ExpiringReport, NegativeStockReport, ReorderReport } from './inventory-reports/ExceptionReports';
import { useReportFilters } from './inventory-reports/filters';
import { MovementReport } from './inventory-reports/MovementReport';
import { RegisterReport, type RegisterKind } from './inventory-reports/RegisterReport';
import { StockHealthReport } from './inventory-reports/StockHealthReport';
import { ValuationReport } from './inventory-reports/ValuationReport';

/** The list of inventory reports, grouped by the question they answer. */
function Catalogue() {
  const [q, setQ] = useState('');
  const shown = INVENTORY_REPORTS.filter((r) => matchesReport({ title: r.label, description: r.description }, q));
  return (
    <div className="space-y-6">
      <ListPageHeader icon={BarChart3} title={tx('Inventory Reports')} description={tx('Choose a report. You can filter by date, location, category and product inside it.')}
        actions={<SearchInput value={q} onChange={setQ} placeholder={tx('Search reports…')} className="w-64" />} />
      {shown.length === 0 && <EmptyState icon={BarChart3} title={tx('No report found')} />}
      {INVENTORY_REPORT_GROUPS.map((g) => {
        const reports = shown.filter((r) => r.group === g.key);
        if (reports.length === 0) return null;
        return (
          <section key={g.key} className="space-y-3">
            <div>
              <h2 className="text-lg font-semibold">{g.title}</h2>
              <p className="text-sm text-muted-foreground">{g.description}</p>
            </div>
            <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3">
              {reports.map(({ value, icon: Icon, label, description }) => (
                <Link key={value} to={inventoryReportHref(value)}
                  className="group flex items-start gap-3 rounded-xl border bg-card p-4 shadow-sm transition-colors hover:border-primary/50 hover:bg-primary/5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
                  <span className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl bg-primary/10 text-primary"><Icon className="h-5 w-5" /></span>
                  <span className="min-w-0">
                    <span className="block font-medium group-hover:text-primary">{label}</span>
                    <span className="block text-sm text-muted-foreground">{description}</span>
                  </span>
                </Link>
              ))}
            </div>
          </section>
        );
      })}
    </div>
  );
}

const REGISTERS = new Set<string>(['stock_in', 'stock_out', 'damages', 'adjustments', 'transfers'] satisfies RegisterKind[]);

export function InventoryReportsPage() {
  const ctl = useReportFilters();
  const qc = useQueryClient();
  const current = INVENTORY_REPORTS.find((r) => r.value === ctl.filters.tab);
  if (!current) return <Catalogue />;

  return (
    <div className="space-y-4">
      <Link to="/inventory/reports" className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-primary">
        <ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('All inventory reports')}
      </Link>
      <ListPageHeader icon={current.icon} title={current.label} description={current.description}
        actions={(
          <>
            <FilterSelect value={current.value} allLabel={tx('All inventory reports')} className="w-[210px]"
              options={INVENTORY_REPORTS.map((r) => ({ value: r.value, label: r.label }))}
              onChange={(v) => ctl.set({ tab: v, source: '', reason: '', staffId: '', direction: '' })} />
            <Button variant="outline" size="sm" onClick={() => qc.invalidateQueries({ queryKey: ['inventory-report'] })}>
              <RefreshCw className="me-2 h-3.5 w-3.5" />{tx('Refresh')}
            </Button>
          </>
        )} />
      {current.value === 'movements' && <MovementReport ctl={ctl} />}
      {REGISTERS.has(current.value) && <RegisterReport key={current.value} kind={current.value as RegisterKind} ctl={ctl} />}
      {current.value === 'valuation' && <ValuationReport ctl={ctl} />}
      {current.value === 'health' && <StockHealthReport ctl={ctl} />}
      {current.value === 'analysis' && <AnalysisReport ctl={ctl} />}
      {current.value === 'reorder' && <ReorderReport ctl={ctl} />}
      {current.value === 'expiring' && <ExpiringReport ctl={ctl} />}
      {current.value === 'negative' && <NegativeStockReport ctl={ctl} />}
    </div>
  );
}

export default InventoryReportsPage;
