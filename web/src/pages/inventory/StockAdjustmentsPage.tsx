import { useQuery, useQueries, useMutation, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { Plus, Trash2, Save, CheckCircle2, XCircle, Eye, RefreshCw, Undo2 } from 'lucide-react';
import { Card, CardContent } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import { Skeleton } from '@/components/ui/skeleton';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { useStaffOptions } from '@/features/inventory/staff-options';
import { ReasonDialog, isStockDriftError } from '@/features/inventory/reason-dialog';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import {
  Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter,
} from '@/components/ui/dialog';
import { PERMISSIONS } from '@erp/shared';
import { DataTablePagination } from '@/components/list/data-table-pagination';
import { api } from '@/lib/api';
import { describeApiError, notifyApiError } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { notify } from '@/lib/notify';
import { dateTime } from '@/lib/format';
import { useClientPage } from '@/lib/use-client-page';
import { DocDateRange, DocListCapNotice, docDateParams } from '@/features/inventory/doc-list';
import { useAuthStore } from '@/stores/auth.store';
import { locationOption, useStockLocations } from '@/features/inventory/locations';

import {
  type StockLevel, fetchAllStockLevels, fmtQty, apiErrorMessage as errMsg,
} from '@/features/inventory/stock-levels';
import { tx } from '@/lib/i18n/tx';
import { ScanToAdd, type ScannedProduct } from '@/components/scan/scan-box';
import { LotField } from '@/features/inventory/lot-field';
import { NO_VARIANT, VariantSelect } from '@/features/products/variant-select';
import { fetchVariantOptions } from '@/features/products/variants-api';
import { type VariantStockRow, variantQty, variantStockQuery } from '@/features/inventory/variant-stock';

interface AdjustmentItem {
  id: string; productId: string; productName: string; unit: string | null;
  qtySystem: string | number; qtyActual: string | number; qtyDiff: string | number;
  /** The line's variant (2026-12-08); null for a product without variants or stock held without one. */
  variantId?: string | null; variantName?: string | null;
}
interface AdjustmentRow {
  id: string; adjCode: string; createdAt: string; reason: string; status: string; notes: string | null;
  location: { id: string; code: string; name: string } | null;
  items: AdjustmentItem[];
  approvedAt: string | null; postedAt: string | null;
  reversedAt?: string | null; reversalReason?: string | null;
}

interface DraftLine {
  key: number;
  productId: string;
  /**
   * ADR-S058: variant of a product with variants (its stock is counted per variant); {@link NO_VARIANT} counts the
   * stock held without a variant (received before the product got variants).
   */
  variantId?: string | null;
  /** Counted quantity as typed; '' means not yet counted. */
  actual: string;
  /** Review M-7: the product has variants, so the line must name one (its stock is per variant). */
  hasVariants?: boolean;
  /** Counts one lot of a lot-tracked product instead of the whole product; `lotOnHand` is that lot's quantity. */
  batchNumber?: string;
  lotOnHand?: number;
}

// Must match STOCK_ADJUSTMENT_REASONS in @erp/shared (API rejects anything else).
const ADJUSTMENT_REASONS = [
  { value: 'cycle_count', label: tx('Cycle Count') },
  { value: 'damaged', label: tx('Damaged') },
  { value: 'expired', label: tx('Expired') },
  { value: 'theft', label: tx('Theft / Loss') },
  { value: 'found', label: tx('Found / Surplus') },
  { value: 'initial_count', label: tx('Initial Stock Count') },
  { value: 'other', label: tx('Other') },
];
const REASON_LABELS = Object.fromEntries(ADJUSTMENT_REASONS.map((r) => [r.value, r.label]));

const STATUS_COLORS: Record<string, string> = {
  draft: 'bg-gray-100 text-gray-700',
  pending: 'bg-amber-100 text-amber-700',
  approved: 'bg-emerald-100 text-emerald-700',
  completed: 'bg-emerald-100 text-emerald-700',
  rejected: 'bg-red-100 text-red-700',
  cancelled: 'bg-red-100 text-red-700',
  reversed: 'bg-slate-200 text-slate-700',
};
const STATUS_LABELS: Record<string, string> = { completed: 'posted' };

let lineSeq = 0;
const blankLine = (): DraftLine => ({ key: ++lineSeq, productId: '', actual: '' });

export function StockAdjustmentsPage() {
  const qc = useQueryClient();
  // Same permissions the API enforces: create, and approve for approve / cancel / reverse.
  const has = useAuthStore((s) => s.hasPermission);
  const canCreate = has(PERMISSIONS.inventoryDoc.create);
  const canApprove = has(PERMISSIONS.inventoryDoc.approve);
  const [showForm, setShowForm] = useState(false);
  const [viewing, setViewing] = useState<AdjustmentRow | null>(null);
  const [statusFilter, setStatusFilter] = useState('all');
  const [dateFrom, setDateFrom] = useState('');
  const [dateTo, setDateTo] = useState('');
  const [locationId, setLocationId] = useState('');
  const [reason, setReason] = useState('cycle_count');
  const [notes, setNotes] = useState('');
  const [responsibleId, setResponsibleId] = useState('');
  const [approvedId, setApprovedId] = useState('');
  const [lines, setLines] = useState<DraftLine[]>([blankLine()]);
  // Approval refused because stock moved since the adjustment was created.
  const [drift, setDrift] = useState<{ id: string; code: string; lines: string[] } | null>(null);
  const [reversing, setReversing] = useState<AdjustmentRow | null>(null);

  const staffOptionsQuery = useStaffOptions();
  const staffOptions = staffOptionsQuery.data ?? [];

  const adjustments = useQuery<AdjustmentRow[]>({
    queryKey: ['stock-adjustments', statusFilter, dateFrom, dateTo],
    queryFn: async () => {
      const params: Record<string, string> = { ...docDateParams(dateFrom, dateTo) };
      if (statusFilter !== 'all') params.status = statusFilter;
      return (await api.get<AdjustmentRow[]>('/inventory/adjustments', { params })).data;
    },
  });

  const paged = useClientPage(adjustments.data, 25, `${statusFilter}|${dateFrom}|${dateTo}`);

  const locations = useStockLocations();
  const locationOptions = useMemo(() => (locations.locations ?? []).map(locationOption), [locations.locations]);

  const stockLevels = useQuery<StockLevel[]>({
    queryKey: ['inventory-product-stock-levels', 'adjustment', locationId],
    queryFn: () => fetchAllStockLevels(locationId),
    enabled: showForm && !!locationId,
    staleTime: 0,
  });

  const levelById = useMemo(
    () => new Map((stockLevels.data ?? []).map((s) => [s.id, s])),
    [stockLevels.data],
  );

  // 2026-12-08 (owner request): each product with variants on the form loads its on-hand per variant at the location,
  // so a variant line shows its own system figure and difference instead of being counted blind.
  const variantProductIds = useMemo(
    () => [...new Set(lines.filter((l) => l.productId && (l.hasVariants || l.variantId)).map((l) => l.productId))],
    [lines],
  );
  const variantStockQueries = useQueries({
    queries: variantProductIds.map((pid) => ({ ...variantStockQuery(pid, locationId), enabled: showForm && !!locationId })),
  });
  const variantStockBy = new Map<string, VariantStockRow[] | undefined>(
    variantProductIds.map((pid, i) => [pid, variantStockQueries[i]?.data]),
  );
  const variantStockFetching = variantStockQueries.some((q) => q.isFetching);
  /** The on-hand a line is counted against: the variant's for a variant line, the product's otherwise. */
  const variantLine = (l: DraftLine) => !!l.productId && (!!l.variantId || !!l.hasVariants);
  const systemOf = (l: DraftLine): number | undefined => {
    if (!l.productId) return undefined;
    if (l.batchNumber?.trim()) return l.lotOnHand ?? 0;
    if (variantLine(l)) {
      return l.variantId ? variantQty(variantStockBy.get(l.productId), l.variantId === NO_VARIANT ? null : l.variantId) : undefined;
    }
    return levelById.get(l.productId)?.totalQuantity ?? 0;
  };
  const prefill = (q: number | undefined) => (q === undefined ? '' : String(Number(q.toFixed(6))));

  const productOptions = useMemo(
    () => (stockLevels.data ?? []).map((s) => ({
      value: s.id,
      label: s.name,
      code: s.code,
      hint: tx('On hand: {{v1}}{{v2}}', { v1: fmtQty(s.totalQuantity), v2: s.uom ? ` ${s.uom}` : '' }),
    })),
    [stockLevels.data],
  );

  const resetForm = () => {
    setLines([blankLine()]);
    setNotes('');
    setReason('cycle_count');
    setResponsibleId('');
    setApprovedId('');
  };

  const invalidateStock = () => {
    for (const key of ['stock-adjustments', 'inventory-product-stock-levels', 'inventory-items', 'inventory-stats', 'inventory-ledger', 'inventory-variant-stock', 'inventory-item-detail', 'inventory-serials']) {
      qc.invalidateQueries({ queryKey: [key] });
    }
  };

  const filled = lines.filter((l) => l.productId);
  const lineCounts = new Map<string, number>();
  // One line per product and variant: two variants of one product are different stock.
  const lineKey = (l: DraftLine) => `${l.productId}|${l.variantId === NO_VARIANT ? '' : l.variantId ?? ''}`;
  for (const l of filled) lineCounts.set(lineKey(l), (lineCounts.get(lineKey(l)) ?? 0) + 1);
  const duplicateIds = new Set([...lineCounts].filter(([, n]) => n > 1).map(([id]) => id));
  const invalidActual = filled.some((l) => l.actual.trim() === '' || !Number.isFinite(Number(l.actual)) || Number(l.actual) < 0);
  const missingVariant = filled.some((l) => l.hasVariants !== false && !l.variantId);
  const canSubmit = !missingVariant && !!locationId && !!responsibleId && !!approvedId && filled.length > 0 && !invalidActual && duplicateIds.size === 0 && !stockLevels.isFetching && !variantStockFetching;

  const create = useMutation({
    mutationFn: async (post: boolean) => {
      // Stable keys: a retry after a lost answer replays instead of creating (and posting) a second adjustment.
      const doc = await idempotentPost<AdjustmentRow>('/inventory/adjustments', {
        locationId,
        responsibleById: responsibleId,
        approvedById: approvedId,
        reason,
        notes: notes.trim() || undefined,
        items: filled.map((l) => ({
          productId: l.productId,
          ...(l.variantId && l.variantId !== NO_VARIANT ? { variantId: l.variantId } : {}),
          qtyActual: Number(l.actual),
          unit: levelById.get(l.productId)?.uom ?? undefined,
          ...(l.batchNumber?.trim() ? { batchNumber: l.batchNumber.trim() } : {}),
        })),
      });
      if (!post) return { doc, posted: false as const };
      try {
        return { doc: await idempotentPost<AdjustmentRow>(`/inventory/adjustments/${doc.id}/approve`, {}), posted: true as const };
      } catch (e) {
        // Document exists; it just could not post yet (approval policy / permission).
        return { doc, posted: false as const, postError: describeApiError(e, tx('Posting failed')) };
      }
    },
    onSuccess: (r) => {
      if (r.posted) notify.success(tx('{{adjCode}} posted — stock updated', { adjCode: r.doc.adjCode }));
      else if ('postError' in r && r.postError) notify.error(tx('{{adjCode}} saved as pending: {{postError}}', { adjCode: r.doc.adjCode, postError: r.postError }));
      else notify.success(tx('{{adjCode}} saved as pending', { adjCode: r.doc.adjCode }));
      setShowForm(false);
      resetForm();
      invalidateStock();
    },
    onError: (e: unknown) => notifyApiError(e, tx('Could not save adjustment')),
  });

  const approve = useMutation({
    mutationFn: (v: { id: string; forceReason?: string }) =>
      idempotentPost<AdjustmentRow>(
        `/inventory/adjustments/${v.id}/approve`,
        v.forceReason ? { force: true, forceReason: v.forceReason } : {},
      ),
    onSuccess: (d) => { notify.success(tx('{{adjCode}} posted — stock updated', { adjCode: d.adjCode })); setViewing(null); setDrift(null); invalidateStock(); },
    onError: (e: any, v) => {
      if (isStockDriftError(e)) {
        const row = adjustments.data?.find((a) => a.id === v.id);
        setDrift({ id: v.id, code: row?.adjCode ?? '', lines: e.response.data.drifted ?? [] });
        return;
      }
      notifyApiError(e, tx('Posting failed'));
    },
  });

  const reverse = useMutation({
    mutationFn: (v: { id: string; reason: string }) =>
      idempotentPost<AdjustmentRow>(`/inventory/adjustments/${v.id}/reverse`, { reason: v.reason }),
    onSuccess: (d) => { notify.success(tx('{{adjCode}} reversed — stock and journals restored', { adjCode: d.adjCode })); setReversing(null); setViewing(null); invalidateStock(); },
    onError: (e: unknown) => notifyApiError(e, tx('Reversal failed')),
  });

  const cancel = useMutation({
    mutationFn: (id: string) => idempotentPost<AdjustmentRow>(`/inventory/adjustments/${id}/cancel`),
    onSuccess: (d) => { notify.success(`${d.adjCode} cancelled`); setViewing(null); qc.invalidateQueries({ queryKey: ['stock-adjustments'] }); },
    onError: (e: unknown) => notifyApiError(e, tx('Cancel failed')),
  });

  const updateLine = (key: number, patch: Partial<DraftLine>) =>
    setLines((prev) => prev.map((l) => (l.key === key ? { ...l, ...patch } : l)));

  const pickProduct = (key: number, productId: string, scannedVariantId: string | null = null) => {
    const level = levelById.get(productId);
    // Review M-7: the listed on-hand is the total of all variants, so a product with variants is pre-filled only once
    // its variant is known (chosen, or scanned with its barcode) with that variant's own figure; a product without
    // variants is pre-filled with the system figure.
    updateLine(key, { productId, variantId: scannedVariantId, actual: '', hasVariants: undefined, batchNumber: '', lotOnHand: undefined });
    fetchVariantOptions(qc, productId).then(async (options) => {
      const hasVariants = options.length > 0;
      let actual: string | undefined;
      if (!hasVariants) actual = level ? prefill(level.totalQuantity) : undefined;
      else if (scannedVariantId && locationId) {
        const rows = await qc.fetchQuery(variantStockQuery(productId, locationId)).catch(() => undefined);
        actual = rows ? prefill(variantQty(rows, scannedVariantId)) : undefined;
      }
      setLines((prev) => prev.map((l) => (l.key === key && l.productId === productId
        ? { ...l, hasVariants, actual: actual ?? l.actual }
        : l)));
    }).catch(() => updateLine(key, { hasVariants: false }));
  };
  /** IIP E4: a scanned product fills the first empty line, or a new one. */
  const addScanned = (hit: ScannedProduct) => {
    const open = lines.find((l) => !l.productId);
    let key: number;
    if (open) key = open.key;
    else {
      const nl = blankLine();
      key = nl.key;
      setLines((p) => [...p, nl]);
    }
    // A variant's own barcode names the variant: keep it (it used to be dropped, leaving the line to be picked again).
    pickProduct(key, hit.productId, hit.variantId ?? null);
  };
  /** A variant line is pre-filled with the variant's own on-hand at the location (blank until it is loaded). */
  const pickVariant = (key: number, productId: string, variantId: string | null) => {
    const q = variantId ? variantQty(variantStockBy.get(productId), variantId === NO_VARIANT ? null : variantId) : undefined;
    updateLine(key, { variantId, actual: prefill(q), batchNumber: '', lotOnHand: undefined });
  };
  /** The actual quantity follows what the line is measured against: the lot, or the whole product once it is cleared. */
  const pickLot = (line: DraftLine, batchNumber: string, lotOnHand: number | undefined) => {
    const next = { ...line, batchNumber, lotOnHand };
    updateLine(line.key, { batchNumber, lotOnHand, actual: prefill(batchNumber.trim() ? lotOnHand : systemOf(next)) });
  };

  const isPending = (s: string) => s === 'pending' || s === 'draft';

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="text-2xl font-semibold">{tx('Stock Adjustments')}</h1>
          <p className="text-sm text-muted-foreground">{tx('Correct stock levels, record damages, cycle counts')}</p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <DocDateRange from={dateFrom} to={dateTo} onFrom={setDateFrom} onTo={setDateTo} />
          <Select value={statusFilter} onValueChange={setStatusFilter}>
            <SelectTrigger className="w-40"><SelectValue /></SelectTrigger>
            <SelectContent>
              <SelectItem value="all">{tx('All statuses')}</SelectItem>
              <SelectItem value="pending">{tx('Pending')}</SelectItem>
              <SelectItem value="completed">{tx('Posted')}</SelectItem>
              <SelectItem value="cancelled">{tx('Cancelled')}</SelectItem>
              <SelectItem value="reversed">{tx('Reversed')}</SelectItem>
            </SelectContent>
          </Select>
          {canCreate && (
            <Button onClick={() => { resetForm(); setShowForm(true); }}>
              <Plus className="mr-2 h-4 w-4" />{tx('New Adjustment')}
            </Button>
          )}
        </div>
      </div>

      {adjustments.isLoading && <Skeleton className="h-48 w-full" />}
      {adjustments.isError && (
        <Card><CardContent className="p-8 text-center text-destructive">{errMsg(adjustments.error, tx('Failed to load adjustments'))}</CardContent></Card>
      )}
      <DocListCapNotice count={adjustments.data?.length} />
      {adjustments.data && adjustments.data.length === 0 && (
        <Card><CardContent className="p-8 text-center text-muted-foreground">
          {statusFilter !== 'all' || dateFrom || dateTo ? tx('No adjustments for these filters.') : tx('No adjustments yet. Click "New Adjustment" to create one.')}
        </CardContent></Card>
      )}
      {paged.totalPages > 1 && (
        <p className="text-xs text-muted-foreground">
          {tx('All {{count}} adjustments are loaded at once. Filter by status to narrow the list.', { count: paged.total.toLocaleString() })}
        </p>
      )}
      {adjustments.data && adjustments.data.length > 0 && (
        <div className="overflow-x-auto rounded-md border">
          <table className="w-full text-sm">
            <thead>
              <tr className="border-b bg-muted/50">
                <th className="px-3 py-2 text-left">{tx('Adj #')}</th>
                <th className="px-3 py-2 text-left">{tx('Date')}</th>
                <th className="px-3 py-2 text-left">{tx('Location')}</th>
                <th className="px-3 py-2 text-left">{tx('Reason')}</th>
                <th className="px-3 py-2 text-right">{tx('Items')}</th>
                <th className="px-3 py-2 text-right">{tx('Net Diff')}</th>
                <th className="px-3 py-2 text-left">{tx('Status')}</th>
                <th className="px-3 py-2 text-left">{tx('Notes')}</th>
                <th className="px-3 py-2 text-right">{tx('Actions')}</th>
              </tr>
            </thead>
            <tbody>
              {paged.pageRows.map((adj) => {
                const net = adj.items.reduce((s, i) => s + Number(i.qtyDiff), 0);
                return (
                  <tr key={adj.id} className="border-b hover:bg-muted/30">
                    <td className="px-3 py-2 font-mono text-xs font-medium">{adj.adjCode}</td>
                    <td className="px-3 py-2 whitespace-nowrap">{dateTime(adj.createdAt)}</td>
                    <td className="px-3 py-2">{adj.location ? `${adj.location.code} — ${adj.location.name}` : '—'}</td>
                    <td className="px-3 py-2"><Badge variant="outline" className="text-xs">{REASON_LABELS[adj.reason] ?? adj.reason}</Badge></td>
                    <td className="px-3 py-2 text-right font-mono tabular-nums">{adj.items.length}</td>
                    <td className={`px-3 py-2 text-right font-mono tabular-nums ${net > 0 ? 'text-emerald-600' : net < 0 ? 'text-destructive' : ''}`}>
                      {net > 0 ? '+' : ''}{fmtQty(net)}
                    </td>
                    <td className="px-3 py-2">
                      <span className={`inline-flex px-2.5 py-0.5 rounded text-xs font-semibold ${STATUS_COLORS[adj.status] ?? 'bg-gray-100 text-gray-700'}`}>
                        {STATUS_LABELS[adj.status] ?? adj.status}
                      </span>
                    </td>
                    <td className="px-3 py-2 max-w-48 truncate text-muted-foreground">{adj.notes ?? '—'}</td>
                    <td className="px-3 py-2">
                      <div className="flex justify-end gap-1">
                        <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('View')} onClick={() => setViewing(adj)}>
                          <Eye className="h-4 w-4" />
                        </Button>
                        {canApprove && isPending(adj.status) && (
                          <>
                            <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('Approve & post')}
                              disabled={approve.isPending} onClick={() => approve.mutate({ id: adj.id })}>
                              <CheckCircle2 className="h-4 w-4 text-emerald-600" />
                            </Button>
                            <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('Cancel')}
                              disabled={cancel.isPending}
                              onClick={() => { if (window.confirm(tx('Cancel {{adjCode}}?', { adjCode: adj.adjCode }))) cancel.mutate(adj.id); }}>
                              <XCircle className="h-4 w-4 text-destructive" />
                            </Button>
                          </>
                        )}
                        {canApprove && adj.status === 'completed' && (
                          <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('Reverse posted adjustment')}
                            disabled={reverse.isPending} onClick={() => setReversing(adj)}>
                            <Undo2 className="h-4 w-4 text-slate-600" />
                          </Button>
                        )}
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {paged.totalPages > 1 && (
            <DataTablePagination
              page={paged.page} pageSize={paged.pageSize} total={paged.total} totalPages={paged.totalPages}
              onPageChange={paged.setPage} onPageSizeChange={paged.setPageSize} pageSizeOptions={[25, 50, 100]}
              noun={tx('adjustment')}
            />
          )}
        </div>
      )}

      {/* Create Adjustment Dialog */}
      <Dialog open={showForm} onOpenChange={(o) => { if (!create.isPending) setShowForm(o); }}>
        <DialogContent className="w-[calc(100vw-2rem)] max-w-3xl max-h-[90vh] overflow-y-auto">
          <DialogHeader><DialogTitle>{tx('New Stock Adjustment')}</DialogTitle></DialogHeader>
          <div className="space-y-4">
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div>
                <label className="text-sm font-medium">{tx('Location')} <span className="text-destructive">*</span></label>
                <SearchableSelect
                  value={locationId}
                  onValueChange={(v) => {
                    setLocationId(v);
                    setLines((cur) => cur.map((l) => ({ ...l, batchNumber: '', lotOnHand: undefined })));
                  }}
                  options={locationOptions}
                  footer={locations.footer}
                  placeholder={tx('Select location')}
                  searchPlaceholder={tx('Search locations…')}
                />
              </div>
              <div>
                <label className="text-sm font-medium">{tx('Reason')}</label>
                <Select value={reason} onValueChange={setReason}>
                  <SelectTrigger><SelectValue /></SelectTrigger>
                  <SelectContent>
                    {ADJUSTMENT_REASONS.map((r) => (
                      <SelectItem key={r.value} value={r.value}>{r.label}</SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              </div>
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div>
                <label className="text-sm font-medium">{tx('Responsible Person')} <span className="text-destructive">*</span></label>
                <SearchableSelect
                  value={responsibleId}
                  onValueChange={setResponsibleId}
                  options={staffOptions}
                  placeholder={tx('Select staff…')}
                  searchPlaceholder={tx('Search staff…')}
                  emptyText={tx('No staff match')}
                />
              </div>
              <div>
                <label className="text-sm font-medium">{tx('Approved By')} <span className="text-destructive">*</span></label>
                <SearchableSelect
                  value={approvedId}
                  onValueChange={setApprovedId}
                  options={staffOptions}
                  placeholder={tx('Select staff…')}
                  searchPlaceholder={tx('Search staff…')}
                  emptyText={tx('No staff match')}
                />
              </div>
            </div>

            <div className="space-y-2">
              <div className="flex items-center justify-between">
                <label className="text-sm font-medium">{tx('Items')}</label>
                <div className="flex gap-2">
                  <Button size="sm" variant="ghost" disabled={!locationId || stockLevels.isFetching || variantStockFetching}
                    onClick={() => { stockLevels.refetch(); qc.invalidateQueries({ queryKey: ['inventory-variant-stock'] }); }}
                    title={tx('Reload system quantities')}>
                    <RefreshCw className={`mr-1 h-3 w-3 ${stockLevels.isFetching || variantStockFetching ? 'animate-spin' : ''}`} />{tx('Refresh')}
                  </Button>
                  <Button size="sm" variant="outline" disabled={!locationId} onClick={() => setLines((p) => [...p, blankLine()])}>
                    <Plus className="mr-1 h-3 w-3" />{tx('Add Item')}
                  </Button>
                </div>
              </div>

              {locationId && <ScanToAdd onProduct={addScanned} />}
              {!locationId ? (
                <div className="rounded-md border border-dashed p-6 text-center text-sm text-muted-foreground">
                  {tx('Select a location first — system quantities are per location.')}
                </div>
              ) : stockLevels.isError ? (
                <div className="rounded-md border p-6 text-center text-sm text-destructive">
                  {errMsg(stockLevels.error, tx('Failed to load stock levels'))}
                </div>
              ) : (
                <div className="overflow-x-auto rounded-md border">
                  <table className="w-full min-w-[560px] text-sm">
                    <thead>
                      <tr className="border-b bg-muted/50">
                        <th className="px-2 py-1.5 text-left">{tx('Product')}</th>
                        <th className="w-28 px-2 py-1.5 text-right">{tx('System')}</th>
                        <th className="w-32 px-2 py-1.5 text-right">{tx('Actual')}</th>
                        <th className="w-24 px-2 py-1.5 text-right">{tx('Diff')}</th>
                        <th className="w-8"></th>
                      </tr>
                    </thead>
                    <tbody>
                      {lines.map((ln) => {
                        const level = ln.productId ? levelById.get(ln.productId) : undefined;
                        const isVariantLine = variantLine(ln);
                        const system = systemOf(ln);
                        const actualNum = Number(ln.actual);
                        // A variant line is measured against the variant's own on-hand at the location (2026-12-08).
                        const hasActual = !!ln.productId && system !== undefined && ln.actual.trim() !== '' && Number.isFinite(actualNum);
                        const diff = hasActual ? actualNum - system : 0;
                        const dup = duplicateIds.has(lineKey(ln));
                        return (
                          <tr key={ln.key} className="border-b align-middle last:border-0">
                            <td className="px-2 py-1.5">
                              <SearchableSelect
                                value={ln.productId}
                                onValueChange={(v) => pickProduct(ln.key, v)}
                                options={productOptions}
                                placeholder={stockLevels.isLoading ? tx('Loading products…') : tx('Select product…')}
                                searchPlaceholder={tx('Search products…')}
                                emptyText={tx('No products match')}
                                disabled={stockLevels.isLoading}
                              />
                              <VariantSelect productId={ln.productId || null} value={ln.variantId}
                                onChange={(v) => pickVariant(ln.key, ln.productId, v)}
                                stock={ln.productId ? variantStockBy.get(ln.productId) : undefined} unit={level?.uom} />
                              {level?.batchTracking && (!isVariantLine || ln.variantId) && (
                                <LotField allowNew className="mt-1" productId={ln.productId} locationId={locationId}
                                  variantId={ln.variantId === NO_VARIANT ? null : ln.variantId} value={ln.batchNumber ?? ''}
                                  placeholder={tx('Lot (empty = the whole product)')}
                                  onChange={(batchNumber, onHand) => pickLot(ln, batchNumber, onHand)} />
                              )}
                              {dup && <p className="mt-1 text-xs text-destructive">{isVariantLine ? tx('Variant already on another line') : tx('Product already on another line')}</p>}
                            </td>
                            <td className="px-2 py-1.5 text-right font-mono tabular-nums text-muted-foreground">
                              {!ln.productId || (isVariantLine && !ln.variantId)
                                ? '—'
                                : system === undefined || (!isVariantLine && stockLevels.isFetching && !level)
                                  ? '…'
                                  : <>{fmtQty(system)}{level?.uom ? <span className="ml-1 text-xs">{level.uom}</span> : null}</>}
                            </td>
                            <td className="px-2 py-1.5">
                              <Input
                                type="number" min="0" step="any" inputMode="decimal"
                                className="h-8 text-right tabular-nums"
                                disabled={!ln.productId}
                                value={ln.actual}
                                onChange={(e) => updateLine(ln.key, { actual: e.target.value })}
                              />
                            </td>
                            <td className={`px-2 py-1.5 text-right font-mono tabular-nums ${
                              diff > 0 ? 'text-emerald-600' : diff < 0 ? 'text-destructive' : ''
                            }`}>
                              {hasActual ? `${diff > 0 ? '+' : ''}${fmtQty(diff)}` : '—'}
                            </td>
                            <td className="px-2 py-1.5">
                              <Button size="icon" variant="ghost" className="h-7 w-7"
                                onClick={() => setLines((p) => (p.length > 1 ? p.filter((l) => l.key !== ln.key) : [blankLine()]))}>
                                <Trash2 className="h-3.5 w-3.5 text-destructive" />
                              </Button>
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}
              {missingVariant && filled.some((l) => l.hasVariants) && (
                <p className="text-xs text-destructive">{tx('Choose a variant on every line of a product with variants.')}</p>
              )}
              {invalidActual && <p className="text-xs text-destructive">{tx('Every selected product needs a counted quantity of 0 or more.')}</p>}
            </div>

            <div>
              <label className="text-sm font-medium">{tx('Notes')}</label>
              <Input value={notes} onChange={(e) => setNotes(e.target.value)} placeholder={tx('Optional adjustment notes')} />
            </div>
          </div>
          <DialogFooter className="gap-2">
            <Button variant="outline" disabled={create.isPending} onClick={() => setShowForm(false)}>{tx('Cancel')}</Button>
            <Button variant="secondary" disabled={!canSubmit || create.isPending} onClick={() => create.mutate(false)}>
              <Save className="mr-2 h-4 w-4" />{tx('Save as Pending')}
            </Button>
            {canApprove && (
              <Button disabled={!canSubmit || create.isPending} onClick={() => create.mutate(true)}>
                <CheckCircle2 className="mr-2 h-4 w-4" />{create.isPending ? tx('Saving…') : tx('Post Adjustment')}
              </Button>
            )}
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* View Adjustment Dialog */}
      <Dialog open={!!viewing} onOpenChange={(o) => { if (!o) setViewing(null); }}>
        <DialogContent className="w-[calc(100vw-2rem)] max-w-2xl max-h-[90vh] overflow-y-auto">
          {viewing && (
            <>
              <DialogHeader><DialogTitle>{viewing.adjCode}</DialogTitle></DialogHeader>
              <div className="grid grid-cols-2 gap-2 text-sm">
                <div><span className="text-muted-foreground">{tx('Location:')} </span>{viewing.location ? `${viewing.location.code} — ${viewing.location.name}` : '—'}</div>
                <div><span className="text-muted-foreground">{tx('Reason:')} </span>{REASON_LABELS[viewing.reason] ?? viewing.reason}</div>
                <div><span className="text-muted-foreground">{tx('Created:')} </span>{dateTime(viewing.createdAt)}</div>
                <div><span className="text-muted-foreground">{tx('Status:')} </span>{STATUS_LABELS[viewing.status] ?? viewing.status}</div>
                {viewing.postedAt && <div><span className="text-muted-foreground">{tx('Posted:')} </span>{dateTime(viewing.postedAt)}</div>}
                {viewing.notes && <div className="col-span-2"><span className="text-muted-foreground">{tx('Notes:')} </span>{viewing.notes}</div>}
                {viewing.reversedAt && (
                  <div className="col-span-2"><span className="text-muted-foreground">{tx('Reversed:')} </span>{dateTime(viewing.reversedAt)}{viewing.reversalReason ? ` — ${viewing.reversalReason}` : ''}</div>
                )}
              </div>
              <div className="overflow-x-auto rounded-md border">
                <table className="w-full text-sm">
                  <thead>
                    <tr className="border-b bg-muted/50">
                      <th className="px-2 py-1.5 text-left">{tx('Product')}</th>
                      <th className="px-2 py-1.5 text-right">{tx('System')}</th>
                      <th className="px-2 py-1.5 text-right">{tx('Actual')}</th>
                      <th className="px-2 py-1.5 text-right">{tx('Diff')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {viewing.items.map((i) => {
                      const d = Number(i.qtyDiff);
                      return (
                        <tr key={i.id} className="border-b last:border-0">
                          <td className="px-2 py-1.5">
                            {i.productName}
                            {i.variantName ? <span className="ml-1 text-muted-foreground">· {i.variantName}</span> : null}
                          </td>
                          <td className="px-2 py-1.5 text-right font-mono tabular-nums">{fmtQty(Number(i.qtySystem))}</td>
                          <td className="px-2 py-1.5 text-right font-mono tabular-nums">{fmtQty(Number(i.qtyActual))}</td>
                          <td className={`px-2 py-1.5 text-right font-mono tabular-nums ${d > 0 ? 'text-emerald-600' : d < 0 ? 'text-destructive' : ''}`}>
                            {d > 0 ? '+' : ''}{fmtQty(d)}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
              {isPending(viewing.status) && (
                <p className="text-xs text-muted-foreground">
                  {tx('System figures are a snapshot from when this was saved. Posting counts each product to its Actual quantity at the current on-hand.')}
                </p>
              )}
              <DialogFooter className="gap-2">
                {canApprove && isPending(viewing.status) && (
                  <>
                    <Button variant="outline" disabled={cancel.isPending}
                      onClick={() => { if (window.confirm(tx('Cancel {{adjCode}}?', { adjCode: viewing.adjCode }))) cancel.mutate(viewing.id); }}>
                      <XCircle className="mr-2 h-4 w-4" />{tx('Cancel Adjustment')}
                    </Button>
                    <Button disabled={approve.isPending} onClick={() => approve.mutate({ id: viewing.id })}>
                      <CheckCircle2 className="mr-2 h-4 w-4" />{approve.isPending ? tx('Posting…') : tx('Approve & Post')}
                    </Button>
                  </>
                )}
                {canApprove && viewing.status === 'completed' && (
                  <Button variant="outline" onClick={() => setReversing(viewing)}>
                    <Undo2 className="mr-2 h-4 w-4" />{tx('Reverse')}
                  </Button>
                )}
              </DialogFooter>
            </>
          )}
        </DialogContent>
      </Dialog>

      <ReasonDialog
        open={!!drift}
        onOpenChange={(o) => { if (!o) setDrift(null); }}
        title={tx('Stock moved since {{v1}} was created', { v1: drift?.code ?? 'this adjustment' })}
        description={
          <>
            <p>{tx('Sales or receipts changed these quantities after the count was entered. Posting now sets them to the counted figures and books the difference as variance.')}</p>
            {drift && drift.lines.length > 0 && (
              <ul className="list-disc space-y-0.5 pl-5 text-xs">
                {drift.lines.slice(0, 8).map((l) => <li key={l}>{l}</li>)}
                {drift.lines.length > 8 && <li>{tx('…and')} {drift.lines.length - 8} {tx('more')}</li>}
              </ul>
            )}
            <p>{tx('Safer: cancel it and create a fresh adjustment. Or post anyway with a reason.')}</p>
          </>
        }
        confirmLabel={tx('Post anyway')}
        pendingLabel={tx('Posting…')}
        pending={approve.isPending}
        placeholder={tx('e.g. Recounted the shelf after the sales — counted figures are correct')}
        onConfirm={(reason) => drift && approve.mutate({ id: drift.id, forceReason: reason })}
      />

      <ReasonDialog
        open={!!reversing}
        onOpenChange={(o) => { if (!o) setReversing(null); }}
        title={tx('Reverse {{v1}}', { v1: reversing?.adjCode ?? '' })}
        description={<p>{tx('Posts the opposite stock movement and journal entries today. The original stays on record, marked reversed.')}</p>}
        confirmLabel={tx('Reverse adjustment')}
        pendingLabel={tx('Reversing…')}
        destructive
        pending={reverse.isPending}
        onConfirm={(reason) => reversing && reverse.mutate({ id: reversing.id, reason })}
      />
    </div>
  );
}
