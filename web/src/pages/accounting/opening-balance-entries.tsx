import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { FileInput, Plus } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { DataTable } from '@/components/data-table';
import { DataTablePagination, ListCard, ListPageHeader, StatusPill, type Tone } from '@/components/list';
import { Button } from '@/components/ui/button';
import {
  useOpeningEntries, useOpeningSummary, type EntryStatus, type OpeningEntryRow, type OpeningMigration,
} from '@/features/opening-balances/api';
import { inTile, statusText } from '@/features/opening-balances/form';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { CutOffCard } from './cut-off-card';
import { OpeningBalanceDialog } from './opening-balance-dialog';
import { DirectOpeningBalances, PostedDirectly } from './opening-balances-direct';

export const ENTRY_TONE: Record<EntryStatus, Tone> = {
  waiting_approval: 'warning', returned: 'danger', posted: 'success', reversed: 'neutral', cancelled: 'neutral',
};

const STATUSES: EntryStatus[] = ['waiting_approval', 'returned', 'posted', 'reversed', 'cancelled'];
const PAGE_SIZE = 20;

/** The move from the old books: its cut-off date, how far it is, and every entry with its state (ADR-S108). */
export function OpeningEntriesPage({ migration }: { migration: OpeningMigration }) {
  const permissions = useAuthStore((s) => s.permissions);
  const mayRead = permissions.includes(PERMISSIONS.openingBalance.read);
  const mayEnter = permissions.includes(PERMISSIONS.openingBalance.create) && migration.enabled && migration.status === 'open';
  const navigate = useNavigate();
  const [entering, setEntering] = useState(false);
  const set = !!migration.cutOffDate;

  return (
    <div className="space-y-5">
      <ListPageHeader icon={FileInput} title={tx('Opening Balances')}
        description={tx('What was open in the old books when your company started here: brought over once, approved, and never counted as new business.')}
        actions={mayEnter && <Button onClick={() => setEntering(true)}><Plus className="me-1.5 h-4 w-4" /> {tx('Enter an old balance')}</Button>} />
      <CutOffCard migration={migration} />
      {set && <Figures />}
      {set && <EntryList />}
      {/* Without a cut-off date balances are posted directly, as before; with one only the list of what was posted stays. */}
      {mayRead && (set ? <PostedDirectly /> : <DirectOpeningBalances embedded />)}
      {entering && <OpeningBalanceDialog migration={migration} onClose={() => setEntering(false)} onSaved={(e) => navigate(`/opening-balances/${e.id}`)} />}
    </div>
  );
}

function Figures() {
  const { data: s } = useOpeningSummary(true);
  if (!s) return null;
  const tiles: Array<{ label: string; value: string; alert?: boolean }> = [
    { label: tx('Customers brought over'), value: String(s.customers) },
    { label: tx('They owed us'), value: money(s.receivables, s.currencyCode) },
    { label: tx('They had paid in advance'), value: money(s.advances, s.currencyCode) },
    { label: tx('Waiting for approval'), value: s.waiting ? `${s.waiting} · ${money(s.waitingAmount, s.currencyCode)}` : '0', alert: s.waiting > 0 },
    { label: tx('Sent back to correct'), value: String(s.returned), alert: s.returned > 0 },
    { label: tx('Advances without a VAT decision'), value: String(s.vatToDecide), alert: s.vatToDecide > 0 },
  ];
  return (
    <dl className="grid grid-cols-2 gap-3 sm:grid-cols-[repeat(auto-fill,minmax(13.5rem,1fr))]">
      {tiles.map((t) => (
        <div key={t.label} className="rounded-xl border bg-card px-4 py-3 shadow-sm">
          <dt className="text-xs font-medium text-muted-foreground">{t.label}</dt>
          <dd className={cn('mt-0.5 font-semibold tabular-nums', t.alert && 'text-amber-700 dark:text-amber-400')}>{inTile(t.value)}</dd>
        </div>
      ))}
    </dl>
  );
}

function EntryList() {
  const [status, setStatus] = useState<EntryStatus | ''>('');
  const [page, setPage] = useState(1);
  const { data, isLoading } = useOpeningEntries({ status: status || undefined, page, pageSize: PAGE_SIZE });
  const navigate = useNavigate();
  return (
    <section className="space-y-3">
      <div role="group" aria-label={tx('Status')} className="flex flex-wrap gap-1.5">
        {(['', ...STATUSES] as const).map((s) => (
          <button key={s || 'all'} type="button" aria-pressed={status === s} onClick={() => { setStatus(s); setPage(1); }}
            className={cn('rounded-full border px-3 py-1 text-sm transition', status === s ? 'border-primary bg-primary text-primary-foreground' : 'hover:bg-muted')}>
            {s ? statusText(s) : tx('All')}
          </button>
        ))}
      </div>
      <ListCard>
        <DataTable<OpeningEntryRow>
          loading={isLoading}
          data={data?.data ?? []}
          getRowId={(r) => r.id}
          onRowClick={(r) => navigate(`/opening-balances/${r.id}`)}
          emptyMessage={status ? tx('No entry has this status.') : tx('Nothing entered yet. Start with a customer who owed you money on the cut-off date.')}
          columns={[
            { key: 'number', header: tx('Entry'), render: (r) => <Link className="whitespace-nowrap font-medium text-primary hover:underline" to={`/opening-balances/${r.id}`} onClick={(e) => e.stopPropagation()}>{r.number}</Link> },
            { key: 'partner', header: tx('Customer'), render: (r) => (r.partnerCount > 1 ? tx('{{v1}} customers', { v1: r.partnerCount }) : r.partnerName ?? '-') },
            { key: 'debt', header: tx('Owes us'), className: 'text-end tabular-nums', render: (r) => (Number(r.customerDebt) ? money(r.customerDebt) : '-') },
            { key: 'advance', header: tx('Paid in advance'), className: 'text-end tabular-nums', render: (r) => (Number(r.customerAdvance) ? money(r.customerAdvance) : '-') },
            { key: 'entered', header: tx('Entered'), render: (r) => <>{date(r.createdAt)}{r.createdByName ? <span className="block text-xs text-muted-foreground">{r.createdByName}</span> : null}</> },
            { key: 'status', header: tx('Status'), render: (r) => <StatusPill tone={ENTRY_TONE[r.status]}>{statusText(r.status)}</StatusPill> },
          ]}
        />
        {data && data.meta.total > PAGE_SIZE && (
          <DataTablePagination page={page} pageSize={PAGE_SIZE} total={data.meta.total} totalPages={data.meta.totalPages} onPageChange={setPage} noun="entry" />
        )}
      </ListCard>
    </section>
  );
}
