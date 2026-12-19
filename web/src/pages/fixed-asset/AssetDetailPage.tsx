import { useMemo, useState } from 'react';
import { Link, useParams, useNavigate } from 'react-router';
import { useForm } from 'react-hook-form';
import { ArrowLeft, Plus } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { useAuthStore } from '@/stores/auth.store';
import { notify } from '@/lib/notify';
import { formatCurrency } from '@/lib/utils';
import {
  useAsset, useAllAssetCategories, useAssetAssignments, useCreateAssignment, useAssetTransfers, useCreateTransfer, useAssetMaintenance,
  useCreateMaintenance, useUpdateMaintenance, useAssetWarranties, useCreateWarranty, useAssetDisposal, useCreateDisposal, useReverseDisposal,
  useAssetAcquisition, useUpsertAcquisition, useAssetDepreciation, useAssetUsage, useRecordAssetUsage, usePostDepreciation,
  useReverseDepreciation, useRunDepreciation, useUpdateAssetRecord,
} from '@/features/fixed-asset/api';
import { useCashAccounts, useCurrencies, useTaxes } from '@/features/accounting/api';
import type { Asset, AssetBook } from '@/features/fixed-asset/types';
import { tx } from '@/lib/i18n/tx';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { PlantUnitLink } from './PlantUnitLink';
import { ImpairmentTab } from './ImpairmentTab';
import { BookTab, CheckOutTab, Confirm, InspectionsTab, InsuranceTab, RepairsTab, RevaluationTab } from './AssetRecordTabs';
import { errorText, lastEndedMonth, todayIso } from './fa-ui';
import { localDay } from '@/lib/dates';

const statusColor: Record<string, string> = { active: 'bg-green-100 text-green-800', under_maintenance: 'bg-yellow-100 text-yellow-800', disposed: 'bg-red-100 text-red-800', lost_stolen: 'bg-red-100 text-red-800', in_repair: 'bg-orange-100 text-orange-800', reserved: 'bg-blue-100 text-blue-800' };

export function AssetDetailPage() {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const { data: asset, isLoading } = useAsset(id!);
  const { data: categories } = useAllAssetCategories();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canCreate = hasPermission(PERMISSIONS.fixedAsset.create);
  const canEdit = hasPermission(PERMISSIONS.fixedAsset.update);
  const canDispose = hasPermission(PERMISSIONS.fixedAsset.dispose);
  const canImpair = hasPermission(PERMISSIONS.fixedAsset.impair);
  const [tab, setTab] = useState('overview');

  if (isLoading) return <div className="p-8 text-center text-muted-foreground">{tx('Loading...')}</div>;
  if (!asset) return <div className="p-8 text-center text-muted-foreground">{tx('Asset not found')}</div>;
  const disposed = asset.status === 'disposed';
  const onBooks = !!asset.book?.capitalised;

  return (
    <div className="space-y-6">
      <div className="flex items-center gap-4">
        <Button variant="ghost" size="icon" onClick={() => navigate('/fixed-assets/register')}><ArrowLeft className="h-5 w-5" /></Button>
        <div>
          <h1 className="text-2xl font-bold">{asset.name}</h1>
          <p className="text-sm text-muted-foreground">{asset.assetCode} {asset.serialNumber && `· ${asset.serialNumber}`}</p>
        </div>
        <Badge className={statusColor[asset.status] ?? ''}>{asset.status.replace(/_/g, ' ')}</Badge>
        {!disposed && (onBooks
          ? <Badge variant="outline" className="border-green-300 text-green-800">{tx('On the books')}</Badge>
          : <Badge variant="outline" className="border-amber-300 text-amber-800" title={tx('Record the acquisition (or import the opening balance) to capitalise and depreciate it.')}>{tx('Register only')}</Badge>)}
      </div>

      <Tabs value={tab} onValueChange={setTab}>
        <TabsList className="flex-wrap">
          <TabsTrigger value="overview">{tx('Overview')}</TabsTrigger>
          <TabsTrigger value="book">{tx('Book')}</TabsTrigger>
          <TabsTrigger value="acquisition">{tx('Acquisition')}</TabsTrigger>
          <TabsTrigger value="depreciation">{tx('Depreciation')}</TabsTrigger>
          <TabsTrigger value="revaluation">{tx('Revaluation')}</TabsTrigger>
          <TabsTrigger value="impairment">{tx('Impairment')}</TabsTrigger>
          <TabsTrigger value="disposal">{tx('Disposal')}</TabsTrigger>
          <TabsTrigger value="assignments">{tx('Assignments')}</TabsTrigger>
          <TabsTrigger value="transfers">{tx('Transfers')}</TabsTrigger>
          <TabsTrigger value="checkout">{tx('Check-out')}</TabsTrigger>
          <TabsTrigger value="maintenance">{tx('Maintenance')}</TabsTrigger>
          <TabsTrigger value="repairs">{tx('Repairs')}</TabsTrigger>
          <TabsTrigger value="inspections">{tx('Inspections')}</TabsTrigger>
          <TabsTrigger value="insurance">{tx('Insurance')}</TabsTrigger>
          <TabsTrigger value="warranty">{tx('Warranty')}</TabsTrigger>
        </TabsList>

        <TabsContent value="overview" className="space-y-4">
          <OverviewTab asset={asset} book={asset.book} categories={categories ?? []} />
        </TabsContent>
        <TabsContent value="book">{asset.book && <BookTab book={asset.book} />}</TabsContent>
        <TabsContent value="acquisition"><AcquisitionTab assetId={asset.id} canEdit={canCreate && !disposed} /></TabsContent>
        <TabsContent value="depreciation"><DepreciationTab assetId={asset.id} book={asset.book} disposed={disposed} unitsOfProduction={asset.category?.depreciationMethod === 'units_of_production'} totalUnits={asset.totalUnits ?? null} /></TabsContent>
        <TabsContent value="revaluation"><RevaluationTab assetId={asset.id} canCreate={canCreate} canReverse={canEdit} onBooks={onBooks} disposed={disposed} /></TabsContent>
        <TabsContent value="impairment"><ImpairmentTab assetId={asset.id} canImpair={canImpair && onBooks} disposed={disposed} /></TabsContent>
        <TabsContent value="disposal"><DisposalTab assetId={asset.id} assetName={asset.name} canDispose={canDispose} book={asset.book} /></TabsContent>
        <TabsContent value="assignments"><AssignmentsTab assetId={asset.id} canEdit={canEdit && !disposed} /></TabsContent>
        <TabsContent value="transfers"><TransfersTab assetId={asset.id} canCreate={hasPermission(PERMISSIONS.fixedAsset.transfer) && !disposed} /></TabsContent>
        <TabsContent value="checkout"><CheckOutTab assetId={asset.id} canCreate={canCreate && !disposed} canEdit={canEdit} /></TabsContent>
        <TabsContent value="maintenance"><MaintenanceTab assetId={asset.id} canCreate={canCreate && !disposed} canEdit={canEdit} /></TabsContent>
        <TabsContent value="repairs"><RepairsTab assetId={asset.id} canCreate={canCreate && !disposed} canEdit={canEdit} /></TabsContent>
        <TabsContent value="inspections"><InspectionsTab assetId={asset.id} canCreate={canCreate && !disposed} /></TabsContent>
        <TabsContent value="insurance"><InsuranceTab assetId={asset.id} canCreate={canCreate && !disposed} /></TabsContent>
        <TabsContent value="warranty"><WarrantyTab assetId={asset.id} canCreate={canCreate && !disposed} /></TabsContent>
      </Tabs>
    </div>
  );
}

function OverviewTab({ asset, book, categories }: { asset: Asset; book?: AssetBook; categories: any[] }) {
  const catName = categories.find((c: any) => c.id === asset.categoryId)?.name ?? asset.category?.name ?? '-';
  const onBooks = !!book?.capitalised;
  return (
    <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
      <PlantUnitLink assetId={asset.id} />
      <Card><CardHeader><CardTitle className="text-sm font-medium">{onBooks ? tx('Gross carrying amount') : tx('Purchase Cost')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{formatCurrency(onBooks ? book!.gross : asset.purchaseCost ?? '0')}</p></CardContent></Card>
      <Card><CardHeader><CardTitle className="text-sm font-medium">{onBooks ? tx('Net book value') : tx('Current Value')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{formatCurrency(onBooks ? book!.bookValue : asset.currentValue ?? '0')}</p>{onBooks && <p className="text-xs text-muted-foreground">{tx('Accumulated depreciation {{d}} · impairment {{i}}', { d: formatCurrency(book!.accumulatedDepreciation), i: formatCurrency(book!.accumulatedImpairment) })}</p>}</CardContent></Card>
      <Card><CardHeader><CardTitle className="text-sm font-medium">{tx('Depreciation')}</CardTitle></CardHeader><CardContent>{onBooks ? (<><p className="text-lg font-semibold">{book!.depreciatedThrough ? tx('Through {{m}}', { m: book!.depreciatedThrough }) : tx('Not started')}</p><p className="text-xs text-muted-foreground">{book!.nextDueMonth ? tx('Next month due: {{m}}', { m: book!.nextDueMonth }) : tx('Nothing due')} · {tx('{{m}} of {{t}} months left', { m: book!.remainingLifeMonths, t: book!.usefulLifeMonths })}</p></>) : <p className="text-sm text-muted-foreground">{tx('Not on the books: record the acquisition to start depreciation.')}</p>}</CardContent></Card>
      <Card><CardHeader><CardTitle className="text-sm font-medium">{tx('Salvage Value')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{formatCurrency(asset.salvageValue ?? '0')}</p></CardContent></Card>
      <Card><CardHeader><CardTitle className="text-sm font-medium">{tx('Useful Life')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{asset.usefulLife ?? 60} {tx('months')}</p></CardContent></Card>
      <Card><CardHeader><CardTitle className="text-sm font-medium">{tx('Category')}</CardTitle></CardHeader><CardContent><p className="text-lg">{catName}</p><p className="text-xs text-muted-foreground">{(book?.method ?? asset.category?.depreciationMethod ?? '').replace(/_/g, ' ')}</p></CardContent></Card>
      <div className="md:col-span-3">
        <Card>
          <CardHeader><CardTitle>{tx('Details')}</CardTitle></CardHeader>
          <CardContent>
            <dl className="grid grid-cols-2 gap-2 text-sm">
              {asset.description && <><dt className="text-muted-foreground">{tx('Description')}</dt><dd>{asset.description}</dd></>}
              {asset.brand && <><dt className="text-muted-foreground">{tx('Brand')}</dt><dd>{asset.brand}</dd></>}
              {asset.model && <><dt className="text-muted-foreground">{tx('Model')}</dt><dd>{asset.model}</dd></>}
              {asset.manufacturer && <><dt className="text-muted-foreground">{tx('Manufacturer')}</dt><dd>{asset.manufacturer}</dd></>}
              {asset.serialNumber && <><dt className="text-muted-foreground">{tx('Serial #')}</dt><dd>{asset.serialNumber}</dd></>}
              {asset.barcode && <><dt className="text-muted-foreground">{tx('Barcode')}</dt><dd>{asset.barcode}</dd></>}
              {asset.department && <><dt className="text-muted-foreground">{tx('Department')}</dt><dd>{asset.department}</dd></>}
              {asset.location && <><dt className="text-muted-foreground">{tx('Location')}</dt><dd>{asset.location}</dd></>}
              {asset.purchaseDate && <><dt className="text-muted-foreground">{tx('Purchase Date')}</dt><dd>{new Date(asset.purchaseDate).toLocaleDateString()}</dd></>}
              {(book?.inServiceDate ?? asset.inServiceDate) && <><dt className="text-muted-foreground">{tx('In service from')}</dt><dd>{new Date((book?.inServiceDate ?? asset.inServiceDate)!).toLocaleDateString()}</dd></>}
              {asset.supplierId && <><dt className="text-muted-foreground">{tx('Supplier')}</dt><dd>{asset.supplierId}</dd></>}
              {asset.invoiceNumber && <><dt className="text-muted-foreground">{tx('Invoice #')}</dt><dd>{asset.invoiceNumber}</dd></>}
              <dt className="text-muted-foreground">{tx('Acquisition Method')}</dt><dd className="capitalize">{asset.acquisitionMethod?.replace(/_/g, ' ') ?? '-'}</dd>
              {asset.notes && <><dt className="text-muted-foreground">{tx('Notes')}</dt><dd>{asset.notes}</dd></>}
            </dl>
          </CardContent>
        </Card>
      </div>
    </div>
  );
}

/** The acquisition capitalises the asset (Dr cost / Cr asset clearing), unless its cost is already in the GL. */
function AcquisitionTab({ assetId, canEdit }: { assetId: string; canEdit: boolean }) {
  const { data, isLoading } = useAssetAcquisition(assetId);
  const { data: currencies } = useCurrencies();
  const upsert = useUpsertAcquisition();
  const [open, setOpen] = useState(false);
  const blank = { vendor: '', taxes: '', freight: '', installationCost: '', otherCosts: '', capitalizedCost: '', acquisitionDate: '', notes: '', currencyId: '', exchangeRate: '', costAlreadyPosted: false };
  const form = useForm({ defaultValues: blank });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const acq = data || null;
  const n = (v: string) => (v ? Number(v) : undefined);
  const currencyName = (id?: string | null) => (currencies ?? []).find((c) => (c as { id?: string }).id === id)?.code ?? '';
  return (
    <div>
      <div className="flex justify-between mb-4">
        <h3 className="text-lg font-semibold">{tx('Acquisition Details')}</h3>
        {canEdit && <Button size="sm" onClick={() => { form.reset({ vendor: acq?.vendor ?? '', taxes: acq?.taxes ?? '', freight: acq?.freight ?? '', installationCost: acq?.installationCost ?? '', otherCosts: acq?.otherCosts ?? '', capitalizedCost: acq?.capitalizedCost ?? '', acquisitionDate: acq?.acquisitionDate?.split('T')[0] ?? '', notes: acq?.notes ?? '', currencyId: acq?.currencyId ?? '', exchangeRate: acq?.exchangeRate ?? '', costAlreadyPosted: !!acq?.costAlreadyPosted }); setOpen(true); }}><Plus className="mr-2 h-4 w-4" />{acq ? tx('Edit') : tx('Record acquisition')}</Button>}
      </div>
      {acq ? (
        <Card><CardContent className="pt-6">
          <dl className="grid grid-cols-2 gap-2 text-sm">
            <dt className="text-muted-foreground">{tx('Vendor')}</dt><dd>{acq.vendor ?? '-'}</dd>
            <dt className="text-muted-foreground">{tx('Taxes')}</dt><dd>{acq.taxes ? formatCurrency(acq.taxes) : '-'}</dd>
            <dt className="text-muted-foreground">{tx('Freight')}</dt><dd>{acq.freight ? formatCurrency(acq.freight) : '-'}</dd>
            <dt className="text-muted-foreground">{tx('Installation Cost')}</dt><dd>{acq.installationCost ? formatCurrency(acq.installationCost) : '-'}</dd>
            <dt className="text-muted-foreground">{tx('Other Costs')}</dt><dd>{acq.otherCosts ? formatCurrency(acq.otherCosts) : '-'}</dd>
            <dt className="text-muted-foreground">{tx('Capitalized Cost')}</dt><dd className="font-bold">{acq.capitalizedCost ? formatCurrency(acq.capitalizedCost) : '-'}</dd>
            {acq.currencyId && <><dt className="text-muted-foreground">{tx('Currency')}</dt><dd>{currencyName(acq.currencyId)} @ {acq.exchangeRate}</dd></>}
            <dt className="text-muted-foreground">{tx('Date')}</dt><dd>{acq.acquisitionDate ? new Date(acq.acquisitionDate).toLocaleDateString() : '-'}</dd>
            <dt className="text-muted-foreground">{tx('General ledger')}</dt>
            <dd>{acq.costAlreadyPosted ? tx('Cost already posted elsewhere (no entry)') : acq.journalEntryId ? <Link className="text-primary hover:underline" to={`/journal-entries/${acq.journalEntryId}`}>{tx('Capitalisation entry')}</Link> : '-'}</dd>
            {acq.notes && <><dt className="text-muted-foreground">{tx('Notes')}</dt><dd>{acq.notes}</dd></>}
          </dl>
        </CardContent></Card>
      ) : <p className="text-muted-foreground">{tx('No acquisition record. Recording it puts the asset on the books (Dr asset cost / Cr asset clearing, cleared by the supplier\'s bill).')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Acquisition Details')}</DialogTitle></DialogHeader>
          <form onSubmit={form.handleSubmit(async (v) => {
            try {
              await upsert.mutateAsync({ assetId, data: {
                vendor: v.vendor || undefined, notes: v.notes || undefined, taxes: n(v.taxes), freight: n(v.freight), installationCost: n(v.installationCost),
                otherCosts: n(v.otherCosts), capitalizedCost: n(v.capitalizedCost), acquisitionDate: v.acquisitionDate || undefined,
                currencyId: v.currencyId || undefined, exchangeRate: v.currencyId ? n(v.exchangeRate) : undefined,
                ...(acq ? {} : { costAlreadyPosted: v.costAlreadyPosted }),
              } });
              notify.success(tx('Saved'));
              setOpen(false);
            } catch (e) { notify.error(errorText(e)); }
          })} className="space-y-3">
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Vendor')}</Label><Input {...form.register('vendor')} /></div><div><Label>{tx('Date (first month of service)')}</Label><Input type="date" {...form.register('acquisitionDate')} /></div></div>
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Taxes')}</Label><Input type="number" step="0.01" {...form.register('taxes')} /></div><div><Label>{tx('Freight')}</Label><Input type="number" step="0.01" {...form.register('freight')} /></div></div>
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Installation Cost')}</Label><Input type="number" step="0.01" {...form.register('installationCost')} /></div><div><Label>{tx('Other Costs')}</Label><Input type="number" step="0.01" {...form.register('otherCosts')} /></div></div>
            <div><Label>{tx('Capitalized Cost')}</Label><Input type="number" step="0.01" placeholder={tx('Empty: purchase cost + freight + installation + other')} {...form.register('capitalizedCost')} /></div>
            <div className="grid grid-cols-2 gap-3">
              <div>
                <Label>{tx('Currency')}</Label>
                <Select value={form.watch('currencyId')} onValueChange={(v) => form.setValue('currencyId', v)}>
                  <SelectTrigger><SelectValue placeholder={tx('Base currency')} /></SelectTrigger>
                  <SelectContent>
                    <SelectItem value="">{tx('Base currency')}</SelectItem>
                    {(currencies ?? []).filter((c) => (c as { id?: string }).id).map((c) => <SelectItem key={(c as { id?: string }).id} value={(c as { id?: string }).id!}>{c.code} · {c.name}</SelectItem>)}
                  </SelectContent>
                </Select>
              </div>
              {form.watch('currencyId') && <div><Label>{tx('Exchange rate (base per unit)')}</Label><Input type="number" step="any" min="0" {...form.register('exchangeRate')} /></div>}
            </div>
            {!acq && (
              <label className="flex items-start gap-2 text-sm">
                <input type="checkbox" className="mt-1" {...form.register('costAlreadyPosted')} />
                <span>{tx('The cost is already in the asset account (e.g. a supplier bill posted it): record the asset without a journal entry')}</span>
              </label>
            )}
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit" disabled={upsert.isPending}>{tx('Save')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

function AssignmentsTab({ assetId, canEdit }: { assetId: string; canEdit: boolean }) {
  const { data, isLoading } = useAssetAssignments(assetId);
  const create = useCreateAssignment();
  const update = useUpdateAssetRecord();
  const [open, setOpen] = useState(false);
  const form = useForm({ defaultValues: { assignedToId: '', assignedToType: '', assignedToName: '', assignedDate: todayIso(), notes: '' } });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const giveBack = async (id: string) => {
    try { await update.mutateAsync({ assetId, path: `assignments/${id}/return?returnDate=${todayIso()}` }); notify.success(tx('Returned')); } catch (e) { notify.error(errorText(e)); }
  };
  return (
    <div>
      <div className="flex justify-between mb-4"><h3 className="text-lg font-semibold">{tx('Assignments')}</h3>{canEdit && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Assign')}</Button>}</div>
      {data?.length ? data.map((a: any) => (
        <Card key={a.id} className="mb-2"><CardContent className="pt-4 flex justify-between items-center">
          <div><p className="font-medium">{a.assignedToName ?? a.assignedToId ?? tx('Unknown')}</p><p className="text-sm text-muted-foreground">{a.assignedToType?.replace(/_/g, ' ') ?? ''} · {new Date(a.assignedDate).toLocaleDateString()}{a.returnedDate ? ` → ${new Date(a.returnedDate).toLocaleDateString()}` : tx(' (Active)')}</p></div>
          <div className="flex items-center gap-2">
            {a.conditionBefore && <Badge variant="outline">{a.conditionBefore}</Badge>}
            {canEdit && !a.returnedDate && <Button size="sm" variant="outline" onClick={() => void giveBack(a.id)} disabled={update.isPending}>{tx('Return')}</Button>}
          </div>
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No assignments.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Assign Asset')}</DialogTitle></DialogHeader>
          <form onSubmit={form.handleSubmit(async (v) => { try { await create.mutateAsync({ assetId, data: { ...v, assignedDate: v.assignedDate || undefined } }); notify.success(tx('Assigned')); setOpen(false); form.reset(); } catch (e) { notify.error(errorText(e)); } })} className="space-y-3">
            <div><Label>{tx('Assign To (ID)')}</Label><Input {...form.register('assignedToId')} /></div>
            <div><Label>{tx('Type')}</Label><Select value={form.watch('assignedToType')} onValueChange={(v) => form.setValue('assignedToType', v)}><SelectTrigger><SelectValue placeholder={tx('Type')} /></SelectTrigger><SelectContent>{['employee', 'teacher', 'student', 'department', 'branch', 'room', 'vehicle', 'clinic', 'store'].map((t) => <SelectItem key={t} value={t}>{t}</SelectItem>)}</SelectContent></Select></div>
            <div><Label>{tx('Name')}</Label><Input {...form.register('assignedToName')} /></div>
            <div><Label>{tx('Date')}</Label><Input type="date" {...form.register('assignedDate')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit">{tx('Assign')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

function TransfersTab({ assetId, canCreate }: { assetId: string; canCreate: boolean }) {
  const { data, isLoading } = useAssetTransfers(assetId);
  const create = useCreateTransfer();
  const [open, setOpen] = useState(false);
  const form = useForm({ defaultValues: { toLocation: '', reason: '', notes: '' } });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  return (
    <div>
      <div className="flex justify-between mb-4"><h3 className="text-lg font-semibold">{tx('Transfers')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Transfer')}</Button>}</div>
      {data?.length ? data.map((t: any) => (
        <Card key={t.id} className="mb-2"><CardContent className="pt-4">
          <div className="flex justify-between"><p className="font-medium">{t.fromLocation ?? '?'} → {t.toLocation ?? '?'}</p><span className="text-sm text-muted-foreground">{new Date(t.transferDate).toLocaleDateString()}</span></div>
          {t.reason && <p className="text-sm text-muted-foreground">{t.reason}</p>}
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No transfers.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Transfer Asset')}</DialogTitle></DialogHeader>
          <form onSubmit={form.handleSubmit(async (v) => { try { await create.mutateAsync({ assetId, data: v }); notify.success(tx('Transferred')); setOpen(false); form.reset(); } catch (e: any) { notify.error(errorText(e)); } })} className="space-y-3">
            <div><Label>{tx('To Location')}</Label><Input {...form.register('toLocation')} /></div>
            <div><Label>{tx('Reason')}</Label><Input {...form.register('reason')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit">{tx('Transfer')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

/**
 * ADR-S103: the months of the asset. A run writes the months due (drafts, or posted once they have ended); months are
 * posted in order, and only the latest posted month can be reversed.
 */
function DepreciationTab({ assetId, book, disposed, unitsOfProduction, totalUnits }: { assetId: string; book?: AssetBook; disposed: boolean; unitsOfProduction: boolean; totalUnits: string | null }) {
  const { data, isLoading } = useAssetDepreciation(assetId);
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canRun = hasPermission(PERMISSIONS.assetDepreciation.run);
  const canReverse = hasPermission(PERMISSIONS.assetDepreciation.approve);
  const run = useRunDepreciation();
  const post = usePostDepreciation();
  const reverse = useReverseDepreciation();
  const [period, setPeriod] = useState(lastEndedMonth());
  const [reversing, setReversing] = useState<string | null>(null);
  const rows = useMemo(() => [...(data ?? [])].sort((a, b) => a.period.localeCompare(b.period)), [data]);
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const firstDraft = rows.find((d) => !d.isPosted);
  const lastPosted = [...rows].reverse().find((d) => d.isPosted);
  const onBooks = !!book?.capitalised;

  const doRun = async (postEntries: boolean) => {
    try {
      const r = await run.mutateAsync({ period, postEntries, assetId });
      if (r.entries.length === 0) notify.info(r.skipped[0]?.reason ?? tx('Nothing is due through {{p}}', { p: period }));
      else notify.success(postEntries ? tx('Depreciation posted') : tx('Depreciation drafts written'));
      if (r.entries.length > 0 && r.skipped.length) notify.warning(r.skipped.map((s) => s.reason).join('; '));
    } catch (e) { notify.error(errorText(e)); }
  };
  const doPost = async (id: string) => {
    try { await post.mutateAsync({ assetId, id }); notify.success(tx('Posted')); } catch (e) { notify.error(errorText(e)); }
  };
  const doReverse = async () => {
    const id = reversing;
    setReversing(null);
    if (!id) return;
    try { await reverse.mutateAsync({ assetId, id }); notify.success(tx('Depreciation reversed')); } catch (e) { notify.error(errorText(e)); }
  };

  return (
    <div>
      {unitsOfProduction && <UsagePanel assetId={assetId} totalUnits={totalUnits} />}
      {canRun && onBooks && !disposed && (
        <Card className="mb-4"><CardContent className="flex flex-wrap items-end gap-3 pt-4">
          <div><Label>{tx('Through month')}</Label><Input type="month" value={period} onChange={(e) => setPeriod(e.target.value)} /></div>
          <Button variant="outline" onClick={() => void doRun(false)} disabled={!period || run.isPending}>{tx('Write drafts')}</Button>
          <Button onClick={() => void doRun(true)} disabled={!period || run.isPending}>{tx('Run and post')}</Button>
          <p className="w-full text-xs text-muted-foreground">{tx('Only months that have ended are posted; each is dated at its month end (today when that period is closed). For every asset at once use Fixed assets → Run depreciation.')}</p>
        </CardContent></Card>
      )}
      {!onBooks && !disposed && <p className="mb-4 text-sm text-amber-700">{tx('Not on the books: record the acquisition (or import the opening balance) before depreciating.')}</p>}
      <h3 className="text-lg font-semibold mb-4">{tx('Depreciation Schedule')}</h3>
      {rows.length ? (
        <div className="space-y-2">
          <div className="grid grid-cols-5 gap-4 text-sm font-medium text-muted-foreground px-2">
            <span>{tx('Period')}</span><span className="text-right">{tx('Amount')}</span><span className="text-right">{tx('Accumulated')}</span><span className="text-right">{tx('Book Value')}</span><span />
          </div>
          {rows.map((d) => (
            <div key={d.id} className="grid grid-cols-5 items-center gap-4 text-sm bg-card border rounded-lg px-3 py-2">
              <span>{d.period}{d.isPosted ? <Badge className="ml-2 bg-green-100 text-green-800" variant="outline">{tx('Posted')}</Badge> : <Badge className="ml-2" variant="outline">{tx('Draft')}</Badge>}</span>
              <span className="text-right">{formatCurrency(d.depreciationAmount)}</span>
              <span className="text-right">{formatCurrency(d.accumulatedDepr)}</span>
              <span className="text-right font-medium">{formatCurrency(d.bookValue)}</span>
              <span className="text-right">
                {canRun && !disposed && d.id === firstDraft?.id && d.period <= lastEndedMonth() && <Button size="sm" variant="outline" onClick={() => void doPost(d.id)} disabled={post.isPending}>{tx('Post')}</Button>}
                {canReverse && !disposed && d.id === lastPosted?.id && <Button size="sm" variant="ghost" onClick={() => setReversing(d.id)} disabled={reverse.isPending}>{tx('Reverse')}</Button>}
                {d.journalEntryId && <Link className="ml-2 text-xs text-primary hover:underline" to={`/journal-entries/${d.journalEntryId}`}>{tx('Entry')}</Link>}
              </span>
            </div>
          ))}
        </div>
      ) : <p className="text-muted-foreground">{tx('No depreciation entries yet.')}</p>}
      <Confirm open={!!reversing} onClose={() => setReversing(null)} onConfirm={() => void doReverse()} title={tx('Reverse this month?')}
        description={tx('Its journal entry is reversed and the month becomes due again. Only the latest posted month can be reversed; later drafts are dropped.')} />
    </div>
  );
}

/** Units-of-production usage: one entry per month, required before that month is depreciated. */
function UsagePanel({ assetId, totalUnits }: { assetId: string; totalUnits: string | null }) {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canRecord = hasPermission(PERMISSIONS.assetDepreciation.run);
  const { data } = useAssetUsage(assetId);
  const record = useRecordAssetUsage();
  const form = useForm<{ period: string; units: string; notes: string }>({ defaultValues: { period: localDay().slice(0, 7), units: '', notes: '' } });
  const onSubmit = async (values: { period: string; units: string; notes: string }) => {
    try {
      await record.mutateAsync({ assetId, data: { period: values.period, units: Number(values.units), notes: values.notes || undefined } });
      notify.success(tx('Usage recorded'));
      form.reset({ period: values.period, units: '', notes: '' });
    } catch (err: any) { notify.error(errorText(err)); }
  };
  return (
    <div className="mb-6 space-y-3">
      <h3 className="text-lg font-semibold">{tx('Usage (units of production)')}</h3>
      {!totalUnits && <p className="text-sm text-amber-700">{tx('Set the asset\'s total units; until then depreciation runs skip it.')}</p>}
      {canRecord && (
        <form onSubmit={form.handleSubmit(onSubmit)} className="flex flex-wrap items-end gap-2">
          <div><Label>{tx('Month')}</Label><Input type="month" {...form.register('period', { required: true })} /></div>
          <div><Label>{tx('Units')}</Label><Input type="number" step="any" min="0" {...form.register('units', { required: true })} /></div>
          <div className="flex-1 min-w-[10rem]"><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
          <Button type="submit" disabled={record.isPending}>{tx('Record')}</Button>
        </form>
      )}
      {data?.length ? (
        <div className="space-y-1">
          {data.map((u) => (
            <div key={u.id} className="grid grid-cols-3 gap-4 text-sm bg-card border rounded-lg px-3 py-2">
              <span>{u.period}</span><span className="text-right">{u.units}{totalUnits ? ` / ${totalUnits}` : ''}</span><span className="text-muted-foreground">{u.notes}</span>
            </div>
          ))}
        </div>
      ) : <p className="text-sm text-muted-foreground">{tx('No usage recorded yet.')}</p>}
    </div>
  );
}

function MaintenanceTab({ assetId, canCreate, canEdit }: { assetId: string; canCreate: boolean; canEdit: boolean }) {
  const { data, isLoading } = useAssetMaintenance(assetId);
  const create = useCreateMaintenance();
  const update = useUpdateMaintenance();
  const [open, setOpen] = useState(false);
  const form = useForm({ defaultValues: { title: '', maintenanceType: 'preventive', scheduledDate: '', cost: '', notes: '' } });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const setStatus = async (id: string, status: 'in_progress' | 'completed' | 'cancelled') => {
    try {
      await update.mutateAsync({ assetId, id, data: status === 'completed' ? { status, completedDate: todayIso() } : { status } });
      notify.success(status === 'completed' ? tx('Maintenance completed') : status === 'cancelled' ? tx('Maintenance cancelled') : tx('Maintenance started'));
    } catch (e) { notify.error(errorText(e)); }
  };
  return (
    <div>
      <div className="flex justify-between mb-4"><h3 className="text-lg font-semibold">{tx('Maintenance')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Schedule')}</Button>}</div>
      <p className="mb-3 text-sm text-muted-foreground">{tx('Depreciation continues while the asset is under maintenance (decision D1).')}</p>
      {data?.length ? data.map((m: any) => (
        <Card key={m.id} className="mb-2"><CardContent className="pt-4 flex justify-between items-center">
          <div><p className="font-medium">{m.title}</p><p className="text-sm text-muted-foreground">{m.maintenanceType.replace(/_/g, ' ')} · {m.scheduledDate ? new Date(m.scheduledDate).toLocaleDateString() : ''}{m.cost ? ` · ${formatCurrency(m.cost)}` : ''}</p></div>
          <div className="flex items-center gap-2">
            <Badge>{m.status?.replace(/_/g, ' ')}</Badge>
            {canEdit && m.status === 'scheduled' && <Button size="sm" variant="ghost" onClick={() => void setStatus(m.id, 'in_progress')} disabled={update.isPending}>{tx('Start')}</Button>}
            {canEdit && (m.status === 'scheduled' || m.status === 'in_progress') && (
              <>
                <Button size="sm" variant="outline" onClick={() => void setStatus(m.id, 'completed')} disabled={update.isPending}>{tx('Complete')}</Button>
                <Button size="sm" variant="ghost" onClick={() => void setStatus(m.id, 'cancelled')} disabled={update.isPending}>{tx('Cancel')}</Button>
              </>
            )}
          </div>
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No maintenance records.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Schedule Maintenance')}</DialogTitle></DialogHeader>
          <form onSubmit={form.handleSubmit(async (v) => { try { await create.mutateAsync({ assetId, data: { ...v, cost: v.cost ? Number(v.cost) : undefined, scheduledDate: v.scheduledDate || undefined, notes: v.notes || undefined } }); notify.success(tx('Scheduled')); setOpen(false); form.reset(); } catch (e) { notify.error(errorText(e)); } })} className="space-y-3">
            <div><Label>{tx('Title *')}</Label><Input {...form.register('title', { required: true })} /></div>
            <div><Label>{tx('Type')}</Label><Select value={form.watch('maintenanceType')} onValueChange={(v) => form.setValue('maintenanceType', v)}><SelectTrigger><SelectValue /></SelectTrigger><SelectContent>{['preventive', 'corrective', 'emergency', 'scheduled', 'calibration'].map((t) => <SelectItem key={t} value={t}>{t}</SelectItem>)}</SelectContent></Select></div>
            <div><Label>{tx('Date')}</Label><Input type="date" {...form.register('scheduledDate')} /></div>
            <div><Label>{tx('Cost')}</Label><Input type="number" step="0.01" {...form.register('cost')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit">{tx('Save')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

function WarrantyTab({ assetId, canCreate }: { assetId: string; canCreate: boolean }) {
  const { data, isLoading } = useAssetWarranties(assetId);
  const create = useCreateWarranty();
  const [open, setOpen] = useState(false);
  const form = useForm({ defaultValues: { warrantyStart: '', warrantyEnd: '', vendor: '', coverage: '', notes: '' } });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  return (
    <div>
      <div className="flex justify-between mb-4"><h3 className="text-lg font-semibold">{tx('Warranties')}</h3>{canCreate && <Button size="sm" onClick={() => setOpen(true)}><Plus className="mr-2 h-4 w-4" />{tx('Add Warranty')}</Button>}</div>
      {data?.length ? data.map((w: any) => (
        <Card key={w.id} className="mb-2"><CardContent className="pt-4">
          <div className="flex justify-between"><p className="font-medium">{w.vendor ?? tx('Warranty')}</p><span className="text-sm text-muted-foreground">{new Date(w.warrantyStart).toLocaleDateString()} - {new Date(w.warrantyEnd).toLocaleDateString()}</span></div>
          {w.coverage && <p className="text-sm text-muted-foreground">{w.coverage}</p>}
        </CardContent></Card>
      )) : <p className="text-muted-foreground">{tx('No warranties.')}</p>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Add Warranty')}</DialogTitle></DialogHeader>
          <form onSubmit={form.handleSubmit(async (v) => { try { await create.mutateAsync({ assetId, data: v }); notify.success(tx('Saved')); setOpen(false); form.reset(); } catch (e: any) { notify.error(errorText(e)); } })} className="space-y-3">
            <div className="grid grid-cols-2 gap-3"><div><Label>{tx('Start *')}</Label><Input type="date" {...form.register('warrantyStart')} /></div><div><Label>{tx('End *')}</Label><Input type="date" {...form.register('warrantyEnd')} /></div></div>
            <div><Label>{tx('Vendor')}</Label><Input {...form.register('vendor')} /></div>
            <div><Label>{tx('Coverage')}</Label><Input {...form.register('coverage')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <DialogFooter><Button type="submit">{tx('Save')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}

/**
 * Disposal (D3): a cash sale puts the proceeds on a bank / cash account; a credit sale books them on the disposal
 * clearing account and raises a draft invoice to the buyer, which clears it. The depreciation due before the disposal
 * month is posted first (D2). A disposal can be reversed while its invoice is still a draft.
 */
function DisposalTab({ assetId, assetName, canDispose, book }: { assetId: string; assetName: string; canDispose: boolean; book?: AssetBook }) {
  const { data, isLoading } = useAssetDisposal(assetId);
  const create = useCreateDisposal();
  const reverse = useReverseDisposal();
  const { data: cash } = useCashAccounts();
  const { data: taxes } = useTaxes({ pageSize: 200 });
  const [open, setOpen] = useState(false);
  const [reversing, setReversing] = useState(false);
  const [buyerName, setBuyerName] = useState('');
  const form = useForm({ defaultValues: { disposalMethod: 'sold', disposalDate: todayIso(), disposalValue: '', proceedsMode: 'cash', proceedsAccountId: '', buyerId: '', taxId: '', reason: '', notes: '' } });
  if (isLoading) return <div className="text-muted-foreground">{tx('Loading...')}</div>;
  const salesTaxes = (taxes?.data ?? []).filter((t) => t.isActive && t.type !== 'withholding' && !t.reverseCharge);
  const value = Number(form.watch('disposalValue') || 0);
  const mode = form.watch('proceedsMode');
  const doReverse = async () => {
    setReversing(false);
    try { await reverse.mutateAsync({ assetId }); notify.success(tx('Disposal reversed')); } catch (e) { notify.error(errorText(e)); }
  };
  if (data) return (
    <Card><CardContent className="space-y-2 pt-6">
      <p className="text-lg font-semibold text-red-600">{tx('Disposed (')}{data.disposalMethod?.replace(/_/g, ' ')})</p>
      <p className="text-sm text-muted-foreground">{new Date(data.disposalDate).toLocaleDateString()}{data.disposalValue ? tx(' · Value: {{v1}}', { v1: formatCurrency(data.disposalValue) }) : ''}{data.bookValueAtDisposal ? tx(' · Book value: {{v}}', { v: formatCurrency(data.bookValueAtDisposal) }) : ''}{data.gainLoss ? tx(' · Gain/Loss: {{v1}}', { v1: formatCurrency(data.gainLoss) }) : ''}</p>
      {data.reason && <p className="text-sm">{data.reason}</p>}
      <div className="flex flex-wrap gap-3 text-sm">
        {data.journalEntryId && <Link className="text-primary hover:underline" to={`/journal-entries/${data.journalEntryId}`}>{tx('Disposal entry')}</Link>}
        {data.invoiceId && <Link className="text-primary hover:underline" to={`/invoices/${data.invoiceId}`}>{tx('Buyer invoice (draft until issued)')}</Link>}
      </div>
      {canDispose && <Button variant="outline" onClick={() => setReversing(true)} disabled={reverse.isPending}>{tx('Reverse disposal')}</Button>}
      <Confirm open={reversing} onClose={() => setReversing(false)} onConfirm={() => void doReverse()} title={tx('Reverse this disposal?')}
        description={tx('Its journal entry is reversed, its draft invoice is cancelled and the asset is back on the books with its previous status. Refused once the invoice has been issued.')} />
    </CardContent></Card>
  );
  return (
    <div>
      <p className="text-muted-foreground mb-4">{tx('This asset is not disposed.')}{book?.capitalised ? ` ${tx('Net book value {{v}}.', { v: formatCurrency(book.bookValue) })}` : ` ${tx('Not on the books: the disposal is recorded in the register only.')}`}</p>
      {canDispose && <Button variant="destructive" onClick={() => setOpen(true)}>{tx('Dispose Asset')}</Button>}
      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Dispose "')}{assetName}"</DialogTitle></DialogHeader>
          <form onSubmit={form.handleSubmit(async (v) => {
            const amount = v.disposalValue ? Number(v.disposalValue) : undefined;
            const data: Record<string, unknown> = { disposalMethod: v.disposalMethod, disposalDate: v.disposalDate || undefined, disposalValue: amount, reason: v.reason || undefined, notes: v.notes || undefined };
            if (amount && amount > 0) {
              data.proceedsMode = v.proceedsMode;
              if (v.proceedsMode === 'cash') data.proceedsAccountId = v.proceedsAccountId || undefined;
              else { data.buyerId = v.buyerId || undefined; data.taxId = v.taxId || undefined; }
            }
            try { await create.mutateAsync({ assetId, data }); notify.success(tx('Disposed')); setOpen(false); } catch (e) { notify.error(errorText(e)); }
          })} className="space-y-3">
            <div className="grid grid-cols-2 gap-3">
              <div><Label>{tx('Method')}</Label><Select value={form.watch('disposalMethod')} onValueChange={(v) => form.setValue('disposalMethod', v)}><SelectTrigger><SelectValue /></SelectTrigger><SelectContent>{['sold', 'scrapped', 'donated', 'lost', 'stolen', 'destroyed'].map((m) => <SelectItem key={m} value={m}>{m}</SelectItem>)}</SelectContent></Select></div>
              <div><Label>{tx('Date')}</Label><Input type="date" {...form.register('disposalDate')} /></div>
            </div>
            <div><Label>{tx('Proceeds (excl. tax)')}</Label><Input type="number" min="0" step="0.01" {...form.register('disposalValue')} /></div>
            {value > 0 && (
              <>
                <div className="flex gap-4 text-sm">
                  <label className="flex items-center gap-2"><input type="radio" value="cash" {...form.register('proceedsMode')} />{tx('Paid now (bank / cash)')}</label>
                  <label className="flex items-center gap-2"><input type="radio" value="invoice" {...form.register('proceedsMode')} />{tx('Invoice the buyer')}</label>
                </div>
                {mode === 'cash' ? (
                  <div>
                    <Label>{tx('Received into')}</Label>
                    <Select value={form.watch('proceedsAccountId')} onValueChange={(v) => form.setValue('proceedsAccountId', v)}>
                      <SelectTrigger><SelectValue placeholder={tx('Default cash account')} /></SelectTrigger>
                      <SelectContent>
                        <SelectItem value="">{tx('Default cash account')}</SelectItem>
                        {(cash ?? []).map((a) => <SelectItem key={a.id} value={a.id}>{a.code} · {a.name}</SelectItem>)}
                      </SelectContent>
                    </Select>
                  </div>
                ) : (
                  <>
                    <div><Label>{tx('Buyer *')}</Label><PartnerPicker value={form.watch('buyerId')} label={buyerName} type="customer" onPick={(id, name) => { form.setValue('buyerId', id); setBuyerName(name); }} placeholder={tx('Search customers...')} /></div>
                    <div>
                      <Label>{tx('Tax')}</Label>
                      <Select value={form.watch('taxId')} onValueChange={(v) => form.setValue('taxId', v)}>
                        <SelectTrigger><SelectValue placeholder={tx('No tax')} /></SelectTrigger>
                        <SelectContent>
                          <SelectItem value="">{tx('No tax')}</SelectItem>
                          {salesTaxes.map((t) => <SelectItem key={t.id} value={t.id}>{t.name}</SelectItem>)}
                        </SelectContent>
                      </Select>
                    </div>
                    <p className="text-xs text-muted-foreground">{tx('The proceeds go to the asset disposal clearing account and a draft invoice is raised for the buyer; issuing it clears the account.')}</p>
                  </>
                )}
              </>
            )}
            <div><Label>{tx('Reason')}</Label><Input {...form.register('reason')} /></div>
            <div><Label>{tx('Notes')}</Label><Input {...form.register('notes')} /></div>
            <p className="text-xs text-muted-foreground">{tx('Depreciation due up to the month before the disposal is posted first; the disposal month is not charged.')}</p>
            <DialogFooter><Button type="submit" variant="destructive" disabled={create.isPending || (value > 0 && mode === 'invoice' && !form.watch('buyerId'))}>{tx('Dispose')}</Button></DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}
