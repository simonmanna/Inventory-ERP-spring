import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { History, RefreshCw } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import {
  DataTablePagination, DateRangeFilter, FilterSelect, ListCard, ListPageHeader, ListToolbar, StatusPill,
} from '@/components/list';
import { EmptyState, ListSkeleton, LoadProblem, QtyChange } from '@/features/inventory/stock-ui';
import { fmtQty } from '@/features/inventory/stock-levels';
import { apiErrorMessage } from '@/lib/api-error';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { useStockLocations } from '@/features/inventory/locations';
import { useProductSearch } from '@/features/products/product-search';
import { api } from '@/lib/api';
import { formatMoney, dateTime } from '@/lib/format';
import { referenceLabel } from '@/lib/ledger-links';
import { useAuthStore } from '@/stores/auth.store';
import { DirectStockActions } from './DirectStockActions';
import { tx } from '@/lib/i18n/tx';
import { ExportCsvButton } from '@/features/inventory/stock-export-button';
import { exportLedger } from '@/features/inventory/stock-export';

interface LedgerEntry {
  id: string;
  ledgerCode: string;
  productId: string;
  type: string;
  qtyBefore: number;
  quantityChange: number;
  balanceAfter: number;
  /** Null without `inventory_valuation:read` (hardening R5b): formatMoney shows a dash. */
  unitCost: number | null;
  totalValue: number | null;
  referenceType: string | null;
  referenceId: string | null;
  notes: string | null;
  performedBy: string | null;
  createdAt: string;
  product: { id: string; code: string; name: string };
  variant: { id: string; name: string } | null;
  location: { id: string; code: string; name: string };
  batch: { id: string; batchNumber: string; expiryDate: string } | null;
}

interface LedgerMeta { page: number; pageSize: number; total: number; totalPages: number }

const MOVE_TYPE_LABELS: Record<string, string> = {
  receipt: tx('Receipt'),
  issue: tx('Issue'),
  adjustment_in: tx('Adj In'),
  adjustment_out: tx('Adj Out'),
  transfer_in: tx('Transfer In'),
  transfer_out: tx('Transfer Out'),
  opening_balance: tx('Opening Bal'),
  waste: tx('Waste'),
  return_in: tx('Return In'),
  return_to_supplier: tx('Rtn to Supplier'),
  expiry_write_off: tx('Expiry Write-Off'),
};

function MoveBadge({ type }: { type: string }) {
  const isIn = type.includes('in') || type === 'receipt' || type === 'opening_balance' || type === 'return_in';
  return (
    <StatusPill tone={isIn ? 'success' : 'danger'}>{MOVE_TYPE_LABELS[type] ?? type.replace(/_/g, ' ')}</StatusPill>
  );
}

export function StockLedgerPage() {
  const navigate = useNavigate();
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(25);
  const [productId, setProductId] = useState('');
  const [locationId, setLocationId] = useState('');
  const [typeFilter, setTypeFilter] = useState('');
  const [refTypeFilter, setRefTypeFilter] = useState('');
  const [dateFrom, setDateFrom] = useState('');
  const [dateTo, setDateTo] = useState('');

  const locations = useStockLocations();
  // A product picker searched on the server, instead of a typed product id that refetched the ledger per keystroke.
  // It lists products (product:read), which the ledger itself does not need: without it the filter is not offered.
  const canPickProduct = useAuthStore((s) => s.hasPermission)(PERMISSIONS.product.read);
  const products = useProductSearch<{ id: string; code: string; name: string }>({ enabled: canPickProduct });

  const params = new URLSearchParams();
  params.set('page', String(page));
  params.set('pageSize', String(pageSize));
  if (productId) params.set('productId', productId);
  if (locationId) params.set('locationId', locationId);
  if (typeFilter) params.set('type', typeFilter);
  if (refTypeFilter) params.set('referenceType', refTypeFilter);
  if (dateFrom) params.set('dateFrom', dateFrom);
  if (dateTo) params.set('dateTo', dateTo);

  const ledger = useQuery<{ data: LedgerEntry[]; meta: LedgerMeta }>({
    queryKey: ['inventory-ledger', page, pageSize, productId, locationId, typeFilter, refTypeFilter, dateFrom, dateTo],
    queryFn: async () => (await api.get(`/inventory/ledger?${params.toString()}`)).data,
  });

  const filtered = !!(productId || locationId || typeFilter || refTypeFilter || dateFrom || dateTo);
  const change = (set: (v: string) => void) => (v: string) => { set(v); setPage(1); };
  const clearAll = () => {
    for (const set of [setProductId, setLocationId, setTypeFilter, setRefTypeFilter, setDateFrom, setDateTo]) set('');
    setPage(1);
  };
  const rows = ledger.data?.data ?? [];

  return (
    <div className="space-y-4">
      <ListPageHeader icon={History} title={tx('Stock Ledger')}
        description={tx('Every movement of stock, newest first: what came in, what went out and what was left. Click a line to see the document behind it.')}
        actions={(
          <>
            <DirectStockActions />
            <ExportCsvButton onExport={() => exportLedger(params)} />
            <Button variant="outline" size="sm" aria-label={tx('Refresh')} onClick={() => ledger.refetch()}>
              <RefreshCw className={`h-4 w-4 ${ledger.isFetching ? 'animate-spin' : ''}`} />
            </Button>
          </>
        )} />

      <ListToolbar>
        {canPickProduct && (
          <SearchableSelect
            className="h-9 w-full sm:w-64"
            value={productId}
            onValueChange={change(setProductId)}
            options={products.options}
            onQueryChange={products.onQueryChange}
            loading={products.loading}
            footer={products.footer}
            selectedLabel={products.labelOf(productId)}
            placeholder={tx('All products')}
            clearLabel={tx('All products')}
            searchPlaceholder={tx('Search by code or name…')}
            contentClassName={PRODUCT_PICKER_PANEL}
            wrap
          />
        )}
        <FilterSelect value={locationId} onChange={change(setLocationId)} allLabel={tx('All locations')} className="w-[180px]"
          options={(locations.locations ?? []).map((l) => ({ value: l.id, label: `${l.code} — ${l.name}` }))} />
        <FilterSelect value={typeFilter} onChange={change(setTypeFilter)} allLabel={tx('All types')}
          options={Object.entries(MOVE_TYPE_LABELS).map(([value, label]) => ({ value, label }))} />
        <FilterSelect value={refTypeFilter} onChange={change(setRefTypeFilter)} allLabel={tx('All references')}
          options={[
            { value: 'direct_stock_in', label: tx('Direct Stock In') },
            { value: 'direct_stock_out', label: tx('Direct Stock Out') },
            { value: 'stock_out', label: tx('Stock Out') },
            { value: 'waste', label: tx('Waste') },
          ]} />
        <DateRangeFilter from={dateFrom} to={dateTo} onChange={(a, b) => { setDateFrom(a); setDateTo(b); setPage(1); }} />
        {filtered && <Button size="sm" variant="ghost" onClick={clearAll}>{tx('Clear filters')}</Button>}
      </ListToolbar>

      {ledger.isLoading && <ListSkeleton rows={8} />}
      {ledger.isError && <LoadProblem>{apiErrorMessage(ledger.error, tx('Could not load the stock ledger'))}</LoadProblem>}
      {ledger.data && rows.length === 0 && (
        <EmptyState icon={History} title={tx('No ledger entries found')} hint={filtered ? tx('Nothing matches these filters.') : undefined}
          action={filtered ? <Button size="sm" variant="outline" onClick={clearAll}>{tx('Clear filters')}</Button> : undefined} />
      )}
      {ledger.data && rows.length > 0 && (
        <ListCard>
          <div className="overflow-x-auto">
            <table className="w-full min-w-[980px] text-sm">
              <thead>
                <tr className="border-b">
                  <th className="px-3 py-2 text-start">{tx('Date')}</th>
                  <th className="px-3 py-2 text-start">{tx('Product')}</th>
                  <th className="px-3 py-2 text-start">{tx('Location')}</th>
                  <th className="px-3 py-2 text-start">{tx('Type')}</th>
                  <th className="px-3 py-2 text-end">{tx('Before')}</th>
                  <th className="px-3 py-2 text-end">{tx('Change')}</th>
                  <th className="px-3 py-2 text-end">{tx('After')}</th>
                  <th className="px-3 py-2 text-end">{tx('Unit Cost')}</th>
                  <th className="px-3 py-2 text-end">{tx('Total Value')}</th>
                  <th className="px-3 py-2 text-start">{tx('Reference')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((entry) => (
                  <tr key={entry.id} className="cursor-pointer border-b last:border-0 hover:bg-muted/30"
                    title={tx('Open the transaction this movement came from')} onClick={() => navigate(`/inventory/ledger/${entry.id}`)}>
                    <td className="whitespace-nowrap px-3 py-2">
                      {dateTime(entry.createdAt)}
                      <div className="font-mono text-xs text-muted-foreground">{entry.ledgerCode}</div>
                    </td>
                    <td className="px-3 py-2">
                      <Link to={`/inventory/items/${entry.productId}`} onClick={(e) => e.stopPropagation()} className="font-medium hover:text-primary hover:underline">
                        {entry.product.name}
                      </Link>
                      {entry.variant && <span className="text-muted-foreground"> · {entry.variant.name}</span>}
                      {entry.notes && <div className="max-w-56 truncate text-xs text-muted-foreground" title={entry.notes}>{entry.notes}</div>}
                    </td>
                    <td className="px-3 py-2 text-muted-foreground" title={entry.location.name}>{entry.location.code}</td>
                    <td className="px-3 py-2"><MoveBadge type={entry.type} /></td>
                    <td className="px-3 py-2 text-end tabular-nums text-muted-foreground">{fmtQty(Number(entry.qtyBefore))}</td>
                    <td className="px-3 py-2 text-end"><QtyChange value={Number(entry.quantityChange)} text={fmtQty(Number(entry.quantityChange))} /></td>
                    <td className="px-3 py-2 text-end font-semibold tabular-nums">{fmtQty(Number(entry.balanceAfter))}</td>
                    <td className="px-3 py-2 text-end tabular-nums">{formatMoney(entry.unitCost)}</td>
                    <td className="px-3 py-2 text-end tabular-nums">{formatMoney(entry.totalValue)}</td>
                    <td className="px-3 py-2">
                      {entry.referenceType && entry.referenceId
                        ? <>{referenceLabel(entry.referenceType)}<div className="max-w-40 truncate font-mono text-xs text-muted-foreground" title={entry.referenceId}>{entry.referenceId}</div></>
                        : <span className="text-muted-foreground">—</span>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <DataTablePagination page={ledger.data.meta.page} pageSize={ledger.data.meta.pageSize} total={ledger.data.meta.total}
            totalPages={ledger.data.meta.totalPages} onPageChange={setPage} onPageSizeChange={(n) => { setPageSize(n); setPage(1); }}
            pageSizeOptions={[25, 50, 100]} noun="movement" />
        </ListCard>
      )}
    </div>
  );
}
