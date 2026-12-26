import { type KeyboardEvent, useEffect, useMemo, useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { Fragment } from 'react';
import {
  Boxes, CheckCircle2, ChevronRight, ClipboardCheck, ClipboardList, Eye, History, ListChecks, type LucideIcon, Moon, PackageOpen, Play, Printer,
  Save, Tags, XCircle,
} from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { Badge } from '@/components/ui/badge';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import { FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput } from '@/components/list';
import {
  EmptyState, Fact, Facts, FormField, LineTable, ListSkeleton, LoadProblem, QtyChange, StockDialog, StockStatus,
} from '@/features/inventory/stock-ui';
import { fmtQty } from '@/features/inventory/stock-levels';
import { cn } from '@/lib/utils';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { useProductSearch } from '@/features/products/product-search';
import { defaultLocation, isOpenPlace, rememberLocation, useStockLocations } from '@/features/inventory/locations';
import { api } from '@/lib/api';
import { apiErrorMessage, notifyApiError } from '@/lib/api-error';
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
  opening: tx('Opening stock'),
  closing: tx('End of day'),
  cycle: tx('Stock count'),
  spot: tx('Spot check'),
};

/** What the page offers to count. All products and one category are both a cycle count for the server. */
type CountScope = 'all' | 'category' | 'spot' | 'closing' | 'opening';
const SCOPES: { value: CountScope; icon: LucideIcon; label: string; hint: string }[] = [
  { value: 'all', icon: Boxes, label: tx('All products'), hint: tx('Every product you keep in stock') },
  { value: 'category', icon: Tags, label: tx('One category'), hint: tx('For example only drinks') },
  { value: 'spot', icon: ListChecks, label: tx('Chosen products'), hint: tx('A quick check of a few items') },
  { value: 'closing', icon: Moon, label: tx('End of day'), hint: tx('The daily count at closing time') },
  { value: 'opening', icon: PackageOpen, label: tx('Opening stock'), hint: tx('Only the first count of a new location') },
];

/** Enter jumps to the next quantity on the sheet, so a whole shelf is typed without the mouse. */
function nextQuantity(e: KeyboardEvent<HTMLInputElement>) {
  if (e.key !== 'Enter') return;
  e.preventDefault();
  const all = [...document.querySelectorAll<HTMLInputElement>('input[data-count-qty]')];
  const next = all[all.indexOf(e.currentTarget) + 1];
  next?.focus();
  next?.select();
}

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

/** Reasons offered for every difference at once. */
const COMMON_REASONS = [tx('Counting difference'), tx('Damaged'), tx('Expired'), tx('Theft / Loss'), tx('Found / Surplus')];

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
      <tr className={cn('border-b hover:bg-muted/20', isDraft && counted !== null && 'bg-emerald-50/50 dark:bg-emerald-500/5')}>
        <td className={`px-3 py-1.5 ${indent ? 'ps-10' : ''}`}>
          <span className="font-medium">{ln.productName}</span>
          {ln.unit && <span className="ms-1 text-xs text-muted-foreground">({ln.unit})</span>}
          {ln.lotLine && <span className="ms-1 text-xs text-muted-foreground">· {ln.batchNumber ? tx('Lot {{lot}}', { lot: ln.batchNumber }) : tx('No lot / new lot')}</span>}
        </td>
        <td className="px-3 py-1.5 text-end tabular-nums">{blindView ? <span className="text-xs text-muted-foreground">{tx('Hidden')}</span> : fmtQty(num(ln.systemQty))}</td>
        <td className="px-3 py-1.5">
          <Input type="number" inputMode="decimal" min="0" step="any" data-count-qty className="h-9 text-end tabular-nums" placeholder="—" disabled={!isDraft}
            aria-label={tx('Actual quantity of {{name}}', { name: ln.productName })} onKeyDown={nextQuantity} value={ed.countedQty} onChange={(e) => setEdit(ln.id, { countedQty: e.target.value })} />
        </td>
        <td className={`px-3 py-1.5 text-end tabular-nums ${tone}`}>
          {variance === null ? '—' : `${variance > 0 ? '+' : ''}${fmtQty(variance)}`}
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
          <td colSpan={6} className={`px-3 py-2 ${indent ? 'ps-10' : ''}`}>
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
  const [scope, setScope] = useState<CountScope>('all');
  const chooseScope = (v: CountScope) => {
    setScope(v);
    setCountType(v === 'all' || v === 'category' ? 'cycle' : v);
    if (v !== 'category') setScopeCategoryId('');
  };
  const canReview = useAuthStore((st) => st.hasPermission)('inventory_count:submit');
  const lookups = useLookups();
  const spotProducts = useProductSearch<{ id: string; code: string; name: string }>({ enabled: countType === 'spot' });
  const partial = countType === 'cycle' || countType === 'spot';
  const scopeParams = partial
    ? {
        ...(scopeCategoryId && countType === 'cycle' ? { scopeCategoryIds: scopeCategoryId } : {}),
        ...(scopeProductIds.length && countType === 'spot' ? { scopeProductIds: scopeProductIds.join(',') } : {}),
      }
    : {};

  const [session, setSession] = useState<CountSession | null>(null);
  const [edits, setEdits] = useState<Record<string, CountEdit>>({});
  const [search, setSearch] = useState('');
  const [category, setCategory] = useState('');
  const [show, setShow] = useState<'' | 'todo' | 'variance'>('');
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
    chooseScope(s.countType === 'cycle' ? (s.scopeCategoryIds?.length ? 'category' : 'all') : s.countType);
    if (s.countType === 'cycle' && s.scopeCategoryIds?.length) setScopeCategoryId(s.scopeCategoryIds[0]);
    setTab('count');
    setSearch('');
    setCategory('');
    setShow('');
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
  /** Only one count may be open per location: another one that is still open there is offered instead of refused. */
  const otherDraft = session?.status === 'draft' ? undefined
    : history.data?.find((s) => s.status === 'draft' && s.locationId === locationId && s.id !== sheet.data?.id);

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
        ...(countType === 'spot' && scopeProductIds.length ? { scopeProductIds } : {}),
        ...(restart ? { restart: true } : {}),
      })).data,
    onSuccess: (s) => {
      loadSession(s);
      qc.invalidateQueries({ queryKey: ['inventory-counts'] });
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
        setShow('variance');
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
      qc.invalidateQueries({ queryKey: ['inventory-counts'] });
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
      if (category && (categoryOf.get(ln.productId) ?? 'Uncategorised') !== category) return false;
      if (show === 'todo' && ed.countedQty.trim() !== '') return false;
      if (show === 'variance' && !(variance !== null && variance !== 0) && serialProblem(ln, ed) === null) return false;
      return true;
    });
  }, [rows, search, category, show, categoryOf]);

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

  const giveReason = (reason: string) => setEdits((prev) => {
    const next = { ...prev };
    for (const r of rows) {
      if (r.variance !== null && r.variance !== 0 && !r.ed.reason.trim()) next[r.ln.id] = { ...r.ed, reason };
    }
    return next;
  });

  const grouped = useMemo(() => {
    const groups: Array<{
      key: string;
      parentProductId: string | null;
      parentProductName: string | null;
      isVariantGroup: boolean;
      items: typeof filtered;
    }> = [];

    // The server sorts by the product's view order, then by name: a product with variants keeps its place.
    const byParent = new Map<string, (typeof groups)[number]>();
    for (const row of filtered) {
      const parent = row.ln.parentProductId;
      const group = parent ? byParent.get(parent) : undefined;
      if (group) {
        group.items.push(row);
        continue;
      }
      const next = {
        key: parent ? `vgrp-${parent}` : row.ln.id, parentProductId: parent ?? null,
        parentProductName: row.ln.parentProductName ?? null, isVariantGroup: !!parent, items: [row],
      };
      groups.push(next);
      if (parent) byParent.set(parent, next);
    }

    return groups;
  }, [filtered]);

  const rowProps = { isDraft, blindView, locationId: session?.locationId ?? locationId, setEdit };

  const percent = rows.length ? Math.round((countedTotal / rows.length) * 100) : 0;
  const submitCount = () => {
    if (missingReasons > 0) {
      setShow('variance');
      notify.error(tx('{{missingReasons}} variance line(s) need a reason', { missingReasons }));
      return;
    }
    const left = rows.length - countedTotal;
    if (left > 0 && !window.confirm(tx('{{n}} item(s) are not counted yet. Their stock stays as it is. Submit the count?', { n: left }))) return;
    submit.mutate();
  };
  const needsProducts = countType === 'spot' && scopeProductIds.length === 0;
  const needsCategory = scope === 'category' && !scopeCategoryId;

  return (
    <div className="space-y-4">
      <ListPageHeader icon={ClipboardList} title={tx('Inventory Count')}
        description={tx('Count what is really on the shelf. Differences are posted as an adjustment when you submit.')}
        actions={(
          <div className="flex rounded-lg border bg-muted/40 p-0.5" role="group" aria-label={tx('View')}>
            {([['count', tx('Count'), ClipboardList], ['history', tx('History'), History]] as const).map(([t, label, Icon]) => (
              <button key={t} type="button" aria-pressed={tab === t} onClick={() => setTab(t)}
                className={cn('flex items-center gap-1.5 rounded-md px-3 py-1.5 text-sm font-medium', tab === t ? 'bg-background shadow-sm' : 'text-muted-foreground hover:text-foreground')}>
                <Icon className="h-4 w-4" />{label}
              </button>
            ))}
          </div>
        )} />

      {tab === 'count' && !isDraft && (
        <section className="space-y-5 rounded-xl border bg-card p-4 shadow-sm sm:p-5">
          <div className="grid gap-4 sm:grid-cols-2">
            <FormField label={tx('Where do you count?')}>
              <Select value={locationId} onValueChange={(v) => leaveCount(() => { setLocationId(v); rememberLocation(v); })}>
                <SelectTrigger aria-label={tx('Location')}><SelectValue placeholder={tx('Store / Kitchen / Warehouse')} /></SelectTrigger>
                <SelectContent>
                  {locations.locations?.filter((l) => l.type !== 'transit' && (isOpenPlace(l) || l.id === locationId)).map((l) => (
                    <SelectItem key={l.id} value={l.id}>{l.code} — {l.name}</SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </FormField>
          </div>

          <fieldset>
            <legend className="mb-1.5 text-sm font-medium">{tx('What do you count?')}</legend>
            <div className="grid grid-cols-2 gap-2 md:grid-cols-3 xl:grid-cols-5">
              {SCOPES.map(({ value, icon: Icon, label, hint }) => (
                <button key={value} type="button" aria-pressed={scope === value} onClick={() => chooseScope(value)}
                  className={cn('flex flex-col items-start gap-1 rounded-xl border p-3 text-start transition-colors hover:border-primary/50 hover:bg-primary/5 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
                    scope === value && 'border-primary bg-primary/5 ring-1 ring-primary')}>
                  <Icon className={cn('h-5 w-5', scope === value ? 'text-primary' : 'text-muted-foreground')} aria-hidden="true" />
                  <span className="text-sm font-medium">{label}</span>
                  <span className="text-xs text-muted-foreground">{hint}</span>
                </button>
              ))}
            </div>
          </fieldset>

          {scope === 'category' && (
            <FormField label={tx('Category')} required className="max-w-sm">
              <FilterSelect value={scopeCategoryId} onChange={setScopeCategoryId} allLabel={tx('Choose a category…')} className="w-full"
                options={(lookups.categories.data ?? []).map((c) => ({ value: c.id, label: c.name }))} />
            </FormField>
          )}
          {scope === 'spot' && (
            <FormField label={tx('Items to check')} required>
              <div className="max-w-md">
                <SearchableSelect value="" contentClassName={PRODUCT_PICKER_PANEL} wrap
                  options={spotProducts.options.filter((o) => !scopeProductIds.includes(o.value))}
                  onQueryChange={spotProducts.onQueryChange} loading={spotProducts.loading} footer={spotProducts.footer}
                  placeholder={tx('Add an item…')} searchPlaceholder={tx('Search by code or name…')} emptyText={tx('No products match')}
                  onValueChange={(v) => setScopeProductIds((cur) => [...cur, v])} />
              </div>
              <div className="mt-1 flex flex-wrap gap-1">
                {scopeProductIds.map((id) => (
                  <Badge key={id} variant="secondary" className="gap-1">
                    {spotProducts.labelOf(id) ?? id}
                    <button type="button" aria-label={tx('Remove {{name}}', { name: spotProducts.labelOf(id) ?? id })}
                      onClick={() => setScopeProductIds((cur) => cur.filter((x) => x !== id))}><XCircle className="h-3 w-3" /></button>
                  </Badge>
                ))}
              </div>
            </FormField>
          )}

          {locations.isError ? (
            <LoadProblem>
              {tx('Could not load stock locations, so no count can be started.')}{' '}
              <Button size="sm" variant="outline" onClick={() => locations.refetch()}>{tx('Retry')}</Button>
            </LoadProblem>
          ) : !locations.isLoading && (locations.locations?.length ?? 0) === 0 ? (
            <LoadProblem>{tx('No stock locations exist yet. Create one under Inventory → Locations before counting.')}</LoadProblem>
          ) : null}

          {otherDraft ? (
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-200">
              <span>{tx('Count {{code}} ({{type}}) is still open at this location. Finish or cancel it before you start another one.', { code: otherDraft.countCode, type: COUNT_TYPE_LABEL[otherDraft.countType] ?? otherDraft.countType })}</span>
              <Button size="sm" onClick={() => resumeDraft(otherDraft)}><Play className="me-1.5 h-4 w-4" />{tx('Continue this count')}</Button>
            </div>
          ) : (
            <div className="flex flex-wrap items-center gap-x-6 gap-y-3 border-t pt-4">
              <label className="flex items-center gap-2 text-sm" title={tx('(hide system quantities from counters)')}>
                <input type="checkbox" className="h-4 w-4" checked={blind} onChange={(e) => setBlind(e.target.checked)} />
                <span>{tx('Hide the system quantity while counting')}</span>
              </label>
              <label className="flex items-center gap-2 text-sm" title={tx('(no manual stock moves until the count is submitted; sales still post)')}>
                <input type="checkbox" className="h-4 w-4" checked={freezeLocation} onChange={(e) => setFreezeLocation(e.target.checked)} />
                <span>{tx('Block other stock moves here until the count is done (sales go on)')}</span>
              </label>
              <Button className="ms-auto w-full sm:w-auto" disabled={!locationId || needsProducts || needsCategory || start.isPending || locations.isLoading} onClick={() => start.mutate(false)}>
                <Play className="me-2 h-4 w-4" />{start.isPending ? tx('Starting…') : tx('Start Count')}
              </Button>
            </div>
          )}
        </section>
      )}

      {tab === 'count' && sheet.isLoading && <ListSkeleton rows={8} />}

      {tab === 'count' && sheet.isError && (
        <LoadProblem>
          {apiErrorMessage(sheet.error, tx('Could not load the count sheet.'))}{' '}
          <Button size="sm" variant="outline" onClick={() => sheet.refetch()}>{tx('Retry')}</Button>
        </LoadProblem>
      )}

      {tab === 'count' && session && needsProducts && isPreview && (
        <EmptyState icon={ListChecks} title={tx('Choose the products to check')} hint={tx('Add them above, then start the count.')} />
      )}
      {tab === 'count' && session && !(needsProducts && isPreview) && (
        <div className="space-y-3">
          {isDraft && (
            <div className="sticky top-0 z-20 space-y-3 rounded-xl border bg-card p-3 shadow-sm sm:p-4">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="truncate font-semibold">{session.name ?? session.countCode}</span>
                    <StockStatus status="draft" />
                  </div>
                  <p className="text-sm text-muted-foreground">
                    {session.location?.name ?? ''} · {COUNT_TYPE_LABEL[session.countType] ?? session.countType} · {session.countCode}{session.blind ? tx(' · blind') : ''}
                  </p>
                </div>
                <div className="flex flex-wrap gap-2">
                  <Button size="sm" variant="ghost" asChild>
                    <a href={`/inventory/count/${session.id}/sheet`} target="_blank" rel="noreferrer">
                      <Printer className="me-1 h-4 w-4" /> {tx('Print')}
                    </a>
                  </Button>
                  <ExportCsvButton onExport={() => exportCount(session.countCode ?? 'preview', session.lines,
                    (l) => edits[(l as CountLine).id]?.countedQty ?? (l as CountLine).countedQty)} />
                  <Button size="sm" variant="ghost" disabled={start.isPending}
                    onClick={() => {
                      if (window.confirm(tx('Discard {{v1}} and every quantity entered so far, and start a fresh sheet?', { v1: session.countCode }))) start.mutate(true);
                    }}>
                    {tx('Start over')}
                  </Button>
                  <Button size="sm" variant="ghost" className="text-destructive" onClick={() => { if (window.confirm(tx('Cancel count {{code}}? Every quantity entered so far is discarded.', { code: session.countCode }))) cancel.mutate(); }} disabled={cancel.isPending}>
                    <XCircle className="me-1 h-4 w-4" /> {tx('Cancel')}
                  </Button>
                  {blindView && canReview && (
                    <Button size="sm" variant="outline" onClick={() => review.mutate()} disabled={review.isPending}>
                      <Eye className="me-1 h-4 w-4" /> {review.isPending ? tx('Loading…') : tx('Review variances')}
                    </Button>
                  )}
                  <Button size="sm" variant="outline" onClick={() => setSaveDraftOpen(true)} disabled={saveDraft.isPending}>
                    <Save className="me-1 h-4 w-4" /> {saveDraft.isPending ? tx('Saving…') : tx('Save Draft')}
                  </Button>
                  <Button size="sm" onClick={submitCount} disabled={submit.isPending || countedTotal === 0}>
                    <CheckCircle2 className="me-1 h-4 w-4" /> {submit.isPending ? tx('Submitting…') : tx('Submit Count')}
                  </Button>
                </div>
              </div>
              <div className="flex items-center gap-3">
                <div className="h-2 flex-1 overflow-hidden rounded-full bg-muted" role="progressbar" aria-label={tx('Counted')} aria-valuenow={percent} aria-valuemin={0} aria-valuemax={100}>
                  <div className="h-full rounded-full bg-emerald-500 transition-[width]" style={{ width: `${percent}%` }} />
                </div>
                <span className="whitespace-nowrap text-sm tabular-nums text-muted-foreground">
                  {blindView
                    ? tx('{{countedTotal}} of {{length}} counted · variances hidden', { countedTotal, length: rows.length })
                    : tx('{{countedTotal}} of {{length}} counted · {{varianceCount}} different', { countedTotal, length: rows.length, varianceCount })}
                </span>
              </div>
              {missingReasons > 0 && (
                <div className="flex flex-wrap items-center gap-1.5 text-sm" role="group" aria-label={tx('One reason for all')}>
                  <span className="text-amber-700 dark:text-amber-400">{tx('{{n}} difference(s) need a reason. Use one for all:', { n: missingReasons })}</span>
                  {COMMON_REASONS.map((r) => (
                    <Button key={r} size="sm" variant="outline" className="h-7 rounded-full px-3" onClick={() => giveReason(r)}>{r}</Button>
                  ))}
                </div>
              )}
            </div>
          )}
          {isPreview && (
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h2 className="text-base font-semibold">
                {tx('Products to count')} <span className="font-normal text-muted-foreground">({rows.length})</span>
              </h2>
              <span className="text-sm text-muted-foreground">{tx('Start the count to type the actual quantities.')}</span>
            </div>
          )}

          <ListToolbar>
            <SearchInput value={search} onChange={setSearch} placeholder={tx('Search product…')} />
            <FilterSelect value={category} onChange={setCategory} allLabel={tx('All categories')} className="w-[190px]"
              options={categories.map((c) => ({ value: c, label: c }))} />
            {isDraft && (
              <FilterSelect value={show} onChange={(v) => setShow(v as typeof show)} allLabel={tx('Every item')} className="w-[180px]"
                options={[{ value: 'todo', label: tx('Not counted yet') }, ...(blindView ? [] : [{ value: 'variance', label: tx('Only variances') }])]} />
            )}
            {isDraft && <div className="min-w-[220px] flex-1"><ScanToAdd onProduct={onScanned} /></div>}
          </ListToolbar>

          {/* Count table */}
          <ListCard>
            <div className="overflow-x-auto">
            <table className="w-full min-w-[640px] text-sm">
              <thead>
                <tr className="border-b bg-muted/50">
                  <th className="px-3 py-2 text-start">{tx('Product')}</th>
                  <th className="px-3 py-2 text-end">{tx('System')}</th>
                  <th className="px-3 py-2 text-end w-28">{tx('Actual')}</th>
                  <th className="px-3 py-2 text-end">{tx('Variance')}</th>
                  <th className="px-3 py-2 text-start">{tx('Reason')}</th>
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
                            <Badge variant="secondary" className="ms-1 text-xs">{group.items.length} {tx('variants')}</Badge>
                          </div>
                        </td>
                      </tr>
                      {expanded && group.items.map((row) => <CountRow key={row.ln.id} row={row} indent {...rowProps} />)}
                      {expanded && group.items.length === 0 && (
                        <tr><td colSpan={6} className="px-3 py-4 ps-10 text-center text-muted-foreground">{tx('No variants')}</td></tr>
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
          </ListCard>
        </div>
      )}

      {tab === 'history' && (
        <div className="space-y-2">
          {history.isLoading && <ListSkeleton />}
          {history.isError && <LoadProblem>{tx('Failed to load count history')}</LoadProblem>}
          {history.data && history.data.length > 0 && (
            <ListCard>
              <div className="overflow-x-auto">
              <table className="w-full min-w-[820px] text-sm">
                <thead>
                  <tr className="border-b bg-muted/50">
                    <th className="px-3 py-2 text-start">{tx('Code')}</th>
                    <th className="px-3 py-2 text-start">{tx('Location')}</th>
                    <th className="px-3 py-2 text-start">{tx('Type')}</th>
                    <th className="px-3 py-2 text-start">{tx('Status')}</th>
                    <th className="px-3 py-2 text-end">{tx('Items')}</th>
                    <th className="px-3 py-2 text-start">{tx('Started')}</th>
                    <th className="px-3 py-2 text-start">{tx('Submitted')}</th>
                    <th className="px-3 py-2 text-center w-40">{tx('Actions')}</th>
                  </tr>
                </thead>
                <tbody>
                  {history.data.map((s) => (
                    <tr key={s.id} className="cursor-pointer border-b last:border-0 hover:bg-muted/30" onClick={() => setViewSessionId(s.id)}>
                      <td className="px-3 py-2 font-mono">{s.countCode}</td>
                      <td className="px-3 py-2">{s.location ? `${s.location.code} — ${s.location.name}` : '—'}</td>
                      <td className="px-3 py-2">{COUNT_TYPE_LABEL[s.countType] ?? s.countType}</td>
                      <td className="px-3 py-2">
                        <StockStatus status={s.status} />
                      </td>
                      <td className="px-3 py-2 text-end">{s._count?.lines ?? '—'}</td>
                      <td className="px-3 py-2 whitespace-nowrap">{dateTime(s.startedAt)}</td>
                      <td className="px-3 py-2 whitespace-nowrap">{s.submittedAt ? dateTime(s.submittedAt) : '—'}</td>
                      <td className="px-3 py-2">
                        <div className="flex items-center justify-center gap-1" onClick={(e) => e.stopPropagation()}>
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
            </ListCard>
          )}
          {history.data && history.data.length === 0 && (
            <EmptyState icon={ClipboardCheck} title={tx('No counts yet')} hint={tx('Start a count to compare the shelf with the system.')} />
          )}
        </div>
      )}

      {/* Save Draft Dialog */}
      <StockDialog open={saveDraftOpen} onOpenChange={setSaveDraftOpen} icon={Save} size="md" title={tx('Save Count Draft')}
        description={tx('Your quantities are kept. Come back any time to finish the count.')}
        footer={(
          <>
            <Button variant="outline" onClick={() => setSaveDraftOpen(false)}>{tx('Cancel')}</Button>
            <Button onClick={() => { saveDraft.mutate(); setSaveDraftOpen(false); }} disabled={saveDraft.isPending || !draftName.trim()}>
              <Save className="me-1 h-4 w-4" /> {saveDraft.isPending ? tx('Saving…') : tx('Save Draft')}
            </Button>
          </>
        )}>
        <FormField label={tx('Name')} htmlFor="count-name" required>
          <Input id="count-name" value={draftName} onChange={(e) => setDraftName(e.target.value)} placeholder={tx('e.g. Inventory Count Jul 01')} />
        </FormField>
        <FormField label={tx('Description')} htmlFor="count-notes">
          <Textarea id="count-notes" value={draftNotes} onChange={(e) => setDraftNotes(e.target.value)} placeholder={tx('Any notes about this count…')} />
        </FormField>
      </StockDialog>

      {/* View Count Detail Dialog */}
      <StockDialog open={!!viewSessionId} onOpenChange={(o) => { if (!o) setViewSessionId(null); }} icon={ClipboardList} size="lg"
        title={viewSession.data?.countCode ?? tx('Inventory Count')} badge={viewSession.data && <StockStatus status={viewSession.data.status} />}
        footer={viewSession.data?.status === 'draft' && (
          <Button onClick={() => { const d = viewSession.data; setViewSessionId(null); if (d) resumeDraft(d); }}>
            <Play className="me-1.5 h-4 w-4" /> {tx('Continue counting')}
          </Button>
        )}>
        {viewSession.isLoading && <ListSkeleton />}
        {viewSession.isError && <LoadProblem>{tx('Failed to load count details')}</LoadProblem>}
        {viewSession.data && <CountDetail s={viewSession.data} />}
      </StockDialog>
    </div>
  );
}

/** A count as it was entered: what the system had, what was found and the difference. */
function CountDetail({ s }: { s: CountSession }) {
  const counted = s.lines.filter((l) => l.countedQty !== null);
  const different = counted.filter((l) => l.systemQty !== null && Number(l.countedQty) !== Number(l.systemQty));
  return (
    <>
      <Facts>
        <Fact label={tx('Location')}>{s.location ? `${s.location.code} — ${s.location.name}` : '—'}</Fact>
        <Fact label={tx('Type')}>{COUNT_TYPE_LABEL[s.countType] ?? s.countType}</Fact>
        <Fact label={tx('Counted')}>{tx('{{countedTotal}} of {{length}} counted · {{varianceCount}} different', { countedTotal: counted.length, length: s.lines.length, varianceCount: different.length })}</Fact>
        <Fact label={tx('Started')}>{dateTime(s.startedAt)}</Fact>
        {s.submittedAt && <Fact label={tx('Submitted')}>{dateTime(s.submittedAt)}</Fact>}
        {s.notes && <Fact wide label={tx('Notes')}>{s.notes}</Fact>}
      </Facts>
      <LineTable>
        <table className="w-full min-w-[560px] text-sm">
          <thead>
            <tr className="border-b">
              <th className="px-3 py-2 text-start">{tx('Product')}</th>
              <th className="px-3 py-2 text-end">{tx('System')}</th>
              <th className="px-3 py-2 text-end">{tx('Actual')}</th>
              <th className="px-3 py-2 text-end">{tx('Variance')}</th>
              <th className="px-3 py-2 text-start">{tx('Reason')}</th>
            </tr>
          </thead>
          <tbody>
            {s.lines.map((ln) => {
              const actual = ln.countedQty === null ? null : Number(ln.countedQty);
              const diff = actual === null || ln.systemQty === null ? null : Number((actual - Number(ln.systemQty)).toFixed(6));
              return (
                <tr key={ln.id} className="border-b last:border-0">
                  <td className="px-3 py-2">
                    {ln.parentProductName && ln.parentProductName !== ln.productName && <span className="block text-xs text-muted-foreground">{ln.parentProductName}</span>}
                    <span className="font-medium">{ln.productName}</span>
                    {ln.unit && <span className="ms-1 text-xs text-muted-foreground">({ln.unit})</span>}
                    {ln.batchNumber && <span className="ms-1 text-xs text-muted-foreground">· {tx('Lot {{lot}}', { lot: ln.batchNumber })}</span>}
                  </td>
                  <td className="px-3 py-2 text-end tabular-nums text-muted-foreground">{ln.systemQty === null ? tx('Hidden') : fmtQty(Number(ln.systemQty))}</td>
                  <td className="px-3 py-2 text-end font-medium tabular-nums">{actual === null ? '—' : fmtQty(actual)}</td>
                  <td className="px-3 py-2 text-end">{diff === null ? '—' : <QtyChange value={diff} text={fmtQty(diff)} />}</td>
                  <td className="px-3 py-2 text-muted-foreground">{ln.reason ?? '—'}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </LineTable>
    </>
  );
}
