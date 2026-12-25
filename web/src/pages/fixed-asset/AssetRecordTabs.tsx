import { useState } from 'react';
import { Link } from 'react-router';
import { useForm } from 'react-hook-form';
import { Plus } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent } from '@/components/ui/card';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { AlertDialog, AlertDialogAction, AlertDialogCancel, AlertDialogContent, AlertDialogDescription, AlertDialogFooter, AlertDialogHeader, AlertDialogTitle } from '@/components/ui/alert-dialog';
import { notify } from '@/lib/notify';
import { formatCurrency } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { date as fmtDate } from '@/lib/format';
import {
  useAssetCheckInOuts, useAssetInspections, useAssetInsurance, useAssetRepairs, useAssetRevaluations, useCreateAssetRecord,
  useCreateRevaluation, useReverseRevaluation, useUpdateAssetRecord,
} from '@/features/fixed-asset/api';
import type { AssetBook } from '@/features/fixed-asset/types';
import { errorText, movementLabel, todayIso } from './fa-ui';

const date = (d: string | null | undefined) => (d ? fmtDate(d) : '-');
const amount = (v: string | null | undefined) => (v != null && Number(v) !== 0 ? formatCurrency(v) : '');
/** Numbers from an optional text input: '' is left out of the request. */
const num = (v: string) => (v === '' ? undefined : Number(v));
const text = (v: string) => (v === '' ? undefined : v);

/** ADR-S103: the asset ledger, every movement of cost, depreciation, impairment and revaluation surplus. */
export function BookTab({ book }: { book: AssetBook }) {
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 gap-4 md:grid-cols-4">
        <Figure label={tx('Gross carrying amount')} value={formatCurrency(book.gross)} />
        <Figure label={tx('Accumulated depreciation')} value={formatCurrency(book.accumulatedDepreciation)} />
        <Figure label={tx('Accumulated impairment')} value={formatCurrency(book.accumulatedImpairment)} />
        <Figure label={tx('Net book value')} value={formatCurrency(book.bookValue)} strong />
        <Figure label={tx('Revaluation surplus')} value={formatCurrency(book.revaluationSurplus)} />
        <Figure label={tx('Depreciated through')} value={book.depreciatedThrough ?? '-'} />
        <Figure label={tx('Next month due')} value={book.nextDueMonth ?? '-'} />
        <Figure label={tx('Remaining life')} value={tx('{{m}} of {{t}} months', { m: book.remainingLifeMonths, t: book.usefulLifeMonths })} />
      </div>
      {!book.entries.length ? (
        <p className="text-muted-foreground">{tx('Not on the books yet: record the acquisition (or import the opening balance) to capitalise the asset.')}</p>
      ) : (
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead><tr className="border-b text-left text-muted-foreground">
              <th className="py-2 pr-3">{tx('Date')}</th><th className="py-2 pr-3">{tx('Movement')}</th><th className="py-2 pr-3">{tx('Month')}</th>
              <th className="py-2 pr-3 text-right">{tx('Cost')}</th><th className="py-2 pr-3 text-right">{tx('Depreciation')}</th>
              <th className="py-2 pr-3 text-right">{tx('Impairment')}</th><th className="py-2 pr-3 text-right">{tx('Surplus')}</th><th className="py-2">{tx('Journal entry')}</th>
            </tr></thead>
            <tbody>
              {book.entries.map((e) => (
                <tr key={e.id} className={`border-b last:border-0 ${e.reversedAt ? 'text-muted-foreground line-through' : ''}`}>
                  <td className="py-2 pr-3">{date(e.entryDate)}</td>
                  <td className="py-2 pr-3">{movementLabel(e.kind)}{e.notes ? <span className="block text-xs text-muted-foreground no-underline">{e.notes}</span> : null}</td>
                  <td className="py-2 pr-3">{e.period ?? ''}</td>
                  <td className="py-2 pr-3 text-right">{amount(e.gross)}</td>
                  <td className="py-2 pr-3 text-right">{amount(e.depreciation)}</td>
                  <td className="py-2 pr-3 text-right">{amount(e.impairment)}</td>
                  <td className="py-2 pr-3 text-right">{amount(e.surplus)}</td>
                  <td className="py-2">{e.journalEntryId ? <Link className="text-primary hover:underline" to={`/journal-entries/${e.journalEntryId}`}>{e.entryNumber ?? tx('View')}</Link> : ''}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}

function Figure({ label, value, strong }: { label: string; value: string; strong?: boolean }) {
  return (
    <Card>
      <CardContent className="pt-4">
        <p className="text-xs text-muted-foreground">{label}</p>
        <p className={strong ? 'text-xl font-bold' : 'text-lg font-semibold'}>{value}</p>
      </CardContent>
    </Card>
  );
}

/** IAS 16 revaluation by elimination (decision D4): carried at the new value, depreciated over the remaining life. */
export function RevaluationTab({ assetId, canCreate, canReverse, onBooks, disposed }: { assetId: string; canCreate: boolean; canReverse: boolean; onBooks: boolean; disposed: boolean }) {
  const { data, isLoading } = useAssetRevaluations(assetId);
  const create = useCreateRevaluation();
  const reverse = useReverseRevaluation();
  const [open, setOpen] = useState(false);
  const [reversing, setReversing] = useState<string | null>(null);
  const form = useForm({ defaultValues: { newValue: '', revaluationDate: todayIso(), reason: '', notes: '' } });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const latestLive = (data ?? []).find((r) => !r.reversedAt);
  const submit = form.handleSubmit(async (v) => {
    try {
      await create.mutateAsync({ assetId, data: { newValue: Number(v.newValue), revaluationDate: v.revaluationDate || undefined, reason: text(v.reason), notes: text(v.notes) } });
      notify.success(tx('Revaluation posted'));
      setOpen(false);
      form.reset({ newValue: '', revaluationDate: todayIso(), reason: '', notes: '' });
    } catch (e) { notify.error(errorText(e)); }
  });
  const doReverse = async () => {
    const id = reversing;
    setReversing(null);
    if (!id) return;
    try { await reverse.mutateAsync({ assetId, id }); notify.success(tx('Revaluation reversed')); } catch (e) { notify.error(errorText(e)); }
  };
  return (
    <div className="space-y-4">
      <div className="flex justify-between">
        <h3 className="text-lg font-semibold">{tx('Revaluations')}</h3>
        {canCreate && !disposed && <Button size="sm" onClick={() => setOpen(true)} disabled={!onBooks} title={onBooks ? undefined : tx('Capitalise the asset first')}><Plus className="mr-2 h-4 w-4" />{tx('Revalue')}</Button>}
      </div>
      <p className="text-sm text-muted-foreground">
        {tx('The depreciation due before the date is posted first. Accumulated depreciation is eliminated and the asset is carried at the new value: an increase goes to the revaluation surplus (after reversing an earlier loss), a decrease reduces the surplus, then hits profit. The new value is depreciated over the remaining life.')}
      </p>
      {data?.length ? data.map((r) => (
        <Card key={r.id}><CardContent className="flex items-center justify-between pt-4">
          <div>
            <p className="font-medium">{r.previousValue != null ? `${formatCurrency(r.previousValue)} → ` : ''}{formatCurrency(r.newValue)}</p>
            <p className="text-sm text-muted-foreground">{date(r.revaluationDate)}{r.reason ? ` · ${r.reason}` : ''}</p>
          </div>
          <div className="flex items-center gap-2">
            {r.reversedAt && <Badge variant="outline">{tx('Reversed')}</Badge>}
            {canReverse && !disposed && r.id === latestLive?.id && <Button size="sm" variant="outline" onClick={() => setReversing(r.id)} disabled={reverse.isPending}>{tx('Reverse')}</Button>}
          </div>
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No revaluations.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Revalue asset')}</DialogTitle></DialogHeader>
          <form onSubmit={submit} className="space-y-3">
            <div><Label>{tx('Fair value (new carrying amount) *')}</Label><Input type="number" min="0" step="0.01" {...form.register('newValue', { required: true })} /></div>
            <div><Label>{tx('Date')}</Label><Input type="date" {...form.register('revaluationDate')} /></div>
            <div><Label>{tx('Reason')}</Label><Input {...form.register('reason')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit" disabled={create.isPending}>{tx('Post')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
      <Confirm open={!!reversing} onClose={() => setReversing(null)} onConfirm={() => void doReverse()} title={tx('Reverse this revaluation?')}
        description={tx('Its journal entry is reversed and the asset returns to its carrying amount before it. Only the latest revaluation can be reversed, and not once depreciation was posted after it.')} />
    </div>
  );
}

/** Breakdowns and their repair (the asset shows "in repair" until the repair is completed). */
export function RepairsTab({ assetId, canCreate, canEdit }: { assetId: string; canCreate: boolean; canEdit: boolean }) {
  const { data, isLoading } = useAssetRepairs(assetId);
  const create = useCreateAssetRecord();
  const update = useUpdateAssetRecord();
  const [open, setOpen] = useState(false);
  const blank = { breakdownDate: todayIso(), description: '', vendor: '', sparePartsCost: '', laborCost: '', downtimeHours: '', vendorInvoiceRef: '', notes: '' };
  const form = useForm({ defaultValues: blank });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const submit = form.handleSubmit(async (v) => {
    const parts = num(v.sparePartsCost);
    const labor = num(v.laborCost);
    try {
      await create.mutateAsync({ assetId, path: 'repairs', data: {
        breakdownDate: v.breakdownDate, description: text(v.description), vendor: text(v.vendor), sparePartsCost: parts, laborCost: labor,
        totalCost: parts !== undefined || labor !== undefined ? (parts ?? 0) + (labor ?? 0) : undefined,
        downtimeHours: num(v.downtimeHours), vendorInvoiceRef: text(v.vendorInvoiceRef), notes: text(v.notes),
      } });
      notify.success(tx('Repair recorded'));
      setOpen(false);
      form.reset(blank);
    } catch (e) { notify.error(errorText(e)); }
  });
  const setStatus = async (id: string, status: 'completed' | 'cancelled') => {
    try {
      await update.mutateAsync({ assetId, path: `repairs/${id}`, data: status === 'completed' ? { status, repairDate: todayIso() } : { status } });
      notify.success(status === 'completed' ? tx('Repair completed') : tx('Repair cancelled'));
    } catch (e) { notify.error(errorText(e)); }
  };
  return (
    <div>
      <div className="mb-4 flex justify-between"><h3 className="text-lg font-semibold">{tx('Repairs')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Record breakdown')}</Button>}</div>
      <p className="mb-3 text-sm text-muted-foreground">{tx('Repair costs are recorded here for history; bill them through expenses or a supplier bill. Depreciation continues while the asset is in repair.')}</p>
      {data?.length ? data.map((r) => (
        <Card key={r.id} className="mb-2"><CardContent className="flex items-center justify-between pt-4">
          <div>
            <p className="font-medium">{r.description ?? tx('Breakdown')}</p>
            <p className="text-sm text-muted-foreground">{date(r.breakdownDate)}{r.repairDate ? ` → ${date(r.repairDate)}` : ''}{r.vendor ? ` · ${r.vendor}` : ''}{r.totalCost ? ` · ${formatCurrency(r.totalCost)}` : ''}</p>
          </div>
          <div className="flex items-center gap-2">
            <Badge>{(r.status ?? 'pending').replace(/_/g, ' ')}</Badge>
            {canEdit && r.status !== 'completed' && r.status !== 'cancelled' && (
              <>
                <Button size="sm" variant="outline" onClick={() => void setStatus(r.id, 'completed')} disabled={update.isPending}>{tx('Complete')}</Button>
                <Button size="sm" variant="ghost" onClick={() => void setStatus(r.id, 'cancelled')} disabled={update.isPending}>{tx('Cancel')}</Button>
              </>
            )}
          </div>
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No repairs.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Record breakdown')}</DialogTitle></DialogHeader>
          <form onSubmit={submit} className="space-y-3">
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Breakdown date *')}</Label><Input type="date" {...form.register('breakdownDate', { required: true })} /></div><div><Label>{tx('Vendor')}</Label><Input {...form.register('vendor')} /></div></div>
            <div><Label>{tx('Description')}</Label><Input {...form.register('description')} /></div>
            <div className="grid grid-cols-3 gap-3">
              <div><Label>{tx('Spare parts')}</Label><Input type="number" step="0.01" min="0" {...form.register('sparePartsCost')} /></div>
              <div><Label>{tx('Labour')}</Label><Input type="number" step="0.01" min="0" {...form.register('laborCost')} /></div>
              <div><Label>{tx('Downtime (hours)')}</Label><Input type="number" step="0.5" min="0" {...form.register('downtimeHours')} /></div>
            </div>
            <div><Label>{tx('Vendor invoice ref.')}</Label><Input {...form.register('vendorInvoiceRef')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit" disabled={create.isPending}>{tx('Save')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export function InspectionsTab({ assetId, canCreate }: { assetId: string; canCreate: boolean }) {
  const { data, isLoading } = useAssetInspections(assetId);
  const create = useCreateAssetRecord();
  const [open, setOpen] = useState(false);
  const blank = { inspector: '', inspectionDate: todayIso(), condition: '', isWorking: true, isDamaged: false, isMissing: false, requiresRepair: false, notes: '' };
  const form = useForm({ defaultValues: blank });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const submit = form.handleSubmit(async (v) => {
    try {
      await create.mutateAsync({ assetId, path: 'inspections', data: { ...v, inspector: text(v.inspector), condition: text(v.condition), notes: text(v.notes) } });
      notify.success(tx('Inspection recorded'));
      setOpen(false);
      form.reset(blank);
    } catch (e) { notify.error(errorText(e)); }
  });
  return (
    <div>
      <div className="mb-4 flex justify-between"><h3 className="text-lg font-semibold">{tx('Inspections')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Record inspection')}</Button>}</div>
      {data?.length ? data.map((i) => (
        <Card key={i.id} className="mb-2"><CardContent className="flex items-center justify-between pt-4">
          <div>
            <p className="font-medium">{i.condition ?? tx('Inspection')}{i.inspector ? ` · ${i.inspector}` : ''}</p>
            <p className="text-sm text-muted-foreground">{date(i.inspectionDate)}{i.notes ? ` · ${i.notes}` : ''}</p>
          </div>
          <div className="flex flex-wrap gap-1">
            {i.isWorking === false && <Badge variant="destructive">{tx('Not working')}</Badge>}
            {i.isDamaged && <Badge variant="destructive">{tx('Damaged')}</Badge>}
            {i.isMissing && <Badge variant="destructive">{tx('Missing')}</Badge>}
            {i.requiresRepair && <Badge variant="outline">{tx('Needs repair')}</Badge>}
            {i.isWorking && !i.isDamaged && !i.isMissing && !i.requiresRepair && <Badge className="bg-green-100 text-green-800" variant="outline">{tx('OK')}</Badge>}
          </div>
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No inspections.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Record inspection')}</DialogTitle></DialogHeader>
          <form onSubmit={submit} className="space-y-3">
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Inspector')}</Label><Input {...form.register('inspector')} /></div><div><Label>{tx('Date')}</Label><Input type="date" {...form.register('inspectionDate')} /></div></div>
            <div><Label>{tx('Condition')}</Label><Input placeholder={tx('e.g. good, fair, poor')} {...form.register('condition')} /></div>
            <div className="grid grid-cols-2 gap-2 text-sm">
              <label className="flex items-center gap-2"><input type="checkbox" {...form.register('isWorking')} />{tx('Working')}</label>
              <label className="flex items-center gap-2"><input type="checkbox" {...form.register('isDamaged')} />{tx('Damaged')}</label>
              <label className="flex items-center gap-2"><input type="checkbox" {...form.register('isMissing')} />{tx('Missing')}</label>
              <label className="flex items-center gap-2"><input type="checkbox" {...form.register('requiresRepair')} />{tx('Needs repair')}</label>
            </div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit" disabled={create.isPending}>{tx('Save')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export function InsuranceTab({ assetId, canCreate }: { assetId: string; canCreate: boolean }) {
  const { data, isLoading } = useAssetInsurance(assetId);
  const create = useCreateAssetRecord();
  const [open, setOpen] = useState(false);
  const blank = { policyNumber: '', company: '', premium: '', coverageAmount: '', startDate: '', renewalDate: '', contactPerson: '', contactPhone: '', notes: '' };
  const form = useForm({ defaultValues: blank });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const submit = form.handleSubmit(async (v) => {
    try {
      await create.mutateAsync({ assetId, path: 'insurance', data: {
        policyNumber: text(v.policyNumber), company: text(v.company), premium: num(v.premium), coverageAmount: num(v.coverageAmount),
        startDate: text(v.startDate), renewalDate: text(v.renewalDate), contactPerson: text(v.contactPerson), contactPhone: text(v.contactPhone), notes: text(v.notes),
      } });
      notify.success(tx('Policy saved'));
      setOpen(false);
      form.reset(blank);
    } catch (e) { notify.error(errorText(e)); }
  });
  return (
    <div>
      <div className="mb-4 flex justify-between"><h3 className="text-lg font-semibold">{tx('Insurance')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Add policy')}</Button>}</div>
      {data?.length ? data.map((p) => (
        <Card key={p.id} className="mb-2"><CardContent className="pt-4">
          <div className="flex justify-between"><p className="font-medium">{p.company ?? tx('Policy')}{p.policyNumber ? ` · ${p.policyNumber}` : ''}</p><span className="text-sm text-muted-foreground">{date(p.startDate)} → {date(p.renewalDate)}</span></div>
          <p className="text-sm text-muted-foreground">{p.coverageAmount ? tx('Cover {{v}}', { v: formatCurrency(p.coverageAmount) }) : ''}{p.premium ? ` · ${tx('Premium {{v}}', { v: formatCurrency(p.premium) })}` : ''}{p.contactPerson ? ` · ${p.contactPerson}` : ''}</p>
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No insurance policies.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Add policy')}</DialogTitle></DialogHeader>
          <form onSubmit={submit} className="space-y-3">
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Insurer')}</Label><Input {...form.register('company')} /></div><div><Label>{tx('Policy number')}</Label><Input {...form.register('policyNumber')} /></div></div>
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Premium')}</Label><Input type="number" step="0.01" min="0" {...form.register('premium')} /></div><div><Label>{tx('Cover amount')}</Label><Input type="number" step="0.01" min="0" {...form.register('coverageAmount')} /></div></div>
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Start')}</Label><Input type="date" {...form.register('startDate')} /></div><div><Label>{tx('Renewal')}</Label><Input type="date" {...form.register('renewalDate')} /></div></div>
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Contact person')}</Label><Input {...form.register('contactPerson')} /></div><div><Label>{tx('Contact phone')}</Label><Input {...form.register('contactPhone')} /></div></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit" disabled={create.isPending}>{tx('Save')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

/** Short loans of the asset: checked out to someone, checked back in with its condition. */
export function CheckOutTab({ assetId, canCreate, canEdit }: { assetId: string; canCreate: boolean; canEdit: boolean }) {
  const { data, isLoading } = useAssetCheckInOuts(assetId);
  const create = useCreateAssetRecord();
  const update = useUpdateAssetRecord();
  const [open, setOpen] = useState(false);
  const [returning, setReturning] = useState<string | null>(null);
  const [condition, setCondition] = useState('');
  const blank = { checkedOutTo: '', checkedOutToType: '', checkoutDate: todayIso(), expectedReturnDate: '', conditionBefore: '', notes: '' };
  const form = useForm({ defaultValues: blank });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const submit = form.handleSubmit(async (v) => {
    try {
      await create.mutateAsync({ assetId, path: 'checkinout', data: {
        checkedOutTo: text(v.checkedOutTo), checkedOutToType: text(v.checkedOutToType), checkoutDate: text(v.checkoutDate),
        expectedReturnDate: text(v.expectedReturnDate), conditionBefore: text(v.conditionBefore), notes: text(v.notes),
      } });
      notify.success(tx('Checked out'));
      setOpen(false);
      form.reset(blank);
    } catch (e) { notify.error(errorText(e)); }
  });
  const checkIn = async () => {
    const id = returning;
    setReturning(null);
    if (!id) return;
    const params = new URLSearchParams({ returnDate: todayIso() });
    if (condition) params.set('condition', condition);
    try {
      await update.mutateAsync({ assetId, path: `checkinout/${id}/checkin?${params.toString()}` });
      notify.success(tx('Checked in'));
      setCondition('');
    } catch (e) { notify.error(errorText(e)); }
  };
  return (
    <div>
      <div className="mb-4 flex justify-between"><h3 className="text-lg font-semibold">{tx('Check-out')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Check out')}</Button>}</div>
      {data?.length ? data.map((c) => (
        <Card key={c.id} className="mb-2"><CardContent className="flex items-center justify-between pt-4">
          <div>
            <p className="font-medium">{c.checkedOutTo ?? '-'}{c.checkedOutToType ? ` · ${c.checkedOutToType}` : ''}</p>
            <p className="text-sm text-muted-foreground">{date(c.checkoutDate)} → {c.returnDate ? date(c.returnDate) : tx('due {{d}}', { d: date(c.expectedReturnDate) })}{c.conditionAfter ? ` · ${c.conditionAfter}` : ''}</p>
          </div>
          {c.returnDate ? <Badge variant="outline">{tx('Returned')}</Badge>
            : canEdit && <Button size="sm" variant="outline" onClick={() => setReturning(c.id)}>{tx('Check in')}</Button>}
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No check-outs.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Check out')}</DialogTitle></DialogHeader>
          <form onSubmit={submit} className="space-y-3">
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('To *')}</Label><Input {...form.register('checkedOutTo', { required: true })} /></div><div><Label>{tx('Type')}</Label><Input placeholder={tx('e.g. employee, site')} {...form.register('checkedOutToType')} /></div></div>
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Date')}</Label><Input type="date" {...form.register('checkoutDate')} /></div><div><Label>{tx('Expected return')}</Label><Input type="date" {...form.register('expectedReturnDate')} /></div></div>
            <div><Label>{tx('Condition')}</Label><Input {...form.register('conditionBefore')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit" disabled={create.isPending}>{tx('Check out')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
      <Dialog open={!!returning} onOpenChange={(o) => !o && setReturning(null)}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Check in')}</DialogTitle></DialogHeader>
          <div><Label>{tx('Condition on return')}</Label><Input value={condition} onChange={(e) => setCondition(e.target.value)} /></div>
          <DialogFooter><Button onClick={() => void checkIn()} disabled={update.isPending}>{tx('Check in')}</Button></DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export function Confirm({ open, onClose, onConfirm, title, description }: { open: boolean; onClose: () => void; onConfirm: () => void; title: string; description: string }) {
  return (
    <AlertDialog open={open} onOpenChange={(o) => !o && onClose()}>
      <AlertDialogContent>
        <AlertDialogHeader><AlertDialogTitle>{title}</AlertDialogTitle><AlertDialogDescription>{description}</AlertDialogDescription></AlertDialogHeader>
        <AlertDialogFooter>
          <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
          <AlertDialogAction onClick={onConfirm}>{tx('Confirm')}</AlertDialogAction>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}
