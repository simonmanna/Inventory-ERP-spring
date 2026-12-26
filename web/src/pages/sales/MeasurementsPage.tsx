import { useNavigate } from 'react-router';
import { Ruler, Smartphone } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { AddIcon } from '@/components/ui/add-icon';
import { Button } from '@/components/ui/button';
import { DataTable, type Column } from '@/components/data-table';
import { DataTablePagination, FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput, StatusPill, useListState } from '@/components/list';
import { quoteTime, sheetStage, useMeasurementPeople, useMeasurements, type MeasureSheet } from '@/features/sales/measurements-api';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';

const FILTERS = { status: '', quoted: '', technicianId: '', salespersonId: '', unassigned: '' };

/** Site measurements: jobs to measure, to check and to quote (ADR-S111). */
export function MeasurementsPage() {
  const list = useListState(FILTERS);
  const navigate = useNavigate();
  const canWrite = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.measurementWrite));
  const sales = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.measurementAssign) || s.hasPermission(PERMISSIONS.sales.measurementQuote));
  const people = useMeasurementPeople(canWrite && sales).data;
  const phones = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.fieldDeviceManage));
  const { data, isLoading, isError } = useMeasurements({ page: list.page, pageSize: list.pageSize, q: list.search, ...list.filters });
  const meta = data?.meta;
  const named = (rows?: Array<{ id: string; name: string }>) => (rows ?? []).map((p) => ({ value: p.id, label: p.name }));

  const columns: Column<MeasureSheet>[] = [
    { key: 'number', header: tx('Number'), render: (s) => <span className="font-medium">{s.number}</span> },
    { key: 'customer', header: tx('Customer'), render: (s) => s.partnerName ?? <span>{s.prospectName} <span className="text-xs text-muted-foreground">({tx('not linked')})</span></span> },
    { key: 'site', header: tx('Site'), render: (s) => s.siteName ?? s.siteText ?? '—' },
    { key: 'rows', header: tx('Rows'), render: (s) => (s.rowCount ? `${s.rowCount} · ${s.pieces} ${tx('pcs')}` : '—') },
    { key: 'technician', header: tx('Measures'), render: (s) => s.technicianName ?? '—' },
    { key: 'salesperson', header: tx('Quotes'), render: (s) => s.salespersonName ?? '—' },
    { key: 'planned', header: tx('Planned'), render: (s) => (s.plannedDate ? date(s.plannedDate) : '—') },
    {
      key: 'time', header: tx('Time to quote'),
      render: (s) => { const q = quoteTime(s); return q ? <span className={q.waiting ? 'text-amber-800 dark:text-amber-300' : ''}>{q.text}{q.waiting && ` · ${tx('waiting')}`}</span> : '—'; },
    },
    { key: 'status', header: tx('Status'), render: (s) => { const st = sheetStage(s); return <StatusPill tone={st.tone}>{st.label}</StatusPill>; } },
  ];

  return (
    <div className="space-y-4">
      <ListPageHeader icon={Ruler} title={tx('Site Measurements')} description={tx('Sizes measured on site, checked here and turned into quotations.')}
        actions={<>
          {phones && <Button variant="outline" onClick={() => navigate('/sales/measurements/phones')}><Smartphone className="mr-1.5 h-4 w-4" />{tx('Phones')}</Button>}
          {canWrite && <Button onClick={() => navigate('/sales/measurements/new')}><AddIcon className="mr-1 h-4 w-4" />{tx('New measurement')}</Button>}
        </>} />
      <ListToolbar>
        <SearchInput value={list.searchInput} onChange={list.setSearchInput} placeholder={tx('Number, customer, phone, site…')} />
        <FilterSelect value={list.filters.status} onChange={(v) => list.setFilter('status', v)} allLabel={tx('All statuses')}
          options={[{ value: 'draft', label: tx('Draft') }, { value: 'submitted', label: tx('Submitted') }, { value: 'cancelled', label: tx('Cancelled') }]} />
        <FilterSelect value={list.filters.quoted} onChange={(v) => list.setFilter('quoted', v)} allLabel={tx('Quoted or not')}
          options={[{ value: 'false', label: tx('Not quoted') }, { value: 'true', label: tx('Quoted') }]} />
        {sales && canWrite && <>
          <FilterSelect value={list.filters.technicianId} onChange={(v) => list.setFilter('technicianId', v)} allLabel={tx('Anyone measures')} options={named(people?.technicians)} />
          <FilterSelect value={list.filters.salespersonId} onChange={(v) => list.setFilter('salespersonId', v)} allLabel={tx('Any salesperson')} options={named(people?.salespeople)} />
        </>}
        <label className="flex items-center gap-1.5 text-sm">
          <input type="checkbox" checked={list.filters.unassigned === 'true'} onChange={(e) => list.setFilter('unassigned', e.target.checked ? 'true' : '')} />
          {tx('Unassigned')}
        </label>
      </ListToolbar>
      <ListCard>
        <div className="overflow-x-auto">
          <DataTable columns={columns} data={data?.data ?? []} loading={isLoading} loadingRows={6} getRowId={(s) => s.id}
            onRowClick={(s) => navigate(`/sales/measurements/${s.id}`)} cellClassName="py-2.5 px-4" headerRowClassName="h-10"
            emptyMessage={isError ? tx('Could not load the measurements. Try again.') : tx('No measurements.')} />
        </div>
      </ListCard>
      {meta && (
        <DataTablePagination page={meta.page} pageSize={list.pageSize} total={meta.total} totalPages={meta.totalPages}
          onPageChange={list.setPage} onPageSizeChange={list.setPageSize} noun="measurement" />
      )}
    </div>
  );
}
