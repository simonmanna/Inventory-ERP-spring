import { useNavigate } from 'react-router';
import { Plus, Send } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { DataTable, type Column } from '@/components/data-table';
import { DataTablePagination, FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput, StatusPill, useListState } from '@/components/list';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import {
  CHANNELS, CHANNEL_LABEL, MESSAGE_STATUS_LABEL, MESSAGE_STATUS_TONE, useCampaigns, useMessages, type MarketingMessage, type MessageStatus,
} from '@/features/crm/marketing-api';
import { EmptyState, ErrorState } from '../crm-ui';
import { count, share, useMarketingRights } from './helpers';
import { ChannelName } from './parts';

/** Messages to many people at once: drafts, what is planned, what is on its way and what came of it. */
export function MessagesPage() {
  const list = useListState({ status: '', channel: '', campaignId: '' }, { defaultPageSize: 25 });
  const navigate = useNavigate();
  const { write } = useMarketingRights();
  const { data: campaigns } = useCampaigns();
  const { data, isLoading, isError, refetch } = useMessages({ page: list.page, pageSize: list.pageSize, q: list.search, ...list.filters });
  const rows = data?.data ?? [];
  const filtered = !!(list.search || list.filters.status || list.filters.channel || list.filters.campaignId);

  const columns: Column<MarketingMessage>[] = [
    {
      key: 'name', header: tx('Message'),
      render: (m) => <><span className="font-medium">{m.name}</span>{m.campaignName && <span className="block text-xs text-muted-foreground">{m.campaignName}</span>}</>,
    },
    { key: 'channel', header: tx('Channel'), render: (m) => <ChannelName channel={m.channel} /> },
    { key: 'audience', header: tx('Audience'), render: (m) => m.audienceName ?? '—' },
    { key: 'status', header: tx('Status'), render: (m) => <StatusPill tone={MESSAGE_STATUS_TONE[m.status]}>{MESSAGE_STATUS_LABEL[m.status]}</StatusPill> },
    {
      key: 'when', header: tx('When'), className: 'whitespace-nowrap',
      render: (m) => (m.status === 'scheduled' ? dateTime(m.scheduledAt) : m.startedAt ? dateTime(m.startedAt) : '—'),
    },
    { key: 'sent', header: tx('Sent'), className: 'text-end', render: (m) => <span className="tabular-nums">{m.startedAt ? count(m.sent) : '—'}{m.waiting > 0 && <span className="text-muted-foreground"> / {count(m.sent + m.waiting)}</span>}</span> },
    { key: 'clicked', header: tx('Clicked'), className: 'text-end', render: (m) => <span className="tabular-nums">{m.linkUrl && m.sent > 0 ? `${count(m.clicked)} (${share(m.clicked, m.sent)})` : '—'}</span> },
  ];

  return (
    <div className="space-y-4">
      <ListPageHeader icon={Send} title={tx('Messages')} description={tx('Write one message and send it to a whole audience by email, SMS or WhatsApp.')}
        actions={write && <Button onClick={() => navigate('/crm/marketing/messages/new')}><Plus className="me-1.5 h-4 w-4" />{tx('New message')}</Button>} />
      <ListToolbar>
        <SearchInput value={list.searchInput} onChange={list.setSearchInput} placeholder={tx('Search by name…')} />
        <FilterSelect value={list.filters.status} onChange={(v) => list.setFilter('status', v)} allLabel={tx('All statuses')}
          options={(Object.keys(MESSAGE_STATUS_LABEL) as MessageStatus[]).map((s) => ({ value: s, label: MESSAGE_STATUS_LABEL[s] }))} />
        <FilterSelect value={list.filters.channel} onChange={(v) => list.setFilter('channel', v)} allLabel={tx('All channels')}
          options={CHANNELS.map((c) => ({ value: c, label: CHANNEL_LABEL[c] }))} />
        {(campaigns ?? []).length > 0 && (
          <FilterSelect value={list.filters.campaignId} onChange={(v) => list.setFilter('campaignId', v)} allLabel={tx('All campaigns')} className="w-[200px]"
            options={campaigns!.map((c) => ({ value: c.id, label: c.name }))} />
        )}
      </ListToolbar>
      {isError ? <ErrorState message={tx('Could not load the messages.')} onRetry={() => refetch()} /> : (
        <ListCard>
          <div className="overflow-x-auto">
            <DataTable columns={columns} data={rows} loading={isLoading} getRowId={(m) => m.id} onRowClick={(m) => navigate(`/crm/marketing/messages/${m.id}`)}
              cellClassName="py-2.5 px-4" headerRowClassName="h-10"
              emptyMessage={filtered ? tx('No message matches these filters.') : (
                <EmptyState icon={Send} title={tx('No messages yet')} hint={tx('Choose an audience, write the text, check who gets it, then send it now or at a set time.')} />
              )} />
          </div>
        </ListCard>
      )}
      {data && data.meta.total > 0 && (
        <DataTablePagination page={data.meta.page} pageSize={list.pageSize} total={data.meta.total} totalPages={data.meta.totalPages} onPageChange={list.setPage}
          onPageSizeChange={list.setPageSize} noun="message" />
      )}
    </div>
  );
}
