import { useState } from 'react';
import { useParams, Link } from 'react-router';
import {
  Wrench, CheckCircle2, X, FileText, ArrowRight, User, Package,
  ClipboardList, History, Paperclip, CreditCard, Stethoscope, BadgeCheck,
} from 'lucide-react';
import {
  useRepairOrder, useTransitionRepairOrder, useAssignTechnician, useAddRepairItem,
  useRemoveRepairItem, useCreateDiagnosis, useCreateRepairQuotation, useApproveQuotation,
  useRejectQuotation, useCreateRepairJob, useStartJob, useCompleteJob, useTestJob,
  useReservePart, useIssuePart, useDeletePart, useBillRepair, useRepairTechnicians,
  useRepairLabourTypes, useAddRepairAttachment, useRemoveRepairAttachment,
} from '@/features/repair/api';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { date, orgCurrencyCode } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { GatePassPanel } from '@/features/gate-pass/GatePassPanel';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { useProductSearch } from '@/features/products/product-search';
import { NO_VARIANT, VariantSelect } from '@/features/products/variant-select';
import { useProductVariantOptions } from '@/features/products/variants-api';
import { locationOption, useStockLocations } from '@/features/inventory/locations';
import { formatCurrency } from '@/lib/utils';

const fmt = (n: number | string) => formatCurrency(n || 0);

const STATUS_STYLES: Record<string, string> = {
  received: 'bg-blue-100 text-blue-800',
  diagnosis: 'bg-violet-100 text-violet-800',
  waiting_approval: 'bg-amber-100 text-amber-800',
  approved: 'bg-cyan-100 text-cyan-800',
  repairing: 'bg-emerald-100 text-emerald-800',
  testing: 'bg-teal-100 text-teal-800',
  ready_pickup: 'bg-indigo-100 text-indigo-800',
  delivered: 'bg-sky-100 text-sky-800',
  closed: 'bg-muted text-muted-foreground',
  cancelled: 'bg-muted text-muted-foreground',
};

export function RepairOrderDetailPage() {
  const { id } = useParams<{ id: string }>();
  const { data: order, isLoading } = useRepairOrder(id);
  const transition = useTransitionRepairOrder();
  const bill = useBillRepair();

  const [run, setRun] = useState<{ label: string; fn: () => Promise<any> } | null>(null);
  const exec = async (label: string, fn: () => Promise<any>) => {
    setRun({ label, fn });
    try { await fn(); } finally { setRun(null); }
  };

  if (isLoading) return <div className="p-6 text-sm text-muted-foreground">{tx('Loading…')}</div>;
  if (!order) return <div className="p-6 text-sm text-muted-foreground">{tx('Repair order not found.')}</div>;

  const active = !['closed', 'cancelled'].includes(order.status);

  return (
    <div className="space-y-4 p-6">
      <div className="flex items-center gap-2 text-xs text-muted-foreground">
        <Link to="/repair/orders" className="hover:text-foreground">{tx('Repair')}</Link>
        <span>/</span>
        <span className="text-foreground">{order.repairNumber}</span>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Wrench className="h-5 w-5 text-primary" />
          <div>
            <div className="flex items-center gap-2">
              <h1 className="text-xl font-semibold">{order.repairNumber}</h1>
              <Badge variant="outline" className={STATUS_STYLES[order.status] ?? ''}>{order.status.replace(/_/g, ' ')}</Badge>
              <Badge variant="outline">{order.orderType.replace(/_/g, ' ')} · {order.priority}</Badge>
            </div>
            <p className="text-sm text-muted-foreground">
              {order.itemType ?? tx('Item')}{order.brand ? ` · ${order.brand} ${order.model ?? ''}` : ''}
              {order.serialNumber ? tx(' · SN {{serialNumber}}', { serialNumber: order.serialNumber }) : ''}
              {order.imei ? tx(' · IMEI {{imei}}', { imei: order.imei }) : ''}
              {order.plateNumber ? tx(' · Plate {{plateNumber}}', { plateNumber: order.plateNumber }) : ''}
              {order.vin ? tx(' · VIN {{vin}}', { vin: order.vin }) : ''}
              {' · '}{order.partner?.name ?? tx('Walk-in')}
            </p>
          </div>
        </div>
        <div className="flex flex-wrap gap-2">
          {active && (
            <>
              {order.status === 'received' && (
                <Button size="sm" onClick={() => exec(tx('Moved to diagnosis'), () => transition.mutateAsync({ id: order.id, dto: { status: 'diagnosis' } }))}>
                  <ArrowRight className="h-4 w-4" /> {tx('Start diagnosis')}
                </Button>
              )}
              {order.status === 'approved' && (
                <Button size="sm" onClick={() => exec(tx('Started repair'), () => transition.mutateAsync({ id: order.id, dto: { status: 'repairing' } }))}>
                  <Wrench className="h-4 w-4" /> {tx('Start repair')}
                </Button>
              )}
              {order.status === 'repairing' && (
                <Button size="sm" onClick={() => exec(tx('Moved to testing'), () => transition.mutateAsync({ id: order.id, dto: { status: 'testing' } }))}>
                  <ClipboardList className="h-4 w-4" /> {tx('Send to testing')}
                </Button>
              )}
              {order.status === 'testing' && (
                <Button size="sm" onClick={() => exec(tx('Ready for pickup'), () => transition.mutateAsync({ id: order.id, dto: { status: 'ready_pickup' } }))}>
                  <CheckCircle2 className="h-4 w-4" /> {tx('Mark ready')}
                </Button>
              )}
              {order.status === 'ready_pickup' && !order.invoiceId && (
                <Button size="sm" onClick={() => exec('Billed', () => bill.mutateAsync({ id: order.id }))}>
                  <CreditCard className="h-4 w-4" /> {tx('Bill customer')}
                </Button>
              )}
              {order.status === 'ready_pickup' && order.invoiceId && (
                <Button size="sm" onClick={() => exec('Delivered', () => transition.mutateAsync({ id: order.id, dto: { status: 'delivered' } }))}>
                  <BadgeCheck className="h-4 w-4" /> {tx('Deliver')}
                </Button>
              )}
              {order.status === 'delivered' && (
                <Button size="sm" onClick={() => exec('Closed', () => transition.mutateAsync({ id: order.id, dto: { status: 'closed' } }))}>
                  <CheckCircle2 className="h-4 w-4" /> {tx('Close')}
                </Button>
              )}
              {!['closed', 'cancelled'].includes(order.status) && order.status !== 'delivered' && (
                <Button size="sm" variant="destructive" onClick={() => exec('Cancelled', () => transition.mutateAsync({ id: order.id, dto: { status: 'cancelled' } }))}>
                  <X className="h-4 w-4" /> {tx('Cancel')}
                </Button>
              )}
            </>
          )}
        </div>
      </div>

      {['ready_pickup', 'delivered', 'closed'].includes(order.status) && <GatePassPanel sourceType="repair" sourceId={order.id} />}

      <OrderTabs order={order} exec={exec} running={run?.label} />
    </div>
  );
}

// Hooks must be called at top level of the component that renders the tabs —
// they're called here (a component) so query keys stay stable.
function OrderTabs({ order, exec, running }: { order: any; exec: (l: string, fn: () => Promise<any>) => void; running?: string }) {
  const assign = useAssignTechnician();
  const addItem = useAddRepairItem();
  const removeItem = useRemoveRepairItem();
  const createDiagnosis = useCreateDiagnosis();
  const createQuotation = useCreateRepairQuotation();
  const approveQuotation = useApproveQuotation();
  const rejectQuotation = useRejectQuotation();
  const createJob = useCreateRepairJob();
  const startJob = useStartJob();
  const completeJob = useCompleteJob();
  const testJob = useTestJob();
  const reservePart = useReservePart();
  const issuePart = useIssuePart();
  const deletePart = useDeletePart();
  const addAttachment = useAddRepairAttachment();
  const removeAttachment = useRemoveRepairAttachment();
  const { data: technicians } = useRepairTechnicians();
  const { data: labourTypes } = useRepairLabourTypes();

  const [itemForm, setItemForm] = useState({ itemType: '', brand: '', model: '', serialNumber: '', problemDescription: '' });
  const [techForm, setTechForm] = useState({ technicianId: '', note: '' });
  const [diagForm, setDiagForm] = useState({ symptoms: '', rootCause: '', faults: '', estimatedCost: '', estimatedTimeHours: '', riskNotes: '' });
  const [quotationLines, setQuotationLines] = useState<any[]>([{ kind: 'labour', description: '', quantity: 1, unitPrice: '' }]);
  const [jobForm, setJobForm] = useState({ technicianId: '', priority: 'medium', deadline: '', estimatedHours: '', instructions: '' });
  const [partForm, setPartForm] = useState({ productId: '', variantId: '', locationId: '', quantity: 1, unitCost: '' });
  // K-review (R7): searched on the server (no silent 500-product cap); a product with variants needs its variant.
  const products = useProductSearch<{ id: string; code?: string | null; name: string }>();
  const partVariants = useProductVariantOptions(partForm.productId || undefined);
  const needsVariant = (partVariants.data?.length ?? 0) > 0 && !partForm.variantId;
  const { locations, footer: locationsFooter } = useStockLocations();
  const locationName = (id?: string | null) => (id ? locations?.find((l) => l.id === id)?.name ?? id.slice(0, 8) : null);
  const [attachForm, setAttachForm] = useState({ kind: 'before', caption: '', fileId: '' });

  const items = order.items ?? [];
  const quotation = order.quotation;
  const diagnosis = order.diagnosis;
  const jobs = order.jobs ?? [];
  const parts = order.parts ?? [];
  const history = order.history ?? [];
  const attachments = order.attachments ?? [];

  const setItem = (k: string, v: string) => setItemForm((f) => ({ ...f, [k]: v }));
  const setDiag = (k: string, v: string) => setDiagForm((f) => ({ ...f, [k]: v }));
  const setJob = (k: string, v: string) => setJobForm((f) => ({ ...f, [k]: v }));
  const setPart = (k: string, v: string) => setPartForm((f) => ({ ...f, [k]: v }));
  const setAttach = (k: string, v: string) => setAttachForm((f) => ({ ...f, [k]: v }));
  const setLine = (i: number, k: string, v: string) =>
    setQuotationLines((lines) => lines.map((l, idx) => (idx === i ? { ...l, [k]: v } : l)));

  const submitItem = () => exec(tx('Item added'), () => addItem.mutateAsync({ id: order.id, dto: itemForm }));
  const submitTech = () => exec(tx('Technician assigned'), () => assign.mutateAsync({ id: order.id, dto: techForm }));
  const submitDiagnosis = () =>
    exec(tx('Diagnosis saved'), () =>
      createDiagnosis.mutateAsync({
        id: order.id,
        dto: {
          ...diagForm,
          faults: diagForm.faults ? diagForm.faults.split('\n').map((s) => s.trim()).filter(Boolean) : [],
          estimatedCost: diagForm.estimatedCost ? Number(diagForm.estimatedCost) : undefined,
          estimatedTimeHours: diagForm.estimatedTimeHours ? Number(diagForm.estimatedTimeHours) : undefined,
        },
      }));
  const submitQuotation = () =>
    exec(tx('Quotation created'), () =>
      createQuotation.mutateAsync({
        id: order.id,
        dto: {
          lines: quotationLines.map((l, i) => ({
            kind: l.kind,
            description: l.description,
            quantity: Number(l.quantity) || 1,
            unitPrice: Number(l.unitPrice) || 0,
            lineNumber: i + 1,
          })),
        },
      }));
  const submitJob = () =>
    exec(tx('Job created'), () =>
      createJob.mutateAsync({
        id: order.id,
        dto: {
          ...jobForm,
          deadline: jobForm.deadline ? new Date(jobForm.deadline).toISOString() : undefined,
          estimatedHours: jobForm.estimatedHours ? Number(jobForm.estimatedHours) : undefined,
          technicianId: jobForm.technicianId || undefined,
        },
      }));
  const submitPart = () =>
    exec(tx('Part reserved'), () =>
      reservePart.mutateAsync({
        id: order.id,
        dto: {
          productId: partForm.productId,
          // K-review 2 (N-3): "No variant" reserves the stock held without one (the server checks it exists).
          variantId: partForm.variantId && partForm.variantId !== NO_VARIANT ? partForm.variantId : undefined,
          // K4 (X-11): with a location the reservation holds the stock until the part is issued or removed.
          locationId: partForm.locationId || undefined,
          quantity: Number(partForm.quantity) || 1,
          unitCost: partForm.unitCost ? Number(partForm.unitCost) : undefined,
        },
      }));
  const submitAttach = () => exec(tx('Attachment added'), () => addAttachment.mutateAsync({ id: order.id, dto: attachForm }));

  return (
    <Tabs defaultValue="overview">
      <TabsList>
        <TabsTrigger value="overview">{tx('Overview')}</TabsTrigger>
        <TabsTrigger value="items">{tx('Items (')}{items.length})</TabsTrigger>
        <TabsTrigger value="diagnosis">{tx('Diagnosis')}</TabsTrigger>
        <TabsTrigger value="quotation">{tx('Quotation')}</TabsTrigger>
        <TabsTrigger value="jobs">{tx('Jobs (')}{jobs.length})</TabsTrigger>
        <TabsTrigger value="parts">{tx('Parts (')}{parts.length})</TabsTrigger>
        <TabsTrigger value="attachments">{tx('Photos (')}{attachments.length})</TabsTrigger>
        <TabsTrigger value="history">{tx('History')}</TabsTrigger>
      </TabsList>

      {/* ── Overview ─────────────────────────────────────────────── */}
      <TabsContent value="overview" className="space-y-4">
        <div className="grid gap-4 lg:grid-cols-3">
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Order details')}</CardTitle></CardHeader>
            <CardContent className="grid grid-cols-2 gap-x-4 gap-y-2 p-4 text-sm">
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Type')}</dt><dd className="text-right">{order.orderType.replace(/_/g, ' ')}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Priority')}</dt><dd className="text-right capitalize">{order.priority}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Due date')}</dt><dd className="text-right">{order.dueDate ? date(order.dueDate) : '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Received')}</dt><dd className="text-right">{order.receivedAt ? date(order.receivedAt) : '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Technician')}</dt><dd className="text-right">{order.technician?.name ?? '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Quotation')}</dt><dd className="text-right">{order.quotation?.quotationNumber ?? '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Invoice')}</dt><dd className="text-right">{order.invoiceId ? order.invoiceId.slice(0, 8) : '—'}</dd>
            </CardContent>
          </Card>
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Item')}</CardTitle></CardHeader>
            <CardContent className="grid grid-cols-2 gap-x-4 gap-y-2 p-4 text-sm">
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Item type')}</dt><dd className="text-right">{order.itemType ?? '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Brand / model')}</dt><dd className="text-right">{order.brand ? `${order.brand} ${order.model ?? ''}` : '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Serial')}</dt><dd className="text-right">{order.serialNumber ?? '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('IMEI')}</dt><dd className="text-right">{order.imei ?? '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Asset tag')}</dt><dd className="text-right">{order.assetTag ?? '—'}</dd>
              <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Plate / VIN')}</dt><dd className="text-right">{order.plateNumber ?? order.vin ?? '—'}</dd>
            </CardContent>
          </Card>
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Problem & totals')}</CardTitle></CardHeader>
            <CardContent className="space-y-3 p-4 text-sm">
              <p className="text-muted-foreground">{order.problemDescription ?? tx('No problem description.')}</p>
              <div className="space-y-1 border-t pt-2">
                <div className="flex justify-between"><span className="text-muted-foreground">{tx('Labour')}</span><span>{fmt(order.labourTotal)}</span></div>
                <div className="flex justify-between"><span className="text-muted-foreground">{tx('Parts')}</span><span>{fmt(order.partsTotal)}</span></div>
                <div className="flex justify-between"><span className="text-muted-foreground">{tx('Tax')}</span><span>{fmt(order.taxTotal)}</span></div>
                <div className="flex justify-between font-semibold"><span>{tx('Total')}</span><span>{fmt(order.totalAmount)}</span></div>
              </div>
            </CardContent>
          </Card>
        </div>

        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Assign technician')}</CardTitle></CardHeader>
          <CardContent className="flex flex-wrap items-end gap-3 p-4">
            <div className="min-w-52 flex-1">
              <Label>{tx('Technician')}</Label>
              <select value={techForm.technicianId} onChange={(e) => setTechForm((f) => ({ ...f, technicianId: e.target.value }))} className="w-full rounded-md border bg-card px-3 py-2 text-sm">
                <option value="">{tx('— Unassigned —')}</option>
                {(technicians?.items ?? technicians ?? []).map((t: any) => (
                  <option key={t.id} value={t.id}>{t.name}</option>
                ))}
              </select>
            </div>
            <Button size="sm" onClick={submitTech} disabled={!!running || !techForm.technicianId}>
              <User className="h-4 w-4" /> {tx('Assign')}
            </Button>
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── Items ────────────────────────────────────────────────── */}
      <TabsContent value="items" className="space-y-4">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Devices / equipment on this order')}</CardTitle></CardHeader>
          <CardContent className="p-0">
            <div className="divide-y">
              {items.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No items — the header item serves as the primary device.')}</p>}
              {items.map((it: any) => (
                <div key={it.id} className="flex items-center justify-between px-4 py-3">
                  <div>
                    <p className="text-sm font-medium">{it.itemType ?? tx('Item')} {it.brand ? `· ${it.brand} ${it.model ?? ''}` : ''}</p>
                    <p className="text-xs text-muted-foreground">
                      {it.serialNumber ? tx('SN {{serialNumber}} · ', { serialNumber: it.serialNumber }) : ''}{it.imei ? tx('IMEI {{imei}} · ', { imei: it.imei }) : ''}{it.problemDescription ?? ''}
                    </p>
                  </div>
                  <Button size="sm" variant="ghost" onClick={() => exec(tx('Item removed'), () => removeItem.mutateAsync(it.id))}>
                    <X className="h-4 w-4" />
                  </Button>
                </div>
              ))}
            </div>
          </CardContent>
        </Card>
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Add item')}</CardTitle></CardHeader>
          <CardContent className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-5">
            <Input placeholder={tx('Type (phone, laptop…)')} value={itemForm.itemType} onChange={(e) => setItem('itemType', e.target.value)} />
            <Input placeholder={tx('Brand')} value={itemForm.brand} onChange={(e) => setItem('brand', e.target.value)} />
            <Input placeholder={tx('Model')} value={itemForm.model} onChange={(e) => setItem('model', e.target.value)} />
            <Input placeholder={tx('Serial')} value={itemForm.serialNumber} onChange={(e) => setItem('serialNumber', e.target.value)} />
            <Button size="sm" onClick={submitItem} disabled={!!running}>{tx('Add')}</Button>
            <Input className="sm:col-span-5" placeholder={tx('Problem description')} value={itemForm.problemDescription} onChange={(e) => setItem('problemDescription', e.target.value)} />
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── Diagnosis ────────────────────────────────────────────── */}
      <TabsContent value="diagnosis" className="space-y-4">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Diagnosis')} {diagnosis ? tx('· updated {{v1}}', { v1: date(diagnosis.updatedAt) }) : ''}</CardTitle></CardHeader>
          <CardContent className="space-y-3 p-4">
            {diagnosis ? (
              <div className="grid grid-cols-1 gap-x-6 gap-y-2 text-sm sm:grid-cols-2">
                <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Symptoms')}</dt><dd>{diagnosis.symptoms ?? '—'}</dd>
                <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Root cause')}</dt><dd>{diagnosis.rootCause ?? '—'}</dd>
                <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Faults')}</dt><dd>{(diagnosis.faults ?? []).join(', ') || '—'}</dd>
                <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Est. cost')}</dt><dd>{diagnosis.estimatedCost ? fmt(diagnosis.estimatedCost) : '—'}</dd>
                <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Est. time')}</dt><dd>{diagnosis.estimatedTimeHours ? `${diagnosis.estimatedTimeHours} h` : '—'}</dd>
                <dt className="text-xs uppercase tracking-wide text-muted-foreground">{tx('Risks')}</dt><dd>{diagnosis.riskNotes ?? '—'}</dd>
              </div>
            ) : (
              <p className="text-sm text-muted-foreground">{tx('No diagnosis yet.')}</p>
            )}
          </CardContent>
        </Card>
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Record diagnosis')}</CardTitle></CardHeader>
          <CardContent className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-3">
            <Input className="sm:col-span-3" placeholder={tx('Symptoms')} value={diagForm.symptoms} onChange={(e) => setDiag('symptoms', e.target.value)} />
            <Input className="sm:col-span-3" placeholder={tx('Root cause')} value={diagForm.rootCause} onChange={(e) => setDiag('rootCause', e.target.value)} />
            <textarea className="rounded-md border bg-card px-3 py-2 text-sm sm:col-span-3" rows={2} placeholder={tx('Faults (one per line)')} value={diagForm.faults} onChange={(e) => setDiag('faults', e.target.value)} />
            <Input type="number" placeholder={tx('Est. cost ({{v1}})', { v1: orgCurrencyCode() })} value={diagForm.estimatedCost} onChange={(e) => setDiag('estimatedCost', e.target.value)} />
            <Input type="number" placeholder={tx('Est. time (hours)')} value={diagForm.estimatedTimeHours} onChange={(e) => setDiag('estimatedTimeHours', e.target.value)} />
            <Input placeholder={tx('Risk notes')} value={diagForm.riskNotes} onChange={(e) => setDiag('riskNotes', e.target.value)} />
            <div className="sm:col-span-3">
              <Button size="sm" onClick={submitDiagnosis} disabled={!!running}>
                <Stethoscope className="h-4 w-4" /> {tx('Save diagnosis')}
              </Button>
            </div>
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── Quotation ────────────────────────────────────────────── */}
      <TabsContent value="quotation" className="space-y-4">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Quotation')} {quotation ? tx('· {{quotationNumber}} rev {{revision}}', { quotationNumber: quotation.quotationNumber, revision: quotation.revision }) : ''}</CardTitle></CardHeader>
          <CardContent className="p-0">
            {quotation ? (
              <>
                <div className="flex items-center justify-between px-4 py-3">
                  <Badge variant="outline" className={quotation.status === 'approved' ? 'bg-emerald-100 text-emerald-800' : quotation.status === 'rejected' ? 'bg-red-100 text-red-800' : quotation.status === 'pending' ? 'bg-amber-100 text-amber-800' : 'bg-muted text-muted-foreground'}>
                    {quotation.status}
                  </Badge>
                  <div className="flex gap-2">
                    {quotation.status === 'pending' && (
                      <>
                        <Button size="sm" onClick={() => exec(tx('Quotation approved'), () => approveQuotation.mutateAsync({ id: quotation.id }))}>
                          <BadgeCheck className="h-4 w-4" /> {tx('Approve')}
                        </Button>
                        <Button size="sm" variant="destructive" onClick={() => exec(tx('Quotation rejected'), () => rejectQuotation.mutateAsync({ id: quotation.id }))}>
                          <X className="h-4 w-4" /> {tx('Reject')}
                        </Button>
                      </>
                    )}
                  </div>
                </div>
                <div className="divide-y border-t">
                  {(quotation.lines ?? []).map((l: any) => (
                    <div key={l.id} className="flex items-center justify-between px-4 py-2 text-sm">
                      <div>
                        <p className="font-medium">{l.description}</p>
                        <p className="text-xs text-muted-foreground uppercase">{l.kind} {tx('· qty')} {l.quantity}</p>
                      </div>
                      <span>{fmt(l.amount)}</span>
                    </div>
                  ))}
                </div>
                <div className="flex items-center justify-end gap-6 border-t px-4 py-3 text-sm">
                  <span>{tx('Labour')} <b>{fmt(quotation.labourTotal)}</b></span>
                  <span>{tx('Parts')} <b>{fmt(quotation.partsTotal)}</b></span>
                  <span>{tx('Tax')} <b>{fmt(quotation.taxTotal)}</b></span>
                  <span className="font-semibold">{tx('Total')} <b>{fmt(quotation.totalAmount)}</b></span>
                </div>
              </>
            ) : (
              <p className="p-6 text-sm text-muted-foreground">{tx('No quotation yet — build one below.')}</p>
            )}
          </CardContent>
        </Card>
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Create / revise quotation')}</CardTitle></CardHeader>
          <CardContent className="space-y-3 p-4">
            {quotationLines.map((l, i) => (
              <div key={i} className="grid grid-cols-12 gap-2">
                <select
                  value={l.kind}
                  onChange={(e) => setLine(i, 'kind', e.target.value)}
                  className="col-span-2 rounded-md border bg-card px-2 py-2 text-sm"
                >
                  <option value="labour">{tx('Labour')}</option>
                  <option value="part">{tx('Part')}</option>
                </select>
                <input
                  className="col-span-5 rounded-md border bg-card px-3 py-2 text-sm"
                  placeholder={l.kind === 'labour' ? tx('Description (or labour type)') : tx('Description (or product name)')}
                  value={l.description}
                  onChange={(e) => setLine(i, 'description', e.target.value)}
                />
                <input
                  className="col-span-2 rounded-md border bg-card px-3 py-2 text-sm"
                  type="number"
                  placeholder={tx('Qty')}
                  value={l.quantity}
                  onChange={(e) => setLine(i, 'quantity', e.target.value)}
                />
                <input
                  className="col-span-3 rounded-md border bg-card px-3 py-2 text-sm"
                  type="number"
                  placeholder={tx('Unit price')}
                  value={l.unitPrice}
                  onChange={(e) => setLine(i, 'unitPrice', e.target.value)}
                />
              </div>
            ))}
            <div className="flex gap-2">
              <Button size="sm" variant="outline" onClick={() => setQuotationLines((ls) => [...ls, { kind: 'labour', description: '', quantity: 1, unitPrice: '' }])}>
                {tx('+ Line')}
              </Button>
              <Button size="sm" onClick={submitQuotation} disabled={!!running}>
                <FileText className="h-4 w-4" /> {tx('Create quotation')}
              </Button>
              {labourTypes?.items?.length > 0 && (
                <span className="self-center text-xs text-muted-foreground">
                  {tx('Labour types:')} {(labourTypes.items as any[]).map((t) => t.name).join(', ')}
                </span>
              )}
            </div>
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── Jobs ─────────────────────────────────────────────────── */}
      <TabsContent value="jobs" className="space-y-4">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Work orders')}</CardTitle></CardHeader>
          <CardContent className="p-0">
            <div className="divide-y">
              {jobs.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No jobs yet.')}</p>}
              {jobs.map((j: any) => (
                <div key={j.id} className="flex items-center justify-between px-4 py-3">
                  <div>
                    <p className="text-sm font-medium">{j.jobNumber} · {j.technician?.name ?? tx('Unassigned')}</p>
                    <p className="text-xs text-muted-foreground">
                      {j.status.replace(/_/g, ' ')}{j.priority ? ` · ${j.priority}` : ''}
                      {j.deadline ? tx(' · due {{v1}}', { v1: date(j.deadline) }) : ''}
                      {j.actualHours != null ? ` · ${j.actualHours} h` : j.estimatedHours != null ? tx(' · est {{estimatedHours}} h', { estimatedHours: j.estimatedHours }) : ''}
                    </p>
                  </div>
                  <div className="flex gap-2">
                    {j.status === 'pending' && (
                      <Button size="sm" variant="outline" onClick={() => exec(tx('Job started'), () => startJob.mutateAsync(j.id))}>{tx('Start')}</Button>
                    )}
                    {j.status === 'in_progress' && (
                      <Button size="sm" variant="outline" onClick={() => exec(tx('Job to testing'), () => testJob.mutateAsync(j.id))}>{tx('To testing')}</Button>
                    )}
                    {j.status === 'testing' && (
                      <Button size="sm" onClick={() => exec(tx('Job completed'), () => completeJob.mutateAsync({ id: j.id }))}>
                        <CheckCircle2 className="h-4 w-4" /> {tx('Complete')}
                      </Button>
                    )}
                    <Badge variant="outline">{j.status.replace(/_/g, ' ')}</Badge>
                  </div>
                </div>
              ))}
            </div>
          </CardContent>
        </Card>
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Create job')}</CardTitle></CardHeader>
          <CardContent className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-4">
            <select value={jobForm.technicianId} onChange={(e) => setJob('technicianId', e.target.value)} className="rounded-md border bg-card px-3 py-2 text-sm">
              <option value="">{tx('— Technician —')}</option>
              {(technicians?.items ?? technicians ?? []).map((t: any) => (
                <option key={t.id} value={t.id}>{t.name}</option>
              ))}
            </select>
            <select value={jobForm.priority} onChange={(e) => setJob('priority', e.target.value)} className="rounded-md border bg-card px-3 py-2 text-sm">
              <option value="low">{tx('Low')}</option><option value="medium">{tx('Medium')}</option>
              <option value="high">{tx('High')}</option><option value="urgent">{tx('Urgent')}</option>
            </select>
            <Input type="date" value={jobForm.deadline} onChange={(e) => setJob('deadline', e.target.value)} />
            <Input type="number" placeholder={tx('Est. hours')} value={jobForm.estimatedHours} onChange={(e) => setJob('estimatedHours', e.target.value)} />
            <Input className="sm:col-span-4" placeholder={tx('Instructions')} value={jobForm.instructions} onChange={(e) => setJob('instructions', e.target.value)} />
            <div className="sm:col-span-4">
              <Button size="sm" onClick={submitJob} disabled={!!running}>
                <ClipboardList className="h-4 w-4" /> {tx('Create job')}
              </Button>
            </div>
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── Parts ────────────────────────────────────────────────── */}
      <TabsContent value="parts" className="space-y-4">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Parts reserved / issued')}</CardTitle></CardHeader>
          <CardContent className="p-0">
            <div className="divide-y">
              {parts.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No parts yet.')}</p>}
              {parts.map((p: any) => (
                <div key={p.id} className="flex items-center justify-between px-4 py-3">
                  <div>
                    <p className="text-sm font-medium">{p.product?.name ?? p.productId.slice(0, 8)}</p>
                    <p className="text-xs text-muted-foreground">{tx('Qty')} {p.quantity} · {fmt(p.totalCost)}{p.locationId ? ` · ${locationName(p.locationId)}` : ''}</p>
                  </div>
                  <div className="flex items-center gap-2">
                    {p.status === 'reserved' && (
                      <Button size="sm" variant="outline" disabled={!!running || (!p.locationId && !partForm.locationId)}
                        title={!p.locationId && !partForm.locationId ? tx('Choose a location below to issue from') : undefined}
                        onClick={() => exec(tx('Part issued'), () => issuePart.mutateAsync({
                          id: p.id,
                          dto: p.locationId ? undefined : { locationId: partForm.locationId },
                        }))}>
                        <Package className="h-4 w-4" /> {tx('Issue')}
                      </Button>
                    )}
                    <Badge variant="outline">{p.status}</Badge>
                    <Button size="sm" variant="ghost" onClick={() => exec(tx('Part removed'), () => deletePart.mutateAsync(p.id))}>
                      <X className="h-4 w-4" />
                    </Button>
                  </div>
                </div>
              ))}
            </div>
          </CardContent>
        </Card>
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Reserve part')}</CardTitle></CardHeader>
          <CardContent className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-4">
            <div className="sm:col-span-2">
              <SearchableSelect value={partForm.productId}
                onValueChange={(v) => setPartForm((f) => ({ ...f, productId: v, variantId: '' }))}
                placeholder={tx('Choose a product')} searchPlaceholder={tx('Search by code or name…')}
                options={products.options} onQueryChange={products.onQueryChange} loading={products.loading}
                footer={products.footer} selectedLabel={products.labelOf(partForm.productId)}
                contentClassName={PRODUCT_PICKER_PANEL} />
              <VariantSelect productId={partForm.productId || null} value={partForm.variantId || null}
                onChange={(v) => setPart('variantId', v ?? '')} allowNoVariant />
            </div>
            <SearchableSelect className="sm:col-span-2" value={partForm.locationId} onValueChange={(v) => setPart('locationId', v)}
              placeholder={tx('Reserve from location')} searchPlaceholder={tx('Search locations…')}
              options={(locations ?? []).map(locationOption)} footer={locationsFooter} />
            <Input type="number" placeholder={tx('Qty')} value={partForm.quantity} onChange={(e) => setPart('quantity', e.target.value)} />
            <Input type="number" placeholder={tx('Unit cost (blank = product cost)')} value={partForm.unitCost} onChange={(e) => setPart('unitCost', e.target.value)} />
            <div className="sm:col-span-4">
              <Button size="sm" onClick={submitPart} disabled={!!running || !partForm.productId || !partForm.locationId || needsVariant}
                title={needsVariant ? tx('Choose variant…') : undefined}>
                <Package className="h-4 w-4" /> {tx('Reserve part')}
              </Button>
            </div>
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── Attachments ──────────────────────────────────────────── */}
      <TabsContent value="attachments" className="space-y-4">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Photos & documents')}</CardTitle></CardHeader>
          <CardContent className="p-0">
            <div className="divide-y">
              {attachments.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No attachments.')}</p>}
              {attachments.map((a: any) => (
                <div key={a.id} className="flex items-center justify-between px-4 py-3">
                  <div>
                    <p className="text-sm font-medium capitalize">{a.kind.replace(/_/g, ' ')}{a.caption ? ` · ${a.caption}` : ''}</p>
                    <p className="text-xs text-muted-foreground">{a.fileId ?? tx('No file linked')}</p>
                  </div>
                  <Button size="sm" variant="ghost" onClick={() => exec(tx('Attachment removed'), () => removeAttachment.mutateAsync(a.id))}>
                    <X className="h-4 w-4" />
                  </Button>
                </div>
              ))}
            </div>
          </CardContent>
        </Card>
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Add attachment')}</CardTitle></CardHeader>
          <CardContent className="grid grid-cols-1 gap-3 p-4 sm:grid-cols-4">
            <select value={attachForm.kind} onChange={(e) => setAttach('kind', e.target.value)} className="rounded-md border bg-card px-3 py-2 text-sm">
              <option value="before">{tx('Before repair')}</option>
              <option value="after">{tx('After repair')}</option>
              <option value="damage">{tx('Damage')}</option>
              <option value="receipt">{tx('Receipt')}</option>
              <option value="warranty">{tx('Warranty')}</option>
              <option value="signature">{tx('Signature')}</option>
              <option value="invoice">{tx('Invoice')}</option>
            </select>
            <Input placeholder={tx('Caption')} value={attachForm.caption} onChange={(e) => setAttach('caption', e.target.value)} />
            <Input placeholder={tx('File ID (uploads module)')} value={attachForm.fileId} onChange={(e) => setAttach('fileId', e.target.value)} />
            <Button size="sm" onClick={submitAttach} disabled={!!running}>
              <Paperclip className="h-4 w-4" /> {tx('Add')}
            </Button>
          </CardContent>
        </Card>
      </TabsContent>

      {/* ── History ──────────────────────────────────────────────── */}
      <TabsContent value="history">
        <Card>
          <CardHeader className="bg-muted/30 border-b rounded-t-lg"><CardTitle className="text-sm">{tx('Status history')}</CardTitle></CardHeader>
          <CardContent className="p-0">
            <div className="divide-y">
              {history.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No history.')}</p>}
              {[...history].reverse().map((h: any) => (
                <div key={h.id} className="flex items-center justify-between px-4 py-3">
                  <div className="flex items-center gap-3">
                    <History className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <p className="text-sm">
                        {h.fromStatus ? `${h.fromStatus.replace(/_/g, ' ')} → ` : ''}
                        <b>{h.toStatus.replace(/_/g, ' ')}</b>
                        {h.action ? ` · ${h.action}` : ''}
                      </p>
                      {h.note && <p className="text-xs text-muted-foreground">{h.note}</p>}
                    </div>
                  </div>
                  <span className="text-xs text-muted-foreground">{date(h.changedAt)}</span>
                </div>
              ))}
            </div>
          </CardContent>
        </Card>
      </TabsContent>
    </Tabs>
  );
}
