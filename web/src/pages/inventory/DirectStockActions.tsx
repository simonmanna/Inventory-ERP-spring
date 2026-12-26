import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Fragment, useMemo, useState } from 'react';
import { PackageMinus, PackagePlus, Plus, XCircle } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { useStaffOptions } from '@/features/inventory/staff-options';
import { locationOption, rememberLocation, useStockLocations } from '@/features/inventory/locations';
import { useProductSearch } from '@/features/products/product-search';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import { FormField, LineTable, StockDialog, useStockDefaults } from '@/features/inventory/stock-ui';
import { api } from '@/lib/api';
import { notifyApiError } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { formatMoney } from '@/lib/format';
import { notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { tx } from '@/lib/i18n/tx';
import { VariantSelect } from '@/features/products/variant-select';
import { parseSerials } from '@/features/inventory/count-serials';
import { SerialPicker } from '@/features/inventory/count-serials-field';

type InLine = { uid: string; productId: string; variantId?: string | null; name: string; quantity: number; unitCost: string; zeroCostReason?: string; batchNumber: string; expiryDate: string; serials: string };
type OutLine = { uid: string; productId: string; variantId?: string | null; name: string; quantity: number; distStrategy: string; batchNumber: string; serials: string[] };

let lineSeq = 0;
const lineId = () => `line-${++lineSeq}`;
/** A cost typed as 0 (not left blank): the backend needs a reason and the valuation-manage permission. */
const isZeroCost = (v: string) => v.trim() !== '' && Number(v) === 0;
/** Some, but not all, of a line's units are named. */
const serialsOff = (named: number, quantity: number) => named > 0 && named !== quantity;
const blankIn = (): InLine => ({ uid: lineId(), productId: '', name: '', quantity: 1, unitCost: '', batchNumber: '', expiryDate: '', serials: '' });
const blankOut = (): OutLine => ({ uid: lineId(), productId: '', name: '', quantity: 1, distStrategy: 'FEFO', batchNumber: '', serials: [] });

interface DirectStockActionsProps {
  /** Extra query keys to invalidate after a successful post (page-specific lists). */
  invalidateKeys?: string[];
}

/**
 * The "Direct Stock In" / "Direct Stock Out" buttons and their dialogs, shared
 * by every page that needs to move stock ad hoc (Stock Levels, Stock Ledger).
 * Owns its own queries, form state and posting — the host page only renders it.
 */
export function DirectStockActions({ invalidateKeys = [] }: DirectStockActionsProps) {
  // Both routes need `inventory:move`: without it the buttons are not offered at all.
  const has = useAuthStore((s) => s.hasPermission);
  const canMove = has(PERMISSIONS.inventory.move);
  const [inOpen, setInOpen] = useState(false);
  const [outOpen, setOutOpen] = useState(false);
  const dialogOpen = inOpen || outOpen;

  // Every location (the default page held only the 25 newest), loaded when a dialog opens.
  const locations = useStockLocations({ enabled: canMove && dialogOpen });
  const locationOptions = useMemo(() => (locations.openLocations ?? []).map(locationOption), [locations.openLocations]);

  const staffOptionsQuery = useStaffOptions();
  const staffOptions = staffOptionsQuery.data ?? [];

  // Searched on the server: loading one page of products left the rest unpickable.
  const products = useProductSearch<{ id: string; code: string; name: string; serialTracking?: boolean }>({ enabled: canMove && dialogOpen });
  const isSerial = (productId: string) => !!products.get(productId)?.serialTracking;
  const productPicker = {
    options: products.options,
    onQueryChange: products.onQueryChange,
    loading: products.loading,
    footer: products.footer,
    placeholder: tx('Select product…'),
    searchPlaceholder: tx('Search by code or name…'),
    emptyText: tx('No products match'),
    contentClassName: PRODUCT_PICKER_PANEL,
    wrap: true,
  };

  const qc = useQueryClient();

  const canReadSettings = has(PERMISSIONS.setting.read);
  const invSettings = useQuery<{ key: string; value: unknown }[]>({
    queryKey: ['settings-effective', 'inventory'],
    queryFn: async () => (await api.get('/settings/effective?group=inventory')).data,
    enabled: canMove && canReadSettings,
    staleTime: 60_000,
  });
  const settingOn = (key: string) => Boolean(invSettings.data?.find((s) => s.key === key)?.value);
  // Reading the settings needs `setting:read`, which most stock roles lack: say so instead of "no approval needed".
  const approvalUnknown = !canReadSettings || invSettings.isError;
  const inApprovalNeeded = settingOn('inventory.stockInApprovalNeeded');
  const outApprovalNeeded = settingOn('inventory.stockOutApprovalNeeded');

  /** Refresh every list a stock movement can change, plus the host page's own. */
  const invalidateAll = () => {
    for (const key of ['inventory-product-stock-levels', 'inventory-stats', 'inventory-ledger', 'inventory-serials', 'inventory-item-detail', ...invalidateKeys]) {
      qc.invalidateQueries({ queryKey: [key] });
    }
  };

  // — Direct Stock In state
  const [inLocId, setInLocId] = useState('');
  const [inNotes, setInNotes] = useState('');
  const [inResponsibleId, setInResponsibleId] = useState('');
  const [inApprovedId, setInApprovedId] = useState('');
  const [inLines, setInLines] = useState<InLine[]>(() => [blankIn()]);

  // Direct stock moves stock without a document: idempotentPost keeps one Idempotency-Key until the server gives a
  // final answer, so a retry after a lost answer (also one refused offline in between) never posts twice.
  const directIn = useMutation({
    mutationFn: async () => {
      const items = inLines
        .filter((l) => l.productId && l.quantity > 0)
        .map((l) => ({
          productId: l.productId,
          ...(l.variantId ? { variantId: l.variantId } : {}),
          quantity: l.quantity,
          ...(l.unitCost ? { unitCost: Number(l.unitCost) } : {}),
          // IPR D3: an explicit 0 cost needs a reason; a blank cost uses the current cost.
          ...(isZeroCost(l.unitCost) && l.zeroCostReason?.trim() ? { zeroCostReason: l.zeroCostReason.trim() } : {}),
          ...(l.batchNumber ? { batchNumber: l.batchNumber } : {}),
          ...(l.expiryDate ? { expiryDate: l.expiryDate } : {}),
          ...(isSerial(l.productId) && l.serials.trim() ? { serialNumbers: parseSerials(l.serials) } : {}),
        }));
      return idempotentPost('/inventory/direct-stock/in', {
        locationId: inLocId,
        responsibleById: inResponsibleId,
        approvedById: inApprovedId || undefined,
        items,
        notes: inNotes || undefined,
      });
    },
    onSuccess: (data: any) => {
      notify.success(tx('Stock in {{code}} completed', { code: data.code }));
      setInOpen(false);
      setInLocId('');
      setInNotes('');
      setInResponsibleId('');
      setInApprovedId('');
      setInLines([blankIn()]);
      invalidateAll();
    },
    onError: (e: unknown) => notifyApiError(e, tx('Stock in failed')),
  });

  // — Direct Stock Out state
  const [outLocId, setOutLocId] = useState('');
  const [outNotes, setOutNotes] = useState('');
  const [outResponsibleId, setOutResponsibleId] = useState('');
  const [outApprovedId, setOutApprovedId] = useState('');
  const [outLines, setOutLines] = useState<OutLine[]>(() => [blankOut()]);

  const directOut = useMutation({
    mutationFn: async () => {
      const items = outLines
        .filter((l) => l.productId && l.quantity > 0)
        .map((l) => ({
          productId: l.productId,
          ...(l.variantId ? { variantId: l.variantId } : {}),
          quantity: l.quantity,
          distStrategy: l.distStrategy,
          ...(l.batchNumber ? { batchNumber: l.batchNumber } : {}),
          ...(l.serials.length > 0 ? { serialNumbers: l.serials } : {}),
        }));
      return idempotentPost('/inventory/direct-stock/out', {
        locationId: outLocId,
        responsibleById: outResponsibleId,
        approvedById: outApprovedId || undefined,
        items,
        notes: outNotes || undefined,
      });
    },
    onSuccess: (data: any) => {
      notify.success(tx('Stock out {{code}} completed', { code: data.code }));
      setOutOpen(false);
      setOutLocId('');
      setOutNotes('');
      setOutResponsibleId('');
      setOutApprovedId('');
      setOutLines([blankOut()]);
      invalidateAll();
    },
    onError: (e: unknown) => notifyApiError(e, tx('Stock out failed')),
  });

  const updateIn = (uid: string, patch: Partial<InLine>) =>
    setInLines((cur) => cur.map((x) => (x.uid === uid ? { ...x, ...patch } : x)));
  const updateOut = (uid: string, patch: Partial<OutLine>) =>
    setOutLines((cur) => cur.map((x) => (x.uid === uid ? { ...x, ...patch } : x)));

  const pickInProduct = (uid: string, productId: string) => {
    const p = products.get(productId);
    if (p) updateIn(uid, { productId, variantId: null, name: p.name, serials: '' });
  };

  const pickOutProduct = (uid: string, productId: string) => {
    const p = products.get(productId);
    if (p) updateOut(uid, { productId, variantId: null, name: p.name, serials: [] });
  };

  // Footer figures and the Manual-batch guard, so each dialog states what it is
  // about to do before the button is pressed.
  const inFilled = inLines.filter((l) => l.productId && l.quantity > 0);
  const inFilledCount = inFilled.length;
  const inTotalQty = inFilled.reduce((n, l) => n + l.quantity, 0);
  const inTotalValue = inFilled.reduce((n, l) => n + (l.unitCost ? Number(l.unitCost) * l.quantity : 0), 0);

  const outFilled = outLines.filter((l) => l.productId && l.quantity > 0);
  const outFilledCount = outFilled.length;
  const outTotalQty = outFilled.reduce((n, l) => n + l.quantity, 0);
  const outMissingBatch = outFilled.filter((l) => l.distStrategy === 'MANUAL' && !l.batchNumber.trim()).length;

  // Naming no serial number is allowed unless the company requires them; naming some but not all is a mistake.
  const inBadSerials = inFilled.some((l) => isSerial(l.productId) && serialsOff(parseSerials(l.serials).length, l.quantity));
  const outBadSerials = outFilled.some((l) => isSerial(l.productId) && serialsOff(l.serials.length, l.quantity));

  const startValues = useStockDefaults();
  /** Opens a dialog with the usual people and location filled in; what was typed before stays. */
  const openIn = () => {
    const start = startValues();
    setInLocId((cur) => cur || start.locationId);
    setInResponsibleId((cur) => cur || start.responsibleId);
    setInApprovedId((cur) => cur || start.approverId);
    setInOpen(true);
  };
  const openOut = () => {
    const start = startValues();
    setOutLocId((cur) => cur || start.locationId);
    setOutResponsibleId((cur) => cur || start.responsibleId);
    setOutApprovedId((cur) => cur || start.approverId);
    setOutOpen(true);
  };

  if (!canMove) return null;

  return (
    <>
      <div className="flex items-center gap-2">
        <Button size="sm" onClick={openIn}>
          <PackagePlus className="me-1.5 h-4 w-4" />{tx('Stock In')}
        </Button>
        <Button size="sm" variant="outline" onClick={openOut}>
          <PackageMinus className="me-1.5 h-4 w-4" />{tx('Stock Out')}
        </Button>
      </div>

    {/* Direct Stock In Dialog */}
    <StockDialog open={inOpen} onOpenChange={setInOpen} size="xl" icon={PackagePlus} tone="success"
      title={tx('Direct Stock In')}
      description={tx('Put goods into a location without a purchase order. Leave the unit cost empty to use the current average cost.')}
      footer={(
        <>
          <div className="me-auto text-xs text-muted-foreground">
            {inFilledCount} {tx('item')}{inFilledCount !== 1 ? 's' : ''} · {inTotalQty} {tx('unit')}{inTotalQty !== 1 ? 's' : ''}
            {inTotalValue > 0 && (
              <> {tx('· valued')} <span className="font-semibold text-foreground">{formatMoney(inTotalValue)}</span></>
            )}
          </div>
          <div className="flex gap-2">
            <Button variant="outline" onClick={() => setInOpen(false)}>{tx('Cancel')}</Button>
            <Button disabled={!inLocId || !inResponsibleId || (inApprovalNeeded && !inApprovedId) || inFilledCount === 0 || inBadSerials || directIn.isPending} onClick={() => directIn.mutate()}>
              {directIn.isPending ? tx('Processing…') : tx('Complete Stock In')}
            </Button>
          </div>
        </>
      )}>
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
            <FormField label={tx('Location')} required>
              <SearchableSelect
                value={inLocId}
                onValueChange={(v) => { setInLocId(v); rememberLocation(v); }}
                options={locationOptions}
                footer={locations.footer}
                placeholder={tx('Select location…')}
                searchPlaceholder={tx('Search locations…')}
              />
            </FormField>
            <FormField label={tx('Responsible Person')} required>
              <SearchableSelect value={inResponsibleId} onValueChange={setInResponsibleId} options={staffOptions}
                placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
            </FormField>
            <FormField label={tx('Approved By')} required={inApprovalNeeded}
              hint={approvalUnknown ? tx('Your company may require an approver.') : undefined}>
              <SearchableSelect value={inApprovedId} onValueChange={setInApprovedId} options={staffOptions}
                placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
            </FormField>
            <FormField label={tx('Notes')} htmlFor="direct-in-notes">
              <Input id="direct-in-notes" placeholder={tx('Reference, supplier, reason…')} value={inNotes} onChange={(e) => setInNotes(e.target.value)} />
            </FormField>
          </div>

          <LineTable>
            <table className="w-full min-w-[860px] table-fixed text-sm">
              <colgroup>
                <col className="w-[30%]" />
                <col className="w-[11%]" />
                <col className="w-[15%]" />
                <col className="w-[15%]" />
                <col className="w-[13%]" />
                <col className="w-[16%]" />
                <col className="w-[52px]" />
              </colgroup>
              <thead>
                <tr className="border-b text-start text-xs uppercase tracking-wider">
                  <th className="px-3 py-2.5 font-semibold">{tx('Product')}</th>
                  <th className="px-3 py-2.5 text-end font-semibold">{tx('Qty')}</th>
                  <th className="px-3 py-2.5 text-end font-semibold">{tx('Unit Cost')}</th>
                  <th className="px-3 py-2.5 text-end font-semibold">{tx('Line Total')}</th>
                  <th className="px-3 py-2.5 font-semibold">{tx('Batch #')}</th>
                  <th className="px-3 py-2.5 font-semibold">{tx('Expiry')}</th>
                  <th className="px-3 py-2.5" />
                </tr>
              </thead>
              <tbody>
                {inLines.map((line) => (
                  <Fragment key={line.uid}>
                  <tr className="border-b align-middle last:border-0">
                    <td className="px-2 py-2">
                      <SearchableSelect
                        {...productPicker}
                        value={line.productId}
                        onValueChange={(v) => pickInProduct(line.uid, v)}
                        selectedLabel={products.labelOf(line.productId) ?? line.name}
                      />
                      <VariantSelect
                        productId={line.productId || null}
                        value={line.variantId}
                        onChange={(v) => updateIn(line.uid, { variantId: v })}
                      />
                    </td>
                    <td className="px-2 py-2">
                      <Input type="number" min={0} step="any" className="text-end tabular-nums" value={line.quantity}
                        onChange={(e) => updateIn(line.uid, { quantity: Number(e.target.value) })} />
                    </td>
                    <td className="px-2 py-2">
                      <Input type="number" step="0.01" min={0} className="text-end tabular-nums" placeholder={tx('Avg cost')} value={line.unitCost}
                        onChange={(e) => updateIn(line.uid, { unitCost: e.target.value })} />
                      {isZeroCost(line.unitCost) && (
                        <Input className="mt-1" placeholder={tx('Reason for zero cost')} maxLength={500}
                          aria-label={tx('Reason for zero cost')} value={line.zeroCostReason ?? ''}
                          onChange={(e) => updateIn(line.uid, { zeroCostReason: e.target.value })} />
                      )}
                    </td>
                    <td className="px-3 py-2 text-end tabular-nums">
                      {line.unitCost && line.quantity > 0
                        ? formatMoney(Number(line.unitCost) * line.quantity)
                        : <span className="text-muted-foreground">—</span>}
                    </td>
                    <td className="px-2 py-2">
                      <Input placeholder={tx('Optional')} value={line.batchNumber} onChange={(e) => updateIn(line.uid, { batchNumber: e.target.value })} />
                    </td>
                    <td className="px-2 py-2">
                      <Input type="date" value={line.expiryDate} onChange={(e) => updateIn(line.uid, { expiryDate: e.target.value })} />
                    </td>
                    <td className="px-2 py-2 text-center">
                      <Button variant="ghost" size="icon" className="h-8 w-8 text-muted-foreground hover:text-destructive" disabled={inLines.length <= 1} title={tx('Remove line')} onClick={() => setInLines((prev) => prev.filter((x) => x.uid !== line.uid))}>
                        <XCircle className="h-4 w-4" />
                      </Button>
                    </td>
                  </tr>
                  {isSerial(line.productId) && (
                    <tr className="border-b">
                      <td colSpan={7} className="px-3 py-2">
                        <label className="block text-xs">
                          <span className={serialsOff(parseSerials(line.serials).length, line.quantity) ? 'text-destructive' : 'text-muted-foreground'}>
                            {tx('Serial numbers: {{n}} of {{total}} (one per line)', { n: parseSerials(line.serials).length, total: line.quantity })}
                          </span>
                          <textarea className="mt-1 block h-20 w-full max-w-md rounded-md border bg-background p-2 font-mono text-xs"
                            value={line.serials} onChange={(e) => updateIn(line.uid, { serials: e.target.value })} />
                        </label>
                      </td>
                    </tr>
                  )}
                  </Fragment>
                ))}
              </tbody>
            </table>
          </LineTable>
          <Button variant="outline" size="sm" onClick={() => setInLines((prev) => [...prev, blankIn()])}>
            <Plus className="me-1 h-3 w-3" />{tx('Add Item')}
          </Button>
    </StockDialog>

    {/* Direct Stock Out Dialog */}
    <StockDialog open={outOpen} onOpenChange={setOutOpen} size="xl" icon={PackageMinus} tone="danger"
      title={tx('Direct Stock Out')}
      description={tx('Take goods out of a location. FEFO and FIFO pick the batch for you; Manual needs the batch number.')}
      footer={(
        <>
          <div className="me-auto text-xs text-muted-foreground">
            {outFilledCount} {tx('item')}{outFilledCount !== 1 ? 's' : ''} · {outTotalQty} {tx('unit')}{outTotalQty !== 1 ? 's' : ''} {tx('leaving stock')}
          </div>
          <div className="flex gap-2">
            <Button variant="outline" onClick={() => setOutOpen(false)}>{tx('Cancel')}</Button>
            <Button disabled={!outLocId || !outResponsibleId || (outApprovalNeeded && !outApprovedId) || outFilledCount === 0 || outMissingBatch > 0 || outBadSerials || directOut.isPending} onClick={() => directOut.mutate()}>
              {directOut.isPending ? tx('Processing…') : tx('Complete Stock Out')}
            </Button>
          </div>
        </>
      )}>
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
            <FormField label={tx('Location')} required>
              <SearchableSelect
                value={outLocId}
                onValueChange={(v) => {
                  setOutLocId(v);
                  rememberLocation(v);
                  setOutLines((cur) => cur.map((l) => ({ ...l, serials: [] }))); // units of the other location
                }}
                options={locationOptions}
                footer={locations.footer}
                placeholder={tx('Select location…')}
                searchPlaceholder={tx('Search locations…')}
              />
            </FormField>
            <FormField label={tx('Responsible Person')} required>
              <SearchableSelect value={outResponsibleId} onValueChange={setOutResponsibleId} options={staffOptions}
                placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
            </FormField>
            <FormField label={tx('Approved By')} required={outApprovalNeeded}
              hint={approvalUnknown ? tx('Your company may require an approver.') : undefined}>
              <SearchableSelect value={outApprovedId} onValueChange={setOutApprovedId} options={staffOptions}
                placeholder={tx('Select staff…')} searchPlaceholder={tx('Search staff…')} emptyText={tx('No staff match')} />
            </FormField>
            <FormField label={tx('Notes')} htmlFor="direct-out-notes">
              <Input id="direct-out-notes" placeholder={tx('Reference, reason…')} value={outNotes} onChange={(e) => setOutNotes(e.target.value)} />
            </FormField>
          </div>

          <LineTable>
            <table className="w-full min-w-[860px] table-fixed text-sm">
              <colgroup>
                <col className="w-[38%]" />
                <col className="w-[13%]" />
                <col className="w-[20%]" />
                <col className="w-[23%]" />
                <col className="w-[52px]" />
              </colgroup>
              <thead>
                <tr className="border-b text-start text-xs uppercase tracking-wider">
                  <th className="px-3 py-2.5 font-semibold">{tx('Product')}</th>
                  <th className="px-3 py-2.5 text-end font-semibold">{tx('Qty')}</th>
                  <th className="px-3 py-2.5 font-semibold">{tx('Strategy')}</th>
                  <th className="px-3 py-2.5 font-semibold">{tx('Batch #')}</th>
                  <th className="px-3 py-2.5" />
                </tr>
              </thead>
              <tbody>
                {outLines.map((line) => (
                  <Fragment key={line.uid}>
                  <tr className="border-b align-middle last:border-0">
                    <td className="px-2 py-2">
                      <SearchableSelect
                        {...productPicker}
                        value={line.productId}
                        onValueChange={(v) => pickOutProduct(line.uid, v)}
                        selectedLabel={products.labelOf(line.productId) ?? line.name}
                      />
                      <VariantSelect
                        productId={line.productId || null}
                        value={line.variantId}
                        onChange={(v) => updateOut(line.uid, { variantId: v, serials: [] })}
                      />
                    </td>
                    <td className="px-2 py-2">
                      <Input type="number" min={0} step="any" className="text-end tabular-nums" value={line.quantity}
                        onChange={(e) => updateOut(line.uid, { quantity: Number(e.target.value) })} />
                    </td>
                    <td className="px-2 py-2">
                      <Select value={line.distStrategy} onValueChange={(v) => updateOut(line.uid, {
                        distStrategy: v, batchNumber: v !== 'MANUAL' ? '' : line.batchNumber,
                      })}>
                        <SelectTrigger className="min-w-0"><SelectValue /></SelectTrigger>
                        <SelectContent>
                          <SelectItem value="FEFO">{tx('FEFO — earliest expiry')}</SelectItem>
                          <SelectItem value="FIFO">{tx('FIFO — oldest first')}</SelectItem>
                          <SelectItem value="MANUAL">{tx('Manual batch')}</SelectItem>
                        </SelectContent>
                      </Select>
                    </td>
                    <td className="px-2 py-2">
                      <Input
                        placeholder={line.distStrategy === 'MANUAL' ? tx('Required') : tx('Auto-picked')}
                        disabled={line.distStrategy !== 'MANUAL'}
                        value={line.batchNumber}
                        onChange={(e) => updateOut(line.uid, { batchNumber: e.target.value })}
                      />
                    </td>
                    <td className="px-2 py-2 text-center">
                      <Button variant="ghost" size="icon" className="h-8 w-8 text-muted-foreground hover:text-destructive" disabled={outLines.length <= 1} title={tx('Remove line')} onClick={() => setOutLines((prev) => prev.filter((x) => x.uid !== line.uid))}>
                        <XCircle className="h-4 w-4" />
                      </Button>
                    </td>
                  </tr>
                  {isSerial(line.productId) && outLocId && (
                    <tr className="border-b">
                      <td colSpan={5} className="px-3 py-2">
                        <SerialPicker productId={line.productId} variantId={line.variantId} locationId={outLocId} value={line.serials}
                          wrong={serialsOff(line.serials.length, line.quantity)}
                          legend={tx('Tick the serial numbers leaving: {{n}} of {{total}}', { n: line.serials.length, total: line.quantity })}
                          onChange={(serials) => updateOut(line.uid, { serials })} />
                      </td>
                    </tr>
                  )}
                  </Fragment>
                ))}
              </tbody>
            </table>
          </LineTable>
          <Button variant="outline" size="sm" onClick={() => setOutLines((prev) => [...prev, blankOut()])}>
            <Plus className="me-1 h-3 w-3" />{tx('Add Item')}
          </Button>

          {outMissingBatch > 0 && (
            <p className="text-xs text-destructive">
              {outMissingBatch} {tx('line')}{outMissingBatch !== 1 ? 's' : ''} {tx('set to Manual still need a batch number.')}
            </p>
          )}
    </StockDialog>
  </>
  );
}
