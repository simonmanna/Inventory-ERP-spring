import { useNavigate } from 'react-router';
import { Eye, HandCoins, ReceiptText } from 'lucide-react';
import type { PaginatedResult } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { DataTable, type Column } from '@/components/data-table';
import {
  DataTablePagination, DateRangeFilter, ExportMenu, FilterChips, FilterSelect, ListCard,
  ListPageHeader, ListToolbar, SearchInput, StatusPill, dateRangeLabel, describeFilters,
  useListState, type ActiveChip, type Tone,
} from '@/components/list';
import { api } from '@/lib/api';
import { fetchAllPages, type ExportColumn } from '@/lib/export-list';
import { currencyDecimals, money, date, useOrgCurrency } from '@/lib/format';
import { ccyAmount } from '@/features/pos/till-currency';
import { useReceipts } from '@/pages/pos/api';
import type { Receipt } from '@/pages/pos/types';
import { tx } from '@/lib/i18n/tx';

const methodLabel: Record<string, string> = {
  cash: tx('Cash'),
  card: tx('Card'),
  mobile_money: tx('Mobile Money'),
  mixed: tx('Mixed'),
  credit: tx('Credit'),
};

/** How a payment on account may have come in besides: recorded in the back office. */
const otherMethods: Record<string, string> = { bank: tx('Bank'), cheque: tx('Cheque') };

const settlementLabel: Record<string, string> = {
  unsettled: tx('Unsettled'),
  partially_settled: tx('Partially Paid'),
  settled: tx('Settled'),
  written_off: tx('Written Off'),
};

const settlementTone: Record<string, Tone> = {
  unsettled: 'neutral',
  partially_settled: 'warning',
  settled: 'success',
  written_off: 'danger',
};

const toOptions = (m: Record<string, string>) => Object.entries(m).map(([value, label]) => ({ value, label }));

/** What the list shows; empty: both. Sales alone is what the server answers without `kind`. */
const kindLabel: Record<string, string> = { sale: tx('Sales'), payment: tx('Payments on credit') };

const FILTERS = { kind: '', paymentMode: '', settlementStatus: '', dateFrom: '', dateTo: '' };

export function ReceiptsPage() {
  const navigate = useNavigate();
  const currency = useOrgCurrency();
  const list = useListState(FILTERS);
  const { kind, paymentMode, settlementStatus, dateFrom, dateTo } = list.filters;

  const query = {
    search: list.search || undefined,
    kind: kind === 'sale' ? undefined : kind === 'payment' ? 'payment' as const : 'all' as const,
    paymentMode: paymentMode || undefined,
    settlementStatus: settlementStatus || undefined,
    dateFrom: dateFrom || undefined,
    dateTo: dateTo || undefined,
  };
  const { data, isLoading, isFetching } = useReceipts({ page: list.page, pageSize: list.pageSize, ...query });
  const rows = data?.data ?? [];
  const meta = data?.meta;

  const chips: ActiveChip[] = [
    ...(list.search ? [{ key: 'q', label: `“${list.search}”`, onRemove: () => list.setSearchInput('') }] : []),
    ...(kind ? [{ key: 'kind', label: kindLabel[kind] ?? kind, onRemove: () => list.setFilter('kind', '') }] : []),
    ...(paymentMode ? [{ key: 'method', label: methodLabel[paymentMode] ?? paymentMode, onRemove: () => list.setFilter('paymentMode', '') }] : []),
    ...(settlementStatus ? [{ key: 'settlement', label: settlementLabel[settlementStatus] ?? settlementStatus, onRemove: () => list.setFilter('settlementStatus', '') }] : []),
    ...(dateFrom || dateTo ? [{ key: 'date', label: dateRangeLabel(dateFrom, dateTo), onRemove: () => list.setFilters({ dateFrom: '', dateTo: '' }) }] : []),
  ];

  const method = (r: Receipt) => (r.paymentMode ? methodLabel[r.paymentMode] ?? otherMethods[r.paymentMode] ?? r.paymentMode : '—');
  const isPayment = (r: Receipt) => r.kind === 'payment';
  /** The receipt a row opens: of a payment, that of the sale it was paid on. */
  const open = (r: Receipt) => navigate(`/pos/receipts/${r.invoiceId ?? r.id}`);

  const columns: Column<Receipt>[] = [
    {
      key: 'invoiceNumber',
      header: tx('Receipt #'),
      render: (r) => (isPayment(r) ? (
        <div>
          <span className="font-medium text-primary">{r.documentNumber}</span>
          <span className="flex items-center gap-1 text-xs text-emerald-700 dark:text-emerald-400">
            <HandCoins className="h-3.5 w-3.5 shrink-0" aria-hidden /> {tx('Payment on {{invoice}}', { invoice: r.invoiceNumber ?? '' })}
          </span>
        </div>
      ) : <span className="font-medium text-primary">{r.documentNumber}</span>),
    },
    { key: 'partner', header: tx('Customer'), render: (r) => r.partner?.name ?? <span className="text-muted-foreground">{tx('Walk-in')}</span> },
    { key: 'issueDate', header: tx('Date'), render: (r) => <span className="whitespace-nowrap text-muted-foreground">{date(r.issueDate)}</span> },
    { key: 'itemCount', header: tx('Items'), className: 'text-right', render: (r) => <span className="tabular-nums text-muted-foreground">{r.itemCount ?? '—'}</span> },
    {
      key: 'paymentMode',
      header: tx('Method'),
      render: (r) => <span className="rounded-md bg-muted px-1.5 py-0.5 text-xs font-medium">{method(r)}</span>,
    },
    { key: 'totalAmount', header: tx('Total'), className: 'text-right', render: (r) => (
      <div>
        <span className="font-semibold tabular-nums">{money(r.totalAmount, currency)}</span>
        {r.tenderCurrency ? <span className="block text-xs tabular-nums text-muted-foreground">{ccyAmount(Number(r.tenderAmount), r.tenderCurrency, currencyDecimals(r.tenderCurrency))}</span> : null}
      </div>
    ) },
    {
      key: 'settlementStatus',
      header: tx('Settlement'),
      render: (r) => (
        <StatusPill tone={settlementTone[r.settlementStatus] ?? 'neutral'}>
          {settlementLabel[r.settlementStatus] ?? r.settlementStatus}
        </StatusPill>
      ),
    },
    {
      key: 'actions',
      header: '',
      className: 'w-12 text-right',
      render: (r) => (
        <Button variant="ghost" size="icon" className="h-8 w-8" onClick={(e) => { e.stopPropagation(); open(r); }} aria-label={tx('View receipt')}>
          <Eye className="h-4 w-4" />
        </Button>
      ),
    },
  ];

  const exportColumns: ExportColumn<Receipt>[] = [
    { header: tx('Receipt #'), value: (r) => r.documentNumber },
    { header: tx('Type'), value: (r) => (isPayment(r) ? tx('Payment on {{invoice}}', { invoice: r.invoiceNumber ?? '' }) : tx('Sale')) },
    { header: tx('Customer'), value: (r) => r.partner?.name ?? '' },
    { header: tx('Date'), value: (r) => date(r.issueDate) },
    { header: tx('Items'), value: (r) => r.itemCount ?? '', align: 'right' },
    { header: tx('Method'), value: method },
    { header: tx('Total'), value: (r) => money(r.totalAmount, currency), align: 'right' },
    { header: tx('Settlement'), value: (r) => settlementLabel[r.settlementStatus] ?? r.settlementStatus },
  ];

  const fetchAll = () =>
    fetchAllPages<Receipt>(async (page, pageSize) => {
      const res = (await api.get<PaginatedResult<Receipt>>('/pos/receipts', { params: { ...query, page, pageSize } })).data;
      return { rows: res.data, totalPages: res.meta.totalPages };
    }, { pageSize: 100 });

  return (
    <div className="space-y-4">
      <ListPageHeader
        icon={ReceiptText}
        title={tx('Receipts')}
        description={tx('Sales, and the payments customers make later on credit sales. Click a row to view its full detail.')}
        actions={
          <ExportMenu
            basename="receipts"
            title={tx('Receipts')}
            subtitle={describeFilters(chips)}
            columns={exportColumns}
            pageRows={rows}
            total={meta?.total}
            fetchAll={fetchAll}
            totals={(all) => {
              // A payment on credit is money for a sale that is counted already: added to the sales it would count twice.
              const rows = kind === 'payment' ? all : all.filter((x) => !isPayment(x));
              const label = kind === 'payment' ? tx('Payments on credit') : tx('Sales');
              return [`${tx('Total')} (${label})`, '', '', '', '', '', money(rows.reduce((s, x) => s + Number(x.totalAmount || 0), 0), currency), ''];
            }}
          />
        }
      />

      <ListToolbar chips={<FilterChips chips={chips} onClearAll={list.clearFilters} />}>
        <SearchInput value={list.searchInput} onChange={list.setSearchInput} placeholder={tx('Search receipt # or customer…')} />
        <FilterSelect value={kind} onChange={(v) => list.setFilter('kind', v)} options={toOptions(kindLabel)} allLabel={tx('All types')} />
        <FilterSelect value={paymentMode} onChange={(v) => list.setFilter('paymentMode', v)} options={toOptions(methodLabel)} allLabel={tx('All methods')} />
        <FilterSelect value={settlementStatus} onChange={(v) => list.setFilter('settlementStatus', v)} options={toOptions(settlementLabel)} allLabel={tx('All settlements')} />
        <DateRangeFilter from={dateFrom} to={dateTo} onChange={(f, t) => list.setFilters({ dateFrom: f, dateTo: t })} />
      </ListToolbar>

      <ListCard>
        <div className={isFetching && !isLoading ? 'opacity-60 transition-opacity' : 'transition-opacity'}>
          <DataTable
            columns={columns}
            data={rows}
            loading={isLoading}
            loadingRows={10}
            getRowId={(r) => r.id}
            onRowClick={open}
            cellClassName="py-2.5 px-4"
            headerRowClassName="h-10"
            emptyMessage={chips.length ? tx('No receipts match these filters.') : tx('No receipts yet.')}
          />
        </div>
        {meta && (
          <DataTablePagination
            page={meta.page}
            pageSize={list.pageSize}
            total={meta.total}
            totalPages={meta.totalPages}
            onPageChange={list.setPage}
            onPageSizeChange={list.setPageSize}
            noun="receipt"
          />
        )}
      </ListCard>
    </div>
  );
}
