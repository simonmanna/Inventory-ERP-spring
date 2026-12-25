import { useMemo, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { keepPreviousData, useQuery, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { AlertTriangle, CalendarClock, Undo2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ListPageHeader } from '@/components/list';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';
import type { ReportResult } from '@/features/sales/report-center-api';
import { apiErrorMessage } from '@/lib/api-error';
import { localDay } from '@/lib/dates';
import { date, dateTime, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { Field } from '@/pages/crm/crm-ui';
import { useAuthStore } from '@/stores/auth.store';
import { accrualsReport, blockedBy, endName, linesReport, monthEnds, pickAccruals, pickLines, type Accrual, type AccrualDetail, type Preview } from './accrual-view';
import { PickMany, type TabProps } from './commissions/commission-ui';
import { choices, chosen, useChoices } from './reports/local-report';
import { FilterBar, FilterField, selectCls, TypedInput } from './reports/ReportFilters';
import { patched } from './reports/report-filters';
import { isDay } from './reports/report-period';
import { Answer, Freshness } from './reports/ReportStatus';
import { ReportTable, useReading } from './reports/ReportTable';
import { FileButtons, KpiTiles } from './reports/ReportViewer';
import { useAddress } from './reports/use-address';

const KEY = ['sales', 'unbilled-accruals'];
const STATUSES = [{ value: 'posted', label: tx('Posted') }, { value: 'cancelled', label: tx('Cancelled') }];

/**
 * ADR-S094 C7b (AD-3): revenue of goods delivered but not invoiced at a period end. The preview shows each sale line as
 * of the end of that day; posting accrues it on that day (Dr unbilled receivable / Cr revenue, no VAT) and reverses
 * it the next day. Cancelling an accrual reverses both entries.
 */
export function UnbilledAccrualsPage() {
  const address = useAddress();
  const posted = address.state.tab === 'posted';
  // a tab is a page of its own: the back button returns to the one before
  const show = (key: string) => address.write((now) => patched(now, { tab: key, partnerId: '', branchId: '', status: '', year: '' }), true);
  const list = useQuery({ queryKey: KEY, queryFn: async () => (await api.get<Accrual[]>('/sales/unbilled-accruals')).data });
  const tab = (key: string, label: string) => (
    <button type="button" role="tab" aria-selected={posted === (key === 'posted')} onClick={() => show(key)}
      className={cn('rounded-md px-3 py-1.5 text-sm', posted === (key === 'posted') ? 'bg-primary text-primary-foreground' : 'hover:bg-muted')}>{label}</button>
  );
  return (
    <div className="space-y-4">
      <ListPageHeader icon={CalendarClock} title={tx('Unbilled Revenue Accruals')}
        description={tx('Revenue of goods delivered but not invoiced at a period end: accrued on that day and reversed the next day.')} />
      <div className="flex w-fit max-w-full flex-wrap rounded-lg border bg-card p-0.5" role="tablist" aria-label={tx('Unbilled Revenue Accruals')}>
        {tab('', tx('To accrue'))}
        {tab('posted', list.data ? `${tx('Accruals')} (${list.data.length})` : tx('Accruals'))}
      </div>
      {posted ? <Accruals {...address} list={list} /> : <ToAccrue {...address} />}
    </div>
  );
}

function ToAccrue({ state, change, reset }: TabProps) {
  const qc = useQueryClient();
  const navigate = useNavigate();
  const canPost = useAuthStore((s) => s.hasPermission(PERMISSIONS.journalEntry.post));
  const ends = useMemo(() => monthEnds(13), []);
  const today = localDay();
  const day = isDay(state.day) && state.day <= today ? state.day : ends[0];
  const [confirming, setConfirming] = useState(false);
  const query = useQuery({
    queryKey: [...KEY, 'preview', day], placeholderData: keepPreviousData, retry: false,
    queryFn: async () => (await api.get<Preview>('/sales/unbilled-accruals/preview', { params: { periodEnd: day } })).data,
  });
  const p = query.data;
  const all = useMemo(() => p?.lines ?? [], [p]);
  const customers = useChoices(useMemo(() => choices(all, (l) => l.partnerId, (l) => l.partnerName), [all]), state.partnerId);
  const branches = useChoices(useMemo(() => choices(all, (l) => l.branchId ?? 'none', (l) => l.branchName ?? tx('No branch')), [all]), state.branchId);
  const report = useMemo(() => linesReport('unbilled-revenue', 'Unbilled revenue', day, pickLines(all, state), [
    ...chosen(state, 'partnerId', 'Customer', customers), ...chosen(state, 'branchId', 'Branch', branches),
  ]), [all, state, day, customers, branches]);
  const reading = useReading(report);
  const part = report.rows.length < all.length;
  const loading = !p || query.isPlaceholderData;
  const blocked = blockedBy(loading ? undefined : p);
  const pick = (v: string) => change({ day: v === ends[0] ? '' : v });

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <Freshness at={query.dataUpdatedAt ? new Date(query.dataUpdatedAt) : null} busy={query.isFetching} onRefresh={() => query.refetch()} />
        <FileButtons reading={reading} disabled={loading} />
        {canPost && <Button size="sm" disabled={!!blocked} title={blocked ?? undefined} onClick={() => setConfirming(true)}>{tx('Post accrual')}</Button>}
      </div>
      <FilterBar active={!!(state.day || state.partnerId || state.branchId)} onReset={reset}>
        <FilterField label={tx('Period end')}>
          <select aria-label={tx('Period end')} className={selectCls} value={ends.includes(day) || day === today ? day : 'other'} onChange={(e) => e.target.value !== 'other' && pick(e.target.value)}>
            {!ends.includes(today) && <option value={today}>{tx('Today')}</option>}
            {ends.map((d) => <option key={d} value={d}>{endName(d)}</option>)}
            {!ends.includes(day) && day !== today && <option value="other">{date(day)}</option>}
          </select>
        </FilterField>
        <FilterField label={tx('Another day')}>
          <TypedInput type="date" aria-label={tx('Another day')} value={day} min="2000-01-01" max={today} check={(v) => isDay(v) && v <= today} onCommit={(v) => v && pick(v)} />
        </FilterField>
        <PickMany label={tx('Customer')} param="partnerId" state={state} change={change} options={customers} />
        <PickMany label={tx('Branch')} param="branchId" state={state} change={change} options={branches} />
      </FilterBar>
      <Answer query={query} failed={tx('Could not compute the accrual')}>
        {p && (
          <div className="space-y-4">
            <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1 rounded-xl border bg-card p-4 shadow-sm">
              <span className="text-sm text-muted-foreground">{tx('To accrue')}</span>
              <span className="text-xl font-semibold tabular-nums">{money(p.amount, p.currencyCode)}</span>
              <span className="text-sm text-muted-foreground">{p.lineCount === 1 ? tx('1 sale line · reversed on {{v2}}', { v2: date(p.reverseOn) }) : tx('{{v1}} sale lines · reversed on {{v2}}', { v1: p.lineCount, v2: date(p.reverseOn) })}</span>
              {part && <span className="text-sm font-medium text-amber-700 dark:text-amber-300">{tx('Posting accrues every sale line, not only the ones shown.')}</span>}
            </div>
            {p.existing && (
              <p role="status" className="rounded-xl border border-sky-200 bg-sky-50 p-3 text-sm text-sky-900 dark:border-sky-900 dark:bg-sky-950/40 dark:text-sky-200">
                {tx('Already accrued for this day: {{v1}} ({{v2}}). Cancel it to post again.', { v1: p.existing.number, v2: money(p.existing.amount, p.currencyCode) })}
                {Number(p.existing.amount) !== Number(p.amount) && ` ${tx('The figures have changed since.')}`}
              </p>
            )}
            {p.problems.length > 0 && (
              <div role="alert" className="rounded-xl border border-destructive/40 bg-destructive/5 p-3 text-sm">
                <div className="mb-1 flex items-center gap-1 font-medium text-destructive"><AlertTriangle className="h-4 w-4" />{tx('These sale lines cannot be valued; fix them before posting:')}</div>
                <ul className="list-disc ps-5">{p.problems.map((x) => <li key={x.orderId + x.message}><Link className="underline" to={`/sales/orders/${x.orderId}`}>{x.number}</Link>: {x.message}</li>)}</ul>
              </div>
            )}
            {all.length === 0
              ? <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground shadow-sm">{tx('Nothing was delivered without an invoice by this day.')}</p>
              : <><KpiTiles kpis={report.kpis} /><ReportTable reading={reading} onDrill={(r) => r._route && navigate(r._route)} /><Notes of={report} /></>}
          </div>
        )}
      </Answer>
      {confirming && p && !loading && (
        <PostDialog preview={p} onClose={() => setConfirming(false)} onDone={() => { void qc.invalidateQueries({ queryKey: KEY }); change({ tab: 'posted', partnerId: '', branchId: '' }); }} />
      )}
    </div>
  );
}

function Accruals({ state, change, reset, list }: TabProps & { list: ReturnType<typeof useQuery<Accrual[]>> }) {
  const qc = useQueryClient();
  const canReverse = useAuthStore((s) => s.hasPermission(PERMISSIONS.journalEntry.reverse));
  const all = useMemo(() => list.data ?? [], [list.data]);
  const years = useMemo(() => [...new Set(all.map((a) => a.periodEnd.slice(0, 4)))].sort().reverse(), [all]);
  const report = useMemo(() => accrualsReport(pickAccruals(all, state), [
    ...chosen(state, 'year', 'Year', years.map((y) => ({ value: y, label: y }))), ...chosen(state, 'status', 'Status', STATUSES),
  ]), [all, state, years]);
  const reading = useReading(report);
  const [open, setOpen] = useState<string | null>(null);
  const [cancelling, setCancelling] = useState<Accrual | null>(null);
  const byId = useMemo(() => new Map(all.map((a) => [a.id, a])), [all]);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <Freshness at={list.dataUpdatedAt ? new Date(list.dataUpdatedAt) : null} busy={list.isFetching} onRefresh={() => list.refetch()} />
        <FileButtons reading={reading} disabled={!list.data} />
      </div>
      <FilterBar active={!!(state.year || state.status)} onReset={reset}>
        <FilterField label={tx('Year')}>
          <select aria-label={tx('Year')} className={selectCls} value={state.year ?? ''} onChange={(e) => change({ year: e.target.value })}>
            <option value="">{tx('All years')}</option>{years.map((y) => <option key={y} value={y}>{y}</option>)}
          </select>
        </FilterField>
        <PickMany label={tx('Status')} param="status" state={state} change={change} options={STATUSES} />
      </FilterBar>
      <Answer query={list} failed={tx('Could not load the accruals.')}>
        {all.length === 0
          ? <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground shadow-sm">{tx('No accruals yet.')}</p>
          : (
            <>
              <KpiTiles kpis={report.kpis} />
              <ReportTable reading={reading} onDrill={(r) => setOpen(String(r.id))} opens={() => true} actions={canReverse ? (r) => {
                const a = byId.get(String(r.id));
                return a?.status === 'posted' && <Button size="sm" variant="outline" className="h-7" onClick={() => setCancelling(a)}><Undo2 className="me-1 h-3 w-3" />{tx('Cancel')}</Button>;
              } : undefined} />
              <Notes of={report} />
            </>
          )}
      </Answer>
      {open && <DetailDialog id={open} onClose={() => setOpen(null)} />}
      {cancelling && <CancelDialog accrual={cancelling} onClose={() => setCancelling(null)} onDone={() => { void qc.invalidateQueries({ queryKey: KEY }); }} />}
    </div>
  );
}

const Notes = ({ of }: { of: ReportResult }) => of.notes.map((n) => <p key={n} className="text-xs text-muted-foreground">{tx(n)}</p>);

/** One accrual: who posted it, its entries and the sale lines it accrued. */
function DetailDialog({ id, onClose }: { id: string; onClose: () => void }) {
  const navigate = useNavigate();
  const query = useQuery({ queryKey: [...KEY, 'one', id], queryFn: async () => (await api.get<AccrualDetail>(`/sales/unbilled-accruals/${id}`)).data });
  const a = query.data;
  const report = useMemo(() => (a ? linesReport(`unbilled-accrual-${a.number}`, 'Unbilled revenue accrual', a.periodEnd, a.lines) : undefined), [a]);
  const reading = useReading(report);
  const fact = (label: string, value: string | null) => value && <div><dt className="text-xs text-muted-foreground">{label}</dt><dd>{value}</dd></div>;
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-6xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{a?.number ?? tx('Unbilled revenue accrual')}</DialogTitle>
          <DialogDescription>{a ? `${date(a.periodEnd)} · ${money(a.amount, a.currencyCode ?? undefined)}` : ''}</DialogDescription>
        </DialogHeader>
        <Answer query={query} failed={tx('Could not load this accrual.')}>
          {a && (
            <div className="space-y-4 text-sm">
              <dl className="grid grid-cols-2 gap-3 sm:grid-cols-4">
                {fact(tx('Status'), a.status === 'posted' ? tx('Posted') : tx('Cancelled'))}
                {fact(tx('Reversed on'), date(a.reverseOn))}
                {fact(tx('Journal entries'), [a.entryNumber, a.reversalEntryNumber].filter(Boolean).join(' · '))}
                {fact(tx('Posted by'), [a.createdByName, dateTime(a.createdAt)].filter(Boolean).join(' · '))}
                {fact(tx('Notes'), a.notes)}
                {a.status === 'cancelled' && fact(tx('Cancelled by'), [a.cancelledByName, a.cancelledAt && dateTime(a.cancelledAt)].filter(Boolean).join(' · '))}
                {fact(tx('Reason'), a.cancelReason)}
              </dl>
              <div className="flex flex-wrap justify-end gap-2"><FileButtons reading={reading} disabled={false} /></div>
              <ReportTable reading={reading} onDrill={(r) => r._route && navigate(r._route)} />
              {report && <Notes of={report} />}
            </div>
          )}
        </Answer>
      </DialogContent>
    </Dialog>
  );
}

function PostDialog({ preview, onClose, onDone }: { preview: Preview; onClose: () => void; onDone: () => void }) {
  const [notes, setNotes] = useState('');
  const [busy, setBusy] = useState(false);
  const submit = () => {
    setBusy(true);
    idempotentPost('/sales/unbilled-accruals', { periodEnd: preview.periodEnd, ...(notes.trim() ? { notes: notes.trim() } : {}) })
      .then(() => { toast.success(tx('Accrual posted')); onClose(); onDone(); })
      .catch((e) => toast.error(apiErrorMessage(e, tx('Could not post the accrual'))))
      .finally(() => setBusy(false));
  };
  return (
    <Dialog open onOpenChange={(v) => !v && !busy && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Post accrual')}</DialogTitle>
          <DialogDescription>
            {tx('Accrue {{v1}} of revenue on {{v2}} and reverse it on {{v3}}?', { v1: money(preview.amount, preview.currencyCode), v2: date(preview.periodEnd), v3: date(preview.reverseOn) })}
          </DialogDescription>
        </DialogHeader>
        <Field label={tx('Notes (optional)')}><Input value={notes} maxLength={500} onChange={(e) => setNotes(e.target.value)} /></Field>
        <DialogFooter><Button variant="outline" onClick={onClose} disabled={busy}>{tx('Cancel')}</Button><Button disabled={busy} onClick={submit}>{tx('Post accrual')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function CancelDialog({ accrual, onClose, onDone }: { accrual: Accrual; onClose: () => void; onDone: () => void }) {
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const submit = () => {
    setBusy(true);
    idempotentPost(`/sales/unbilled-accruals/${accrual.id}/cancel`, { reason: reason.trim() })
      .then(() => { toast.success(tx('Accrual cancelled')); onClose(); onDone(); })
      .catch((e) => toast.error(apiErrorMessage(e, tx('Action failed'))))
      .finally(() => setBusy(false));
  };
  return (
    <Dialog open onOpenChange={(v) => !v && !busy && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Cancel')} {accrual.number}</DialogTitle>
          <DialogDescription>{tx('Both journal entries of this accrual are reversed.')}</DialogDescription>
        </DialogHeader>
        <Field label={tx('Reason')}><Input value={reason} maxLength={500} onChange={(e) => setReason(e.target.value)} /></Field>
        <DialogFooter><Button variant="outline" onClick={onClose} disabled={busy}>{tx('Close')}</Button><Button disabled={busy || !reason.trim()} onClick={submit}>{tx('Cancel accrual')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
