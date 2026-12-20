import { useState } from 'react';
import { useNavigate, useParams } from 'react-router';
import { toast } from 'sonner';
import { ArrowLeft, CalendarDays, CheckCircle2, Plus, X, Layers, Banknote } from 'lucide-react';
import {
  useRentalAgreement,
  useConfirmAgreement,
  useCheckoutAgreement,
  useCancelAgreement,
  useRentalDeposit,
  useCollectDeposit,
  useRefundDeposit,
  useClassifyDeposit,
  depositKindLabel,
  useExtendLine,
  useSwapUnit,
  useRentalReturns,
} from '@/features/rental/api';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiErrorMessage } from '@/lib/api-error';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import { GatePassPanel } from '@/features/gate-pass/GatePassPanel';
import { companyInstant } from '@/lib/dates';
import { formatCurrency } from '@/lib/utils';

const fmt = (n: number | string) => formatCurrency(n || 0);

const STATUS_STYLES: Record<string, string> = {
  draft: 'bg-muted text-muted-foreground',
  pending_approval: 'bg-amber-100 text-amber-800',
  confirmed: 'bg-blue-100 text-blue-800',
  checked_out: 'bg-emerald-100 text-emerald-800',
  overdue: 'bg-red-100 text-red-800',
  closed: 'bg-muted text-muted-foreground',
  cancelled: 'bg-muted text-muted-foreground',
};

function InfoRow({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="flex items-start gap-4 py-2.5">
      <dt className="w-40 flex-shrink-0 pt-0.5 text-xs font-semibold uppercase tracking-wide text-muted-foreground">{label}</dt>
      <dd className="flex-1 text-sm">{value ?? <span className="text-muted-foreground">—</span>}</dd>
    </div>
  );
}

export function RentalAgreementDetailPage() {
  const { id = '' } = useParams();
  const navigate = useNavigate();
  const { data: agreement } = useRentalAgreement(id);
  const { data: deposit } = useRentalDeposit(id);
  const { data: returnsData } = useRentalReturns({ agreementId: id });
  const confirm = useConfirmAgreement();
  const checkout = useCheckoutAgreement();
  const cancel = useCancelAgreement();
  const collect = useCollectDeposit();
  const refund = useRefundDeposit();
  const classify = useClassifyDeposit();
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.rental.manage));
  const [checkoutKind, setCheckoutKind] = useState<'refundable' | 'advance'>('refundable');
  const [classifyOpen, setClassifyOpen] = useState(false);
  const [classifyKind, setClassifyKind] = useState<'refundable' | 'advance'>('refundable');
  const [classifyReason, setClassifyReason] = useState('');
  const extendLine = useExtendLine();
  const swapUnit = useSwapUnit();

  const [collectOpen, setCollectOpen] = useState(false);
  const [collectAmt, setCollectAmt] = useState('');
  const [refundOpen, setRefundOpen] = useState(false);
  const [refundAmt, setRefundAmt] = useState('');
  const [extendFor, setExtendFor] = useState('');
  const [extendLineId, setExtendLineId] = useState('');

  const lines = agreement?.lines ?? [];
  const returns = returnsData?.items ?? [];

  const run = async (fn: () => Promise<unknown>, msg: string) => {
    try {
      await fn();
      toast.success(msg);
    } catch (e: any) {
      toast.error(e?.response?.data?.message ?? msg + ' failed');
    }
  };

  if (!agreement) {
    return (
      <div className="space-y-4 p-6">
        <button onClick={() => navigate('/rental/agreements')} className="flex items-center gap-2 text-sm text-muted-foreground hover:text-foreground">
          <ArrowLeft className="h-4 w-4" /> {tx('Agreements')}
        </button>
        <p className="text-sm text-muted-foreground">{tx('Loading agreement…')}</p>
      </div>
    );
  }

  return (
    <div className="space-y-4 p-6">
      {/* Breadcrumb */}
      <nav className="flex items-center gap-2 text-sm text-muted-foreground">
        <button onClick={() => navigate('/rental/agreements')} className="hover:text-foreground">{tx('Rentals')}</button>
        <span>/</span>
        <span>{tx('Agreements')}</span>
        <span>/</span>
        <span className="text-foreground">{agreement.agreementNumber}</span>
      </nav>

      {/* Header bar */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <CalendarDays className="h-5 w-5 text-primary" />
          <div>
            <div className="flex items-center gap-2">
              <h1 className="text-xl font-semibold">{agreement.agreementNumber}</h1>
              <Badge variant="outline" className={STATUS_STYLES[agreement.status] ?? ''}>{agreement.status}</Badge>
            </div>
            <p className="text-sm text-muted-foreground">
              {date(agreement.startAt)} → {date(agreement.dueAt)} {tx('· Partner')} {agreement.partnerId.slice(0, 8)}…
            </p>
          </div>
        </div>
        <div className="flex gap-2">
          {agreement.status === 'pending_approval' && (
            <Button size="sm" onClick={() => run(() => confirm.mutateAsync(agreement.id), tx('Agreement confirmed'))}>
              <CheckCircle2 className="h-4 w-4" /> {tx('Confirm')}
            </Button>
          )}
          {agreement.status === 'confirmed' && (
            <>
              <select
                aria-label={tx('Deposit kind')}
                value={checkoutKind}
                onChange={(e) => setCheckoutKind(e.target.value === 'advance' ? 'advance' : 'refundable')}
                className="h-9 rounded-md border bg-card px-2 text-sm"
              >
                <option value="refundable">{tx('Deposit: refundable')}</option>
                <option value="advance">{tx('Deposit: advance (prepaid rent)')}</option>
              </select>
              <Button size="sm" onClick={() => run(() => checkout.mutateAsync({ id: agreement.id, dto: checkoutKind === 'advance' ? { depositKind: 'advance' } : undefined }), tx('Checked out'))}>
                <Layers className="h-4 w-4" /> {tx('Checkout')}
              </Button>
            </>
          )}
          {(agreement.status === 'draft' || agreement.status === 'confirmed') && (
            <Button size="sm" variant="destructive" onClick={() => run(() => cancel.mutateAsync(agreement.id), tx('Agreement cancelled'))}>
              <X className="h-4 w-4" /> {tx('Cancel')}
            </Button>
          )}
        </div>
      </div>

      <GatePassPanel sourceType="rental" sourceId={agreement.id} />

      <Tabs defaultValue="lines">
        <TabsList>
          <TabsTrigger value="lines">{tx('Lines')}</TabsTrigger>
          <TabsTrigger value="deposit">{tx('Deposit')}</TabsTrigger>
          <TabsTrigger value="returns">{tx('Returns (')}{returns.length})</TabsTrigger>
          <TabsTrigger value="summary">{tx('Summary')}</TabsTrigger>
        </TabsList>

        <TabsContent value="lines" className="space-y-4">
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg">
              <CardTitle className="text-sm">{tx('Rental lines')}</CardTitle>
            </CardHeader>
            <CardContent className="p-0">
              <div className="divide-y">
                {lines.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No lines.')}</p>}
                {lines.map((l) => (
                  <div key={l.id} className="flex items-center justify-between px-4 py-3">
                    <div>
                      <p className="text-sm font-medium">{l.product?.name ?? l.productId.slice(0, 8)}</p>
                      <p className="text-xs text-muted-foreground">{tx('Qty')} {l.quantity} · {l.ratePeriod} {tx('· due')} {date(l.dueAt)}</p>
                    </div>
                    <div className="flex items-center gap-3">
                      <span className="text-sm font-medium">{fmt(l.lineTotal)}</span>
                      <div className="flex gap-1">
                        <button
                          className="rounded border px-2 py-1 text-xs hover:bg-muted"
                          onClick={() => { setExtendLineId(l.id); setExtendFor(''); }}
                          title={tx('Extend due date')}
                        >
                          {tx('Extend')}
                        </button>
                        <button
                          className="rounded border px-2 py-1 text-xs hover:bg-muted"
                          onClick={() => {
                            const to = window.prompt('Swap to unit ID (leave empty to pick first available):', '');
                            run(() => swapUnit.mutateAsync({ agreementId: agreement.id, lineId: l.id, toUnitId: to ?? '' }), tx('Unit swapped'));
                          }}
                          title={tx('Swap unit')}
                        >
                          {tx('Swap')}
                        </button>
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            </CardContent>
          </Card>

          {extendLineId && (
            <Card>
              <CardHeader className="bg-muted/30 border-b rounded-t-lg">
                <CardTitle className="text-sm">{tx('Extend line')}</CardTitle>
              </CardHeader>
              <CardContent className="flex items-end gap-2 p-4">
                <label className="flex-1">
                  <span className="mb-1 block text-xs font-medium text-muted-foreground">{tx('New due date')}</span>
                  <input type="date" value={extendFor} onChange={(e) => setExtendFor(e.target.value)} className="w-full rounded-md border bg-card px-3 py-2 text-sm" />
                </label>
                <Button
                  size="sm"
                  onClick={() => run(
                    () => extendLine.mutateAsync({ agreementId: agreement.id, lineId: extendLineId, newDueAt: companyInstant(`${extendFor}T23:59:59`) }),
                    tx('Line extended'),
                  )}
                  disabled={!extendFor}
                >
                  {tx('Apply')}
                </Button>
              </CardContent>
            </Card>
          )}
        </TabsContent>

        <TabsContent value="deposit" className="space-y-4">
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-sm">{tx('Deposit ledger')}</CardTitle>
                {deposit && (
                  <div className="flex items-center gap-2">
                    <Badge variant="outline" className={deposit.kind ? '' : 'bg-amber-100 text-amber-800'}>{depositKindLabel(deposit.kind)}</Badge>
                    {canManage && (
                      <Button size="sm" variant="outline" onClick={() => { setClassifyKind(deposit.kind === 'advance' ? 'advance' : 'refundable'); setClassifyReason(''); setClassifyOpen(true); }}>
                        {tx('Classify')}
                      </Button>
                    )}
                  </div>
                )}
              </div>
              {deposit?.classificationReason && (
                <p className="text-xs text-muted-foreground">{deposit.classificationReason}</p>
              )}
            </CardHeader>
            <CardContent className="p-0">
              <dl className="grid grid-cols-2 gap-4 p-4 lg:grid-cols-4">
                <div className="rounded-lg border p-3">
                  <dt className="text-xs font-semibold uppercase tracking-wide text-muted-foreground">{tx('Collected')}</dt>
                  <dd className="mt-1 text-lg font-semibold">{fmt(deposit?.totalCollected ?? 0)}</dd>
                </div>
                <div className="rounded-lg border p-3">
                  <dt className="text-xs font-semibold uppercase tracking-wide text-muted-foreground">{tx('Applied')}</dt>
                  <dd className="mt-1 text-lg font-semibold">{fmt(deposit?.totalApplied ?? 0)}</dd>
                </div>
                <div className="rounded-lg border p-3">
                  <dt className="text-xs font-semibold uppercase tracking-wide text-muted-foreground">{tx('Refunded')}</dt>
                  <dd className="mt-1 text-lg font-semibold">{fmt(deposit?.totalRefunded ?? 0)}</dd>
                </div>
                <div className="rounded-lg border p-3">
                  <dt className="text-xs font-semibold uppercase tracking-wide text-muted-foreground">{tx('Forfeited')}</dt>
                  <dd className="mt-1 text-lg font-semibold">{fmt(deposit?.totalForfeited ?? 0)}</dd>
                </div>
              </dl>
              <div className="flex gap-2 px-4 pb-4">
                <Button size="sm" variant="outline" onClick={() => setCollectOpen((v) => !v)}>
                  <Plus className="h-4 w-4" /> {tx('Collect')}
                </Button>
                <Button size="sm" variant="outline" onClick={() => setRefundOpen((v) => !v)}>
                  <Banknote className="h-4 w-4" /> {tx('Refund')}
                </Button>
              </div>
              {collectOpen && (
                <div className="flex items-end gap-2 border-t px-4 py-3">
                  <input
                    type="number"
                    placeholder={tx('Amount')}
                    value={collectAmt}
                    onChange={(e) => setCollectAmt(e.target.value)}
                    className="w-40 rounded-md border bg-card px-3 py-2 text-sm"
                  />
                  <Button size="sm" onClick={() => run(() => collect.mutateAsync({ agreementId: agreement.id, method: 'cash', amount: Number(collectAmt) }), tx('Deposit collected'))}>
                    {tx('Collect')}
                  </Button>
                </div>
              )}
              {refundOpen && (
                <div className="flex items-end gap-2 border-t px-4 py-3">
                  <input
                    type="number"
                    placeholder={tx('Amount')}
                    value={refundAmt}
                    onChange={(e) => setRefundAmt(e.target.value)}
                    className="w-40 rounded-md border bg-card px-3 py-2 text-sm"
                  />
                  <Button size="sm" onClick={() => run(() => refund.mutateAsync({ agreementId: agreement.id, method: 'cash', amount: Number(refundAmt) }), tx('Deposit refunded'))}>
                    {tx('Refund')}
                  </Button>
                </div>
              )}
            </CardContent>
          </Card>
        </TabsContent>

        <TabsContent value="returns">
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg">
              <CardTitle className="text-sm">{tx('Returns for this agreement')}</CardTitle>
            </CardHeader>
            <CardContent className="p-0">
              <div className="divide-y">
                {returns.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No returns recorded.')}</p>}
                {returns.map((r) => (
                  <div key={r.id} className="flex items-center justify-between px-4 py-3">
                    <div>
                      <p className="text-sm font-medium">{r.returnNumber}</p>
                      <p className="text-xs text-muted-foreground">{date(r.receivedAt)} · {r.lines.length} {tx('line(s)')}</p>
                    </div>
                    <Badge variant="outline">{r.lines.every((l) => l.isMissing) ? 'missing' : r.lines.some((l) => l.damages.length > 0) ? 'damaged' : 'ok'}</Badge>
                  </div>
                ))}
              </div>
            </CardContent>
          </Card>
        </TabsContent>

        <TabsContent value="summary">
          <Card>
            <CardHeader className="bg-muted/30 border-b rounded-t-lg">
              <CardTitle className="text-sm">{tx('Agreement summary')}</CardTitle>
            </CardHeader>
            <CardContent>
              <dl className="divide-y">
                <InfoRow label={tx('Number')} value={agreement.agreementNumber} />
                <InfoRow label={tx('Status')} value={<Badge variant="outline" className={STATUS_STYLES[agreement.status] ?? ''}>{agreement.status}</Badge>} />
                <InfoRow label={tx('Start')} value={date(agreement.startAt)} />
                <InfoRow label={tx('Due')} value={date(agreement.dueAt)} />
                <InfoRow label={tx('Fees total')} value={fmt(agreement.lines?.reduce((s, l) => s + Number(l.lineTotal), 0) ?? 0)} />
                <InfoRow label={tx('Late fees')} value={fmt(agreement.lateFeeTotal ?? 0)} />
                <InfoRow label={tx('Damage charges')} value={fmt(agreement.damageTotal ?? 0)} />
                <InfoRow label={tx('Deposit applied')} value={fmt(agreement.depositApplied ?? 0)} />
                <InfoRow label={tx('Settlement')} value={fmt(agreement.settlementTotal ?? 0)} />
              </dl>
            </CardContent>
          </Card>
        </TabsContent>
      </Tabs>
      <Dialog open={classifyOpen} onOpenChange={(o) => { if (!classify.isPending) setClassifyOpen(o); }}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>{tx('Classify deposit')} · {agreement.agreementNumber}</DialogTitle>
          </DialogHeader>
          <div className="space-y-3">
            <div className="space-y-1">
              <Label htmlFor="deposit-kind">{tx('Kind')}</Label>
              <select id="deposit-kind" value={classifyKind} onChange={(e) => setClassifyKind(e.target.value === 'advance' ? 'advance' : 'refundable')}
                className="h-9 w-full rounded-md border bg-card px-2 text-sm">
                <option value="refundable">{tx('Refundable security deposit')}</option>
                <option value="advance">{tx('Advance (prepaid rent)')}</option>
              </select>
            </div>
            <div className="space-y-1">
              <Label htmlFor="deposit-reason">{tx('Reason')}</Label>
              <Textarea id="deposit-reason" value={classifyReason} onChange={(e) => setClassifyReason(e.target.value)} />
            </div>
            <p className="text-xs text-muted-foreground">{tx('The classification is audited and drives reporting; it does not move ledger value.')}</p>
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setClassifyOpen(false)} disabled={classify.isPending}>{tx('Cancel')}</Button>
            <Button disabled={classify.isPending || !classifyReason.trim()} onClick={async () => {
              try {
                await classify.mutateAsync({ agreementId: agreement.id, kind: classifyKind, reason: classifyReason.trim() });
                toast.success(tx('Deposit classified'));
                setClassifyOpen(false);
              } catch (e) {
                toast.error(apiErrorMessage(e, tx('Could not classify the deposit')));
              }
            }}>{tx('Save')}</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
