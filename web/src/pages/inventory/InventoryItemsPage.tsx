import { useQuery } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { AlertTriangle, Boxes, MapPin, Package, PackageX, RefreshCw } from 'lucide-react';
import { Button } from '@/components/ui/button';
import {
  DataTablePagination, FilterChips, FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput, StatusPill,
  type ActiveChip,
} from '@/components/list';
import { useStockLocations } from '@/features/inventory/locations';
import { api } from '@/lib/api';
import { formatMoney } from '@/lib/format';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { DirectStockActions } from './DirectStockActions';
import { tx } from '@/lib/i18n/tx';
import { ExportCsvButton } from '@/features/inventory/stock-export-button';
import { exportStockLevels } from '@/features/inventory/stock-export';
import { apiErrorMessage } from '@/lib/api-error';
import { useSeesCost } from '@/features/inventory/cost-visibility';
import { fmtQty, stockLevelsQuery } from '@/features/inventory/stock-levels';
import { EmptyState, ListSkeleton, LoadProblem, StatTile, StatTiles } from '@/features/inventory/stock-ui';

interface ProductStockLevel {
  id: string;
  code: string;
  name: string;
  sku: string | null;
  productType: string;
  minQuantity: number | null;
  batchTracking: boolean;
  uom: string | null;
  totalQuantity: number;
  averageCost: number | null;
  totalValue?: number | null;
  isLow: boolean;
  isOut: boolean;
}

interface Stats { totalItems: number; lowStockCount: number; totalLocations: number; totalProducts: number }

const PRODUCT_TYPE_LABELS: Record<string, string> = {
  stockable: tx('Stockable'),
  consumable: tx('Consumable'),
  service: tx('Service'),
  fee: tx('Fee'),
  subscription: tx('Subscription'),
  asset: tx('Asset'),
};

export function InventoryItemsPage() {
  const navigate = useNavigate();
  const [search, setSearch] = useState('');
  const [locationId, setLocationId] = useState('');
  const [view, setView] = useState<'all' | 'low' | 'out'>('all');
  const debouncedSearch = useDebouncedValue(search, 350);
  // IIP D1: the list is paged on the server (was the first 25 products only); a filter change returns to page 1.
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(25);
  useEffect(() => { setPage(1); }, [debouncedSearch, locationId, view, pageSize]);

  // IIP D9 / S-9: one SQL aggregate; refreshed every 2 minutes and on window focus (was polled every 30 s).
  // IIP D6: stockOnly counts the same universe the list shows (stock-tracked goods).
  const stats = useQuery<Stats>({
    queryKey: ['inventory-stats', 'stock-only'],
    queryFn: async () => (await api.get<Stats>('/inventory/stats', { params: { stockOnly: 'true' } })).data,
    refetchInterval: 120_000,
    refetchOnWindowFocus: true,
  });

  const { locations } = useStockLocations();

  // IIP D6: services, fees and other non-stock products are left out (a product still holding stock stays listed).
  const query = stockLevelsQuery({ search: debouncedSearch, locationId: locationId || 'all', view, page, pageSize });

  const seesCost = useSeesCost();

  const items = useQuery<{ data: ProductStockLevel[]; meta: { page: number; pageSize: number; total: number; totalPages: number } }>({
    queryKey: ['inventory-product-stock-levels', debouncedSearch, locationId, view, page, pageSize],
    queryFn: async () => (await api.get(`/inventory/product-stock-levels?${query}`)).data,
  });

  const location = locations?.find((l) => l.id === locationId);
  const chips: ActiveChip[] = [
    ...(search ? [{ key: 'q', label: `“${search}”`, onRemove: () => setSearch('') }] : []),
    ...(location ? [{ key: 'loc', label: `${location.code} — ${location.name}`, onRemove: () => setLocationId('') }] : []),
    ...(view !== 'all' ? [{ key: 'view', label: view === 'low' ? tx('Low Stock') : tx('Out of Stock'), onRemove: () => setView('all') }] : []),
  ];
  const clearAll = () => { setSearch(''); setLocationId(''); setView('all'); };

  return (
    <div className="space-y-4">
      <ListPageHeader
        icon={Boxes}
        title={tx('Stock Levels')}
        description={tx('What you have on hand, per product and location. Click a product to see where it is and how it moved.')}
        actions={(
          <>
            <DirectStockActions />
            <ExportCsvButton onExport={() => exportStockLevels(new URLSearchParams(query))} />
            <Button variant="outline" size="sm" aria-label={tx('Refresh')} onClick={() => items.refetch()}>
              <RefreshCw className={`h-4 w-4 ${items.isFetching ? 'animate-spin' : ''}`} />
            </Button>
          </>
        )}
      />

      <StatTiles>
        <StatTile icon={Package} tone="info" label={tx('Total Products')} value={stats.data?.totalProducts ?? '—'} loading={stats.isLoading}
          active={view === 'all'} onClick={() => setView('all')} />
        <StatTile icon={Boxes} tone="success" label={tx('In Stock')} value={stats.data?.totalItems ?? '—'} loading={stats.isLoading} />
        <StatTile icon={AlertTriangle} tone="warning" label={tx('Low Stock')} value={stats.data?.lowStockCount ?? '—'} loading={stats.isLoading}
          active={view === 'low'} onClick={() => setView(view === 'low' ? 'all' : 'low')} />
        <StatTile icon={MapPin} tone="accent" label={tx('Locations')} value={stats.data?.totalLocations ?? '—'} loading={stats.isLoading} />
      </StatTiles>

      <ListToolbar chips={<FilterChips chips={chips} onClearAll={clearAll} />}>
        <SearchInput value={search} onChange={setSearch} placeholder={tx('Search products…')} />
        <FilterSelect value={locationId} onChange={setLocationId} allLabel={tx('All locations')} className="w-[190px]"
          options={(locations ?? []).map((l) => ({ value: l.id, label: `${l.code} — ${l.name}` }))} />
        <FilterSelect value={view === 'all' ? '' : view} onChange={(v) => setView((v || 'all') as typeof view)} allLabel={tx('Any stock level')}
          options={[{ value: 'low', label: tx('Low Stock') }, { value: 'out', label: tx('Out of Stock') }]} />
      </ListToolbar>

      {items.isLoading && <ListSkeleton rows={8} />}
      {items.isError && <LoadProblem>{apiErrorMessage(items.error, tx('Could not load stock levels'))}</LoadProblem>}
      {items.data?.data.length === 0 && (
        <EmptyState icon={PackageX} title={tx('No products found')}
          hint={chips.length ? tx('Nothing matches these filters.') : tx('Create products and receive stock to see it here.')}
          action={chips.length ? <Button size="sm" variant="outline" onClick={clearAll}>{tx('Clear filters')}</Button> : undefined} />
      )}

      {!!items.data?.data.length && (
        <ListCard>
          <div className="overflow-x-auto">
            <table className="w-full min-w-[680px] text-sm">
              <thead>
                <tr className="border-b bg-muted/50">
                  <th className="px-3 py-2 text-left font-medium">{tx('Product')}</th>
                  <th className="px-3 py-2 text-left font-medium">{tx('Type')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('On Hand')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Min Qty')}</th>
                  {seesCost && <th className="px-3 py-2 text-right font-medium">{tx('Avg Cost')}</th>}
                  {seesCost && <th className="px-3 py-2 text-right font-medium">{tx('Total Value')}</th>}
                  <th className="px-3 py-2 text-center font-medium">{tx('Status')}</th>
                </tr>
              </thead>
              <tbody>
                {items.data.data.map((item) => {
                  // The server values stock by its costing method; the average-cost product is only a fallback.
                  const value = item.totalValue != null ? Number(item.totalValue) : Number(item.averageCost ?? 0) * item.totalQuantity;
                  return (
                    <tr key={item.id} className="border-b hover:bg-muted/30 cursor-pointer" onClick={() => navigate(`/inventory/items/${item.id}`)}>
                      <td className="px-3 py-2.5">
                        <Link to={`/inventory/items/${item.id}`} className="font-medium hover:text-primary hover:underline" onClick={(e) => e.stopPropagation()}>{item.name}</Link>
                        <div className="font-mono text-xs text-muted-foreground">{item.code}</div>
                      </td>
                      <td className="px-3 py-2">
                        <span className="text-muted-foreground">{PRODUCT_TYPE_LABELS[item.productType] ?? item.productType}</span>
                      </td>
                      <td className={`px-3 py-2 text-right font-semibold tabular-nums ${item.isOut ? 'text-destructive' : item.isLow ? 'text-amber-600' : ''}`}>
                        {fmtQty(Number(item.totalQuantity))}{item.uom && <span className="ms-1 text-xs font-normal text-muted-foreground">{item.uom}</span>}
                      </td>
                      <td className="px-3 py-2 text-right text-muted-foreground">
                        {item.minQuantity != null ? fmtQty(Number(item.minQuantity)) : '—'}
                      </td>
                      {seesCost && (
                        <td className="px-3 py-2 text-right tabular-nums">
                          {formatMoney(item.averageCost)}
                        </td>
                      )}
                      {seesCost && (
                        <td className="px-3 py-2 text-right tabular-nums">
                          {formatMoney(value)}
                        </td>
                      )}
                      <td className="px-3 py-2 text-center">
                        {item.isOut ? (
                          <StatusPill tone="danger">{tx('Out of stock')}</StatusPill>
                        ) : item.isLow ? (
                          <StatusPill tone="warning">{tx('Low stock')}</StatusPill>
                        ) : (
                          <StatusPill tone="success">{tx('In stock')}</StatusPill>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <DataTablePagination
            page={items.data.meta.page}
            pageSize={items.data.meta.pageSize}
            total={items.data.meta.total}
            totalPages={items.data.meta.totalPages}
            onPageChange={setPage}
            onPageSizeChange={setPageSize}
            pageSizeOptions={[25, 50, 100, 200]}
            noun="product"
          />
        </ListCard>
      )}
    </div>
  );
}
