import { useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Plus, X } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { defaultLocation, useStockLocations } from '@/features/inventory/locations';
import { notify, apiMessage } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { date } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import { useProductSearch } from '@/features/products/product-search';
import { fmtQty } from '@/features/inventory/stock-levels';
import { GatePassPanel } from '@/features/gate-pass/GatePassPanel';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { fetchVariantOptions } from '@/features/products/variants-api';
import { VariantSelect } from '@/features/products/variant-select';
import { useProductVariantOptions } from '@/features/products/variants-api';
import {
  useAbc,
  useBinStock,
  usePickOrder,
  usePickOrders,
  usePutawayRules,
  useWarehouseAction,
  useWarehouseBins,
  useWarehouseOverview,
  useWarehouseTasks,
  useWaves,
  type BinStock,
  type PickOrder,
  type WarehouseBin,
  type WarehouseTask,
} from '@/features/inventory/warehouse-api';

const SELECT = 'h-9 rounded-md border border-input bg-background px-3 text-sm';
const q = (v: string | number | null | undefined) => (v === null || v === undefined ? '—' : fmtQty(Number(v)));

/** IIP D4: a failed read shows its error (was a skeleton for ever, or an empty-list message). */
function LoadError({ error, fallback }: { error: unknown; fallback: string }) {
  return (
    <div role="alert" className="rounded-md border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive">
      {apiMessage(error, fallback)}
    </div>
  );
}

function useRun() {
  const action = useWarehouseAction();
  return {
    pending: action.isPending,
    run: async (method: 'post' | 'put' | 'patch' | 'delete', path: string, body?: unknown, done?: string) => {
      try {
        const res = await action.mutateAsync({ method, path, body });
        if (done) notify.success(done);
        return res;
      } catch (err) {
        notify.error(apiMessage(err, tx('Request failed')));
        return undefined;
      }
    },
  };
}

/** Warehouse management: bins, putaway, floor tasks, pick / pack / ship, waves and ABC cycle counts (roadmap 2.1). */
export default function WarehousePage() {
  const { locations, isLoading: locationsLoading, isError: locationsFailed, error: locationsError } = useStockLocations();
  const [locationId, setLocationId] = useState<string>('');
  const loc = locationId || defaultLocation(locations)?.id || '';

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="text-2xl font-semibold">{tx('Warehouse management')}</h1>
          <p className="text-sm text-muted-foreground">
            {tx('Bins, putaway, picking, packing, shipping and cycle counts inside one location.')}
          </p>
        </div>
        <div className="space-y-1">
          <Label htmlFor="wh-loc">{tx('Location')}</Label>
          <select id="wh-loc" className={SELECT} value={loc} onChange={(e) => setLocationId(e.target.value)}>
            {(locations ?? []).map((l) => (
              <option key={l.id} value={l.id}>
                {l.code} — {l.name}
              </option>
            ))}
          </select>
        </div>
      </div>
      {locationsFailed ? (
        <LoadError error={locationsError} fallback={tx('Could not load locations')} />
      ) : locationsLoading ? (
        <Skeleton className="h-32 w-full" />
      ) : !loc ? (
        <p className="text-sm text-muted-foreground">{tx('No locations yet.')}</p>
      ) : (
        <Tabs defaultValue="overview">
          <TabsList className="flex-wrap">
            <TabsTrigger value="overview">{tx('Overview')}</TabsTrigger>
            <TabsTrigger value="bins">{tx('Bins')}</TabsTrigger>
            <TabsTrigger value="rules">{tx('Putaway rules')}</TabsTrigger>
            <TabsTrigger value="tasks">{tx('Tasks')}</TabsTrigger>
            <TabsTrigger value="picks">{tx('Pick orders')}</TabsTrigger>
            <TabsTrigger value="abc">{tx('ABC cycle counts')}</TabsTrigger>
          </TabsList>
          <TabsContent value="overview"><OverviewTab loc={loc} /></TabsContent>
          <TabsContent value="bins"><BinsTab loc={loc} /></TabsContent>
          <TabsContent value="rules"><RulesTab loc={loc} /></TabsContent>
          <TabsContent value="tasks"><TasksTab loc={loc} /></TabsContent>
          <TabsContent value="picks"><PicksTab loc={loc} /></TabsContent>
          <TabsContent value="abc"><AbcTab loc={loc} /></TabsContent>
        </Tabs>
      )}
    </div>
  );
}

function OverviewTab({ loc }: { loc: string }) {
  const can = useAuthStore((s) => s.hasPermission);
  const { data, isLoading, isError, error } = useWarehouseOverview(loc);
  const { run, pending } = useRun();
  const [steps, setSteps] = useState<string>('');
  if (isError) return <LoadError error={error} fallback={tx('Could not load the warehouse overview')} />;
  if (isLoading || !data) return <Skeleton className="h-32 w-full" />;
  return (
    <div className="space-y-4">
      <div className="grid gap-3 sm:grid-cols-4">
        <Stat label={tx('Bins')} value={String(data.bins)} />
        <Stat label={tx('Open tasks')} value={String(data.openTasks)} />
        <Stat label={tx('Open pick orders')} value={String(data.openPickOrders)} />
        <Stat label={tx('Waiting for putaway')} value={q(data.unbinnedQty)} />
      </div>
      <div className="flex flex-wrap items-end gap-2">
        {can(PERMISSIONS.warehouse.operate) && (
          <Button disabled={pending} onClick={() => run('post', '/warehouse/putaway/generate', { locationId: loc }, tx('Putaway tasks created'))}>
            {tx('Generate putaway')}
          </Button>
        )}
        {can(PERMISSIONS.warehouse.manage) && (
          <>
            <select className={SELECT} value={steps || String(data.settings.outboundSteps)} onChange={(e) => setSteps(e.target.value)} aria-label={tx('Outbound steps')}>
              <option value="1">{tx('1 step: pick and ship')}</option>
              <option value="2">{tx('2 steps: pick, then ship')}</option>
              <option value="3">{tx('3 steps: pick, pack, ship')}</option>
            </select>
            <Button variant="outline" disabled={pending} onClick={() => run('put', `/warehouse/locations/${loc}/settings`, { outboundSteps: Number(steps || data.settings.outboundSteps) }, tx('Saved'))}>
              {tx('Save')}
            </Button>
            {(data.mismatches ?? 0) > 0 && (
              <Button variant="destructive" disabled={pending} title={tx('Take bin stock above the stock ledger out of the bins (no stock or GL posting)')} onClick={() => run('post', `/warehouse/locations/${loc}/reconcile`, {}, tx('Bins reconciled with the stock ledger'))}>
                {tx('Reconcile bins ({{count}})', { count: data.mismatches ?? 0 })}
              </Button>
            )}
          </>
        )}
      </div>
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>{tx('Product')}</TableHead>
            <TableHead className="text-right">{tx('On hand')}</TableHead>
            <TableHead className="text-right">{tx('In bins')}</TableHead>
            <TableHead className="text-right">{tx('Staged')}</TableHead>
            <TableHead className="text-right">{tx('Waiting for putaway')}</TableHead>
          </TableRow>
        </TableHeader>
        <TableBody>
          {data.products.map((p) => (
            <TableRow key={p.productId + p.variantKey}>
              <TableCell>
                {p.productName}
                {p.mismatch && <Badge variant="destructive" className="ml-2">{tx('Bins exceed stock by {{qty}}', { qty: q(p.excessBinnedQty ?? 0) })}</Badge>}
                {Number(p.awaitingShipQty ?? 0) > 0 && (
                  <Badge variant="outline" className="ml-2" title={tx('A posted document already took these goods out of stock; they leave the bins when their pick order is picked and shipped.')}>
                    {tx('{{qty}} issued, waiting to ship', { qty: q(p.awaitingShipQty) })}
                  </Badge>
                )}
              </TableCell>
              <TableCell className="text-right">{q(p.locationQty)}</TableCell>
              <TableCell className="text-right">{q(p.binnedQty)}</TableCell>
              <TableCell className="text-right">{q(p.stagedQty)}</TableCell>
              <TableCell className="text-right">{q(p.unbinnedQty)}</TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  );
}

function Stat({ label, value }: { label: string; value: string }) {
  return (
    <Card>
      <CardContent className="p-4">
        <div className="text-xs text-muted-foreground">{label}</div>
        <div className="text-xl font-semibold">{value}</div>
      </CardContent>
    </Card>
  );
}

function BinsTab({ loc }: { loc: string }) {
  const canManage = useAuthStore((s) => s.hasPermission)(PERMISSIONS.warehouse.manage);
  const { data, isLoading, isError, error } = useWarehouseBins(loc);
  const { run, pending } = useRun();
  const [code, setCode] = useState('');
  const [kind, setKind] = useState('bin');
  const [parentId, setParentId] = useState('');
  const [maxQty, setMaxQty] = useState('');
  const [editing, setEditing] = useState<WarehouseBin | null>(null);
  const [adjusting, setAdjusting] = useState<WarehouseBin | null>(null);
  const parents = (data ?? []).filter((b) => b.kind !== 'bin');
  return (
    <div className="space-y-3">
      {canManage && (
        <form
          className="flex flex-wrap items-end gap-2"
          onSubmit={async (e) => {
            e.preventDefault();
            const ok = await run('post', '/warehouse/bins', {
              locationId: loc, code, kind, parentId: parentId || undefined, maxQty: maxQty ? Number(maxQty) : undefined,
            }, tx('Saved'));
            if (ok) setCode('');
          }}
        >
          <div className="space-y-1">
            <Label htmlFor="bin-code">{tx('Code')}</Label>
            <Input id="bin-code" value={code} onChange={(e) => setCode(e.target.value)} placeholder="A-01-02" />
          </div>
          <div className="space-y-1">
            <Label htmlFor="bin-kind">{tx('Kind')}</Label>
            <select id="bin-kind" className={SELECT} value={kind} onChange={(e) => setKind(e.target.value)}>
              <option value="zone">{tx('Zone')}</option>
              <option value="aisle">{tx('Aisle')}</option>
              <option value="rack">{tx('Rack')}</option>
              <option value="bin">{tx('Bin')}</option>
            </select>
          </div>
          <div className="space-y-1">
            <Label htmlFor="bin-parent">{tx('Inside')}</Label>
            <select id="bin-parent" className={SELECT} value={parentId} onChange={(e) => setParentId(e.target.value)}>
              <option value="">—</option>
              {parents.map((p) => <option key={p.id} value={p.id}>{p.path}</option>)}
            </select>
          </div>
          <div className="space-y-1">
            <Label htmlFor="bin-max">{tx('Capacity')}</Label>
            <Input id="bin-max" type="number" value={maxQty} onChange={(e) => setMaxQty(e.target.value)} className="w-28" />
          </div>
          <Button type="submit" disabled={!code || pending}>{tx('Add')}</Button>
        </form>
      )}
      {isError ? <LoadError error={error} fallback={tx('Could not load bins')} /> : isLoading ? <Skeleton className="h-24 w-full" /> : !data?.length ? (
        <p className="text-sm text-muted-foreground">{tx('No bins yet.')}</p>
      ) : (
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>{tx('Code')}</TableHead>
              <TableHead>{tx('Kind')}</TableHead>
              <TableHead className="text-right">{tx('Quantity')}</TableHead>
              <TableHead className="text-right">{tx('Capacity')}</TableHead>
              <TableHead>{tx('Status')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {data.map((b) => (
              <TableRow key={b.id}>
                <TableCell className="font-mono" style={{ paddingLeft: `${0.75 + b.depth * 1.25}rem` }}>{b.code}</TableCell>
                <TableCell>{b.kind}</TableCell>
                <TableCell className="text-right">{q(b.quantity)}</TableCell>
                <TableCell className="text-right">{q(b.maxQty)}</TableCell>
                <TableCell>
                  <Badge variant={b.isActive ? 'default' : 'secondary'}>{b.isActive ? tx('Active') : tx('Inactive')}</Badge>
                  {canManage && (
                    <>
                      <Button size="sm" variant="ghost" disabled={pending} onClick={() => setEditing(b)}>{tx('Edit')}</Button>
                      {b.kind === 'bin' && (
                        <Button size="sm" variant="ghost" disabled={pending} onClick={() => setAdjusting(b)}>{tx('Correct contents')}</Button>
                      )}
                      <Button size="sm" variant="ghost" disabled={pending} onClick={() => run('delete', `/warehouse/bins/${b.id}`, undefined, tx('Saved'))}>
                        {tx('Remove')}
                      </Button>
                    </>
                  )}
                </TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      )}
      {editing && <EditBin bin={editing} parents={parents} onClose={() => setEditing(null)} />}
      {adjusting && <AdjustBin loc={loc} bin={adjusting} onClose={() => setAdjusting(null)} />}
    </div>
  );
}

function EditBin({ bin, parents, onClose }: { bin: WarehouseBin; parents: WarehouseBin[]; onClose: () => void }) {
  const { run, pending } = useRun();
  const [code, setCode] = useState(bin.code);
  const [name, setName] = useState(bin.name ?? '');
  const [parentId, setParentId] = useState(bin.parentId ?? '');
  const [usage, setUsage] = useState(bin.usage);
  const [sequence, setSequence] = useState(String(bin.pickSequence));
  const [maxQty, setMaxQty] = useState(bin.maxQty === null ? '' : String(Number(bin.maxQty)));
  const [mixed, setMixed] = useState(bin.mixedProducts);
  const [active, setActive] = useState(bin.isActive);
  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent>
        <DialogHeader><DialogTitle>{tx('Edit {{code}}', { code: bin.code })}</DialogTitle></DialogHeader>
        <div className="grid grid-cols-2 gap-3">
          <div className="space-y-1">
            <Label htmlFor="eb-code">{tx('Code')}</Label>
            <Input id="eb-code" maxLength={40} value={code} onChange={(e) => setCode(e.target.value)} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="eb-name">{tx('Name')}</Label>
            <Input id="eb-name" value={name} onChange={(e) => setName(e.target.value)} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="eb-parent">{tx('Inside')}</Label>
            <select id="eb-parent" className={`${SELECT} w-full`} value={parentId} onChange={(e) => setParentId(e.target.value)}>
              <option value="">—</option>
              {parents.filter((p) => p.id !== bin.id).map((p) => <option key={p.id} value={p.id}>{p.path}</option>)}
            </select>
          </div>
          <div className="space-y-1">
            <Label htmlFor="eb-usage">{tx('Use')}</Label>
            <select id="eb-usage" className={`${SELECT} w-full`} value={usage} onChange={(e) => setUsage(e.target.value as WarehouseBin['usage'])}>
              <option value="storage">{tx('Storage')}</option>
              <option value="receiving">{tx('Receiving')}</option>
              <option value="output">{tx('Output')}</option>
              <option value="quarantine">{tx('Quarantine')}</option>
            </select>
          </div>
          <div className="space-y-1">
            <Label htmlFor="eb-seq">{tx('Picking order')}</Label>
            <Input id="eb-seq" type="number" step={1} value={sequence} onChange={(e) => setSequence(e.target.value)} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="eb-max">{tx('Capacity')}</Label>
            <Input id="eb-max" type="number" min={0} step="any" value={maxQty} onChange={(e) => setMaxQty(e.target.value)} />
            {bin.maxQty !== null && !maxQty.trim() && (
              <p className="text-xs text-destructive">{tx('A capacity can be changed but not removed.')}</p>
            )}
          </div>
          <label className="flex items-center gap-2 text-sm">
            <input type="checkbox" checked={mixed} onChange={(e) => setMixed(e.target.checked)} />{tx('May hold several products')}
          </label>
          <label className="flex items-center gap-2 text-sm">
            <input type="checkbox" checked={active} onChange={(e) => setActive(e.target.checked)} />{tx('Active')}
          </label>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Close')}</Button>
          <Button disabled={pending || !code.trim() || (bin.maxQty !== null && !maxQty.trim())} onClick={async () => {
            const ok = await run('patch', `/warehouse/bins/${bin.id}`, {
              code: code.trim(), name: name.trim(), usage, mixedProducts: mixed, isActive: active,
              parentId, // '' takes the bin out of its zone
              ...(sequence.trim() ? { pickSequence: Number(sequence) } : {}),
              ...(maxQty.trim() ? { maxQty: Number(maxQty) } : {}),
            }, tx('Saved'));
            if (ok) onClose();
          }}>{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

const binStockLabel = (s: BinStock) => [s.productName, s.variantName, s.batchNumber && tx('lot {{lot}}', { lot: s.batchNumber })].filter(Boolean).join(' · ');

/** Corrects what the system says a bin holds. It moves nothing in the stock ledger. */
function AdjustBin({ loc, bin, onClose }: { loc: string; bin: WarehouseBin; onClose: () => void }) {
  const { run, pending } = useRun();
  const { data: held, isLoading, isError, error } = useBinStock(loc, bin.id);
  const [row, setRow] = useState('');
  const [productId, setProductId] = useState('');
  const [variantId, setVariantId] = useState<string | null>(null);
  const [newQty, setNewQty] = useState('');
  const [reason, setReason] = useState('');
  const needsVariant = useNeedsVariant(row === 'new' ? productId : '', variantId);
  const picked = held?.find((h) => h.id === row);
  const target = picked
    ? { productId: picked.productId, variantId: picked.variantKey || undefined, batchId: picked.batchKey || undefined }
    : row === 'new' && productId && !needsVariant ? { productId, variantId: variantId ?? undefined } : null;
  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent>
        <DialogHeader><DialogTitle>{tx('Correct the contents of {{code}}', { code: bin.code })}</DialogTitle></DialogHeader>
        <p className="text-sm text-muted-foreground">{tx('Only the bin record changes. The stock quantity and its value stay as they are.')}</p>
        {isError && <LoadError error={error} fallback={tx('Could not load the bin contents')} />}
        {isLoading ? <Skeleton className="h-16 w-full" /> : (
          <div className="grid gap-3">
            <div className="space-y-1">
              <Label htmlFor="ab-row">{tx('Product')}</Label>
              <select id="ab-row" className={`${SELECT} w-full`} value={row} onChange={(e) => {
                setRow(e.target.value);
                const h = held?.find((x) => x.id === e.target.value);
                setNewQty(h ? String(Number(h.quantity)) : '');
              }}>
                <option value="">{tx('Choose…')}</option>
                {(held ?? []).map((h) => <option key={h.id} value={h.id}>{binStockLabel(h)} — {q(h.quantity)}</option>)}
                <option value="new">{tx('Another product…')}</option>
              </select>
            </div>
            {row === 'new' && (
              <div>
                <ProductPicker value={productId} onChange={(v) => { setProductId(v); setVariantId(null); }} />
                <VariantSelect productId={productId || null} value={variantId} onChange={setVariantId} />
              </div>
            )}
            <div className="space-y-1">
              <Label htmlFor="ab-qty">{tx('Quantity really in the bin')}</Label>
              <Input id="ab-qty" type="number" min={0} step="any" value={newQty} onChange={(e) => setNewQty(e.target.value)} />
            </div>
            <div className="space-y-1">
              <Label htmlFor="ab-reason">{tx('Reason')}</Label>
              <Input id="ab-reason" maxLength={1000} value={reason} onChange={(e) => setReason(e.target.value)} />
            </div>
          </div>
        )}
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Close')}</Button>
          <Button disabled={pending || !target || newQty.trim() === '' || !(Number(newQty) >= 0) || !reason.trim()} onClick={async () => {
            const ok = await run('post', `/warehouse/bins/${bin.id}/adjust`, { ...target, newQty: Number(newQty), reason: reason.trim() }, tx('Saved'));
            if (ok) onClose();
          }}>{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** A product with variants was picked without naming one. */
function useNeedsVariant(productId: string, variantId: string | null | undefined): boolean {
  const { data } = useProductVariantOptions(productId || undefined);
  return !!productId && !!data?.length && !variantId;
}

/** `clearLabel`: the choice may stay empty (a rule for any product). */
function ProductPicker({ value, onChange, clearLabel }: { value: string; onChange: (v: string) => void; clearLabel?: string }) {
  const products = useProductSearch<{ id: string; code: string; name: string }>();
  return (
    <SearchableSelect className="w-64" contentClassName={PRODUCT_PICKER_PANEL} wrap value={value} onValueChange={onChange}
      options={products.options} onQueryChange={products.onQueryChange} loading={products.loading} footer={products.footer}
      selectedLabel={products.labelOf(value)} clearLabel={clearLabel} placeholder={clearLabel ?? tx('Select product…')}
      searchPlaceholder={tx('Search by code or name…')} emptyText={tx('No products match')} />
  );
}

function RulesTab({ loc }: { loc: string }) {
  const canManage = useAuthStore((s) => s.hasPermission)(PERMISSIONS.warehouse.manage);
  const { data: rules, isError: rulesFailed, error: rulesError } = usePutawayRules(loc);
  const { data: bins } = useWarehouseBins(loc);
  const { run, pending } = useRun();
  const [productId, setProductId] = useState('');
  const [target, setTarget] = useState('');
  const targets = (bins ?? []).filter((b) => b.isActive);
  return (
    <div className="space-y-3">
      {canManage && (
        <div className="flex flex-wrap items-end gap-2">
          <div className="space-y-1">
            <Label>{tx('Product (empty = any)')}</Label>
            <ProductPicker value={productId} onChange={setProductId} clearLabel={tx('Any product')} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="rule-target">{tx('Put into')}</Label>
            <select id="rule-target" className={SELECT} value={target} onChange={(e) => setTarget(e.target.value)}>
              <option value="">—</option>
              {targets.map((b) => <option key={b.id} value={b.id}>{b.path}</option>)}
            </select>
          </div>
          <Button
            disabled={!target || pending}
            onClick={() => {
              const bin = targets.find((b) => b.id === target);
              run('post', '/warehouse/putaway-rules', {
                locationId: loc,
                productId: productId || undefined,
                ...(bin?.kind === 'bin' ? { targetBinId: target } : { targetZoneId: target }),
              }, tx('Saved'));
            }}
          >
            {tx('Add')}
          </Button>
        </div>
      )}
      {rulesFailed && <LoadError error={rulesError} fallback={tx('Could not load putaway rules')} />}
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead>{tx('Applies to')}</TableHead>
            <TableHead>{tx('Put into')}</TableHead>
            <TableHead>{tx('Priority')}</TableHead>
            <TableHead />
          </TableRow>
        </TableHeader>
        <TableBody>
          {(rules ?? []).map((r) => (
            <TableRow key={r.id}>
              <TableCell>{r.productName ?? r.categoryName ?? tx('Any product')}</TableCell>
              <TableCell className="font-mono">{r.targetBinCode ?? r.targetZoneCode}</TableCell>
              <TableCell>{r.priority}</TableCell>
              <TableCell>
                {canManage && (
                  <Button size="sm" variant="ghost" disabled={pending} onClick={() => run('delete', `/warehouse/putaway-rules/${r.id}`, undefined, tx('Saved'))}>
                    {tx('Remove')}
                  </Button>
                )}
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </div>
  );
}

function TasksTab({ loc }: { loc: string }) {
  const canOperate = useAuthStore((s) => s.hasPermission)(PERMISSIONS.warehouse.operate);
  const [status, setStatus] = useState('open');
  const { data, isLoading, isError, error } = useWarehouseTasks(loc, status);
  const { run, pending } = useRun();
  const [moving, setMoving] = useState(false);
  const [finishing, setFinishing] = useState<WarehouseTask | null>(null);
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap gap-2">
        <select className={SELECT} value={status} onChange={(e) => setStatus(e.target.value)} aria-label={tx('Status')}>
          <option value="open">{tx('Open')}</option>
          <option value="done">{tx('Done')}</option>
          <option value="cancelled">{tx('Cancelled')}</option>
        </select>
        {canOperate && <Button variant="outline" onClick={() => setMoving(true)}>{tx('Move between bins')}</Button>}
      </div>
      {moving && <MoveBins loc={loc} onClose={() => setMoving(false)} />}
      {finishing && <FinishTask loc={loc} task={finishing} onClose={() => setFinishing(null)} />}
      {isError ? <LoadError error={error} fallback={tx('Could not load tasks')} /> : isLoading ? <Skeleton className="h-24 w-full" /> : !data?.length ? (
        <p className="text-sm text-muted-foreground">{tx('No tasks.')}</p>
      ) : (
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>{tx('Task')}</TableHead>
              <TableHead>{tx('Type')}</TableHead>
              <TableHead>{tx('Product')}</TableHead>
              <TableHead className="text-right">{tx('Quantity')}</TableHead>
              <TableHead>{tx('From')}</TableHead>
              <TableHead>{tx('To')}</TableHead>
              <TableHead />
            </TableRow>
          </TableHeader>
          <TableBody>
            {data.map((t) => (
              <TableRow key={t.id}>
                <TableCell className="font-mono">{t.code}{t.pickOrderCode ? ` · ${t.pickOrderCode}` : ''}</TableCell>
                <TableCell>{t.type}</TableCell>
                <TableCell>{t.productName}</TableCell>
                <TableCell className="text-right">{q(t.doneQty ?? t.quantity)}</TableCell>
                <TableCell className="font-mono">{t.fromBinCode ?? '—'}</TableCell>
                <TableCell className="font-mono">{t.toBinCode ?? '—'}</TableCell>
                <TableCell className="whitespace-nowrap">
                  {canOperate && t.status === 'open' && (
                    <>
                      <Button size="sm" disabled={pending} onClick={() => run('post', `/warehouse/tasks/${t.id}/complete`, {}, tx('Done'))}>
                        {tx('Done')}
                      </Button>
                      <Button size="sm" variant="outline" disabled={pending} onClick={() => setFinishing(t)}>{tx('Other quantity or bin')}</Button>
                      <Button size="sm" variant="ghost" disabled={pending} onClick={() => run('post', `/warehouse/tasks/${t.id}/cancel`)}>
                        {tx('Cancel')}
                      </Button>
                    </>
                  )}
                </TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      )}
    </div>
  );
}

/** A manual move of stock from one bin to another: a task for the floor. */
function MoveBins({ loc, onClose }: { loc: string; onClose: () => void }) {
  const { run, pending } = useRun();
  const { data: held, isLoading, isError, error } = useBinStock(loc);
  const { data: bins } = useWarehouseBins(loc);
  const [row, setRow] = useState('');
  const [toBinId, setToBinId] = useState('');
  const [quantity, setQuantity] = useState('');
  const from = held?.find((h) => h.id === row);
  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent>
        <DialogHeader><DialogTitle>{tx('Move between bins')}</DialogTitle></DialogHeader>
        {isError && <LoadError error={error} fallback={tx('Could not load the bin contents')} />}
        <div className="grid gap-3">
          <div className="space-y-1">
            <Label>{tx('Take from')}</Label>
            <SearchableSelect value={row} loading={isLoading} wrap
              options={(held ?? []).filter((h) => Number(h.quantity) > 0).map((h) => ({ value: h.id, label: binStockLabel(h), code: h.binCode, hint: q(h.quantity) }))}
              onValueChange={(v) => {
                setRow(v);
                setQuantity(String(Number(held?.find((h) => h.id === v)?.quantity ?? 0)));
              }}
              placeholder={tx('Bin and product…')} searchPlaceholder={tx('Search by bin or product…')} emptyText={tx('No bin holds stock.')} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="mv-to">{tx('Put into')}</Label>
            <BinSelect id="mv-to" bins={bins} value={toBinId} onChange={setToBinId} except={from?.binId} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="mv-qty">{tx('Quantity')}</Label>
            <Input id="mv-qty" type="number" min={0} step="any" value={quantity} onChange={(e) => setQuantity(e.target.value)} />
          </div>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Close')}</Button>
          <Button disabled={pending || !from || !toBinId || !(Number(quantity) > 0)} onClick={async () => {
            const ok = await run('post', '/warehouse/tasks', {
              locationId: loc, type: 'move', productId: from!.productId, variantId: from!.variantKey || undefined,
              batchId: from!.batchKey || undefined, quantity: Number(quantity), fromBinId: from!.binId, toBinId,
            }, tx('Move task created'));
            if (ok) onClose();
          }}>{tx('Create task')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function BinSelect({ id, bins, value, onChange, except }: {
  id: string; bins?: WarehouseBin[]; value: string; onChange: (v: string) => void; except?: string;
}) {
  return (
    <select id={id} className={`${SELECT} w-full`} value={value} onChange={(e) => onChange(e.target.value)}>
      <option value="">{tx('Choose…')}</option>
      {(bins ?? []).filter((b) => b.kind === 'bin' && b.isActive && b.id !== except).map((b) => <option key={b.id} value={b.id}>{b.path}</option>)}
    </select>
  );
}

/** Finishes a task with less than planned, or into another bin. */
function FinishTask({ loc, task, onClose }: { loc: string; task: WarehouseTask; onClose: () => void }) {
  const { run, pending } = useRun();
  const { data: bins } = useWarehouseBins(loc);
  const [quantity, setQuantity] = useState(String(Number(task.quantity)));
  const [toBinId, setToBinId] = useState('');
  const valid = quantity.trim() !== '' && Number(quantity) >= 0 && Number(quantity) <= Number(task.quantity);
  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent>
        <DialogHeader><DialogTitle>{tx('Finish {{code}}', { code: task.code })}</DialogTitle></DialogHeader>
        <div className="grid gap-3">
          <div className="space-y-1">
            <Label htmlFor="ft-qty">{tx('Quantity done (planned {{qty}})', { qty: q(task.quantity) })}</Label>
            <Input id="ft-qty" type="number" min={0} max={Number(task.quantity)} step="any" value={quantity} onChange={(e) => setQuantity(e.target.value)} />
            {Number(quantity) < Number(task.quantity) && (
              <p className="text-xs text-amber-700">{tx('The task closes with this quantity; the rest needs a new task.')}</p>
            )}
          </div>
          {task.type !== 'pick' && (
            <div className="space-y-1">
              <Label htmlFor="ft-bin">{tx('Put into (empty = {{bin}})', { bin: task.toBinCode ?? '—' })}</Label>
              <BinSelect id="ft-bin" bins={bins} value={toBinId} onChange={setToBinId} />
            </div>
          )}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Close')}</Button>
          <Button disabled={pending || !valid} onClick={async () => {
            const ok = await run('post', `/warehouse/tasks/${task.id}/complete`, {
              quantity: Number(quantity), ...(toBinId ? { toBinId } : {}),
            }, tx('Done'));
            if (ok) onClose();
          }}>{tx('Done')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** Cancels a pick order; what was already picked goes back into the chosen bin. */
function CancelPick({ loc, order, onClose }: { loc: string; order: PickOrder; onClose: () => void }) {
  const { run, pending } = useRun();
  const { data: bins } = useWarehouseBins(loc);
  const [binId, setBinId] = useState('');
  const picked = Number(order.pickedQty ?? 0) > 0;
  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent>
        <DialogHeader><DialogTitle>{tx('Cancel {{code}}?', { code: order.code })}</DialogTitle></DialogHeader>
        <p className="text-sm text-muted-foreground">{tx('Its open pick tasks are cancelled. Stock quantities do not change.')}</p>
        {picked && (
          <div className="space-y-1">
            <Label htmlFor="cp-bin">{tx('Put the {{qty}} already picked back into', { qty: q(order.pickedQty) })}</Label>
            <BinSelect id="cp-bin" bins={bins} value={binId} onChange={setBinId} />
          </div>
        )}
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Back')}</Button>
          <Button variant="destructive" disabled={pending || (picked && !binId)} onClick={async () => {
            const ok = await run('post', `/warehouse/pick-orders/${order.id}/cancel`, binId ? { returnBinId: binId } : {},
              tx('{{code}} cancelled', { code: order.code }));
            if (ok) onClose();
          }}>{tx('Cancel pick order')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

interface PickDraft { uid: number; productId: string; variantId: string | null; quantity: string }
let pickSeq = 0;
const blankPick = (): PickDraft => ({ uid: ++pickSeq, productId: '', variantId: null, quantity: '' });

function PickLineRow({ line, removable, onChange, onRemove }: {
  line: PickDraft; removable: boolean; onChange: (patch: Partial<PickDraft>) => void; onRemove: () => void;
}) {
  return (
    <div className="flex flex-wrap items-start gap-2">
      <div className="w-64">
        <ProductPicker value={line.productId} onChange={(productId) => onChange({ productId, variantId: null })} />
        <VariantSelect productId={line.productId || null} value={line.variantId} onChange={(variantId) => onChange({ variantId })} />
      </div>
      <Input type="number" min={0} step="any" aria-label={tx('Quantity')} placeholder={tx('Quantity')} className="w-28"
        value={line.quantity} onChange={(e) => onChange({ quantity: e.target.value })} />
      {removable && (
        <Button size="icon" variant="ghost" aria-label={tx('Remove line')} onClick={onRemove}><X className="h-4 w-4" /></Button>
      )}
    </div>
  );
}

function PicksTab({ loc }: { loc: string }) {
  const canOperate = useAuthStore((s) => s.hasPermission)(PERMISSIONS.warehouse.operate);
  const { data, isError: picksFailed, error: picksError } = usePickOrders(loc);
  const { data: waves } = useWaves(loc);
  const { run, pending } = useRun();
  const qc = useQueryClient();
  const [lines, setLines] = useState<PickDraft[]>(() => [blankPick()]);
  const filled = lines.filter((l) => l.productId);
  const [cancelling, setCancelling] = useState<PickOrder | null>(null);
  const [ref, setRef] = useState('');
  // Blocker fix B3: the purpose is an explicit choice. A manual pick takes the stock out when it ships; a pick for a
  // document leaves that to the document, so choosing "manual" for a sale would take the goods out twice.
  const [purpose, setPurpose] = useState('');
  const [selected, setSelected] = useState<string[]>([]);
  const [open, setOpen] = useState<string>();
  const sourced = !!purpose && purpose !== 'manual';
  return (
    <div className="space-y-4">
      {canOperate && (
        <div className="space-y-2">
          <div className="space-y-2">
            <Label>{tx('Products to pick')}</Label>
            {lines.map((l) => (
              <PickLineRow key={l.uid} line={l} removable={lines.length > 1}
                onChange={(patch) => setLines((cur) => cur.map((x) => (x.uid === l.uid ? { ...x, ...patch } : x)))}
                onRemove={() => setLines((cur) => cur.filter((x) => x.uid !== l.uid))} />
            ))}
            <Button size="sm" variant="outline" onClick={() => setLines((cur) => [...cur, blankPick()])}>
              <Plus className="mr-1 h-3 w-3" />{tx('Add Item')}
            </Button>
          </div>
          <div className="flex flex-wrap items-end gap-2">
            <div className="space-y-1">
              <Label htmlFor="pk-purpose">{tx('Picking for')}</Label>
              <select id="pk-purpose" className={SELECT} value={purpose} onChange={(e) => setPurpose(e.target.value)}>
                <option value="">{tx('Choose…')}</option>
                <option value="sales_order">{tx('Sales order')}</option>
                <option value="delivery_order">{tx('Delivery order')}</option>
                <option value="stock_out">{tx('Stock-out')}</option>
                <option value="transfer">{tx('Transfer')}</option>
                <option value="manual">{tx('Manual issue (no document)')}</option>
              </select>
            </div>
            <div className="space-y-1">
              <Label htmlFor="pk-ref">{sourced ? tx('Document number') : tx('Reference')}</Label>
              <Input id="pk-ref" value={ref} onChange={(e) => setRef(e.target.value)} className="w-32" />
            </div>
            <Button
              disabled={!filled.length || filled.some((l) => !(Number(l.quantity) > 0)) || !purpose || (sourced && !ref.trim()) || pending}
              onClick={async () => {
                for (const l of filled.filter((x) => !x.variantId)) {
                  if ((await fetchVariantOptions(qc, l.productId).catch(() => [])).length) {
                    notify.error(tx('Choose a variant on every line of a product with variants.'));
                    return;
                  }
                }
                const ok = await run('post', '/warehouse/pick-orders', {
                  locationId: loc, sourceType: purpose, sourceRef: ref.trim() || undefined,
                  lines: filled.map((l) => ({ productId: l.productId, variantId: l.variantId ?? undefined, quantity: Number(l.quantity) })),
                }, tx('Pick order created'));
                if (ok) { setLines([blankPick()]); setRef(''); }
              }}
            >
              {tx('New pick order')}
            </Button>
            <Button
              variant="outline"
              disabled={!selected.length || pending}
              onClick={async () => {
                const ok = await run('post', '/warehouse/waves', { locationId: loc, pickOrderIds: selected }, tx('Wave created'));
                if (ok) setSelected([]);
              }}
            >
              {tx('Group into wave')} ({selected.length})
            </Button>
          </div>
          {purpose === 'manual' && (
            <p className="text-xs text-amber-700 dark:text-amber-400">
              {tx('Shipping a manual pick takes the stock out of inventory. Use it only when no sales order, delivery, stock-out or transfer will take out the same goods.')}
              {' '}
              {tx('Someone other than its creator, who may approve stock-outs, ships it, through the stock-out approval workflow when one applies.')}
            </p>
          )}
          {sourced && (
            <p className="text-xs text-muted-foreground">
              {tx('The document takes the stock out when it is posted; shipping this pick only records the shipment.')}
              {' '}
              {tx('Post the document before shipping: the pick order ships only once the document has taken the goods out.')}
            </p>
          )}
        </div>
      )}
      {picksFailed && <LoadError error={picksError} fallback={tx('Could not load pick orders')} />}
      <Table>
        <TableHeader>
          <TableRow>
            <TableHead />
            <TableHead>{tx('Pick order')}</TableHead>
            <TableHead>{tx('Reference')}</TableHead>
            <TableHead>{tx('Steps')}</TableHead>
            <TableHead>{tx('Status')}</TableHead>
            <TableHead className="text-right">{tx('Picked')}</TableHead>
            <TableHead>{tx('Wave')}</TableHead>
            <TableHead />
          </TableRow>
        </TableHeader>
        <TableBody>
          {(data ?? []).map((o) => (
            <TableRow key={o.id} className={open === o.id ? 'bg-muted' : ''}>
              <TableCell>
                {o.status === 'draft' && !o.waveId && (
                  <input
                    type="checkbox"
                    aria-label={o.code}
                    checked={selected.includes(o.id)}
                    onChange={(e) => setSelected((s) => (e.target.checked ? [...s, o.id] : s.filter((x) => x !== o.id)))}
                  />
                )}
              </TableCell>
              <TableCell className="cursor-pointer font-mono" onClick={() => setOpen(o.id)}>{o.code}</TableCell>
              <TableCell>{o.sourceRef ?? '—'}</TableCell>
              <TableCell>{o.steps}</TableCell>
              <TableCell><Badge variant="outline">{o.status}</Badge></TableCell>
              <TableCell className="text-right">{q(o.pickedQty)} / {q(o.totalQty)}</TableCell>
              <TableCell className="font-mono">{o.waveCode ?? '—'}</TableCell>
              <TableCell className="whitespace-nowrap">
                {canOperate && o.status === 'draft' && !o.waveId && (
                  <Button size="sm" disabled={pending} onClick={() => run('post', `/warehouse/pick-orders/${o.id}/release`, null, tx('Released'))}>
                    {tx('Release')}
                  </Button>
                )}
                {canOperate && o.steps === 3 && (o.status === 'picked' || o.status === 'picking') && (
                  <Button size="sm" disabled={pending} onClick={() => run('post', `/warehouse/pick-orders/${o.id}/pack`, {}, tx('Packed'))}>
                    {tx('Pack')}
                  </Button>
                )}
                {canOperate && ((o.steps < 3 && o.status === 'picked') || o.status === 'packed') && (
                  <Button size="sm" disabled={pending} onClick={() => run('post', `/warehouse/pick-orders/${o.id}/ship`, {}, tx('Shipped'))}>
                    {tx('Ship')}
                  </Button>
                )}
                {canOperate && !['shipped', 'cancelled'].includes(o.status) && (
                  <Button size="sm" variant="ghost" disabled={pending} onClick={() => setCancelling(o)}>{tx('Cancel')}</Button>
                )}
              </TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
      {cancelling && <CancelPick loc={loc} order={cancelling} onClose={() => setCancelling(null)} />}
      {open && <PickOrderDetail id={open} />}
      {!!waves?.length && (
        <Card>
          <CardHeader><CardTitle className="text-base">{tx('Waves')}</CardTitle></CardHeader>
          <CardContent>
            <Table>
              <TableBody>
                {waves.map((w) => (
                  <TableRow key={w.id}>
                    <TableCell className="font-mono">{w.code}</TableCell>
                    <TableCell><Badge variant="outline">{w.status}</Badge></TableCell>
                    <TableCell>{w.orderCount ?? 0} {tx('pick orders')}</TableCell>
                    <TableCell>
                      {canOperate && w.status === 'open' && (
                        <Button size="sm" disabled={pending} onClick={() => run('post', `/warehouse/waves/${w.id}/release`, null, tx('Released'))}>
                          {tx('Release')}
                        </Button>
                      )}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </CardContent>
        </Card>
      )}
    </div>
  );
}

function PickOrderDetail({ id }: { id: string }) {
  const { data, isError, error } = usePickOrder(id);
  if (isError) return <LoadError error={error} fallback={tx('Could not load the pick order')} />;
  if (!data) return <Skeleton className="h-20 w-full" />;
  return (
    <Card>
      <CardHeader><CardTitle className="text-base">{data.code}</CardTitle></CardHeader>
      <CardContent className="space-y-3">
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>{tx('Product')}</TableHead>
              <TableHead className="text-right">{tx('Quantity')}</TableHead>
              <TableHead className="text-right">{tx('Picked')}</TableHead>
              <TableHead className="text-right">{tx('Packed')}</TableHead>
              <TableHead className="text-right">{tx('Shipped')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {(data.lines ?? []).map((l) => (
              <TableRow key={l.id}>
                <TableCell>{l.productName}</TableCell>
                <TableCell className="text-right">{q(l.quantity)}</TableCell>
                <TableCell className="text-right">{q(l.pickedQty)}</TableCell>
                <TableCell className="text-right">{q(l.packedQty)}</TableCell>
                <TableCell className="text-right">{q(l.shippedQty)}</TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
        {!!data.packages?.length && (
          <p className="text-sm text-muted-foreground">
            {tx('Packages')}: {data.packages.map((p) => p.code).join(', ')}
          </p>
        )}
        <GatePassPanel sourceType="pick_order" sourceId={data.id} />
      </CardContent>
    </Card>
  );
}

function AbcTab({ loc }: { loc: string }) {
  const can = useAuthStore((s) => s.hasPermission);
  const { data, isLoading, isError, error } = useAbc(loc);
  const { run, pending } = useRun();
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        {can(PERMISSIONS.warehouse.manage) && (
          <Button variant="outline" disabled={pending} onClick={() => run('post', `/warehouse/locations/${loc}/abc/classify`, null, tx('Classified'))}>
            {tx('Classify by consumption')}
          </Button>
        )}
        {can(PERMISSIONS.warehouse.operate) && can(PERMISSIONS.inventoryCount.count) && (
          <Button disabled={pending || !data?.due} onClick={() => run('post', `/warehouse/locations/${loc}/cycle-counts`, {}, tx('Cycle count opened in Stock Count'))}>
            {tx('Open cycle count')} ({data?.due ?? 0})
          </Button>
        )}
      </div>
      {isError ? <LoadError error={error} fallback={tx('Could not load the ABC classes')} /> : isLoading ? <Skeleton className="h-24 w-full" /> : !data?.rows.length ? (
        <p className="text-sm text-muted-foreground">{tx('Not classified yet.')}</p>
      ) : (
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>{tx('Product')}</TableHead>
              <TableHead>{tx('Class')}</TableHead>
              <TableHead className="text-right">{tx('Consumption value')}</TableHead>
              <TableHead>{tx('Last counted')}</TableHead>
              <TableHead>{tx('Status')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {data.rows.map((r) => (
              <TableRow key={r.productId}>
                <TableCell>{r.productName}</TableCell>
                <TableCell><Badge>{r.abcClass}</Badge></TableCell>
                <TableCell className="text-right">{q(r.consumptionValue)}</TableCell>
                <TableCell>{r.lastCountedAt ? date(r.lastCountedAt) : '—'}</TableCell>
                <TableCell>
                  {r.scheduled ? tx('Scheduled') : r.due ? <Badge variant="destructive">{tx('Due')}</Badge> : tx('Up to date')}
                </TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      )}
    </div>
  );
}
