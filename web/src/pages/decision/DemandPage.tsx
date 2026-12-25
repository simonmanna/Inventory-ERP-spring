import { useMemo, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { ArrowLeft, ClipboardList, Loader2, Play } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { date, dateTime } from '@/lib/format';
import { Button } from '@/components/ui/button';
import { apiMessage, notify } from '@/lib/notify';
import {
  useDemand, useDraftRequisition, useRunScores, type DemandRow, type DemandStatus, type DcJob,
} from '@/features/decision/api';
import { Pill, amount, monthLabel, num, useDecisionRights } from './shared';

const STATUSES: DemandStatus[] = ['stockout_risk', 'reorder', 'dead', 'overstock', 'slow', 'ok'];

export function demandStatusLabel(s: DemandStatus): string {
  switch (s) {
    case 'stockout_risk': return tx('Runs out before a delivery');
    case 'reorder': return tx('Order now');
    case 'dead': return tx('Not selling');
    case 'overstock': return tx('Too much stock');
    case 'slow': return tx('Slow moving');
    default: return tx('Fine');
  }
}

function statusTone(s: DemandStatus): 'bad' | 'warn' | 'muted' | 'info' | 'good' {
  return s === 'stockout_risk' ? 'bad' : s === 'reorder' ? 'warn' : s === 'dead' || s === 'overstock' ? 'info'
    : s === 'slow' ? 'muted' : 'good';
}

const qty = (v: unknown, digits = 0) => num(v).toLocaleString(undefined, { maximumFractionDigits: digits });

/** The job line shared by both DC-4 pages: when the scores were made, and whether a run is under way. */
export function ScoresJobLine({ job }: { job: DcJob | null }) {
  const busy = job?.status === 'queued' || job?.status === 'running';
  return (
    <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground" aria-live="polite">
      {busy && <span>{job?.status === 'queued' ? tx('Waiting to start…') : tx('Working out the figures…')}</span>}
      {job?.status === 'done' && job.finishedAt && <span>{`${tx('Last worked out')} ${dateTime(job.finishedAt)}`}</span>}
      {job?.status === 'failed' && <span className="text-destructive">{`${tx('The last run failed')}: ${job.error ?? ''}`}</span>}
      <span>{tx('Worked out again every night.')}</span>
    </div>
  );
}

/** Run button shared by both DC-4 pages. */
export function RunScoresButton({ job }: { job: DcJob | null }) {
  const run = useRunScores();
  const busy = job?.status === 'queued' || job?.status === 'running';
  return (
    <Button disabled={busy || run.isPending} onClick={() => run.mutateAsync().then(
      () => notify.success(tx('The figures are being worked out; this page updates when they are ready.')),
      (err) => notify.error(apiMessage(err, tx('Could not start the run'))))}>
      {busy || run.isPending ? <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" aria-hidden /> : <Play className="me-1 h-4 w-4" aria-hidden />}
      {tx('Work out now')}
    </Button>
  );
}

function Why({ r }: { r: DemandRow }) {
  const ev = r.evidence;
  return (
    <div className="space-y-1 text-xs text-muted-foreground">
      <p>{`${qty(r.unitsWindow)} ${tx('sold, less returns, in the last 90 days')} = ${qty(r.dailyVelocity, 2)} ${tx('a day')}.`}</p>
      <p>{`${tx('Available')} ${qty(ev.available as string, 2)} = ${tx('on hand')} ${qty(r.onHand, 2)} − ${tx('reserved')} ${qty(r.reserved, 2)}.`}</p>
      {r.hasRule ? (
        <p>{`${tx('Replenishment rule')}: ${tx('minimum')} ${qty(ev.ruleMin as string, 2)}, ${tx('maximum')} ${ev.ruleMax == null ? '—' : qty(ev.ruleMax as string, 2)}, ${tx('lead time')} ${r.leadTimeDays} ${tx('days')}. ${tx('The suggestion is the inventory module\'s own rule.')}`}</p>
      ) : (
        <p>{`${tx('No replenishment rule')}: ${tx('lead time')} ${r.leadTimeDays} ${tx('days assumed')}; ${tx('reorder at')} ${qty(r.reorderPoint, 1)} (${tx('lead time + 7 days of sales')}); ${tx('order up to lead time + 30 days of sales')}.`}</p>
      )}
      <p>{`${qty(ev.units180 as string)} ${tx('sold in the last 180 days')}${r.lastSaleMonth ? ` · ${tx('last sale')} ${monthLabel(r.lastSaleMonth)}` : ''}.`}</p>
    </div>
  );
}

/** Demand planning (ADR-S107 DC-4): stock-out dates, cover, reorder suggestions, slow and dead stock. */
export function DemandPage() {
  const rights = useDecisionRights();
  const [status, setStatus] = useState<DemandStatus | ''>('');
  const q = useDemand(status);
  const draft = useDraftRequisition();
  const [picked, setPicked] = useState<Record<string, string>>({});
  const [open, setOpen] = useState<string | null>(null);
  const [made, setMade] = useState<{ id: string; number?: string } | null>(null);
  const job = q.data?.lastJob ?? null;
  const rows = q.data?.items ?? [];
  const counts = q.data?.counts ?? {};
  const chosen = useMemo(() => Object.entries(picked).filter(([, v]) => num(v) > 0), [picked]);

  const toggle = (r: DemandRow) => setPicked((p) => {
    const next = { ...p };
    if (next[r.productId] !== undefined) delete next[r.productId];
    else next[r.productId] = String(num(r.suggestedQty) > 0 ? num(r.suggestedQty) : 1);
    return next;
  });

  const submit = () => draft.mutateAsync({ lines: chosen.map(([productId, v]) => ({ productId, quantity: num(v) })) }).then(
    (pr) => { setMade({ id: pr.id, number: pr.requestNumber }); setPicked({}); notify.success(tx('Draft purchase request created')); },
    (err) => notify.error(apiMessage(err, tx('Could not create the purchase request'))));

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Demand planning')}</h1>
            <p className="text-sm text-muted-foreground">{tx('When each product runs out at today\'s pace, what to order, and what is not selling. All warehouses together.')}</p>
          </div>
        </div>
        {rights.scores && <RunScoresButton job={job} />}
      </header>
      <ScoresJobLine job={job} />

      <div className="flex flex-wrap gap-2" role="group" aria-label={tx('Filter by status')}>
        <button type="button" onClick={() => setStatus('')} className={`rounded-full border px-3 py-1 text-xs ${status === '' ? 'border-primary bg-primary/10' : 'hover:bg-muted'}`} aria-pressed={status === ''}>
          {`${tx('All')} · ${Object.values(counts).reduce((a, b) => a + (b ?? 0), 0)}`}
        </button>
        {STATUSES.map((s) => (
          <button key={s} type="button" onClick={() => setStatus(s)} aria-pressed={status === s}
            className={`rounded-full border px-3 py-1 text-xs ${status === s ? 'border-primary bg-primary/10' : 'hover:bg-muted'}`}>
            {`${demandStatusLabel(s)} · ${counts[s] ?? 0}`}
          </button>
        ))}
      </div>

      {made && (
        <p className="rounded-lg border border-emerald-300 bg-emerald-50 p-3 text-sm dark:border-emerald-800 dark:bg-emerald-950">
          {`${tx('Draft purchase request')} ${made.number ?? ''} ${tx('created. Procurement submits and approves it as usual.')} `}
          <Link className="text-primary underline" to="/procurement/purchase-requests">{tx('Open purchase requests')}</Link>
        </p>
      )}

      {q.isError && <p className="text-sm text-destructive">{apiMessage(q.error, tx('Demand could not be loaded.'))}</p>}
      {!q.isLoading && !q.isError && rows.length === 0 && (
        <p className="rounded-xl border p-6 text-center text-sm text-muted-foreground">
          {q.data?.asOf || job?.status === 'done' ? tx('No products with this status.') : tx('No figures yet. Work them out now, or wait for tonight\'s run.')}
        </p>
      )}

      {rows.length > 0 && (
        <div className="overflow-x-auto rounded-xl border">
          <table className="w-full min-w-[52rem] text-sm">
            <thead className="bg-muted/50 text-xs text-muted-foreground">
              <tr>
                {rights.requisition && <th className="w-8 p-2"><span className="sr-only">{tx('Choose')}</span></th>}
                <th className="p-2 text-start font-medium">{tx('Product')}</th>
                <th className="p-2 text-start font-medium">{tx('Status')}</th>
                <th className="p-2 text-end font-medium">{tx('Available')}</th>
                <th className="p-2 text-end font-medium">{tx('A day')}</th>
                <th className="p-2 text-end font-medium">{tx('Days left')}</th>
                <th className="p-2 text-start font-medium">{tx('Runs out')}</th>
                <th className="p-2 text-end font-medium">{tx('Suggested order')}</th>
                <th className="p-2 text-end font-medium">{tx('Stock value')}</th>
                <th className="p-2 text-center font-medium">ABC</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((r) => {
                const on = picked[r.productId] !== undefined;
                return (
                  <FragmentRow key={r.productId} open={open === r.productId} colSpan={rights.requisition ? 10 : 9} why={<Why r={r} />}>
                    {rights.requisition && (
                      <td className="p-2"><input type="checkbox" checked={on} onChange={() => toggle(r)} aria-label={`${tx('Choose')} ${r.productName}`} /></td>
                    )}
                    <td className="p-2">
                      <button type="button" className="text-start hover:underline" onClick={() => setOpen(open === r.productId ? null : r.productId)} aria-expanded={open === r.productId}>
                        {r.productName}
                      </button>
                    </td>
                    <td className="p-2"><Pill tone={statusTone(r.status)}>{demandStatusLabel(r.status)}</Pill></td>
                    <td className="p-2 text-end tabular-nums">{qty(num(r.onHand) - num(r.reserved), 2)}</td>
                    <td className="p-2 text-end tabular-nums">{qty(r.dailyVelocity, 2)}</td>
                    <td className="p-2 text-end tabular-nums">{r.coverDays == null ? '—' : qty(r.coverDays, 0)}</td>
                    <td className="p-2">{r.stockOutDate ? date(r.stockOutDate) : '—'}</td>
                    <td className="p-2 text-end tabular-nums">
                      {on ? (
                        <input type="number" min="0" step="any" inputMode="decimal" value={picked[r.productId]}
                          onChange={(e) => setPicked((p) => ({ ...p, [r.productId]: e.target.value }))}
                          className="w-20 rounded border bg-background px-1 py-0.5 text-end" aria-label={`${tx('Quantity')} ${r.productName}`} />
                      ) : num(r.suggestedQty) > 0 ? qty(r.suggestedQty, 2) : '—'}
                    </td>
                    <td className="p-2 text-end tabular-nums">{r.stockValue == null ? '—' : amount(r.stockValue)}</td>
                    <td className="p-2 text-center">{r.abcClass ?? '—'}</td>
                  </FragmentRow>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {rights.requisition && chosen.length > 0 && (
        <div className="sticky bottom-3 flex flex-wrap items-center justify-between gap-2 rounded-xl border bg-background p-3 shadow-lg">
          <span className="text-sm">{`${chosen.length} ${tx('products chosen')}`}</span>
          <Button disabled={draft.isPending} onClick={submit}>
            {draft.isPending ? <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" aria-hidden /> : <ClipboardList className="me-1 h-4 w-4" aria-hidden />}
            {tx('Create draft purchase request')}
          </Button>
        </div>
      )}

      <p className="text-xs text-muted-foreground">{tx('Based on the pace of the last 90 days; a season or a promotion can change it. A purchase request made here is a draft: nothing is ordered until procurement approves it.')}</p>
    </div>
  );
}

function FragmentRow({ children, open, why, colSpan }: { children: ReactNode; open: boolean; why: ReactNode; colSpan: number }) {
  return (
    <>
      <tr className="border-t">{children}</tr>
      {open && <tr className="bg-muted/30"><td colSpan={colSpan} className="p-3">{why}</td></tr>}
    </>
  );
}
