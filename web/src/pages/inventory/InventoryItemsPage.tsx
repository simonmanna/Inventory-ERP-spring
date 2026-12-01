import { useQuery } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Package, Search, AlertTriangle, TrendingDown,
  Boxes, RefreshCw, MapPin, XCircle,
} from 'lucide-react';
import { Card, CardContent } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import { Skeleton } from '@/components/ui/skeleton';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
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
import { DataTablePagination } from '@/components/list/data-table-pagination';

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
interface Location { id: string; code: string; name: string; type: string }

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
  const [locationId, setLocationId] = useState('all');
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

  const locations = useQuery<Location[]>({
    queryKey: ['inventory-locations'],
    queryFn: async () => {
      const res = await api.get<{ data: Location[] }>('/inventory/locations');
      return res.data.data ?? [];
    },
  });

  // IIP D6: services, fees and other non-stock products are left out (a product still holding stock stays listed).
  const query = stockLevelsQuery({ search: debouncedSearch, locationId, view, page, pageSize });

  const seesCost = useSeesCost();

  const items = useQuery<{ data: ProductStockLevel[]; meta: { page: number; pageSize: number; total: number; totalPages: number } }>({
    queryKey: ['inventory-product-stock-levels', debouncedSearch, locationId, view, page, pageSize],
    queryFn: async () => (await api.get(`/inventory/product-stock-levels?${query}`)).data,
  });

  return (
    <>
      <div className="space-y-4">
        <div className="flex items-center justify-between">
          <h1 className="text-2xl font-semibold">{tx('Stock Levels')}</h1>
          <div className="flex items-center gap-2">
            <DirectStockActions />
            <ExportCsvButton onExport={() => exportStockLevels(new URLSearchParams(query))} />
            <Button variant="outline" size="sm" onClick={() => items.refetch()}>
              <RefreshCw className="mr-2 h-3 w-3" />{tx('Refresh')}
            </Button>
          </div>
        </div>

      <div className="grid grid-cols-2 gap-2 md:grid-cols-4">
        <Card className="p-2">
          <CardContent className="flex items-center gap-2 p-0">
            <Package className="h-4 w-4 text-sky-600 shrink-0" />
            <div className="flex w-full items-center justify-between gap-1">
              <span className="text-xs text-muted-foreground">{tx('Total Products')}</span>
              <span className="text-sm font-bold text-sky-600">{stats.data?.totalProducts ?? '—'}</span>
            </div>
          </CardContent>
        </Card>
        <Card className="p-2">
          <CardContent className="flex items-center gap-2 p-0">
            <Boxes className="h-4 w-4 text-emerald-600 shrink-0" />
            <div className="flex w-full items-center justify-between gap-1">
              <span className="text-xs text-muted-foreground">{tx('In Stock')}</span>
              <span className="text-sm font-bold text-emerald-600">{stats.data?.totalItems ?? '—'}</span>
            </div>
          </CardContent>
        </Card>
        <Card className="p-2">
          <CardContent className="flex items-center gap-2 p-0">
            <AlertTriangle className="h-4 w-4 text-amber-600 shrink-0" />
            <div className="flex w-full items-center justify-between gap-1">
              <span className="text-xs text-muted-foreground">{tx('Low Stock')}</span>
              <span className="text-sm font-bold text-amber-600">{stats.data?.lowStockCount ?? '—'}</span>
            </div>
          </CardContent>
        </Card>
        <Card className="p-2">
          <CardContent className="flex items-center gap-2 p-0">
            <MapPin className="h-4 w-4 text-indigo-600 shrink-0" />
            <div className="flex w-full items-center justify-between gap-1">
              <span className="text-xs text-muted-foreground">{tx('Locations')}</span>
              <span className="text-sm font-bold text-indigo-600">{stats.data?.totalLocations ?? '—'}</span>
            </div>
          </CardContent>
        </Card>
      </div>

      <div className="flex flex-wrap items-center gap-2">
        <div className="relative flex-1 max-w-sm">
          <Search className="absolute left-2.5 top-2.5 h-4 w-4 text-muted-foreground" />
          <Input
            className="pl-8" placeholder={tx('Search products…')}
            value={search} onChange={(e) => setSearch(e.target.value)}
          />
        </div>
        <Select value={locationId} onValueChange={setLocationId}>
          <SelectTrigger className="w-44"><SelectValue placeholder={tx('All locations')} /></SelectTrigger>
          <SelectContent>
            <SelectItem value="all">{tx('All locations')}</SelectItem>
            {locations.data?.map((l) => (
              <SelectItem key={l.id} value={l.id}>{l.code} — {l.name}</SelectItem>
            ))}
          </SelectContent>
        </Select>
        <div className="flex gap-1">
          <Button size="sm" variant={view === 'all' ? 'default' : 'outline'} onClick={() => setView('all')}>{tx('All')}</Button>
          <Button size="sm" variant={view === 'low' ? 'default' : 'outline'} onClick={() => setView('low')}>
            <TrendingDown className="mr-1 h-3 w-3" />{tx('Low Stock')}
          </Button>
          <Button size="sm" variant={view === 'out' ? 'default' : 'outline'} onClick={() => setView('out')}>
            <XCircle className="mr-1 h-3 w-3" />{tx('Out of Stock')}
          </Button>
        </div>
      </div>

      {items.isLoading && <Skeleton className="h-64 w-full" />}

      {items.isError && (
        <div role="alert" className="rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive">
          {apiErrorMessage(items.error, tx('Could not load stock levels'))}
        </div>
      )}

      {items.data && (
        <>
          <div className="overflow-x-auto rounded-md border">
            <table className="w-full text-sm">
              <thead>
                <tr className="border-b bg-muted/50">
                  <th className="px-3 py-2 text-left font-medium">{tx('Product')}</th>
                  <th className="px-3 py-2 text-left font-medium">{tx('Code')}</th>
                  <th className="px-3 py-2 text-left font-medium">{tx('Type')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('On Hand')}</th>
                  <th className="px-3 py-2 text-left font-medium">{tx('Unit')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Min Qty')}</th>
                  {seesCost && <th className="px-3 py-2 text-right font-medium">{tx('Avg Cost')}</th>}
                  {seesCost && <th className="px-3 py-2 text-right font-medium">{tx('Total Value')}</th>}
                  <th className="px-3 py-2 text-center font-medium">{tx('Status')}</th>
                </tr>
              </thead>
              <tbody>
                {items.data.data.length === 0 && (
                  <tr><td colSpan={seesCost ? 9 : 7} className="px-3 py-8 text-center text-muted-foreground">{tx('No products found')}</td></tr>
                )}
                {items.data.data.map((item) => {
                  // The server values stock by its costing method; the average-cost product is only a fallback.
                  const value = item.totalValue != null ? Number(item.totalValue) : Number(item.averageCost ?? 0) * item.totalQuantity;
                  return (
                    <tr key={item.id} className="border-b hover:bg-muted/30 cursor-pointer" onClick={() => navigate(`/inventory/items/${item.id}`)}>
                      <td className="px-3 py-2 font-medium hover:text-primary hover:underline">{item.name}</td>
                      <td className="px-3 py-2 text-muted-foreground">{item.code}</td>
                      <td className="px-3 py-2">
                        <Badge variant="outline" className="text-xs">{PRODUCT_TYPE_LABELS[item.productType] ?? item.productType}</Badge>
                      </td>
                      <td className={`px-3 py-2 text-right font-mono tabular-nums ${item.isOut ? 'text-destructive' : item.isLow ? 'text-amber-600' : ''}`}>
                        {fmtQty(Number(item.totalQuantity))}
                      </td>
                      <td className="px-3 py-2 text-muted-foreground">{item.uom ?? '—'}</td>
                      <td className="px-3 py-2 text-right text-muted-foreground">
                        {item.minQuantity != null ? fmtQty(Number(item.minQuantity)) : '—'}
                      </td>
                      {seesCost && (
                        <td className="px-3 py-2 text-right font-mono tabular-nums">
                          {formatMoney(item.averageCost)}
                        </td>
                      )}
                      {seesCost && (
                        <td className="px-3 py-2 text-right font-mono tabular-nums">
                          {formatMoney(value)}
                        </td>
                      )}
                      <td className="px-3 py-2 text-center">
                        {item.isOut ? (
                          <Badge variant="destructive">{tx('Out of stock')}</Badge>
                        ) : item.isLow ? (
                          <Badge variant="secondary" className="bg-amber-100 text-amber-800">{tx('Low stock')}</Badge>
                        ) : (
                          <Badge variant="default" className="bg-emerald-100 text-emerald-800">{tx('In stock')}</Badge>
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
        </>
      )}
    </div>

  </>
  );
}
