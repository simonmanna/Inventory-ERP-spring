import { useEffect, useMemo, useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { Fragment } from 'react';
import { ClipboardList, History, Play, Save, CheckCircle2, XCircle, Search, Eye, ChevronRight, Printer } from 'lucide-react';
import { Card, CardContent } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import { Skeleton } from '@/components/ui/skeleton';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import {
  Dialog, DialogContent, DialogHeader, DialogTitle,
} from '@/components/ui/dialog';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { useProductSearch } from '@/features/products/product-search';
import { defaultLocation, useStockLocations } from '@/features/inventory/locations';
import { api } from '@/lib/api';
import { notifyApiError } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { notify } from '@/lib/notify';
import { dateTime } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import { useLookups } from './inventory-reports/filters';
import { tx } from '@/lib/i18n/tx';
import { ExportCsvButton } from '@/features/inventory/stock-export-button';
import { exportCount } from '@/features/inventory/stock-export';
import { ScanToAdd, type ScannedProduct } from '@/components/scan/scan-box';
import { countLinesFor, countedAfterScan } from '@/features/inventory/scan-lines';
import { useUnsavedGuard } from '@/pages/sales/use-unsaved-guard';
import { editOf, hasUnsavedCounts, serialDelta, serialProblem, serialsToSave, type CountEdit } from '@/features/inventory/count-serials';
import { CountSerials } from '@/features/inventory/count-serials-field';

type CountType = 'opening' | 'closing' | 'cycle' | 'spot';
const COUNT_TYPE_LABEL: Record<CountType, string> = {
  opening: tx('Morning'),
  closing: tx('Evening'),
  cycle: tx('Cycle'),
  spot: tx('Spot check'),
};

interface Location { id: string; code: string; name: string }
interface ProductLite { id: string; category?: { name?: string } | null }
interface CountLine {
  id: string;
  productId: string;
  variantId?: string | null;
  productName: string;
  parentProductId?: string | null;
  parentProductName?: string | null;
  unit?: string | null;
  /** null while a blind count is a draft (hidden from counters). */
  systemQty: string | null;
  countedQty: string | null;
  variance: string | null;
  reason?: string | null;
  /** Lot counted by this line (batch-tracked products are counted per lot). */
  batchNumber?: string | null;
  /** Line of a per-lot product: a lot, or the "no lot" line when batchNumber is null. */
  lotLine?: boolean;
  /** Draft review only: what submit would post (count + movements after counting − on-hand now). */
  postingDelta?: string | null;
  movementsSinceCount?: string | null;
  /** Serial-tracked product: a difference must name its units. */
  serialTracked?: boolean;
  missingSerials?: string[] | null;
  foundSerials?: string[] | null;
}
interface CountSession {
  id: string;
  countCode: string;
  name?: string | null;
  locationId: string;
  countType: CountType;
  blind?: boolean;
  /** Server masked system quantities (blind draft). */
  systemHidden?: boolean;
  scopeCategoryIds?: string[];
  scopeProductIds?: string[];
  /** `preview` is a sheet the server built but did NOT persist — see GET /inventory/counts/preview. */
  status: 'draft' | 'submitted' | 'cancelled' | 'preview';
  notes?: string | null;
  startedAt: string;
  submittedAt?: string | null;
  adjustmentId?: string | null;
  location?: Location;
  lines: CountLine[];
  _count?: { lines: number };
}

const EMPTY_EDIT: CountEdit = { countedQty: '', reason: '', missing: [], found: '' };

const num = (v: string | number | null | undefined) => Number(v ?? 0);

interface CountRowData { ln: CountLine; ed: CountEdit; counted: number | null; variance: number | null }

/** One line of the sheet, with its serial numbers below it when a serial-tracked product differs. */
function CountRow({ row, indent, isDraft, blindView, locationId, setEdit }: {
  row: CountRowData; indent?: boolean; isDraft: boolean; blindView: boolean; locationId: string;
  setEdit: (id: string, patch: Partial<CountEdit>) => void;
}) {
  const { ln, ed, counted, variance } = row;
  const hasVar = variance !== null && variance !== 0;
  const needReason = hasVar && !ed.reason.trim();
  const tone = variance === null || variance === 0 ? 'text-muted-foreground' : variance > 0 ? 'text-emerald-600' : 'text-destructive';
  return (
    <>
      <tr className="border-b hover:bg-muted/20">
        <td className={`px-3 py-1.5 ${indent ? 'pl-10' : ''}`}>
          {ln.productName}
          {ln.unit && <span className="ml-1 text-xs text-muted-foreground">({ln.unit})</span>}
          {ln.lotLine && <span className="ml-1 text-xs text-muted-foreground">· {ln.batchNumber ? tx('Lot {{lot}}', { lot: ln.batchNumber }) : tx('No lot / new lot')}</span>}
        </td>
        <td className="px-3 py-1.5 text-right font-mono tabular-nums">{blindView ? <span className="text-xs text-muted-foreground">{tx('Hidden')}</span> : num(ln.systemQty)}</td>
        <td className="px-3 py-1.5">
          <Input type="number" inputMode="decimal" className="h-8 text-right" placeholder={isDraft ? '—' : tx('Start count')} disabled={!isDraft} value={ed.countedQty} onChange={(e) => setEdit(ln.id, { countedQty: e.target.value })} />
        </td>
        <td className={`px-3 py-1.5 text-right font-mono tabular-nums ${tone}`}>
          {variance === null ? '—' : `${variance > 0 ? '+' : ''}${variance}`}
          {ln.postingDelta != null && !blindView && variance !== null && Number(ln.postingDelta) !== variance && (
            <div className="text-[10px] font-sans text-muted-foreground" title={tx('Stock moved after this line was counted; submit keeps those movements')}>{tx('posts {{delta}}', { delta: `${Number(ln.postingDelta) > 0 ? '+' : ''}${Number(ln.postingDelta)}` })}</div>
          )}
        </td>
        <td className="px-3 py-1.5">
          {hasVar || blindView ? (
            <Input className={`h-8 ${needReason ? 'border-destructive focus-visible:ring-destructive' : ''}`} placeholder={hasVar ? tx('Reason required…') : tx('Note (optional)')} disabled={!isDraft} value={ed.reason} onChange={(e) => setEdit(ln.id, { reason: e.target.value })} />
          ) : (
            <span className="text-xs text-muted-foreground">—</span>
          )}
        </td>
        <td className="px-3 py-1.5 text-center">
          {counted !== null && variance === 0 && <CheckCircle2 className="mx-auto h-4 w-4 text-emerald-600" />}
        </td>
      </tr>
      {isDraft && serialDelta(ln, ed) !== 0 && (
        <tr className="border-b bg-muted/20">
          <td colSpan={6} className={`px-3 py-2 ${indent ? 'pl-10' : ''}`}>
            <CountSerials line={ln} edit={ed} locationId={locationId} onChange={(patch) => setEdit(ln.id, patch)} />
          </td>
        </tr>
      )}
    </>
  );
}

export function InventoryCountPage() {
  const qc = useQueryClient();
  const [tab, setTab] = useState<'count' | 'history'>('count');
  const [locationId, setLocationId] = useState('');
  // IPR S1: a cycle count is the safe default; an opening count (valued against opening equity) is only for a
  // location with no stock history and is chosen on purpose.
  const [countType, setCountType] = useState<CountType>('cycle');
  const [blind, setBlind] = useState(false);
  // IPR 1b: freeze the location while the draft is open (manual moves refused; sales still post).
  const [freezeLocation, setFreezeLocation] = useState(false);
  const [scopeCategoryId, setScopeCategoryId] = useState('');
  const [scopeProductIds, setScopeProductIds] = useState<string[]>([]);
  const canReview = useAuthStore((st) => st.hasPermission)('inventory_count:submit');
  const lookups = useLookups();
  const spotProducts = useProductSearch<{ id: string; code: string; name: string }>({ enabled: countType === 'spot' });
  const partial = countType === 'cycle' || countType === 'spot';
  const scopeParams = partial
    ? {
        ...(scopeCategoryId && countType === 'cycle' ? { scopeCategoryIds: scopeCategoryId } : {}),
        ...(scopeProductIds.length ? { scopeProductIds: scopeProductIds.join(',') } : {}),
      }
    : {};

  const [session, setSession] = useState<CountSession | null>(null);
  const [edits, setEdits] = useState<Record<string, CountEdit>>({});
  const [search, setSearch] = useState('');
  const [category, setCategory] = useState('all');
  const [onlyVariance, setOnlyVariance] = useState(false);
  const [viewSessionId, setViewSessionId] = useState<string | null>(null);
  const [expandedGroups, setExpandedGroups] = useState<Set<string>>(new Set());
  const [saveDraftOpen, setSaveDraftOpen] = useState(false);
  const [draftName, setDraftName] = useState('');
  const [draftNotes, setDraftNotes] = useState('');

  const toggleGroup = (key: string) => {
    setExpandedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key); else next.add(key);
      return next;
    });
  };

  const viewSession = useQuery<CountSession>({
    queryKey: ['inventory-count', viewSessionId],
    queryFn: async () => {
      if (!viewSessionId) throw new Error(tx('No session'));
      return (await api.get<CountSession>(`/inventory/counts/${viewSessionId}`)).data;
    },
    enabled: !!viewSessionId,
  });

  const locations = useStockLocations();

  // Pick a location as soon as we know one. The page used to open with no
  // location selected, which left "Start Count" disabled and the sheet empty —
  // a supervisor arriving for the morning count saw a blank screen and a dead
  // button, with nothing saying a dropdown had to be touched first.
  useEffect(() => {
    if (locationId) return;
    const first = defaultLocation(locations.locations);
    if (first) setLocationId(first.id);
  }, [locations.locations, locationId]);


  // Product → category name, used only for the category filter dropdown.
  const products = useQuery<ProductLite[]>({
    queryKey: ['products-lite'],
    queryFn: async () => (await api.get<{ data: ProductLite[] }>('/products?pageSize=500')).data.data ?? [],
  });
  const categoryOf = useMemo(() => {
    const m = new Map<string, string>();
    for (const p of products.data ?? []) m.set(p.id, p.category?.name ?? 'Uncategorised');
    return m;
  }, [products.data]);
  const categories = useMemo(
    () => Array.from(new Set([...categoryOf.values()])).sort(),
    [categoryOf],
  );

  const history = useQuery<CountSession[]>({
    queryKey: ['inventory-counts'],
    queryFn: async () => (await api.get<CountSession[]>('/inventory/counts')).data ?? [],
    enabled: tab === 'history',
  });

  const loadSession = (s: CountSession) => {
    setSession(s);
    const e: Record<string, CountEdit> = {};
    for (const ln of s.lines) {
      e[ln.id] = editOf(ln);
    }
    setEdits(e);
    setDraftName(s.name ?? '');
    setDraftNotes(s.notes ?? '');
  };

  /**
   * Pick an unfinished draft up from the History tab. A partial unique index
   * allows only ONE draft per (org, location) (IPR S4), so pointing the
   * location + type selectors at the draft is enough — the sheet query below
   * resolves to that very session and the Count tab becomes editable again,
   * with Save Draft and Submit Count both available.
   */
  const resumeDraft = (s: CountSession) => (session?.id === s.id ? openDraft(s) : leaveCount(() => openDraft(s)));

  const openDraft = (s: CountSession) => {
    setLocationId(s.locationId);
    setCountType(s.countType);
    setTab('count');
    setSearch('');
    setCategory('all');
    setOnlyVariance(false);
    // Drop whatever sheet was loaded so the adopt-effect takes the draft.
    if (session?.id !== s.id) {
      setSession(null);
      setEdits({});
    }
  };

  /**
   * The sheet for the chosen location + type, WITHOUT creating anything: the
   * open draft if one exists (real line ids — the count resumes itself), else a
   * server-built preview of exactly what Start would create. This is what makes
   * the product list visible before a session exists.
   */
  const sheetKey = ['inventory-count-sheet', locationId, countType, scopeParams];
  const sheet = useQuery<CountSession>({
    queryKey: sheetKey,
    queryFn: async () =>
      (await api.get<CountSession>('/inventory/counts/preview', { params: { locationId, countType, ...scopeParams } })).data,
    enabled: !!locationId,
  });

  // Adopt whatever the sheet says, unless the user is mid-count on that exact
  // session (their unsaved keystrokes must survive a background refetch).
  useEffect(() => {
    const s = sheet.data;
    if (!s) return;
    if (session && session.id === s.id && session.status === s.status) return;
    loadSession(s);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sheet.data]);

  /** Saved counts replace every cached sheet, so coming back to this location never shows (and re-saves) an older one. */
  const loadSaved = (s: CountSession) => {
    qc.setQueryData(sheetKey, s);
    qc.removeQueries({ queryKey: ['inventory-count-sheet'], type: 'inactive' });
    loadSession(s);
  };

  const start = useMutation({
    // restart=true discards an open draft that already has counts; without it
    // the API resumes that draft instead of wiping a colleague's work.
    mutationFn: async (restart: boolean = false) =>
      (await api.post<CountSession>('/inventory/counts/start', {
        locationId,
        countType,
        blind,
        ...(freezeLocation ? { freezeLocation: true } : {}),
        ...(partial && countType === 'cycle' && scopeCategoryId ? { scopeCategoryIds: [scopeCategoryId] } : {}),
        ...(partial && scopeProductIds.length ? { scopeProductIds } : {}),
        ...(restart ? { restart: true } : {}),
      })).data,
    onSuccess: (s) => {
      loadSession(s);
      qc.invalidateQueries({ queryKey: ['inventory-count-sheet'] });
      notify.success(tx('Count {{countCode}} ready — {{length}} items', { countCode: s.countCode, length: s.lines.length }));
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Could not start count')),
  });

  const buildPayload = () => ({
    name: draftName.trim() || undefined,
    notes: draftNotes.trim() || undefined,
    lines: (session?.lines ?? []).map((ln) => {
      const ed = edits[ln.id] ?? EMPTY_EDIT;
      const raw = ed.countedQty.trim();
      return {
        lineId: ln.id,
        countedQty: raw === '' ? null : Number(raw),
        reason: ed.reason.trim() || undefined,
        ...serialsToSave(ln, ed),
      };
    }),
  });

  const saveDraft = useMutation({
    mutationFn: async () => {
      if (!session) throw new Error(tx('No session'));
      return (await api.patch<CountSession>(`/inventory/counts/${session.id}/draft`, buildPayload())).data;
    },
    onSuccess: (s) => { loadSaved(s); notify.success(tx('Draft saved')); },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Save failed')),
  });

  // Submitting posts the variance adjustment: idempotentPost keeps one key until the server gives a final answer.
  const submit = useMutation({
    mutationFn: async () => {
      if (!session) throw new Error(tx('No session'));
      // Persist the latest edits, then finalise.
      let saved: CountSession;
      try {
        saved = (await api.patch<CountSession>(`/inventory/counts/${session.id}/draft`, buildPayload())).data;
      } catch (e) {
        // An earlier submit whose answer was lost: the count is already posted, so show that instead of an error.
        const now = await api.get<CountSession>(`/inventory/counts/${session.id}`).then((r) => r.data, () => null);
        if (now?.status === 'submitted') return now;
        throw e;
      }
      // Only the saved count knows what moved since the sheet was loaded, so the serial numbers are checked on it.
      const problems = saved.lines.filter((ln) => serialProblem(ln, editOf(ln)) !== null).length;
      if (problems > 0) {
        loadSaved(saved);
        setOnlyVariance(true);
        notify.error(tx('{{n}} line(s) need their serial numbers', { n: problems }));
        return null;
      }
      return idempotentPost<CountSession>(`/inventory/counts/${session.id}/submit`, {});
    },
    onSuccess: (s) => {
      if (!s) return; // serial numbers are still needed
      notify.success(s.adjustmentId ? tx('Count submitted — stock adjusted') : tx('Count submitted — no variances'));
      setSession(null);
      setEdits({});
      qc.invalidateQueries({ queryKey: ['inventory-counts'] });
      // Drop back to a fresh preview of the (now adjusted) stock.
      qc.invalidateQueries({ queryKey: ['inventory-count-sheet'] });
      qc.invalidateQueries({ queryKey: ['inventory-items'] });
      qc.invalidateQueries({ queryKey: ['inventory-ledger'] });
      qc.invalidateQueries({ queryKey: ['inventory-serials'] });
      qc.invalidateQueries({ queryKey: ['inventory-item-detail'] });
    },
    onError: (e) => notifyApiError(e, tx('Submit failed')),
  });

  /** Blind count: a submitter saves the counts, then loads the unmasked sheet to reconcile. */
  const review = useMutation({
    mutationFn: async () => {
      if (!session) throw new Error(tx('No session'));
      await api.patch(`/inventory/counts/${session.id}/draft`, buildPayload());
      return (await api.get<CountSession>(`/inventory/counts/${session.id}/review`)).data;
    },
    onSuccess: (s) => { loadSaved(s); notify.success(tx('System quantities revealed for review')); },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Could not load the review sheet')),
  });

  const cancel = useMutation({
    mutationFn: async () => {
      if (!session) throw new Error(tx('No session'));
      return (await api.post(`/inventory/counts/${session.id}/cancel`)).data;
    },
    onSuccess: () => {
      setSession(null);
      setEdits({});
      qc.invalidateQueries({ queryKey: ['inventory-count-sheet'] });
      notify.success(tx('Count cancelled'));
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Cancel failed')),
  });

  const setEdit = (id: string, patch: Partial<CountEdit>) =>
    setEdits((prev) => ({ ...prev, [id]: { ...(prev[id] ?? EMPTY_EDIT), ...patch } }));

  /**
   * IIP E4: scan to count. One matching line gets +1 (or the pack quantity of a pack barcode); a product counted per
   * lot narrows the sheet to it so the counter picks the lot line.
   */
  const onScanned = (hit: ScannedProduct) => {
    const matches = countLinesFor(session?.lines ?? [], hit);
    if (matches.length === 0) {
      notify.error(tx('This product is not on the count'));
      return;
    }
    if (matches.length > 1) {
      setSearch(matches[0].productName);
      return;
    }
    const ln = matches[0];
    const next = countedAfterScan(edits[ln.id]?.countedQty, hit.quantity);
    setEdit(ln.id, { countedQty: next });
    notify.success(`${ln.productName}: ${next}`);
  };

  // Derived per-line view (variance from live edits).
  const rows = useMemo(() => {
    const lines = session?.lines ?? [];
    return lines.map((ln) => {
      const ed = edits[ln.id] ?? EMPTY_EDIT;
      const counted = ed.countedQty.trim() === '' ? null : Number(ed.countedQty);
      const variance = counted === null || ln.systemQty === null ? null : counted - num(ln.systemQty);
      return { ln, ed, counted, variance };
    });
  }, [session, edits]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return rows.filter(({ ln, ed, variance }) => {
      if (q) {
        const matches = ln.productName.toLowerCase().includes(q)
          || (ln.parentProductName ?? '').toLowerCase().includes(q);
        if (!matches) return false;
      }
      if (category !== 'all' && (categoryOf.get(ln.productId) ?? 'Uncategorised') !== category) return false;
      if (onlyVariance && !(variance !== null && variance !== 0) && serialProblem(ln, ed) === null) return false;
      return true;
    });
  }, [rows, search, category, onlyVariance, categoryOf]);

  // A preview sheet is real data (system on-hand right now) but nothing is
  // persisted yet, so it is read-only until the count is actually started.
  const isDraft = session?.status === 'draft';
  const isPreview = session?.status === 'preview';
  const blindView = !!session?.systemHidden;

  const countedTotal = rows.filter((r) => r.counted !== null).length;
  const varianceCount = rows.filter((r) => r.variance !== null && r.variance !== 0).length;
  /** Typed quantities are only on this screen until Save Draft: ask before anything replaces them. */
  const unsaved = session?.status === 'draft' && hasUnsavedCounts(session.lines, edits);
  useUnsavedGuard(unsaved, tx('The quantities you typed are not saved. Continue and lose them?'));
  const leaveCount = (go: () => void) => {
    if (unsaved && !window.confirm(tx('The quantities you typed are not saved. Continue and lose them?'))) return;
    go();
  };
  const missingReasons = rows.filter((r) => r.variance !== null && r.variance !== 0 && !r.ed.reason.trim()).length;

  const grouped = useMemo(() => {
    const groups: Array<{
      key: string;
      parentProductId: string | null;
      parentProductName: string | null;
      isVariantGroup: boolean;
      items: typeof filtered;
    }> = [];

    const variantMap = new Map<string, typeof filtered>();
    const standalone: typeof filtered = [];

    for (const row of filtered) {
      if (row.ln.parentProductId) {
        const pid = row.ln.parentProductId;
        if (!variantMap.has(pid)) variantMap.set(pid, []);
        variantMap.get(pid)!.push(row);
      } else {
        standalone.push(row);
      }
    }

    for (const row of standalone) {
      groups.push({ key: row.ln.id, parentProductId: null, parentProductName: null, isVariantGroup: false, items: [row] });
    }

    const sorted = [...variantMap.entries()].sort((a, b) => {
      const an = a[1][0]?.ln.parentProductName ?? '';
      const bn = b[1][0]?.ln.parentProductName ?? '';
      return an.localeCompare(bn);
    });

    for (const [pid, items] of sorted) {
      groups.push({
        key: `vgrp-${pid}`,
        parentProductId: pid,
        parentProductName: items[0]?.ln.parentProductName ?? null,
        isVariantGroup: true,
        items,
      });
    }

    return groups;
  }, [filtered]);

  const rowProps = { isDraft, blindView, locationId: session?.locationId ?? locationId, setEdit };

  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-semibold flex items-center gap-2">
            <ClipboardList className="h-6 w-6" /> {tx('Inventory Count')}
          </h1>
          <p className="text-sm text-muted-foreground">
            {tx('Physically count stock. Variances post an audited adjustment — stock is never overwritten directly.')}
          </p>
        </div>
      </div>

      <div className="flex gap-1 border-b pb-2">
        <Button size="sm" variant={tab === 'count' ? 'default' : 'outline'} onClick={() => setTab('count')}>
          <ClipboardList className="mr-1 h-3 w-3" /> {tx('Count')}
        </Button>
        <Button size="sm" variant={tab === 'history' ? 'default' : 'outline'} onClick={() => setTab('history')}>
          <History className="mr-1 h-3 w-3" /> {tx('History')}
        </Button>
      </div>

      {tab === 'count' && (
        <Card>
          <CardContent className="p-6 space-y-4">
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-3">
              <div>
                <label className="text-sm font-medium">{tx('Location')}</label>
                <Select value={locationId} onValueChange={(v) => leaveCount(() => setLocationId(v))}>
                  <SelectTrigger><SelectValue placeholder={tx('Store / Kitchen / Warehouse')} /></SelectTrigger>
                  <SelectContent>
                    {locations.locations?.map((l) => (
                      <SelectItem key={l.id} value={l.id}>{l.code} — {l.name}</SelectItem>
                    ))}
                  </SelectContent>
                </Select>
              </div>
              <div>
                <label className="text-sm font-medium">{tx('Count Type')}</label>
                <Select value={countType} onValueChange={(v) => leaveCount(() => setCountType(v as CountType))}>
                  <SelectTrigger><SelectValue /></SelectTrigger>
                  <SelectContent>
                    <SelectItem value="opening">{tx('Morning (Opening)')}</SelectItem>
                    <SelectItem value="closing">{tx('Evening (Closing)')}</SelectItem>
                    <SelectItem value="cycle">{tx('Cycle count (by category)')}</SelectItem>
                    <SelectItem value="spot">{tx('Spot check (chosen items)')}</SelectItem>
                  </SelectContent>
                </Select>
              </div>
              <div className="flex items-end">
                {isDraft ? (
                  <div className="flex w-full items-center justify-between gap-2 rounded-md border border-emerald-600/30 bg-emerald-600/10 px-3 py-2 text-sm">
                    <span>{tx('Counting')} <span className="font-medium">{session?.countCode}</span> {tx('— enter actual quantities below.')}</span>
                    <Button
                      size="sm" variant="ghost" className="h-7 shrink-0 text-xs"
                      disabled={start.isPending}
                      onClick={() => {
                        if (window.confirm(tx('Discard {{v1}} and every quantity entered so far, and start a fresh sheet?', { v1: session?.countCode ?? 'this count' }))) start.mutate(true);
                      }}
                    >
                      {tx('Start over')}
                    </Button>
                  </div>
                ) : (
                  <Button className="w-full" disabled={!locationId || start.isPending || locations.isLoading} onClick={() => start.mutate(false)}>
                    <Play className="mr-2 h-4 w-4" />
                    {start.isPending ? tx('Starting…') : locations.isLoading ? tx('Loading locations…') : tx('Start Count')}
                  </Button>
                )}
              </div>
            </div>
            <div className="flex flex-wrap items-end gap-3">
              <label className="flex items-center gap-2 text-sm">
                <input type="checkbox" checked={blind} disabled={isDraft} onChange={(e) => setBlind(e.target.checked)} />
                {tx('Blind count')} <span className="text-xs text-muted-foreground">{tx('(hide system quantities from counters)')}</span>
              </label>
              <label className="flex items-center gap-2 text-sm">
                <input type="checkbox" checked={freezeLocation} disabled={isDraft} onChange={(e) => setFreezeLocation(e.target.checked)} />
                {tx('Freeze location')} <span className="text-xs text-muted-foreground">{tx('(no manual stock moves until the count is submitted; sales still post)')}</span>
              </label>
              {countType === 'cycle' && (
                <div className="min-w-[220px]">
                  <label className="text-sm font-medium" htmlFor="count-scope-category">{tx('Category')}</label>
                  <select
                    id="count-scope-category"
                    className="block h-9 w-full rounded-md border bg-background px-2 text-sm"
                    value={scopeCategoryId}
                    disabled={isDraft}
                    onChange={(e) => setScopeCategoryId(e.target.value)}
                  >
                    <option value="">{tx('Choose a category…')}</option>
                    {(lookups.categories.data ?? []).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
                  </select>
                </div>
              )}
              {countType === 'spot' && (
                <div className="min-w-[260px] flex-1">
                  <span className="text-sm font-medium">{tx('Items to check')}</span>
                  <SearchableSelect value="" disabled={isDraft} contentClassName={PRODUCT_PICKER_PANEL} wrap
                    options={spotProducts.options.filter((o) => !scopeProductIds.includes(o.value))}
                    onQueryChange={spotProducts.onQueryChange} loading={spotProducts.loading} footer={spotProducts.footer}
                    placeholder={tx('Add an item…')} searchPlaceholder={tx('Search by code or name…')} emptyText={tx('No products match')}
                    onValueChange={(v) => setScopeProductIds((cur) => [...cur, v])} />
                  <div className="mt-1 flex flex-wrap gap-1">
                    {scopeProductIds.map((id) => (
                      <Badge key={id} variant="secondary" className="gap-1">
                        {spotProducts.labelOf(id) ?? id}
                        {!isDraft && (
                          <button type="button" aria-label={tx('Remove {{name}}', { name: spotProducts.labelOf(id) ?? id })}
                            onClick={() => setScopeProductIds((cur) => cur.filter((x) => x !== id))}><XCircle className="h-3 w-3" /></button>
                        )}
                      </Badge>
                    ))}
                  </div>
                </div>
              )}
            </div>
            {locations.isError ? (
              <div className="flex items-center gap-3 rounded-md border border-destructive/40 bg-destructive/10 px-3 py-2 text-sm">
                <span>{tx('Could not load stock locations, so no count can be started.')}</span>
                <Button size="sm" variant="outline" onClick={() => locations.refetch()}>{tx('Retry')}</Button>
              </div>
            ) : !locations.isLoading && (locations.locations?.length ?? 0) === 0 ? (
              <p className="text-xs text-destructive">
                {tx('No stock locations exist yet. Create one under Inventory → Locations before counting.')}
              </p>
            ) : (
              <p className="text-xs text-muted-foreground">
                {isDraft
                  ? tx('An unfinished draft for this location and type was resumed. Save it and come back any time before submitting.')
                  : tx('The sheet below is what will be counted. Start the count to enter actual quantities.')}
              </p>
            )}
          </CardContent>
        </Card>
      )}

      {tab === 'count' && sheet.isLoading && (
        <div className="space-y-2">
          <Skeleton className="h-8 w-full" />
          <Skeleton className="h-8 w-full" />
          <Skeleton className="h-8 w-full" />
        </div>
      )}

      {tab === 'count' && sheet.isError && (
        <Card>
          <CardContent className="flex items-center gap-3 p-6 text-sm">
            <span>{(sheet.error as any)?.response?.data?.message ?? tx('Could not load the count sheet.')}</span>
            <Button size="sm" variant="outline" onClick={() => sheet.refetch()}>{tx('Retry')}</Button>
          </CardContent>
        </Card>
      )}

      {tab === 'count' && session && (
        <div className="space-y-3">
          {/* Session bar */}
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-muted/30 p-3">
            <div className="flex items-center gap-3 min-w-0">
              <span className="text-sm font-medium truncate max-w-[280px]" title={session.name ?? ''}>{session.name ?? session.countCode}</span>
              <Badge variant={isPreview ? 'secondary' : 'outline'} className="shrink-0">
                {isPreview ? tx('Not started') : session.countCode}
              </Badge>
              <span className="text-sm text-muted-foreground hidden sm:inline">
                {session.location?.code ?? ''} · {COUNT_TYPE_LABEL[session.countType] ?? session.countType}{session.blind ? tx(' · blind') : ''}
              </span>
              <span className="text-sm text-muted-foreground">
                {isPreview
                  ? tx('{{length}} items to count', { length: rows.length })
                  : blindView ? tx('{{countedTotal}} of {{length}} counted · variances hidden', { countedTotal, length: rows.length }) : tx('{{countedTotal}} of {{length}} · {{varianceCount}} variance', { countedTotal, length: rows.length, varianceCount })}
              </span>
            </div>
            <div className={`flex gap-2 ${isDraft ? '' : 'hidden'}`}>
              {!isPreview && (
                <Button size="sm" variant="ghost" asChild>
                  <a href={`/inventory/count/${session.id}/sheet`} target="_blank" rel="noreferrer">
                    <Printer className="mr-1 h-4 w-4" /> {tx('Count sheet')}
                  </a>
                </Button>
              )}
              <ExportCsvButton onExport={() => exportCount(session.countCode ?? 'preview', session.lines,
                (l) => edits[(l as CountLine).id]?.countedQty ?? (l as CountLine).countedQty)} />
              <Button size="sm" variant="ghost" onClick={() => { if (window.confirm(tx('Cancel count {{code}}? Every quantity entered so far is discarded.', { code: session.countCode }))) cancel.mutate(); }} disabled={cancel.isPending}>
                <XCircle className="mr-1 h-4 w-4" /> {tx('Cancel')}
              </Button>
              {blindView && canReview && (
                <Button size="sm" variant="outline" onClick={() => review.mutate()} disabled={review.isPending}>
                  <Eye className="mr-1 h-4 w-4" /> {review.isPending ? tx('Loading…') : tx('Review variances')}
                </Button>
              )}
              <Button size="sm" variant="outline" onClick={() => setSaveDraftOpen(true)} disabled={saveDraft.isPending}>
                <Save className="mr-1 h-4 w-4" /> {saveDraft.isPending ? tx('Saving…') : tx('Save Draft')}
              </Button>
              <Button
                size="sm"
                onClick={() => {
                  if (missingReasons > 0) { notify.error(tx('{{missingReasons}} variance line(s) need a reason', { missingReasons })); return; }
                  submit.mutate();
                }}
                disabled={submit.isPending || countedTotal === 0}
              >
                <CheckCircle2 className="mr-1 h-4 w-4" /> {submit.isPending ? tx('Submitting…') : tx('Submit Count')}
              </Button>
            </div>
          </div>

          <ScanToAdd onProduct={onScanned} />
          {/* Filters */}
          <div className="flex flex-wrap items-center gap-2">
            <div className="relative">
              <Search className="pointer-events-none absolute left-2 top-2.5 h-4 w-4 text-muted-foreground" />
              <Input className="w-56 pl-8" placeholder={tx('Search product…')} value={search} onChange={(e) => setSearch(e.target.value)} />
            </div>
            <Select value={category} onValueChange={setCategory}>
              <SelectTrigger className="w-48"><SelectValue placeholder={tx('Category')} /></SelectTrigger>
              <SelectContent>
                <SelectItem value="all">{tx('All categories')}</SelectItem>
                {categories.map((c) => (<SelectItem key={c} value={c}>{c}</SelectItem>))}
              </SelectContent>
            </Select>
            <Button size="sm" variant={onlyVariance ? 'default' : 'outline'} onClick={() => setOnlyVariance((v) => !v)}>
              {tx('Only variances')}
            </Button>
          </div>

          {/* Count table */}
          <div className="rounded-md border">
            <table className="w-full text-sm">
              <thead>
                <tr className="border-b bg-muted/50">
                  <th className="px-3 py-2 text-left">{tx('Product')}</th>
                  <th className="px-3 py-2 text-right">{tx('System')}</th>
                  <th className="px-3 py-2 text-right w-28">{tx('Actual')}</th>
                  <th className="px-3 py-2 text-right">{tx('Variance')}</th>
                  <th className="px-3 py-2 text-left">{tx('Reason')}</th>
                  <th className="px-3 py-2 text-center w-10"></th>
                </tr>
              </thead>
              <tbody>
                {grouped.map((group) => {
                  if (!group.isVariantGroup) return <CountRow key={group.key} row={group.items[0]} {...rowProps} />;

                  const expanded = expandedGroups.has(group.key);
                  return (
                    <Fragment key={group.key}>
                      <tr className="border-b bg-muted/40 cursor-pointer hover:bg-muted/60 select-none" onClick={() => toggleGroup(group.key)}>
                        <td className="px-3 py-2" colSpan={6}>
                          <div className="flex items-center gap-2">
                            <ChevronRight className={`h-4 w-4 text-muted-foreground transition-transform ${expanded ? 'rotate-90' : ''}`} />
                            <span className="font-medium">{group.parentProductName}</span>
                            <Badge variant="secondary" className="ml-1 text-xs">{group.items.length} {tx('variants')}</Badge>
                          </div>
                        </td>
                      </tr>
                      {expanded && group.items.map((row) => <CountRow key={row.ln.id} row={row} indent {...rowProps} />)}
                      {expanded && group.items.length === 0 && (
                        <tr><td colSpan={6} className="px-3 py-4 pl-10 text-center text-muted-foreground">{tx('No variants')}</td></tr>
                      )}
                    </Fragment>
                  );
                })}
                {filtered.length === 0 && (
                  <tr><td colSpan={6} className="px-3 py-8 text-center text-muted-foreground">{tx('No items match the filter')}</td></tr>
                )}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {tab === 'history' && (
        <div className="space-y-2">
          {history.isLoading && <Skeleton className="h-48 w-full" />}
          {history.isError && (
            <Card><CardContent className="p-8 text-center text-destructive">{tx('Failed to load count history')}</CardContent></Card>
          )}
          {history.data && history.data.length > 0 && (
            <div className="rounded-md border">
              <table className="w-full text-sm">
                <thead>
                  <tr className="border-b bg-muted/50">
                    <th className="px-3 py-2 text-left">{tx('Code')}</th>
                    <th className="px-3 py-2 text-left">{tx('Location')}</th>
                    <th className="px-3 py-2 text-left">{tx('Type')}</th>
                    <th className="px-3 py-2 text-left">{tx('Status')}</th>
                    <th className="px-3 py-2 text-right">{tx('Items')}</th>
                    <th className="px-3 py-2 text-left">{tx('Started')}</th>
                    <th className="px-3 py-2 text-left">{tx('Submitted')}</th>
                    <th className="px-3 py-2 text-center w-40">{tx('Actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {history.data.map((s) => (
                    <tr key={s.id} className="border-b hover:bg-muted/20">
                      <td className="px-3 py-2 font-mono">{s.countCode}</td>
                      <td className="px-3 py-2">{s.location?.code ?? '—'}</td>
                      <td className="px-3 py-2">{COUNT_TYPE_LABEL[s.countType] ?? s.countType}</td>
                      <td className="px-3 py-2">
                        <Badge variant={s.status === 'submitted' ? 'default' : s.status === 'cancelled' ? 'destructive' : 'outline'}>
                          {s.status}
                        </Badge>
                      </td>
                      <td className="px-3 py-2 text-right">{s._count?.lines ?? '—'}</td>
                      <td className="px-3 py-2 whitespace-nowrap">{dateTime(s.startedAt)}</td>
                      <td className="px-3 py-2 whitespace-nowrap">{s.submittedAt ? dateTime(s.submittedAt) : '—'}</td>
                      <td className="px-3 py-2">
                        <div className="flex items-center justify-center gap-1">
                          {s.status === 'draft' && (
                            <Button size="sm" variant="outline" className="h-7 gap-1 px-2 text-xs" onClick={() => resumeDraft(s)}>
                              <Play className="h-3 w-3" /> {tx('Continue')}
                            </Button>
                          )}
                          <Button size="sm" variant="ghost" onClick={() => setViewSessionId(s.id)} title={tx('View count')}>
                            <Eye className="h-4 w-4" />
                          </Button>
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          {history.data && history.data.length === 0 && (
            <Card><CardContent className="p-8 text-center text-muted-foreground">{tx('No counts yet')}</CardContent></Card>
          )}
        </div>
      )}

      {/* Save Draft Dialog */}
      <Dialog open={saveDraftOpen} onOpenChange={(o) => { if (!o) setSaveDraftOpen(false); }}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Save Count Draft')}</DialogTitle></DialogHeader>
          <div className="space-y-4 pt-2">
            <div>
              <label className="text-sm font-medium">{tx('Name')}</label>
              <Input value={draftName} onChange={(e) => setDraftName(e.target.value)} placeholder={tx('e.g. Inventory Count Jul 01')} />
            </div>
            <div>
              <label className="text-sm font-medium">{tx('Description')} <span className="text-muted-foreground font-normal">{tx('(optional)')}</span></label>
              <textarea
                className="flex min-h-[80px] w-full rounded-md border border-input bg-background px-3 py-2 text-sm ring-offset-background placeholder:text-muted-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 disabled:cursor-not-allowed disabled:opacity-50"
                value={draftNotes} onChange={(e) => setDraftNotes(e.target.value)}
                placeholder={tx('Any notes about this count…')}
              />
            </div>
            <div className="flex justify-end gap-2 pt-2">
              <Button variant="outline" onClick={() => setSaveDraftOpen(false)}>{tx('Cancel')}</Button>
              <Button onClick={() => { saveDraft.mutate(); setSaveDraftOpen(false); }} disabled={saveDraft.isPending || !draftName.trim()}>
                <Save className="mr-1 h-4 w-4" /> {saveDraft.isPending ? tx('Saving…') : tx('Save Draft')}
              </Button>
            </div>
          </div>
        </DialogContent>
      </Dialog>

      {/* View Count Detail Dialog */}
      <Dialog open={!!viewSessionId} onOpenChange={(o) => { if (!o) setViewSessionId(null); }}>
        <DialogContent className="max-w-5xl max-h-[90vh] overflow-y-auto p-0 gap-0">
          {viewSession.isLoading && (
            <div className="p-6"><Skeleton className="h-64 w-full" /></div>
          )}
          {viewSession.isError && (
            <div className="p-6 text-center text-destructive">{tx('Failed to load count details')}</div>
          )}
          {viewSession.data && (
            <>
              <div className="bg-sky-600 px-6 py-4 text-white">
                <DialogHeader>
                  <DialogTitle className="text-white text-lg flex items-center gap-2">
                    <ClipboardList className="h-5 w-5" />
                    {viewSession.data.countCode}
                  </DialogTitle>
                </DialogHeader>
                <div className="mt-2 flex flex-wrap items-center gap-4 text-sm text-white/80">
                  <span>{viewSession.data.location?.name ?? viewSession.data.location?.code ?? '—'}</span>
                  <span className="text-white/50">|</span>
                  <span>{tx('{{v1}} Count', { v1: COUNT_TYPE_LABEL[viewSession.data.countType] ?? viewSession.data.countType })}</span>
                  <span className="text-white/50">|</span>
                  <Badge variant="secondary" className="bg-white/20 text-white border-0">
                    {viewSession.data.status}
                  </Badge>
                  <span className="text-white/50">|</span>
                  <span>{viewSession.data.lines.length} {tx('items')}</span>
                  <span className="text-white/50">|</span>
                  <span>{tx('Started')} {dateTime(viewSession.data.startedAt)}</span>
                  {viewSession.data.submittedAt && (
                    <>
                      <span className="text-white/50">|</span>
                      <span>{tx('Submitted')} {dateTime(viewSession.data.submittedAt)}</span>
                    </>
                  )}
                </div>
                {viewSession.data.status === 'draft' && (
                  <div className="mt-3">
                    <Button
                      size="sm"
                      variant="secondary"
                      className="gap-1"
                      onClick={() => {
                        const d = viewSession.data!;
                        setViewSessionId(null);
                        resumeDraft(d);
                      }}
                    >
                      <Play className="h-3.5 w-3.5" /> {tx('Continue counting')}
                    </Button>
                  </div>
                )}
              </div>
              <div className="p-4">
                <div className="rounded-md border">
                  <table className="w-full text-sm">
                    <thead>
                      <tr className="border-b bg-slate-50">
                        <th className="px-4 py-2.5 text-left text-xs font-semibold text-slate-600 uppercase tracking-wider">{tx('Product')}</th>
                        <th className="px-4 py-2.5 text-right text-xs font-semibold text-slate-600 uppercase tracking-wider">{tx('System')}</th>
                        <th className="px-4 py-2.5 text-right text-xs font-semibold text-slate-600 uppercase tracking-wider">{tx('Actual')}</th>
                        <th className="px-4 py-2.5 text-right text-xs font-semibold text-slate-600 uppercase tracking-wider">{tx('Variance')}</th>
                        <th className="px-4 py-2.5 text-left text-xs font-semibold text-slate-600 uppercase tracking-wider">{tx('Reason')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {(() => {
                        const lines = viewSession.data.lines;
                        const vg = new Map<string, typeof lines>();
                        const sg: typeof lines = [];
                        for (const ln of lines) {
                          if (ln.parentProductId) {
                            const pid = ln.parentProductId;
                            if (!vg.has(pid)) vg.set(pid, []);
                            vg.get(pid)!.push(ln);
                          } else {
                            sg.push(ln);
                          }
                        }
                        const sortedVg = [...vg.entries()].sort((a, b) => (a[1][0]?.parentProductName ?? '').localeCompare(b[1][0]?.parentProductName ?? ''));
                        const allRows: Array<{ type: 'parent' | 'variant'; parentName?: string; ln: typeof lines[0] }> = [];
                        for (const ln of sg) allRows.push({ type: 'variant', ln });
                        for (const [, vlines] of sortedVg) {
                          allRows.push({ type: 'parent', parentName: vlines[0]?.parentProductName ?? undefined, ln: vlines[0] });
                          for (const ln of vlines) allRows.push({ type: 'variant', ln });
                        }
                        return allRows.map((row) => {
                          if (row.type === 'parent') {
                            return (
                              <tr key={`p-${row.ln.parentProductId}`} className="border-b bg-sky-100/60">
                                <td className="px-4 py-2.5" colSpan={5}>
                                  <span className="font-semibold text-slate-700">{row.parentName}</span>
                                </td>
                              </tr>
                            );
                          }
                          const ln = row.ln;
                          const sys = Number(ln.systemQty);
                          const act = ln.countedQty !== null ? Number(ln.countedQty) : null;
                          const varVal = act !== null ? act - sys : null;
                          return (
                            <tr key={ln.id} className={`border-b last:border-0 hover:bg-sky-50/50 transition-colors ${ln.parentProductId ? 'bg-white' : ''}`}>
                              <td className={`px-4 py-2.5 ${ln.parentProductId ? 'pl-10' : ''}`}>
                                <span className={`${ln.parentProductId ? '' : 'font-medium'} text-slate-800`}>{ln.productName}</span>
                                {ln.unit && <span className="ml-1.5 text-xs text-slate-400">({ln.unit})</span>}
                              </td>
                              <td className="px-4 py-2.5 text-right font-mono tabular-nums text-slate-600">{sys}</td>
                              <td className="px-4 py-2.5 text-right font-mono tabular-nums font-medium">{act !== null ? act : <span className="text-slate-300">—</span>}</td>
                              <td className={`px-4 py-2.5 text-right font-mono tabular-nums font-semibold ${varVal === null ? 'text-slate-300' : varVal === 0 ? 'text-slate-400' : varVal > 0 ? 'text-emerald-600' : 'text-red-500'}`}>
                                {varVal === null ? '—' : `${varVal > 0 ? '+' : ''}${varVal}`}
                              </td>
                              <td className="px-4 py-2.5 text-sm text-slate-500">{ln.reason ?? '—'}</td>
                            </tr>
                          );
                        });
                      })()}
                    </tbody>
                  </table>
                </div>
              </div>
            </>
          )}
        </DialogContent>
      </Dialog>
    </div>
  );
}
