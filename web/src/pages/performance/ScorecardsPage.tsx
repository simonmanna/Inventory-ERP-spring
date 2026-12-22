import { Link, useNavigate } from 'react-router';
import { ClipboardList, Plus } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { DataTable, type Column } from '@/components/data-table';
import {
  DataTablePagination, FilterChips, FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput, useListState, type ActiveChip,
} from '@/components/list';
import { Button } from '@/components/ui/button';
import { useScorecards, type Level, type PeriodType, type ScorecardRow, type ScorecardStatus } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { LEVEL_LABEL, PERIOD_LABEL, STATUS_LABEL, percent, periodLabel, ratingNow } from './perf-format';
import { GoalCounts, StatusTag } from './perf-ui';

const FILTERS = { period: '', level: '', status: '' };
const options = (labels: Record<string, string>) => Object.entries(labels).map(([value, label]) => ({ value, label }));

/** Every scorecard the reader may open. */
export function ScorecardsPage() {
  const navigate = useNavigate();
  const has = useAuthStore((s) => s.hasPermission);
  const list = useListState(FILTERS);
  const { period, level, status } = list.filters;
  const { data, isLoading, isError, error } = useScorecards({
    page: list.page, pageSize: list.pageSize, search: list.search || undefined, periodType: period || undefined,
    level: level || undefined, status: status || undefined,
  });
  const chips: ActiveChip[] = [
    ...(list.search ? [{ key: 'q', label: `“${list.search}”`, onRemove: () => list.setSearchInput('') }] : []),
    ...(period ? [{ key: 'period', label: PERIOD_LABEL[period as PeriodType] ?? period, onRemove: () => list.setFilter('period', '') }] : []),
    ...(level ? [{ key: 'level', label: LEVEL_LABEL[level as Level] ?? level, onRemove: () => list.setFilter('level', '') }] : []),
    ...(status ? [{ key: 'status', label: STATUS_LABEL[status as ScorecardStatus] ?? status, onRemove: () => list.setFilter('status', '') }] : []),
  ];
  const columns: Column<ScorecardRow>[] = [
    {
      key: 'owner', header: tx('Owner'), render: (s) => (
        <div>
          <Link to={`/performance/scorecards/${s.id}`} className="font-medium hover:underline" onClick={(e) => e.stopPropagation()}>{s.owner.name}</Link>
          <div className="text-xs text-muted-foreground">{LEVEL_LABEL[s.level]}{s.level !== 'department' && s.department ? ` · ${s.department}` : ''}</div>
        </div>
      ),
    },
    { key: 'period', header: tx('Period'), render: (s) => <span className="whitespace-nowrap">{periodLabel(s.periodType, s.startDate, s.endDate)}</span> },
    { key: 'status', header: tx('Status'), render: (s) => <StatusTag status={s.status} /> },
    { key: 'goals', header: tx('Goals'), render: (s) => <GoalCounts card={s} /> },
    { key: 'overall', header: tx('Result'), className: 'text-end', render: (s) => <span className="font-semibold tabular-nums">{percent(s.overall)}</span> },
    { key: 'rating', header: tx('Rating'), render: (s) => ratingNow(s) ?? '—' },
  ];
  return (
    <div className="space-y-4">
      <ListPageHeader icon={ClipboardList} title={tx('Scorecards')} description={tx('Goals of the company, its departments, teams and employees, period by period.')}
        actions={(has(PERMISSIONS.performance.manage) || has(PERMISSIONS.performance.manageAll)) && (
          <Button asChild><Link to="/performance/scorecards/new"><Plus className="me-1.5 h-4 w-4" />{tx('New scorecard')}</Link></Button>
        )} />
      <ListToolbar chips={<FilterChips chips={chips} onClearAll={list.clearFilters} />}>
        <SearchInput value={list.searchInput} onChange={list.setSearchInput} placeholder={tx('Search by name or code…')} />
        <FilterSelect value={period} onChange={(v) => list.setFilter('period', v)} options={options(PERIOD_LABEL)} allLabel={tx('Every period')} />
        <FilterSelect value={level} onChange={(v) => list.setFilter('level', v)} options={options(LEVEL_LABEL)} allLabel={tx('Every level')} />
        <FilterSelect value={status} onChange={(v) => list.setFilter('status', v)} options={options(STATUS_LABEL)} allLabel={tx('All statuses')} className="w-[210px]" />
      </ListToolbar>
      {isError && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The scorecards could not be loaded.'))}</p>}
      <ListCard>
        <DataTable columns={columns} data={data?.data ?? []} loading={isLoading} getRowId={(s) => s.id}
          onRowClick={(s) => navigate(`/performance/scorecards/${s.id}`)} emptyMessage={tx('No scorecard matches.')} />
        {data && (
          <DataTablePagination page={data.meta.page} pageSize={data.meta.pageSize} total={data.meta.total} totalPages={data.meta.totalPages}
            onPageChange={list.setPage} onPageSizeChange={list.setPageSize} noun="scorecard" />
        )}
      </ListCard>
    </div>
  );
}
