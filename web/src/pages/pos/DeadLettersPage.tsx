import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { AlertTriangle, Loader2, CheckCircle2, Trash2, Inbox, RotateCcw } from 'lucide-react';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Skeleton } from '@/components/ui/skeleton';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { api } from '@/lib/api';
import { useOpenTills } from './api';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';

/** Wave C (C4): an offline sale refused because its fiscal period is closed or locked can be posted dated today. */
const REDATABLE = ['sale.checkout', 'tab.settle'];
const periodClosed = (dl: { opType: string; error: string }) =>
  REDATABLE.includes(dl.opType) && /' is (closed; reopen or post to a different period|locked; cannot post on)/.test(dl.error);

/** The refusals another open shift can solve (`SyncDeadLetterService.SHIFT_REFUSALS`), beside a closed period. */
const SHIFT_REFUSALS = ['The original register session is not open', 'This register is no longer active',
  'This register is open under another cashier'];
export const canBookIntoShift = (dl: Pick<DeadLetter, 'opType' | 'error' | 'failureCode'>): boolean =>
  REDATABLE.includes(dl.opType)
  && (dl.failureCode === 'DEPENDENCY_FAILED' || periodClosed(dl) || SHIFT_REFUSALS.some((t) => dl.error.includes(t)));

interface DeadLetter {
  id: string;
  opId: string;
  deviceName: string;
  deviceSeq: number;
  opType: string;
  occurredAt: string | null;
  error: string;
  httpStatus: number | null;
  failureCode?: string | null;
  /** The server may run it again under its original operation id. */
  retryable?: boolean | null;
  status: string;
  payload: Record<string, unknown>;
  resolutionNote: string | null;
  resolvedAt: string | null;
  createdAt: string;
}

/** Best-effort money read for the summary line — payload shapes vary by op type. */
function opAmount(dl: DeadLetter): number | null {
  const p = dl.payload as any;
  if (Array.isArray(p?.tenders)) return p.tenders.reduce((s: number, t: any) => s + (Number(t?.amount) || 0), 0);
  if (typeof p?.amount === 'number') return p.amount;
  if (typeof p?.openingFloat === 'number') return p.openingFloat;
  return null;
}

/** An offline sale the PLM lifecycle refused: held, nothing posted, safe to run again once the product may be sold. */
const LIFECYCLE_BLOCKED = 'LIFECYCLE_BLOCKED';

/**
 * Rejected offline operations (sync P5).
 *
 * These were rung up on a device, very likely printed and handed to a
 * customer, then refused by the server on sync. Most have no "retry" — they
 * failed a business rule, and blind replay is how you double-post. A manager
 * says what happened and it gets audited.
 *
 * A sale whose shift was closed before it arrived is booked into an open
 * shift that the supervisor chooses; that also runs once, under its original
 * operation id.
 *
 * One exception (owner decision 2026-11-25, ADR-S086 §6): a sale refused
 * because a product was not released for sale (LIFECYCLE_BLOCKED) committed
 * nothing. Once the product is released, or a PLM pos exception is granted,
 * a manager can retry it: the server runs it under its original operation id
 * (idempotent) and checks the lifecycle rule again.
 */
export function DeadLettersPage() {
  const qc = useQueryClient();
  const [status, setStatus] = useState<'open' | 'all'>('open');
  const [resolving, setResolving] = useState<{ dl: DeadLetter; action: 'resolved' | 'discarded' | 'retry' | 'redate' | 'book' } | null>(null);
  const [note, setNote] = useState('');
  const [shiftId, setShiftId] = useState('');
  const { data: openTills = [], isLoading: tillsLoading } = useOpenTills(resolving?.action === 'book');

  const q = useQuery({
    queryKey: ['sync-dead-letters', status] as const,
    queryFn: async (): Promise<DeadLetter[]> => (await api.get(`/sync/dead-letters?status=${status}`)).data,
    refetchInterval: 30_000,
  });

  const resolve = useMutation({
    mutationFn: async () => {
      if (!resolving) return null;
      if (resolving.action === 'retry') {
        return (await api.post(`/sync/dead-letters/${resolving.dl.id}/retry`, { note: note.trim() })).data;
      }
      if (resolving.action === 'redate') {
        return (await api.post(`/sync/dead-letters/${resolving.dl.id}/redate`, { note: note.trim() })).data;
      }
      if (resolving.action === 'book') {
        return (await api.post(`/sync/dead-letters/${resolving.dl.id}/book-into-shift`, { note: note.trim(), cashSessionId: shiftId })).data;
      }
      return (await api.post(`/sync/dead-letters/${resolving.dl.id}/resolve`, {
        status: resolving.action,
        note: note.trim(),
      })).data;
    },
    onSuccess: (answer: any) => {
      // The server runs the sale again and answers with how that went: it can be refused once more.
      if (answer?.result?.status === 'failed') {
        notify.error(tx('The server refused it again: {{reason}}', { reason: answer.result.error ?? '' }));
      } else notify.success(tx('Recorded'));
      setResolving(null);
      setNote('');
      qc.invalidateQueries({ queryKey: ['sync-dead-letters'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const rows = q.data ?? [];
  const openCount = rows.filter((r) => r.status === 'open').length;

  return (
    <div className="space-y-6 p-6">
      <div className="flex items-start justify-between gap-4">
        <div>
          <h1 className="flex items-center gap-2 text-2xl font-semibold">
            <Inbox className="h-6 w-6" /> {tx('Rejected offline sales')}
          </h1>
          <p className="text-muted-foreground">
            {tx('Operations a device sent on sync that the server refused. Each one may be real money that never got recorded.')}
          </p>
        </div>
        <div className="flex gap-2">
          <Button variant={status === 'open' ? 'default' : 'outline'} size="sm" onClick={() => setStatus('open')}>
            {tx('Open')}{openCount > 0 ? ` (${openCount})` : ''}
          </Button>
          <Button variant={status === 'all' ? 'default' : 'outline'} size="sm" onClick={() => setStatus('all')}>
            {tx('All')}
          </Button>
        </div>
      </div>

      {q.isLoading ? (
        <Skeleton className="h-32 w-full" />
      ) : rows.length === 0 ? (
        <Card>
          <CardContent className="flex flex-col items-center gap-2 py-12 text-center">
            <CheckCircle2 className="h-8 w-8 text-emerald-500" />
            <p className="font-medium">{tx('Nothing rejected')}</p>
            <p className="text-sm text-muted-foreground">
              {tx('Every operation pushed by every device has been accepted.')}
            </p>
          </CardContent>
        </Card>
      ) : (
        <div className="space-y-3">
          {rows.map((dl) => {
            const amount = opAmount(dl);
            return (
              <Card key={dl.id} className={dl.status === 'open' ? 'border-rose-400/40' : undefined}>
                <CardHeader className="pb-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <CardTitle className="flex items-center gap-2 text-base">
                      {dl.status === 'open' && <AlertTriangle className="h-4 w-4 text-rose-500" />}
                      <code className="font-mono text-sm">{dl.opType}</code>
                      {amount != null && (
                        <span className="font-semibold">{amount.toLocaleString()}</span>
                      )}
                    </CardTitle>
                    <span className="text-xs text-muted-foreground">
                      {dl.deviceName} {tx('· seq')} {dl.deviceSeq} ·{' '}
                      {dl.occurredAt ? dateTime(dl.occurredAt) : tx('no timestamp')}
                    </span>
                  </div>
                  <CardDescription className="text-rose-400">
                    {dl.httpStatus ? tx('HTTP {{httpStatus}} — ', { httpStatus: dl.httpStatus }) : ''}{dl.error}
                  </CardDescription>
                </CardHeader>
                <CardContent className="space-y-3">
                  <details className="text-xs">
                    <summary className="cursor-pointer text-muted-foreground">{tx('Payload')}</summary>
                    <pre className="mt-2 max-h-48 overflow-auto rounded-md border bg-muted/40 p-2">
                      {JSON.stringify(dl.payload, null, 2)}
                    </pre>
                  </details>
                  {dl.status === 'open' ? (
                    <div className="flex justify-end gap-2">
                      {canBookIntoShift(dl) && (
                        <Button size="sm" onClick={() => { setResolving({ dl, action: 'book' }); setNote(''); setShiftId(''); }}>
                          <RotateCcw className="h-3.5 w-3.5" /> {tx('Book into an open shift')}
                        </Button>
                      )}
                      {(dl.failureCode === LIFECYCLE_BLOCKED || dl.retryable) && (
                        <Button size="sm" onClick={() => { setResolving({ dl, action: 'retry' }); setNote(''); }}>
                          <RotateCcw className="h-3.5 w-3.5" /> {tx('Retry sale')}
                        </Button>
                      )}
                      {periodClosed(dl) && (
                        <Button size="sm" onClick={() => { setResolving({ dl, action: 'redate' }); setNote(''); }}>
                          <RotateCcw className="h-3.5 w-3.5" /> {tx('Post dated today')}
                        </Button>
                      )}
                      <Button size="sm" variant="outline" onClick={() => { setResolving({ dl, action: 'resolved' }); setNote(''); }}>
                        <CheckCircle2 className="h-3.5 w-3.5" /> {tx('Mark handled')}
                      </Button>
                      <Button size="sm" variant="ghost" className="text-rose-400" onClick={() => { setResolving({ dl, action: 'discarded' }); setNote(''); }}>
                        <Trash2 className="h-3.5 w-3.5" /> {tx('Discard')}
                      </Button>
                    </div>
                  ) : (
                    <p className="text-xs text-muted-foreground">
                      <span className="font-medium capitalize">{dl.status}</span>
                      {dl.resolvedAt ? ` on ${dateTime(dl.resolvedAt)}` : ''}
                      {dl.resolutionNote ? ` — "${dl.resolutionNote}"` : ''}
                    </p>
                  )}
                </CardContent>
              </Card>
            );
          })}
        </div>
      )}

      <Dialog open={!!resolving} onOpenChange={(open) => !open && setResolving(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>
              {resolving?.action === 'book'
                ? tx('Book into an open shift')
                : resolving?.action === 'redate'
                ? tx('Post this dated today')
                : resolving?.action === 'retry'
                ? tx('Retry this sale')
                : resolving?.action === 'resolved' ? tx('Mark as handled') : tx('Discard this operation')}
            </DialogTitle>
          </DialogHeader>
          <p className="text-sm text-muted-foreground">
            {resolving?.action === 'book'
              ? tx('The sale is booked once, in the shift you choose. Its cash counts in that drawer: put the money there, or that drawer will be short.')
              : resolving?.action === 'retry' && resolving.dl.failureCode !== LIFECYCLE_BLOCKED
              ? tx('Use this once what the server complained about is solved. The operation runs once under its original number.')
              : resolving?.action === 'redate'
              ? tx('Its day is in a closed accounting period. It runs once under its original operation, dated now, so it lands in the open period; the original time stays on record. Every other rule is checked again.')
              : resolving?.action === 'retry'
              ? tx('Use this once the product has been released for sale or a point-of-sale exception was granted. The sale runs once under its original operation; if the product still cannot be sold it is refused again.')
              : resolving?.action === 'resolved'
              ? tx('Use this once the sale has been re-entered manually, or you confirmed it was already recorded.')
              : tx('Use this only if the operation must never post — a duplicate, a test, or a cancelled sale.')}
          </p>
          {resolving?.action === 'book' ? (
            <div className="grid gap-1.5">
              <Label htmlFor="dl-shift">{tx('Open shift')}</Label>
              <select id="dl-shift" className="h-10 rounded-md border border-input bg-background px-3 text-sm" value={shiftId}
                onChange={(e) => setShiftId(e.target.value)}>
                <option value="">{tx('Select…')}</option>
                {openTills.map((t) => (
                  <option key={t.id} value={t.id}>{[t.cashRegister?.name ?? t.cashRegister?.code, t.cashierName].filter(Boolean).join(' · ')}</option>
                ))}
              </select>
              {!tillsLoading && openTills.length === 0 ? (
                <p className="text-sm text-rose-500">{tx('No shift is open now. Open one at a till first.')}</p>
              ) : null}
            </div>
          ) : null}
          <div className="grid gap-1.5">
            <Label htmlFor="dl-note">{tx('What happened? (recorded in the audit log)')}</Label>
            <Input
              id="dl-note"
              value={note}
              onChange={(e) => setNote(e.target.value)}
              placeholder={resolving?.action === 'book'
                ? tx('The shift was closed before the till was online again')
                : resolving?.action === 'redate'
                ? tx('March was closed before the tablet synced')
                : resolving?.action === 'retry'
                ? tx('Released in ECO-00012')
                : resolving?.action === 'resolved' ? tx('Re-rang as INV-2026-000123') : tx('Duplicate of INV-2026-000123')}
            />
          </div>
          <div className="flex justify-end gap-2">
            <Button variant="outline" onClick={() => setResolving(null)}>{tx('Cancel')}</Button>
            <Button
              variant={resolving?.action === 'discarded' ? 'destructive' : 'default'}
              disabled={!note.trim() || (resolving?.action === 'book' && !shiftId) || resolve.isPending}
              onClick={() => resolve.mutate()}
            >
              {resolve.isPending && <Loader2 className="h-4 w-4 animate-spin" />}
              {tx('Confirm')}
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export default DeadLettersPage;
