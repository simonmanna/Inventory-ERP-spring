import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { Link, useSearchParams } from 'react-router';
import {
  Plus, Trash2, Save, CheckCircle2, XCircle, Eye, AlertTriangle, PackageX, Clock, CalendarX, BookOpen, Undo2,
} from 'lucide-react';
import { ReasonDialog } from '@/features/inventory/reason-dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { useStaffOptions } from '@/features/inventory/staff-options';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import {
  DateRangeFilter, FilterSelect, ListCard, ListPageHeader, ListToolbar,
} from '@/components/list';
import {
  EmptyState, Fact, Facts, FormField, LineTable, ListSkeleton, LoadProblem, StatTile, StatTiles, StockDialog, StockStatus, stockStatusLabel,
  useStockDefaults,
} from '@/features/inventory/stock-ui';
import { api } from '@/lib/api';
import { describeApiError, notifyApiError } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { notify } from '@/lib/notify';
import { dateTime, formatMoney } from '@/lib/format';
import { costText } from '@/features/inventory/cost-visibility';

/** IPR S-2: a value the server hides (null) without inventory_valuation:read shows as a dash, never as zero. */
const costMoney = (v: string | number | null | undefined) => costText(v, true, (x) => formatMoney(Number(x)));
import { useAuthStore } from '@/stores/auth.store';
import {
  type StockLevel, fetchAllStockLevels, fmtQty, apiErrorMessage as errMsg,
} from '@/features/inventory/stock-levels';
import { tx } from '@/lib/i18n/tx';
import { ScanToAdd, type ScannedProduct } from '@/components/scan/scan-box';
import { VariantSelect } from '@/features/products/variant-select';
import { locationOption, rememberLocation, useStockLocations } from '@/features/inventory/locations';
import { firstOfMonth, localDay } from '@/lib/dates';

/** The most records `GET /inventory/waste` returns (newest first). */
const WASTE_LIST_LIMIT = 500;

interface WasteItem {
  id: string; productId: string; productName: string; unit: string | null;
  /** The line's variant (2026-12-08); null without one. */
  variantId?: string | null; variantName?: string | null;
  qty: string | number; unitCost: string | number; totalCost: string | number;
  batchNumber: string | null; isExpiry: boolean;
}

/** A waste line's product, with its variant when it has one. */
const lineName = (i: WasteItem) => (i.variantName ? `${i.productName} · ${i.variantName}` : i.productName);
interface WasteRow {
  id: string; wasteCode: string; createdAt: string; category: string; status: string; notes: string | null;
  totalValue: string | number; postedAt: string | null; approvedAt: string | null;
  reversedAt?: string | null; reversalReason?: string | null;
  location: { id: string; code: string; name: string } | null;
  items: WasteItem[];
}
interface WasteDetail extends WasteRow {
  journalEntries: {
    id: string; entryNumber: string; postingDate: string; status: string; description: string | null;
    lines: { debit: string | number; credit: string | number; account: { code: string; name: string } }[];
  }[];
  ledger: { id: string; ledgerCode: string; quantityChange: string | number; totalValue: string | number }[];
}
interface WasteSummary {
  postedRecords: number; totalValue: number; expiryValue: number;
  pendingRecords: number; pendingValue: number;
  byCategory: { category: string; records: number; value: number }[];
  byLocation: { locationId: string; code: string; name: string; records: number; value: number }[];
  topProducts: { productId: string; productName: string; unit: string | null; qty: number; value: number; lines: number }[];
}

interface DraftLine {
  key: number;
  productId: string;
  /** ADR-S058: variant of a product with variants. */
  variantId?: string | null;
  qty: string;
  batchNumber: string;
  isExpiry: boolean;
}

// Must match WASTE_CATEGORIES in @erp/shared.
const CATEGORIES = [
  { value: 'breakage', label: tx('Damaged / Breakage') },
  { value: 'spoiled', label: tx('Spoiled') },
  { value: 'expired', label: tx('Expired') },
  { value: 'burnt', label: tx('Burnt / Kitchen Error') },
  { value: 'contaminated', label: tx('Contaminated') },
  { value: 'overmixed', label: tx('Production: Overmixed') },
  { value: 'packaging_defect', label: tx('Production: Packaging Defect') },
  { value: 'qc_rejection', label: tx('Production: QC Rejection') },
  { value: 'other', label: tx('Other') },
];
const CATEGORY_LABELS = Object.fromEntries(CATEGORIES.map((c) => [c.value, c.label]));

const STATUSES = ['pending', 'completed', 'cancelled', 'reversed'];
const isPending = (s: string) => s === 'pending' || s === 'draft';

let lineSeq = 0;
const blankLine = (): DraftLine => ({ key: ++lineSeq, productId: '', qty: '', batchNumber: '', isExpiry: false });

export function WastePage() {
  const qc = useQueryClient();
  const has = useAuthStore((s) => s.hasPermission);
  const canCreate = has('inventory_doc:create');
  const canApprove = has('inventory_doc:approve');
  const [searchParams, setSearchParams] = useSearchParams();

  const [tab, setTab] = useState<'records' | 'summary'>('records');
  const [status, setStatus] = useState('');
  const [category, setCategory] = useState('');
  const [filterLoc, setFilterLoc] = useState('');
  const [from, setFrom] = useState(firstOfMonth());
  const [to, setTo] = useState(localDay());

  const [showForm, setShowForm] = useState(false);
  const [viewingId, setViewingId] = useState<string | null>(null);
  const [locationId, setLocationId] = useState('');
  const [formCategory, setFormCategory] = useState('breakage');
  const [notes, setNotes] = useState('');
  const [responsibleId, setResponsibleId] = useState('');
  const [approvedId, setApprovedId] = useState('');
  const [lines, setLines] = useState<DraftLine[]>([blankLine()]);

  const staffOptionsQuery = useStaffOptions();
  const staffOptions = staffOptionsQuery.data ?? [];

  const filterParams = useMemo(() => {
    const p = new URLSearchParams();
    if (category) p.set('category', category);
    if (filterLoc) p.set('locationId', filterLoc);
    if (from) p.set('from', from);
    if (to) p.set('to', to);
    return p;
  }, [category, filterLoc, from, to]);

  const records = useQuery<WasteRow[]>({
    queryKey: ['inventory-waste', status, filterParams.toString()],
    queryFn: async () => {
      const p = new URLSearchParams(filterParams);
      if (status) p.set('status', status);
      return (await api.get<WasteRow[]>(`/inventory/waste?${p.toString()}`)).data;
    },
  });

  const summary = useQuery<WasteSummary>({
    queryKey: ['inventory-waste-summary', filterParams.toString()],
    queryFn: async () => (await api.get<WasteSummary>(`/inventory/waste/summary?${filterParams.toString()}`)).data,
  });

  const locations = useStockLocations();
  const locationOptions = useMemo(() => (locations.openLocations ?? []).map(locationOption), [locations.openLocations]);

  const stockLevels = useQuery<StockLevel[]>({
    queryKey: ['inventory-product-stock-levels', 'waste', locationId],
    queryFn: () => fetchAllStockLevels(locationId),
    enabled: showForm && !!locationId,
    staleTime: 0,
  });
  const levelById = useMemo(() => new Map((stockLevels.data ?? []).map((s) => [s.id, s])), [stockLevels.data]);
  const productOptions = useMemo(
    () => (stockLevels.data ?? []).map((s) => ({
      value: s.id, label: s.name, code: s.code,
      hint: tx('On hand: {{v1}}{{v2}}', { v1: fmtQty(s.totalQuantity), v2: s.uom ? ` ${s.uom}` : '' }),
    })),
    [stockLevels.data],
  );

  const detail = useQuery<WasteDetail>({
    queryKey: ['inventory-waste', 'detail', viewingId],
    queryFn: async () => (await api.get<WasteDetail>(`/inventory/waste/${viewingId}`)).data,
    enabled: !!viewingId,
  });

  // Deep link from the GL / stock ledger: /inventory/waste?code=WST-00012
  const codeParam = searchParams.get('code');
  useEffect(() => {
    if (!codeParam) return;
    let cancelled = false;
    (async () => {
      const list = (await api.get<WasteRow[]>('/inventory/waste')).data;
      const hit = list.find((r) => r.wasteCode === codeParam);
      if (cancelled) return;
      if (hit) setViewingId(hit.id); else notify.error(tx('{{codeParam}} not found', { codeParam }));
      setSearchParams((p) => { p.delete('code'); return p; }, { replace: true });
    })().catch((e) => notify.error(errMsg(e, tx('Could not open record'))));
    return () => { cancelled = true; };
  }, [codeParam, setSearchParams]);

  const invalidate = () => {
    for (const key of ['inventory-waste', 'inventory-waste-summary', 'inventory-product-stock-levels', 'inventory-items', 'inventory-stats', 'inventory-ledger']) {
      qc.invalidateQueries({ queryKey: [key] });
    }
  };

  /** IIP E4: a scanned product fills the first empty line, or a new one. */
  const addScanned = (hit: ScannedProduct) => {
    const open = lines.find((l) => !l.productId);
    if (open) updateLine(open.key, { productId: hit.productId, variantId: hit.variantId ?? null });
    else setLines((p) => [...p, { ...blankLine(), productId: hit.productId, variantId: hit.variantId ?? null,
      isExpiry: formCategory === 'expired' }]);
  };
  const startValues = useStockDefaults();
  const resetForm = () => {
    const start = startValues();
    setLines([blankLine()]);
    setNotes('');
    setFormCategory('breakage');
    setLocationId((cur) => cur || start.locationId);
    setResponsibleId(start.responsibleId);
    setApprovedId(start.approverId);
  };

  const filled = lines.filter((l) => l.productId);
  const badQty = filled.some((l) => !(Number(l.qty) > 0));
  const missingBatch = filled.some((l) => levelById.get(l.productId)?.batchTracking && !l.batchNumber.trim());
  const canSubmit = !!locationId && !!responsibleId && !!approvedId && filled.length > 0 && !badQty && !stockLevels.isFetching;
  const estTotal = filled.reduce((s, l) => s + (Number(l.qty) || 0) * (levelById.get(l.productId)?.averageCost ?? 0), 0);

  const create = useMutation({
    mutationFn: async (post: boolean) => {
      // Stable keys: a retry after a lost answer replays the record instead of registering the loss twice.
      const doc = await idempotentPost<WasteRow>('/inventory/waste', {
        locationId,
        responsibleById: responsibleId,
        approvedById: approvedId,
        category: formCategory,
        notes: notes.trim() || undefined,
        items: filled.map((l) => ({
          productId: l.productId,
          ...(l.variantId ? { variantId: l.variantId } : {}),
          qty: Number(l.qty),
          unit: levelById.get(l.productId)?.uom ?? undefined,
          ...(l.batchNumber.trim() ? { batchNumber: l.batchNumber.trim() } : {}),
          isExpiry: l.isExpiry,
        })),
      });
      if (!post) return { doc, posted: false as const };
      try {
        return { doc: await idempotentPost<WasteRow>(`/inventory/waste/${doc.id}/approve`), posted: true as const };
      } catch (e) {
        return { doc, posted: false as const, postError: describeApiError(e, tx('Posting failed')) };
      }
    },
    onSuccess: (r) => {
      if (r.posted) notify.success(tx('{{wasteCode}} posted — stock written off ({{v2}})', { wasteCode: r.doc.wasteCode, v2: costMoney((r.doc.totalValue)) }));
      else if ('postError' in r && r.postError) notify.error(tx('{{wasteCode}} saved as pending: {{postError}}', { wasteCode: r.doc.wasteCode, postError: r.postError }));
      else notify.success(tx('{{wasteCode}} saved as pending', { wasteCode: r.doc.wasteCode }));
      setShowForm(false);
      resetForm();
      invalidate();
    },
    onError: (e: unknown) => notifyApiError(e, tx('Could not save record')),
  });

  const approve = useMutation({
    mutationFn: (id: string) => idempotentPost<WasteRow>(`/inventory/waste/${id}/approve`),
    onSuccess: (d) => { notify.success(tx('{{wasteCode}} posted — stock written off', { wasteCode: d.wasteCode })); invalidate(); },
    onError: (e: unknown) => notifyApiError(e, tx('Posting failed')),
  });

  const [reversing, setReversing] = useState<{ id: string; code: string } | null>(null);
  const reverse = useMutation({
    mutationFn: (v: { id: string; reason: string }) =>
      idempotentPost<WasteRow>(`/inventory/waste/${v.id}/reverse`, { reason: v.reason }),
    onSuccess: (d) => { notify.success(tx('{{wasteCode}} reversed — stock restored and write-off undone', { wasteCode: d.wasteCode })); setReversing(null); invalidate(); },
    onError: (e: unknown) => notifyApiError(e, tx('Reversal failed')),
  });

  const cancel = useMutation({
    mutationFn: (id: string) => idempotentPost<WasteRow>(`/inventory/waste/${id}/cancel`),
    onSuccess: (d) => { notify.success(`${d.wasteCode} cancelled`); invalidate(); },
    onError: (e: unknown) => notifyApiError(e, tx('Cancel failed')),
  });

  const updateLine = (key: number, patch: Partial<DraftLine>) =>
    setLines((prev) => prev.map((l) => (l.key === key ? { ...l, ...patch } : l)));

  const changeFormCategory = (v: string) => {
    setFormCategory(v);
    // Expired goods post EXPIRY_WRITE_OFF; keep line flags in step with the category.
    setLines((prev) => prev.map((l) => ({ ...l, isExpiry: v === 'expired' })));
  };

  const confirmCancel = (id: string, code: string) => {
    if (window.confirm(tx('Cancel {{code}}? Stock will not be affected.', { code }))) cancel.mutate(id);
  };

  const maxCategoryValue = Math.max(1, ...(summary.data?.byCategory.map((c) => c.value) ?? [1]));

  const s = summary.data;
  const figure = (v: string | undefined) => (summary.isError ? '—' : v ?? '—');
  const newButton = canCreate && (
    <Button onClick={() => { resetForm(); setShowForm(true); }}>
      <Plus className="me-2 h-4 w-4" />{tx('Register Damage / Waste')}
    </Button>
  );

  return (
    <div className="space-y-4">
      <ListPageHeader icon={PackageX} title={tx('Damages & Waste')} actions={newButton}
        description={tx('Register damaged, spoiled and expired stock. Posting removes it from inventory and books the loss to the ledger.')} />

      <StatTiles>
        <StatTile icon={PackageX} tone="danger" label={tx('Posted loss')} loading={summary.isLoading} value={figure(s && formatMoney(s.totalValue))} />
        <StatTile icon={CheckCircle2} tone="success" label={tx('Posted records')} loading={summary.isLoading} value={figure(s && String(s.postedRecords))}
          active={tab === 'records' && status === 'completed'} onClick={() => { setTab('records'); setStatus(status === 'completed' ? '' : 'completed'); }} />
        <StatTile icon={Clock} tone="warning" label={tx('Pending approval')} loading={summary.isLoading} value={figure(s && String(s.pendingRecords))}
          hint={s && formatMoney(s.pendingValue)}
          active={tab === 'records' && status === 'pending'} onClick={() => { setTab('records'); setStatus(status === 'pending' ? '' : 'pending'); }} />
        <StatTile icon={CalendarX} tone="accent" label={tx('Expiry write-offs')} loading={summary.isLoading} value={figure(s && formatMoney(s.expiryValue))} />
      </StatTiles>

      <ListToolbar>
        <div className="flex rounded-lg border bg-muted/40 p-0.5" role="group" aria-label={tx('View')}>
          {([['records', tx('Records')], ['summary', tx('Summary')]] as const).map(([t, label]) => (
            <button key={t} type="button" aria-pressed={tab === t} onClick={() => setTab(t)}
              className={`rounded-md px-3 py-1 text-sm font-medium ${tab === t ? 'bg-background text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground'}`}>
              {label}
            </button>
          ))}
        </div>
        {tab === 'records' && (
          <FilterSelect value={status} onChange={setStatus} allLabel={tx('All statuses')}
            options={STATUSES.map((v) => ({ value: v, label: stockStatusLabel(v) }))} />
        )}
        <FilterSelect value={category} onChange={setCategory} allLabel={tx('All categories')} options={CATEGORIES} className="w-[190px]" />
        <FilterSelect value={filterLoc} onChange={setFilterLoc} allLabel={tx('All locations')} className="w-[180px]"
          options={(locations.locations ?? []).map((l) => ({ value: l.id, label: `${l.code} — ${l.name}` }))} />
        <DateRangeFilter from={from} to={to} onChange={(a, b) => { setFrom(a); setTo(b); }} />
      </ListToolbar>

      {tab === 'records' && (
        <>
          {records.isLoading && <ListSkeleton />}
          {records.isError && <LoadProblem>{errMsg(records.error, tx('Failed to load records'))}</LoadProblem>}
          {records.data && records.data.length === 0 && (
            <EmptyState icon={PackageX} title={tx('No damages or waste recorded for these filters.')}
              hint={tx('Change the dates, or register what was broken, spoiled or expired.')} action={newButton} />
          )}
          {records.data && records.data.length >= WASTE_LIST_LIMIT && (
            <p role="status" className="rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-800">
              {tx('Showing the newest {{n}} records only. Narrow the dates or filters to see older ones.', { n: WASTE_LIST_LIMIT })}
            </p>
          )}
          {records.data && records.data.length > 0 && (
            <ListCard>
              <div className="overflow-x-auto">
              <table className="w-full min-w-[860px] text-sm">
                <thead>
                  <tr className="border-b bg-muted/50">
                    <th className="px-3 py-2 text-start">{tx('Ref #')}</th>
                    <th className="px-3 py-2 text-start">{tx('Date')}</th>
                    <th className="px-3 py-2 text-start">{tx('Location')}</th>
                    <th className="px-3 py-2 text-start">{tx('Category')}</th>
                    <th className="px-3 py-2 text-start">{tx('Items')}</th>
                    <th className="px-3 py-2 text-end">{tx('Value')}</th>
                    <th className="px-3 py-2 text-start">{tx('Status')}</th>
                    <th className="px-3 py-2 text-end">{tx('Actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {records.data.map((r) => (
                    <tr key={r.id} className="cursor-pointer border-b hover:bg-muted/30" onClick={() => setViewingId(r.id)}>
                      <td className="px-3 py-2 font-mono text-xs font-medium">{r.wasteCode}</td>
                      <td className="px-3 py-2 whitespace-nowrap">{dateTime(r.createdAt)}</td>
                      <td className="px-3 py-2">{r.location ? `${r.location.code} — ${r.location.name}` : '—'}</td>
                      <td className="px-3 py-2"><Badge variant="outline" className="text-xs">{CATEGORY_LABELS[r.category] ?? r.category}</Badge></td>
                      <td className="px-3 py-2 max-w-64 truncate text-muted-foreground" title={r.items.map(lineName).join(', ')}>
                        {r.items.length === 1 ? `${lineName(r.items[0])} × ${fmtQty(Number(r.items[0].qty))}` : tx('{{n}} item(s)', { n: r.items.length })}
                      </td>
                      <td className="px-3 py-2 text-end tabular-nums">
                        {costMoney((r.totalValue))}
                        {isPending(r.status) && <span className="ms-1 text-[10px] text-muted-foreground">{tx('est.')}</span>}
                      </td>
                      <td className="px-3 py-2"><StockStatus status={r.status} /></td>
                      <td className="px-3 py-2">
                        <div className="flex justify-end gap-1" onClick={(e) => e.stopPropagation()}>
                          <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('View')} onClick={() => setViewingId(r.id)}>
                            <Eye className="h-4 w-4" />
                          </Button>
                          {canApprove && isPending(r.status) && (
                            <>
                              <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('Approve & post')}
                                disabled={approve.isPending} onClick={() => approve.mutate(r.id)}>
                                <CheckCircle2 className="h-4 w-4 text-emerald-600" />
                              </Button>
                              <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('Cancel')}
                                disabled={cancel.isPending} onClick={() => confirmCancel(r.id, r.wasteCode)}>
                                <XCircle className="h-4 w-4 text-destructive" />
                              </Button>
                            </>
                          )}
                          {canApprove && r.status === 'completed' && (
                            <Button size="icon" variant="ghost" className="h-7 w-7" title={tx('Reverse posted write-off')}
                              disabled={reverse.isPending} onClick={() => setReversing({ id: r.id, code: r.wasteCode })}>
                              <Undo2 className="h-4 w-4 text-slate-600" />
                            </Button>
                          )}
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              </div>
            </ListCard>
          )}
        </>
      )}

      {tab === 'summary' && (
        summary.isLoading ? <ListSkeleton /> : summary.isError ? (
          <LoadProblem>{errMsg(summary.error, tx('Failed to load the summary'))}</LoadProblem>
        ) : summary.data && (
          <div className="grid gap-4 lg:grid-cols-2">
            <section className="space-y-3 rounded-xl border bg-card p-4 shadow-sm">
                <h2 className="font-semibold">{tx('Loss by category')}</h2>
                {summary.data.byCategory.length === 0 && <p className="text-sm text-muted-foreground">{tx('No posted records in this period.')}</p>}
                {summary.data.byCategory.map((c) => (
                  <div key={c.category} className="space-y-1">
                    <div className="flex justify-between text-sm">
                      <span>{CATEGORY_LABELS[c.category] ?? c.category} <span className="text-muted-foreground">({c.records})</span></span>
                      <span className="tabular-nums">{formatMoney(c.value)}</span>
                    </div>
                    <div className="h-2 rounded bg-muted">
                      <div className="h-2 rounded bg-destructive/70" style={{ width: `${(c.value / maxCategoryValue) * 100}%` }} />
                    </div>
                  </div>
                ))}
            </section>
            <section className="space-y-3 rounded-xl border bg-card p-4 shadow-sm">
                <h2 className="font-semibold">{tx('Loss by location')}</h2>
                {summary.data.byLocation.length === 0 && <p className="text-sm text-muted-foreground">{tx('No posted records in this period.')}</p>}
                <table className="w-full text-sm">
                  <tbody>
                    {summary.data.byLocation.map((l) => (
                      <tr key={l.locationId} className="border-b last:border-0">
                        <td className="py-1.5">{l.code} — {l.name}</td>
                        <td className="py-1.5 text-end text-muted-foreground">{l.records}</td>
                        <td className="py-1.5 text-end tabular-nums">{formatMoney(l.value)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
            </section>
            <section className="space-y-3 rounded-xl border bg-card p-4 shadow-sm lg:col-span-2">
                <h2 className="font-semibold">{tx('Top wasted products')}</h2>
                {summary.data.topProducts.length === 0 ? (
                  <p className="text-sm text-muted-foreground">{tx('No posted records in this period.')}</p>
                ) : (
                  <div className="overflow-x-auto">
                    <table className="w-full text-sm">
                      <thead>
                        <tr className="border-b text-start text-muted-foreground">
                          <th className="py-1.5">{tx('Product')}</th>
                          <th className="py-1.5 text-end">{tx('Times')}</th>
                          <th className="py-1.5 text-end">{tx('Qty')}</th>
                          <th className="py-1.5 text-end">{tx('Value')}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {summary.data.topProducts.map((p) => (
                          <tr key={p.productId} className="border-b last:border-0">
                            <td className="py-1.5">{p.productName}</td>
                            <td className="py-1.5 text-end tabular-nums">{p.lines}</td>
                            <td className="py-1.5 text-end tabular-nums">{fmtQty(p.qty)}{p.unit ? ` ${p.unit}` : ''}</td>
                            <td className="py-1.5 text-end tabular-nums">{formatMoney(p.value)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
            </section>
          </div>
        )
      )}

      {/* Register dialog */}
      <StockDialog open={showForm} onOpenChange={(o) => { if (!create.isPending) setShowForm(o); }} icon={PackageX} tone="danger"
        title={tx('Register Damage / Waste')} description={tx('Say what was lost and how much. Posting takes it out of stock at its current cost and books the loss.')}
        footer={(
          <>
            {estTotal > 0 && <span className="me-auto text-sm text-muted-foreground">{tx('Estimated loss')} <span className="font-semibold text-destructive">{formatMoney(estTotal)}</span></span>}
            <Button variant="outline" disabled={create.isPending} onClick={() => setShowForm(false)}>{tx('Cancel')}</Button>
            <Button variant="secondary" disabled={!canSubmit || create.isPending} onClick={() => create.mutate(false)}>
              <Save className="me-2 h-4 w-4" />{tx('Save as Pending')}
            </Button>
            {canApprove && (
              <Button disabled={!canSubmit || create.isPending} onClick={() => create.mutate(true)}>
                <CheckCircle2 className="me-2 h-4 w-4" />{create.isPending ? tx('Saving…') : tx('Post Write-off')}
              </Button>
            )}
          </>
        )}>
            <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
              <FormField label={tx('Location')} required>
                <SearchableSelect value={locationId} onValueChange={(v) => { setLocationId(v); rememberLocation(v); }} options={locationOptions} footer={locations.footer}
                  placeholder={tx('Select location')} searchPlaceholder={tx('Search locations…')} />
              </FormField>
              <FormField label={tx('What happened')}>
                <Select value={formCategory} onValueChange={changeFormCategory}>
                  <SelectTrigger aria-label={tx('What happened')}><SelectValue /></SelectTrigger>
                  <SelectContent>
                    {CATEGORIES.map((c) => <SelectItem key={c.value} value={c.value}>{c.label}</SelectItem>)}
                  </SelectContent>
                </Select>
              </FormField>
              <FormField label={tx('Responsible Person')} required>
                <SearchableSelect value={responsibleId} onValueChange={setResponsibleId} options={staffOptions}
                  placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
              </FormField>
              <FormField label={tx('Approved By')} required>
                <SearchableSelect value={approvedId} onValueChange={setApprovedId} options={staffOptions}
                  placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
              </FormField>
            </div>

            <div className="space-y-2">
              <div className="flex items-center justify-between">
                <label className="text-sm font-medium">{tx('Items')}</label>
                <Button size="sm" variant="outline" disabled={!locationId} onClick={() => setLines((p) => [...p, { ...blankLine(), isExpiry: formCategory === 'expired' }])}>
                  <Plus className="me-1 h-3 w-3" />{tx('Add Item')}
                </Button>
              </div>
              {locationId && <ScanToAdd onProduct={addScanned} />}
              {!locationId ? (
                <div className="rounded-md border border-dashed p-6 text-center text-sm text-muted-foreground">
                  {tx('Select the location the stock is written off from.')}
                </div>
              ) : stockLevels.isError ? (
                <div className="rounded-md border p-6 text-center text-sm text-destructive">{errMsg(stockLevels.error, tx('Failed to load stock levels'))}</div>
              ) : (
                <LineTable>
                  <table className="w-full min-w-[720px] text-sm">
                    <thead>
                      <tr className="border-b bg-muted/50">
                        <th className="px-2 py-1.5 text-start">{tx('Product')}</th>
                        <th className="w-24 px-2 py-1.5 text-end">{tx('On hand')}</th>
                        <th className="w-28 px-2 py-1.5 text-end">{tx('Qty lost')}</th>
                        <th className="w-32 px-2 py-1.5 text-start">{tx('Batch #')}</th>
                        <th className="w-20 px-2 py-1.5 text-center" title={tx('Post as expiry write-off')}>{tx('Expiry')}</th>
                        <th className="w-28 px-2 py-1.5 text-end">{tx('Est. value')}</th>
                        <th className="w-8"></th>
                      </tr>
                    </thead>
                    <tbody>
                      {lines.map((ln) => {
                        const level = ln.productId ? levelById.get(ln.productId) : undefined;
                        const qty = Number(ln.qty) || 0;
                        const over = level && qty > level.totalQuantity;
                        return (
                          <tr key={ln.key} className="border-b align-top last:border-0">
                            <td className="px-2 py-1.5">
                              <SearchableSelect
                                value={ln.productId}
                                onValueChange={(v) => updateLine(ln.key, { productId: v, variantId: null })}
                                options={productOptions}
                                placeholder={stockLevels.isLoading ? tx('Loading products…') : tx('Select product…')}
                                searchPlaceholder={tx('Search products…')}
                                emptyText={tx('No products match')}
                                disabled={stockLevels.isLoading}
                              />
                              <VariantSelect productId={ln.productId || null} value={ln.variantId} onChange={(v) => updateLine(ln.key, { variantId: v })} />
                            </td>
                            <td className="px-2 py-2.5 text-end tabular-nums text-muted-foreground">
                              {level ? <>{fmtQty(level.totalQuantity)}{level.uom ? <span className="ms-1 text-xs">{level.uom}</span> : null}</> : '—'}
                            </td>
                            <td className="px-2 py-1.5">
                              <Input type="number" min="0" step="any" inputMode="decimal" className="h-8 text-end tabular-nums"
                                disabled={!ln.productId} value={ln.qty} onChange={(e) => updateLine(ln.key, { qty: e.target.value })} />
                              {over && (
                                <p className="mt-1 flex items-center gap-1 text-[11px] text-amber-600">
                                  <AlertTriangle className="h-3 w-3" />{tx('More than on hand')}
                                </p>
                              )}
                            </td>
                            <td className="px-2 py-1.5">
                              <Input className="h-8" placeholder={level?.batchTracking ? tx('Required') : tx('Optional')}
                                disabled={!ln.productId} value={ln.batchNumber} onChange={(e) => updateLine(ln.key, { batchNumber: e.target.value })} />
                            </td>
                            <td className="px-2 py-2.5 text-center">
                              <input type="checkbox" className="h-4 w-4" disabled={!ln.productId}
                                checked={ln.isExpiry} onChange={(e) => updateLine(ln.key, { isExpiry: e.target.checked })} />
                            </td>
                            <td className="px-2 py-2.5 text-end tabular-nums">
                              {level && qty > 0 && level.averageCost != null ? formatMoney(qty * level.averageCost) : '—'}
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
                    {filled.length > 0 && (
                      <tfoot>
                        <tr className="bg-muted/30">
                          <td colSpan={5} className="px-2 py-2 text-end text-sm font-medium">{tx('Estimated loss')}</td>
                          <td className="px-2 py-2 text-end font-mono font-semibold tabular-nums text-destructive">{formatMoney(estTotal)}</td>
                          <td />
                        </tr>
                      </tfoot>
                    )}
                  </table>
                </LineTable>
              )}
              {badQty && <p className="text-xs text-destructive">{tx('Every selected product needs a quantity greater than 0.')}</p>}
              {missingBatch && <p className="text-xs text-amber-600">{tx('Batch-tracked products without a batch # are taken earliest-expiry first (FEFO).')}</p>}
            </div>

            <FormField label={tx('Notes')} htmlFor="waste-notes">
              <Input id="waste-notes" value={notes} onChange={(e) => setNotes(e.target.value)} placeholder={tx('What happened? e.g. dropped crate, fridge failure')} />
            </FormField>
      </StockDialog>

      {/* Detail dialog */}
      <StockDialog open={!!viewingId} onOpenChange={(o) => { if (!o) setViewingId(null); }} icon={PackageX} tone="danger"
        title={detail.data?.wasteCode ?? tx('Damages & Waste')} badge={detail.data && <StockStatus status={detail.data.status} />}
        footer={detail.data && canApprove && (isPending(detail.data.status) ? (
          <>
            <Button variant="outline" disabled={cancel.isPending} onClick={() => detail.data && confirmCancel(detail.data.id, detail.data.wasteCode)}>
              <XCircle className="me-2 h-4 w-4" />{tx('Cancel Record')}
            </Button>
            <Button disabled={approve.isPending} onClick={() => detail.data && approve.mutate(detail.data.id)}>
              <CheckCircle2 className="me-2 h-4 w-4" />{approve.isPending ? tx('Posting…') : tx('Approve & Post')}
            </Button>
          </>
        ) : detail.data.status === 'completed' ? (
          <Button variant="outline" onClick={() => detail.data && setReversing({ id: detail.data.id, code: detail.data.wasteCode })}>
            <Undo2 className="me-2 h-4 w-4" />{tx('Reverse')}
          </Button>
        ) : null)}>
          {detail.isLoading && <ListSkeleton />}
          {detail.isError && <LoadProblem>{errMsg(detail.error, tx('Failed to load record'))}</LoadProblem>}
          {detail.data && (() => {
            const d = detail.data;
            return (
              <>
                <Facts>
                  <Fact label={tx('Location')}>{d.location ? `${d.location.code} — ${d.location.name}` : '—'}</Fact>
                  <Fact label={tx('What happened')}>{CATEGORY_LABELS[d.category] ?? d.category}</Fact>
                  <Fact label={isPending(d.status) ? tx('Estimated value') : tx('Value')}>{costMoney(d.totalValue)}</Fact>
                  <Fact label={tx('Registered')}>{dateTime(d.createdAt)}</Fact>
                  {d.postedAt && <Fact label={tx('Posted')}>{dateTime(d.postedAt)}</Fact>}
                  {d.notes && <Fact wide label={tx('Notes')}>{d.notes}</Fact>}
                  {d.reversedAt && (
                    <Fact wide label={tx('Reversed')}>{dateTime(d.reversedAt)}{d.reversalReason ? ` — ${d.reversalReason}` : ''}</Fact>
                  )}
                </Facts>

                <LineTable>
                  <table className="w-full text-sm">
                    <thead>
                      <tr className="border-b bg-muted/50">
                        <th className="px-2 py-1.5 text-start">{tx('Product')}</th>
                        <th className="px-2 py-1.5 text-end">{tx('Qty')}</th>
                        <th className="px-2 py-1.5 text-start">{tx('Batch')}</th>
                        <th className="px-2 py-1.5 text-end">{tx('Unit cost')}</th>
                        <th className="px-2 py-1.5 text-end">{tx('Total')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {d.items.map((i) => (
                        <tr key={i.id} className="border-b last:border-0">
                          <td className="px-2 py-1.5">
                            {i.productName}
                            {i.variantName ? <span className="ms-1 text-muted-foreground">· {i.variantName}</span> : null}
                            {i.isExpiry && <Badge variant="outline" className="ms-2 text-[10px]">{tx('expiry')}</Badge>}
                          </td>
                          <td className="px-2 py-1.5 text-end tabular-nums">{fmtQty(Number(i.qty))}{i.unit ? ` ${i.unit}` : ''}</td>
                          <td className="px-2 py-1.5 text-muted-foreground">{i.batchNumber ?? '—'}</td>
                          <td className="px-2 py-1.5 text-end tabular-nums">{costMoney((i.unitCost))}</td>
                          <td className="px-2 py-1.5 text-end tabular-nums">{costMoney((i.totalCost))}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </LineTable>

                {d.postedAt && (
                  <div className="space-y-2">
                    <h3 className="flex items-center gap-2 text-sm font-semibold"><BookOpen className="h-4 w-4" />{tx('Accounting')}</h3>
                    {d.journalEntries.length === 0 ? (
                      <p className="text-sm text-muted-foreground">{tx('No journal entry — the stock had zero cost, so there was no value to book.')}</p>
                    ) : d.journalEntries.map((je) => (
                      <div key={je.id} className="rounded-md border">
                        <div className="flex items-center justify-between border-b bg-muted/40 px-3 py-1.5 text-sm">
                          <Link to={`/journal-entries/${je.id}`} className="font-mono text-primary hover:underline">{je.entryNumber}</Link>
                          <span className="text-muted-foreground">{je.status}</span>
                        </div>
                        <table className="w-full text-sm">
                          <tbody>
                            {je.lines.map((l, idx) => (
                              <tr key={idx} className="border-b last:border-0">
                                <td className="px-3 py-1">{l.account.code} — {l.account.name}</td>
                                <td className="w-28 px-3 py-1 text-end tabular-nums">{Number(l.debit) ? costMoney((l.debit)) : ''}</td>
                                <td className="w-28 px-3 py-1 text-end tabular-nums">{Number(l.credit) ? costMoney((l.credit)) : ''}</td>
                              </tr>
                            ))}
                          </tbody>
                        </table>
                      </div>
                    ))}
                    <p className="text-xs text-muted-foreground">
                      {d.ledger.length} {tx('stock ledger movement')}{d.ledger.length === 1 ? '' : 's'} ·{' '}
                      <Link to="/inventory/ledger" className="text-primary hover:underline">{tx('Stock Ledger')}</Link>
                    </p>
                  </div>
                )}

              </>
            );
          })()}
      </StockDialog>

      <ReasonDialog
        open={!!reversing}
        onOpenChange={(o) => { if (!o) setReversing(null); }}
        title={tx('Reverse {{v1}}', { v1: reversing?.code ?? '' })}
        description={<p>{tx('Puts the written-off stock back at its original cost and posts the opposite journal entries today. The original record stays, marked reversed.')}</p>}
        confirmLabel={tx('Reverse write-off')}
        pendingLabel={tx('Reversing…')}
        destructive
        pending={reverse.isPending}
        onConfirm={(reason) => reversing && reverse.mutate({ id: reversing.id, reason })}
      />
    </div>
  );
}
