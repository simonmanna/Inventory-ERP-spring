import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { Link, useNavigate } from 'react-router';
import { BarChart3, Columns2, Download, FileSpreadsheet, FileText, Info, Loader2, Printer, Table2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { blobErrorMessage, notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { date } from '@/lib/format';
import {
  downloadReport, useReportCatalog, useReportRun, type AppliedFilter, type ReportDef, type ReportKpi, type ReportParams, type ReportResult, type ReportRow,
} from '@/features/sales/report-center-api';
import { ReportChart } from './ReportChart';
import { csvReport, latinOnly, pdfReport, printReport } from './report-export';
import { ReportFilters } from './ReportFilters';
import { drillState, reportRequest } from './report-filters';
import { formatCell } from './report-format';
import { reportHref } from './report-pages';
import { Answer, Freshness } from './ReportStatus';
import { ReportTable, useReading, type Reading } from './ReportTable';

// ------------------------------------------------------------------ KPI tiles

export type Tile = ReportKpi & { onClick?: () => void; badge?: string; title?: string };

/** `wide`: the page has no list of reports beside it, so five tiles fit in a row where four would leave one alone. */
export function KpiTiles({ kpis, wide }: { kpis: Tile[]; wide?: boolean }) {
  if (kpis.length === 0) return null;
  return (
    <div className={cn('grid grid-cols-2 gap-3 sm:grid-cols-3', wide && [5, 9, 10].includes(kpis.length) ? 'xl:grid-cols-5' : 'xl:grid-cols-4')}>
      {kpis.map((k) => {
        const value = formatCell(k.value, k.type, { key: k.key });
        return (
          <button key={k.key} type="button" disabled={!k.onClick} onClick={k.onClick} title={k.title}
            className={cn('flex min-w-0 flex-col justify-start rounded-xl border bg-card p-3.5 text-start shadow-sm transition-colors', k.onClick && 'hover:border-primary/40 hover:bg-muted/30')}>
            <span className="flex min-h-5 w-full items-center justify-between gap-2">
              <span className="truncate text-[11px] font-medium uppercase tracking-wide text-muted-foreground" title={tx(k.label)}>{tx(k.label)}</span>
              {k.badge && <span className="shrink-0 rounded-full bg-muted px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground">{k.badge}</span>}
            </span>
            <span className={cn('mt-1 block w-full truncate font-semibold tabular-nums', value.length > 15 ? 'text-base' : value.length > 12 ? 'text-lg' : 'text-xl')} title={value}>{value}</span>
            {k.hint && <span className="mt-0.5 line-clamp-2 w-full text-xs text-muted-foreground" title={tx(k.hint)}>{tx(k.hint)}</span>}
          </button>
        );
      })}
    </div>
  );
}

// ------------------------------------------------------------------ figures

export type View = 'split' | 'table' | 'chart';

export const viewOf = (state: ReportParams): View => (state.view === 'chart' || state.view === 'table' ? state.view : 'split');
export const hasChart = (r: ReportResult | undefined): boolean => !!r && r.chart.kind !== 'none' && r.chart.series.length > 0;

export function ViewToggle({ view, onChange }: { view: View; onChange: (patch: ReportParams) => void }) {
  return (
    <div className="flex rounded-lg border bg-card p-0.5" role="group" aria-label={tx('View')}>
      {([['split', Columns2, tx('Both')], ['chart', BarChart3, tx('Chart')], ['table', Table2, tx('Table')]] as const).map(([v, Icon, label]) => (
        <button key={v} type="button" aria-pressed={view === v} onClick={() => onChange({ view: v === 'split' ? '' : v })}
          className={cn('flex items-center gap-1.5 rounded-md px-2.5 py-1.5 text-xs font-medium', view === v ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:bg-muted')}>
          <Icon className="h-3.5 w-3.5" />{label}
        </button>
      ))}
    </div>
  );
}

/** What a report found: tiles, chart, table and notes. */
export function ReportBody({ reading, view, onDrill, wide }: { reading: Reading; view: View; onDrill: (row: ReportRow) => void; wide?: boolean }) {
  const { report } = reading;
  if (!report) return null;
  const points = report.chartData ?? report.rows;
  return (
    <div className="space-y-4">
      {report.compared && <p className="text-xs text-muted-foreground">{tx('Compared with')} {date(report.compared.from)} – {date(report.compared.to)}</p>}
      <KpiTiles kpis={report.kpis} wide={wide} />
      {hasChart(report) && view !== 'table' && (
        <div className="rounded-xl border bg-card p-3 shadow-sm">
          <ReportChart spec={report.chart} rows={points} columns={report.columns} height={view === 'chart' ? 440 : 300} onSelect={points.some((r) => r._drill || r._route) ? onDrill : undefined} />
          {report.chartCut && <p className="mt-1 text-center text-xs text-muted-foreground">{tx('The chart shows the {{shown}} largest of {{of}}.', report.chartCut)}</p>}
        </div>
      )}
      {view !== 'chart' && <ReportTable reading={reading} onDrill={onDrill} />}
      {report.notes.length > 0 && (
        <div className="space-y-1 text-xs text-muted-foreground">
          {report.notes.map((n) => <p key={n} className="flex items-start gap-1.5"><Info className="mt-0.5 h-3.5 w-3.5 shrink-0" />{tx(n)}</p>)}
        </div>
      )}
    </div>
  );
}

/** Opens what a row stands for, with the filters of the page it is on. */
export function useDrill(state: ReportParams) {
  const { data: catalog } = useReportCatalog();
  const navigate = useNavigate();
  return (row: ReportRow) => {
    if (row._drill) navigate(reportHref(catalog, row._drill.report, drillState(state, row._drill.params)));
    else if (row._route) navigate(row._route);
  };
}

/** Files and paper, as the table is searched and sorted. A report has its Excel and CSV files from the server, with every row. */
export function FileButtons({ reading: { report: whole, shown: report }, disabled, busy = false, onServer }: { reading: Reading; disabled: boolean; busy?: boolean; onServer?: (format: 'xlsx' | 'csv') => void }) {
  const print = () => {
    if (report && !printReport(report)) notify.warning(tx('The browser blocked the print window'), tx('Allow pop-ups for this site and try again.'));
  };
  const pdf = () => {
    if (!report || latinOnly(report)) return report && pdfReport(report);
    // the PDF file has Latin letters only; the browser prints every script
    notify.info(tx('Choose “Save as PDF” in the print window'), tx('It shows the names of this report in their own letters.'));
    return print();
  };
  return (
    <>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button variant="outline" size="sm" disabled={!report || disabled || busy}>
            {busy ? <Loader2 className="me-1.5 h-4 w-4 animate-spin" /> : <Download className="me-1.5 h-4 w-4" />}{tx('Export')}
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          {onServer && <DropdownMenuItem onClick={() => onServer('xlsx')}><FileSpreadsheet className="me-2 h-4 w-4" />{tx('Excel (.xlsx)')}</DropdownMenuItem>}
          <DropdownMenuItem onClick={() => (onServer ? onServer('csv') : report && csvReport(report))}><FileText className="me-2 h-4 w-4" />{tx('CSV')}</DropdownMenuItem>
          <DropdownMenuItem onClick={pdf}><FileText className="me-2 h-4 w-4" />{tx('PDF')}</DropdownMenuItem>
          {onServer && whole?.rows.length !== report?.rows.length && <p className="max-w-56 px-2 py-1.5 text-xs text-muted-foreground">{tx('Excel and CSV hold every row of the report, PDF and print the ones found in the table.')}</p>}
        </DropdownMenuContent>
      </DropdownMenu>
      <Button variant="outline" size="sm" disabled={!report || disabled} onClick={print}><Printer className="me-1.5 h-4 w-4" />{tx('Print')}</Button>
    </>
  );
}

// ------------------------------------------------------------------ viewer

/** One report: filters, KPI tiles, chart / table toggle, drill-down, export (Excel, CSV, PDF) and print. */
export function ReportViewer({ def, state, onChange, onReset }: {
  def: ReportDef; state: ReportParams; onChange: (patch: ReportParams) => void; onReset: () => void;
}) {
  const params = useMemo(() => reportRequest(def, state), [def, state]);
  const run = useReportRun(def.key, params);
  const { data: report } = run;
  const reading = useReading(report);
  const drill = useDrill(state);
  const [busy, setBusy] = useState(false);
  // names of the chosen values stay while the next figures load
  const [applied, setApplied] = useState<AppliedFilter[]>([]);
  useEffect(() => { if (report) setApplied(report.applied); }, [report]);
  const stale = run.isPlaceholderData;

  const exportFile = async (format: 'xlsx' | 'csv') => {
    setBusy(true);
    try {
      await downloadReport(def.key, params, format);
    } catch (e) {
      notify.error(tx('Export failed'), await blobErrorMessage(e, ''));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="min-w-0 space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          <h2 className="text-lg font-semibold">{tx(def.title)}</h2>
          <p className="text-sm text-muted-foreground">{tx(def.description)}</p>
        </div>
        <div data-tour="sales.report.export" className="flex flex-wrap items-center gap-2 print:hidden">
          <Freshness at={stale ? null : report?.generatedAt} busy={run.isFetching} onRefresh={() => run.refetch()} />
          {hasChart(report) && <ViewToggle view={viewOf(state)} onChange={onChange} />}
          <FileButtons reading={reading} disabled={stale} busy={busy} onServer={exportFile} />
        </div>
      </div>

      <ReportFilters def={def} state={state} onChange={onChange} onReset={onReset} applied={applied} tour="sales.report.filters" />

      <Answer query={run}>
        <div data-tour="sales.report.body"><ReportBody reading={reading} view={viewOf(state)} onDrill={drill} /></div>
      </Answer>
    </div>
  );
}

export function ReportLink({ to, children }: { to: string; children: ReactNode }) {
  return <Link to={to} className="text-primary hover:underline">{children}</Link>;
}
