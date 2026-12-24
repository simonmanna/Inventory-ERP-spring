import { useState } from 'react';
import { Link } from 'react-router';
import { DataTablePagination, FilterSelect, ListCard, SearchInput, StatusPill } from '@/components/list';
import { DataTable, type Column } from '@/components/data-table';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { countsOf, DELIVERY_STATUS_LABEL, DELIVERY_STATUS_TONE, reasonLabel, useRecipients, type Counts, type Recipient } from '@/features/crm/marketing-api';

const FILTERS = [
  { value: 'sent', label: tx('Sent') }, { value: 'clicked', label: tx('Clicked') }, { value: 'opted_out', label: tx('Opted out') },
  { value: 'waiting', label: tx('Waiting') }, { value: 'failed', label: tx('Not delivered') }, { value: 'unknown', label: tx('Not certain') },
  { value: 'skipped', label: tx('Left out') },
];

/** Everybody a message or a follow-up was meant for, and what became of it. */
export function Recipients({ of, id, counts }: { of: 'messages' | 'follow-ups'; id: string; counts: Counts }) {
  const [status, setStatus] = useState('');
  const [typed, setTyped] = useState('');
  const [page, setPage] = useState(1);
  const q = useDebouncedValue(typed.trim());
  const { data, isLoading } = useRecipients(of, id, { status, q, page, pageSize: 25 }, countsOf(counts));
  const columns: Column<Recipient>[] = [
    {
      key: 'name', header: tx('Person'),
      render: (r) => {
        const to = r.partnerId ? `/crm/customers/${r.partnerId}` : r.dealId ? `/crm/opportunities/${r.dealId}` : null;
        return <>{to ? <Link to={to} className="font-medium hover:underline">{r.name ?? '—'}</Link> : <span className="font-medium">{r.name ?? '—'}</span>}<span className="block text-xs text-muted-foreground" dir="ltr">{r.address}</span></>;
      },
    },
    {
      key: 'status', header: tx('Status'),
      render: (r) => <><StatusPill tone={DELIVERY_STATUS_TONE[r.status]}>{DELIVERY_STATUS_LABEL[r.status]}</StatusPill>{r.reason && <span className="mt-0.5 block max-w-[32ch] text-xs text-muted-foreground">{reasonLabel(r.reason)}</span>}</>,
    },
    { key: 'sentAt', header: tx('Sent'), className: 'whitespace-nowrap', render: (r) => (r.sentAt ? dateTime(r.sentAt) : '—') },
    { key: 'after', header: tx('Then'), render: (r) => [r.clicks > 0 && tx('clicked'), r.optedOutAt && tx('opted out')].filter(Boolean).join(', ') || '—' },
  ];
  return (
    <section className="space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        <h2 className="me-auto font-semibold">{tx('People')}</h2>
        <SearchInput value={typed} onChange={(v) => { setTyped(v); setPage(1); }} placeholder={tx('Name or address…')} className="sm:max-w-[220px]" />
        <FilterSelect value={status} onChange={(v) => { setStatus(v); setPage(1); }} options={FILTERS} allLabel={tx('Everybody')} />
      </div>
      <ListCard>
        <div className="overflow-x-auto">
          <DataTable columns={columns} data={data?.data ?? []} loading={isLoading} getRowId={(r) => r.id} cellClassName="py-2 px-4" headerRowClassName="h-9" emptyMessage={tx('Nobody here.')} />
        </div>
      </ListCard>
      {data && data.meta.totalPages > 1 && <DataTablePagination page={data.meta.page} pageSize={data.meta.pageSize} total={data.meta.total} totalPages={data.meta.totalPages} onPageChange={setPage} noun="person" />}
    </section>
  );
}
