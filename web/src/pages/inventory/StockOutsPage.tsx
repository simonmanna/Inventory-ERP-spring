import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { useSearchParams } from 'react-router';
import { CheckCircle2, Eye, PackageMinus, Plus, Save, Trash2, Undo2, XCircle } from 'lucide-react';
import { PERMISSIONS, STOCK_OUT_CATEGORIES, type StockOutCategory } from '@erp/shared';
import { ConfirmDialog } from '@/components/confirm-dialog';
import {
  DataTablePagination, DateRangeFilter, FilterChips, FilterSelect, ListCard, ListPageHeader, ListToolbar, dateRangeLabel, type ActiveChip,
} from '@/components/list';
import { ScanToAdd, type ScannedProduct } from '@/components/scan/scan-box';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { costText } from '@/features/inventory/cost-visibility';
import { DocListCapNotice, docDateParams } from '@/features/inventory/doc-list';
import { locationOption, rememberLocation, useStockLocations } from '@/features/inventory/locations';
import { LotField } from '@/features/inventory/lot-field';
import { ReasonDialog } from '@/features/inventory/reason-dialog';
import { scanInto } from '@/features/inventory/scan-lines';
import { useStaffOptions } from '@/features/inventory/staff-options';
import { fetchAllStockLevels, fmtQty } from '@/features/inventory/stock-levels';
import {
  EmptyState, Fact, Facts, FormField, LineTable, ListSkeleton, LoadProblem, StockDialog, StockStatus, stockStatusLabel, useStockDefaults,
} from '@/features/inventory/stock-ui';
import { NO_VARIANT, VariantSelect } from '@/features/products/variant-select';
import { api } from '@/lib/api';
import { apiErrorMessage, describeApiError, notifyApiError } from '@/lib/api-error';
import { dateTime, formatMoney } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { idempotentPost } from '@/lib/idempotent-request';
import { notify } from '@/lib/notify';
import { useClientPage } from '@/lib/use-client-page';
import { useAuthStore } from '@/stores/auth.store';

interface StockOutItem {
  id: string; productId: string; productName: string; variantName?: string | null; unit: string | null;
  qty: string | number; unitCost: string | number | null; totalCost: string | number | null; batchNumber: string | null;
}
interface StockOutRow {
  id: string; outCode: string; locationId: string; category: StockOutCategory; status: string;
  reason: string | null; notes: string | null; totalValue: string | number | null; createdAt: string;
  postedAt: string | null; reversedAt: string | null; reversalReason: string | null; items: StockOutItem[];
}
interface DraftLine { uid: string; productId: string; variantId: string | null; quantity: number; batchNumber: string }

const CATEGORY_LABELS: Record<StockOutCategory, string> = {
  general_use: tx('General use'),
  kitchen_testing: tx('Kitchen testing'),
  training: tx('Training'),
  damaged: tx('Damaged'),
  sample: tx('Sample'),
  expired: tx('Expired'),
  complimentary: tx('Complimentary'),
  other: tx('Other'),
};
const STATUSES = ['pending', 'completed', 'cancelled', 'reversed'];
const isPending = (s: string) => s === 'pending' || s === 'draft';
const lineName = (i: StockOutItem) => (i.variantName ? `${i.productName} · ${i.variantName}` : i.productName);
const cost = (v: string | number | null) => costText(v, true, (x) => formatMoney(Number(x)));

let lineSeq = 0;
const blankLine = (): DraftLine => ({ uid: `line-${++lineSeq}`, productId: '', variantId: null, quantity: 1, batchNumber: '' });

/** Stock-out documents: goods used, given away or tested, approved by someone before they leave stock. */
export function StockOutsPage() {
  const qc = useQueryClient();
  const has = useAuthStore((s) => s.hasPermission);
  const canCreate = has(PERMISSIONS.inventoryDoc.create);
  const canApprove = has(PERMISSIONS.inventoryDoc.approve);
  const [searchParams, setSearchParams] = useSearchParams();
  const [status, setStatus] = useState('');
  const [dateFrom, setDateFrom] = useState('');
  const [dateTo, setDateTo] = useState('');
  const [creating, setCreating] = useState(false);
  const [viewing, setViewing] = useState<StockOutRow | null>(null);
  const [confirming, setConfirming] = useState<{ action: 'approve' | 'cancel'; row: StockOutRow } | null>(null);
  const [reversing, setReversing] = useState<StockOutRow | null>(null);

  const list = useQuery({
    queryKey: ['inventory-stock-outs', status, dateFrom, dateTo],
    queryFn: async () => (await api.get<StockOutRow[]>('/inventory/stock-outs', {
      params: { ...docDateParams(dateFrom, dateTo), ...(status ? { status } : {}) },
    })).data,
  });
  const paged = useClientPage(list.data, 25, `${status}|${dateFrom}|${dateTo}`);
  const { locations } = useStockLocations();
  const locationName = (id: string) => {
    const l = locations?.find((x) => x.id === id);
    return l ? `${l.code} — ${l.name}` : '—';
  };

  // Deep link from the stock ledger: /inventory/stock-outs?code=OUT-00012
  const code = searchParams.get('code');
  useEffect(() => {
    if (!code) return;
    let stop = false;
    void (async () => {
      try {
        const hit = (await api.get<StockOutRow[]>('/inventory/stock-outs')).data.find((r) => r.outCode === code);
        if (stop) return;
        if (hit) setViewing(hit); else notify.error(tx('{{codeParam}} not found', { codeParam: code }));
        setSearchParams((p) => { p.delete('code'); return p; }, { replace: true });
      } catch (e) {
        if (!stop) notifyApiError(e, tx('Could not open record'));
      }
    })();
    return () => { stop = true; };
  }, [code, setSearchParams]);

  const refresh = () => {
    for (const key of ['inventory-stock-outs', 'inventory-product-stock-levels', 'inventory-items', 'inventory-stats',
      'inventory-ledger', 'inventory-variant-stock', 'inventory-item-detail']) {
      qc.invalidateQueries({ queryKey: [key] });
    }
  };
  const act = useMutation({
    mutationFn: (v: { id: string; action: 'approve' | 'cancel' | 'reverse'; reason?: string }) =>
      idempotentPost<StockOutRow>(`/inventory/stock-outs/${v.id}/${v.action}`, v.reason ? { reason: v.reason } : undefined),
    onSuccess: (d, v) => {
      notify.success(v.action === 'approve' ? tx('{{code}} posted — stock updated', { code: d.outCode })
        : v.action === 'cancel' ? tx('{{code}} cancelled', { code: d.outCode })
          : tx('{{code}} reversed — stock restored', { code: d.outCode }));
      setConfirming(null);
      setReversing(null);
      setViewing(null);
      refresh();
    },
    onError: (e: unknown) => notifyApiError(e, tx('Request failed')),
  });

  const actions = (r: StockOutRow) => canApprove && (
    <>
      {isPending(r.status) && (
        <>
          <Button size="sm" variant="outline" disabled={act.isPending} onClick={() => setConfirming({ action: 'approve', row: r })}>
            <CheckCircle2 className="me-1 h-3.5 w-3.5" />{tx('Approve & post')}
          </Button>
          <Button size="sm" variant="ghost" disabled={act.isPending} onClick={() => setConfirming({ action: 'cancel', row: r })}>
            <XCircle className="me-1 h-3.5 w-3.5" />{tx('Cancel')}
          </Button>
        </>
      )}
      {r.status === 'completed' && (
        <Button size="sm" variant="ghost" disabled={act.isPending} onClick={() => setReversing(r)}>
          <Undo2 className="me-1 h-3.5 w-3.5" />{tx('Reverse')}
        </Button>
      )}
    </>
  );

  const chips: ActiveChip[] = [
    ...(status ? [{ key: 'status', label: stockStatusLabel(status), onRemove: () => setStatus('') }] : []),
    ...(dateFrom || dateTo ? [{ key: 'date', label: dateRangeLabel(dateFrom, dateTo), onRemove: () => { setDateFrom(''); setDateTo(''); } }] : []),
  ];
  const clearAll = () => { setStatus(''); setDateFrom(''); setDateTo(''); };
  const newButton = canCreate && (
    <Button onClick={() => setCreating(true)}><Plus className="me-2 h-4 w-4" />{tx('New stock issue')}</Button>
  );

  return (
    <div className="space-y-4">
      <ListPageHeader icon={PackageMinus} title={tx('Stock Issues')} actions={newButton}
        description={tx('Goods taken out of stock for own use, samples, training or gifts. Stock leaves when the document is approved.')} />

      <ListToolbar chips={<FilterChips chips={chips} onClearAll={clearAll} />}>
        <FilterSelect value={status} onChange={setStatus} allLabel={tx('All statuses')}
          options={STATUSES.map((s) => ({ value: s, label: stockStatusLabel(s) }))} />
        <DateRangeFilter from={dateFrom} to={dateTo} onChange={(a, b) => { setDateFrom(a); setDateTo(b); }} />
      </ListToolbar>

      {list.isLoading && <ListSkeleton />}
      {list.isError && <LoadProblem>{apiErrorMessage(list.error, tx('Could not load the stock issues'))}</LoadProblem>}
      <DocListCapNotice count={list.data?.length} />
      {list.data?.length === 0 && (
        <EmptyState icon={PackageMinus} title={chips.length ? tx('No stock issues for these filters.') : tx('No stock issues yet')}
          hint={tx('Take goods out of stock for own use, samples or training and keep the reason on record.')}
          action={chips.length ? <Button size="sm" variant="outline" onClick={clearAll}>{tx('Clear filters')}</Button> : newButton} />
      )}
      {!!list.data?.length && (
        <ListCard>
          <div className="overflow-x-auto">
          <table className="w-full min-w-[760px] text-sm">
            <thead>
              <tr className="border-b bg-muted/50 text-left">
                <th className="px-3 py-2">{tx('Ref #')}</th>
                <th className="px-3 py-2">{tx('Date')}</th>
                <th className="px-3 py-2">{tx('Location')}</th>
                <th className="px-3 py-2">{tx('Category')}</th>
                <th className="px-3 py-2">{tx('Items')}</th>
                <th className="px-3 py-2 text-right">{tx('Value')}</th>
                <th className="px-3 py-2">{tx('Status')}</th>
                <th className="px-3 py-2" />
              </tr>
            </thead>
            <tbody>
              {paged.pageRows.map((r) => (
                <tr key={r.id} className="cursor-pointer border-b hover:bg-muted/30" onClick={() => setViewing(r)}>
                  <td className="px-3 py-2 font-mono text-xs font-medium">{r.outCode}</td>
                  <td className="whitespace-nowrap px-3 py-2">{dateTime(r.createdAt)}</td>
                  <td className="px-3 py-2">{locationName(r.locationId)}</td>
                  <td className="px-3 py-2"><Badge variant="outline">{CATEGORY_LABELS[r.category] ?? r.category}</Badge></td>
                  <td className="max-w-64 truncate px-3 py-2 text-muted-foreground" title={r.items.map(lineName).join(', ')}>
                    {r.items.map((i) => `${lineName(i)} × ${fmtQty(Number(i.qty))}`).join(', ')}
                  </td>
                  <td className="px-3 py-2 text-right tabular-nums">{r.postedAt ? cost(r.totalValue) : '—'}</td>
                  <td className="px-3 py-2"><StockStatus status={r.status} /></td>
                  <td className="px-3 py-2">
                    <div className="flex justify-end gap-1" onClick={(e) => e.stopPropagation()}>
                      <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('View')} onClick={() => setViewing(r)}>
                        <Eye className="h-4 w-4" />
                      </Button>
                      {actions(r)}
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          </div>
          {paged.totalPages > 1 && (
            <DataTablePagination page={paged.page} pageSize={paged.pageSize} total={paged.total} totalPages={paged.totalPages}
              onPageChange={paged.setPage} onPageSizeChange={paged.setPageSize} pageSizeOptions={[25, 50, 100]} noun={tx('stock issue')} />
          )}
        </ListCard>
      )}

      {creating && <NewStockOut canApprove={canApprove} onClose={() => setCreating(false)} onSaved={() => { setCreating(false); refresh(); }} />}

      <StockDialog open={!!viewing} onOpenChange={(o) => { if (!o) setViewing(null); }} icon={PackageMinus} size="md"
        title={viewing?.outCode ?? ''} badge={viewing && <StockStatus status={viewing.status} />} footer={viewing && actions(viewing)}>
          {viewing && (
            <>
              <Facts>
                <Fact label={tx('Location')}>{locationName(viewing.locationId)}</Fact>
                <Fact label={tx('Category')}>{CATEGORY_LABELS[viewing.category] ?? viewing.category}</Fact>
                <Fact label={tx('Created')}>{dateTime(viewing.createdAt)}</Fact>
                {viewing.postedAt && <Fact label={tx('Posted')}>{dateTime(viewing.postedAt)}</Fact>}
                {viewing.postedAt && <Fact label={tx('Value')}>{cost(viewing.totalValue)}</Fact>}
                {viewing.reason && <Fact label={tx('Reason')}>{viewing.reason}</Fact>}
                {viewing.notes && <Fact wide label={tx('Notes')}>{viewing.notes}</Fact>}
                {viewing.reversedAt && (
                  <Fact wide label={tx('Reversed')}>{dateTime(viewing.reversedAt)}{viewing.reversalReason ? ` — ${viewing.reversalReason}` : ''}</Fact>
                )}
              </Facts>
              <LineTable>
                <table className="w-full text-sm">
                  <thead>
                    <tr className="border-b bg-muted/50 text-left">
                      <th className="px-2 py-1.5">{tx('Product')}</th>
                      <th className="px-2 py-1.5 text-right">{tx('Qty')}</th>
                      <th className="px-2 py-1.5">{tx('Lot')}</th>
                      <th className="px-2 py-1.5 text-right">{tx('Total')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {viewing.items.map((i) => (
                      <tr key={i.id} className="border-b last:border-0">
                        <td className="px-2 py-1.5">{lineName(i)}</td>
                        <td className="px-2 py-1.5 text-right tabular-nums">{fmtQty(Number(i.qty))}{i.unit ? ` ${i.unit}` : ''}</td>
                        <td className="px-2 py-1.5 font-mono text-xs">{i.batchNumber ?? '—'}</td>
                        <td className="px-2 py-1.5 text-right tabular-nums">{viewing.postedAt ? cost(i.totalCost) : '—'}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </LineTable>
            </>
          )}
      </StockDialog>

      <ConfirmDialog
        open={!!confirming}
        onOpenChange={(o) => { if (!o) setConfirming(null); }}
        title={confirming?.action === 'cancel'
          ? tx('Cancel {{code}}?', { code: confirming.row.outCode })
          : tx('Approve {{code}}?', { code: confirming?.row.outCode ?? '' })}
        description={<p>{confirming?.action === 'cancel'
          ? tx('The document is closed and no stock moves.')
          : tx('The goods leave stock now, and their cost is booked to the ledger.')}</p>}
        confirmLabel={confirming?.action === 'cancel' ? tx('Cancel stock issue') : tx('Approve & post')}
        destructive={confirming?.action === 'cancel'}
        pending={act.isPending}
        onConfirm={() => confirming && act.mutate({ id: confirming.row.id, action: confirming.action })}
      />
      <ReasonDialog
        open={!!reversing}
        onOpenChange={(o) => { if (!o) setReversing(null); }}
        title={tx('Reverse {{v1}}', { v1: reversing?.outCode ?? '' })}
        description={<p>{tx('Puts the goods back at their original cost and posts the opposite journal entries today. The original record stays, marked reversed.')}</p>}
        confirmLabel={tx('Reverse stock issue')}
        pendingLabel={tx('Reversing…')}
        destructive
        pending={act.isPending}
        onConfirm={(reason) => reversing && act.mutate({ id: reversing.id, action: 'reverse', reason })}
      />
    </div>
  );
}

function NewStockOut({ canApprove, onClose, onSaved }: { canApprove: boolean; onClose: () => void; onSaved: () => void }) {
  const start = useStockDefaults()();
  const [chosenLocation, setLocationId] = useState<string>();
  const locationId = chosenLocation ?? start.locationId;
  const [category, setCategory] = useState<StockOutCategory>('general_use');
  const [responsible, setResponsibleId] = useState<string>();
  const [approver, setApproverId] = useState<string>();
  const responsibleId = responsible ?? start.responsibleId;
  const approverId = approver ?? start.approverId;
  const [reason, setReason] = useState('');
  const [notes, setNotes] = useState('');
  const [lines, setLines] = useState<DraftLine[]>(() => [blankLine()]);
  const locations = useStockLocations();
  const staff = useStaffOptions().data ?? [];
  const levels = useQuery({
    queryKey: ['inventory-product-stock-levels', 'stock-out', locationId],
    queryFn: () => fetchAllStockLevels(locationId),
    enabled: !!locationId,
    staleTime: 0,
  });
  const levelById = useMemo(() => new Map((levels.data ?? []).map((s) => [s.id, s])), [levels.data]);
  const products = useMemo(() => (levels.data ?? []).map((s) => ({
    value: s.id, label: s.name, code: s.code,
    hint: tx('On hand: {{v1}}{{v2}}', { v1: fmtQty(s.totalQuantity), v2: s.uom ? ` ${s.uom}` : '' }),
  })), [levels.data]);
  const update = (uid: string, patch: Partial<DraftLine>) =>
    setLines((cur) => cur.map((l) => (l.uid === uid ? { ...l, ...patch } : l)));
  const addScanned = (hit: ScannedProduct) => setLines((cur) => scanInto(cur, hit, blankLine));
  const filled = lines.filter((l) => l.productId);
  const ready = !!locationId && !!responsibleId && !!approverId && filled.length > 0 && filled.every((l) => l.quantity > 0);

  const save = useMutation({
    mutationFn: async (post: boolean) => {
      const doc = await idempotentPost<StockOutRow>('/inventory/stock-outs', {
        locationId, responsibleById: responsibleId, approvedById: approverId, category,
        reason: reason.trim() || undefined, notes: notes.trim() || undefined,
        items: filled.map((l) => ({
          productId: l.productId,
          ...(l.variantId && l.variantId !== NO_VARIANT ? { variantId: l.variantId } : {}),
          qty: l.quantity,
          unit: levelById.get(l.productId)?.uom ?? undefined,
          ...(l.batchNumber ? { batchNumber: l.batchNumber, distStrategy: 'MANUAL' } : {}),
        })),
      });
      if (!post) return { doc, problem: null, posted: false };
      try {
        await idempotentPost(`/inventory/stock-outs/${doc.id}/approve`);
        return { doc, problem: null, posted: true };
      } catch (e) {
        // The document exists; only the posting was refused (approval policy, too little stock).
        return { doc, problem: describeApiError(e, tx('Posting failed')), posted: false };
      }
    },
    onSuccess: ({ doc, problem, posted }) => {
      if (problem) notify.error(tx('{{code}} saved as pending: {{problem}}', { code: doc.outCode, problem }));
      else notify.success(posted ? tx('{{code}} posted — stock updated', { code: doc.outCode }) : tx('{{code}} saved as pending', { code: doc.outCode }));
      onSaved();
    },
    onError: (e: unknown) => notifyApiError(e, tx('Could not save the stock issue')),
  });

  return (
    <StockDialog open onOpenChange={(o) => { if (!o && !save.isPending) onClose(); }} icon={PackageMinus} title={tx('New stock issue')}
      description={tx('Choose where the goods leave from, then add the products.')}
      footer={(
        <>
          <Button variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
          <Button variant="secondary" disabled={!ready || save.isPending} onClick={() => save.mutate(false)}>
            <Save className="me-2 h-4 w-4" />{tx('Save as Pending')}
          </Button>
          {canApprove && (
            <Button disabled={!ready || save.isPending} onClick={() => save.mutate(true)}>
              <CheckCircle2 className="me-2 h-4 w-4" />{save.isPending ? tx('Saving…') : tx('Post stock issue')}
            </Button>
          )}
        </>
      )}>
        <div className="grid gap-3 sm:grid-cols-2">
          <FormField label={tx('Location')} required>
            <SearchableSelect value={locationId} options={(locations.openLocations ?? []).map(locationOption)} footer={locations.footer}
              placeholder={tx('Select location')} searchPlaceholder={tx('Search locations…')}
              onValueChange={(v) => { setLocationId(v); rememberLocation(v); setLines([blankLine()]); }} />
          </FormField>
          <FormField label={tx('Category')}>
            <Select value={category} onValueChange={(v) => setCategory(v as StockOutCategory)}>
              <SelectTrigger aria-label={tx('Category')}><SelectValue /></SelectTrigger>
              <SelectContent>
                {STOCK_OUT_CATEGORIES.map((c) => <SelectItem key={c} value={c}>{CATEGORY_LABELS[c]}</SelectItem>)}
              </SelectContent>
            </Select>
          </FormField>
          <FormField label={tx('Responsible Person')} required>
            <SearchableSelect value={responsibleId} onValueChange={setResponsibleId} options={staff}
              placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
          </FormField>
          <FormField label={tx('Approved By')} required>
            <SearchableSelect value={approverId} onValueChange={setApproverId} options={staff}
              placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
          </FormField>
        </div>

        {!locationId ? (
          <p className="rounded-md border border-dashed p-6 text-center text-sm text-muted-foreground">{tx('Select the location the goods leave from.')}</p>
        ) : levels.isError ? (
          <p role="alert" className="rounded-md border p-6 text-center text-sm text-destructive">{apiErrorMessage(levels.error, tx('Failed to load stock levels'))}</p>
        ) : (
          <div className="space-y-2">
            <ScanToAdd onProduct={addScanned} />
            <LineTable>
              <table className="w-full min-w-[600px] text-sm">
                <thead>
                  <tr className="border-b bg-muted/50 text-left">
                    <th className="px-2 py-1.5">{tx('Product')}</th>
                    <th className="w-28 px-2 py-1.5 text-right">{tx('Quantity')}</th>
                    <th className="w-48 px-2 py-1.5">{tx('Lot')}</th>
                    <th className="w-10" />
                  </tr>
                </thead>
                <tbody>
                  {lines.map((l) => {
                    const level = levelById.get(l.productId);
                    return (
                      <tr key={l.uid} className="border-b align-top last:border-0">
                        <td className="px-2 py-1.5">
                          <SearchableSelect value={l.productId} options={products} loading={levels.isLoading}
                            onValueChange={(v) => update(l.uid, { productId: v, variantId: null, batchNumber: '' })}
                            placeholder={tx('Select product…')} searchPlaceholder={tx('Search products…')} emptyText={tx('No products match')} />
                          <VariantSelect productId={l.productId || null} value={l.variantId} allowNoVariant
                            onChange={(v) => update(l.uid, { variantId: v, batchNumber: '' })} />
                        </td>
                        <td className="px-2 py-1.5">
                          <Input type="number" min="0" step="any" inputMode="decimal" aria-label={tx('Quantity')} className="h-8 text-right tabular-nums"
                            value={l.quantity} onChange={(e) => update(l.uid, { quantity: Number(e.target.value) })} />
                          {level && l.quantity > level.totalQuantity && <p className="mt-1 text-xs text-amber-700">{tx('More than on hand')}</p>}
                        </td>
                        <td className="px-2 py-1.5">
                          {level?.batchTracking ? (
                            <LotField productId={l.productId} variantId={l.variantId === NO_VARIANT ? null : l.variantId} locationId={locationId}
                              value={l.batchNumber} placeholder={tx('Earliest expiry first')}
                              onChange={(batchNumber) => update(l.uid, { batchNumber })} />
                          ) : <span className="text-muted-foreground">—</span>}
                        </td>
                        <td className="px-1 py-1.5">
                          <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('Remove line')}
                            onClick={() => setLines((cur) => (cur.length > 1 ? cur.filter((x) => x.uid !== l.uid) : [blankLine()]))}>
                            <Trash2 className="h-4 w-4 text-destructive" />
                          </Button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </LineTable>
            <Button size="sm" variant="outline" onClick={() => setLines((cur) => [...cur, blankLine()])}>
              <Plus className="me-1 h-3 w-3" />{tx('Add Item')}
            </Button>
          </div>
        )}

        <div className="grid gap-3 sm:grid-cols-2">
          <FormField label={tx('Reason')}><Input value={reason} maxLength={1000} onChange={(e) => setReason(e.target.value)} /></FormField>
          <FormField label={tx('Notes')}><Input value={notes} maxLength={2000} onChange={(e) => setNotes(e.target.value)} /></FormField>
        </div>
    </StockDialog>
  );
}
