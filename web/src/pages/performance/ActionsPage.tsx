import { ListChecks } from 'lucide-react';
import { Skeleton } from '@/components/ui/skeleton';
import {
  DataTablePagination, FilterChips, FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput, useListState, type ActiveChip,
} from '@/components/list';
import { useActions } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { ACTION_LABEL, ActionList } from './actions';

const STATUS: Record<string, string> = { ...ACTION_LABEL, overdue: tx('Overdue') };
const MINE: Record<string, string> = { true: tx('Only mine') };

/** Corrective actions of every scorecard the reader may open, and their own; the ones due first on top. */
export function ActionsPage() {
  const list = useListState({ status: '', mine: '' });
  const { status, mine } = list.filters;
  const { data, isLoading, isError, error } = useActions({
    page: list.page, pageSize: list.pageSize, search: list.search || undefined, status: status || undefined, mine: mine ? true : undefined,
  });
  const chips: ActiveChip[] = [
    ...(list.search ? [{ key: 'q', label: `“${list.search}”`, onRemove: () => list.setSearchInput('') }] : []),
    ...(status ? [{ key: 'status', label: STATUS[status] ?? status, onRemove: () => list.setFilter('status', '') }] : []),
    ...(mine ? [{ key: 'mine', label: MINE.true, onRemove: () => list.setFilter('mine', '') }] : []),
  ];
  return (
    <div className="space-y-4">
      <ListPageHeader icon={ListChecks} title={tx('Corrective actions')} description={tx('What was agreed about missed targets, by whom and until when.')} />
      <ListToolbar chips={<FilterChips chips={chips} onClearAll={list.clearFilters} />}>
        <SearchInput value={list.searchInput} onChange={list.setSearchInput} placeholder={tx('Search by action or person…')} />
        <FilterSelect value={status} onChange={(v) => list.setFilter('status', v)} allLabel={tx('All statuses')}
          options={['open', 'overdue', 'done', 'cancelled'].map((value) => ({ value, label: STATUS[value] }))} />
        <FilterSelect value={mine} onChange={(v) => list.setFilter('mine', v)} allLabel={tx('Everybody')} options={[{ value: 'true', label: MINE.true }]} />
      </ListToolbar>
      {isError && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The actions could not be loaded.'))}</p>}
      {isLoading && <Skeleton className="h-64" />}
      {data && (
        <ListCard>
          {data.data.length ? <ActionList actions={data.data} withScorecard className="rounded-none border-0 shadow-none" />
            : <p className="py-10 text-center text-sm text-muted-foreground">{tx('No action matches.')}</p>}
          <DataTablePagination page={data.meta.page} pageSize={data.meta.pageSize} total={data.meta.total} totalPages={data.meta.totalPages}
            onPageChange={list.setPage} onPageSizeChange={list.setPageSize} noun="action" />
        </ListCard>
      )}
    </div>
  );
}
