import { useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { useAsk } from '@/components/ask-dialog';
import { api } from '@/lib/api';
import { money } from '@/lib/format';
import { apiMessage, blobErrorMessage, notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { Field } from '@/pages/crm/crm-ui';
import { Freshness, Answer } from '../reports/ReportStatus';
import { useReading } from '../reports/ReportTable';
import { FileButtons } from '../reports/ReportViewer';
import { FilterBar, FilterField } from '../reports/ReportFilters';
import { monthName, statusText } from '../reports/report-format';
import { choices, chosen, useChoices } from '../reports/local-report';
import { months, pickStatements, statementsReport, type Statement } from './commission-view';
import { MonthSelect, PickMany, RowsOf, useCommissionSave, type TabProps } from './commission-ui';

const STATUSES = [['draft', tx('Draft')], ['approved', tx('Approved')], ['paid', tx('Paid')], ['cancelled', tx('Cancelled')]].map(([value, label]) => ({ value, label }));

export function Statements({ state, change, reset, canManage }: TabProps & { canManage: boolean }) {
  const query = useQuery({ queryKey: ['sales', 'commission-statements'], queryFn: async () => (await api.get<Statement[]>('/sales/commissions/statements')).data });
  const all = useMemo(() => query.data ?? [], [query.data]);
  const rows = useMemo(() => pickStatements(all, state), [all, state]);
  const people = useChoices(useMemo(() => choices(all, (s) => s.salespersonId, (s) => s.salespersonName), [all]), state.salespersonId);
  const report = useMemo(() => statementsReport(rows, [
    ...chosen(state, 'month', 'Month', [{ value: state.month ?? '', label: state.month ? monthName(state.month) : '' }]), ...chosen(state, 'salespersonId', 'Salesperson', people), ...chosen(state, 'status', 'Status', STATUSES),
  ]), [rows, state, people]);
  const reading = useReading(report);
  const act = useCommissionSave(async ({ id, action }: { id: string; action: 'approve' | 'cancel' | 'paid' }) =>
    (await api.post(`/sales/commissions/statements/${id}/${action}`, {}, action === 'paid' ? { headers: { 'Idempotency-Key': crypto.randomUUID() } } : undefined)).data, undefined, tx('Done'));
  const [open, setOpen] = useState<string | null>(null);
  const [making, setMaking] = useState(false);
  const byId = useMemo(() => new Map(all.map((s) => [s.id, s])), [all]);

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <Freshness at={query.dataUpdatedAt ? new Date(query.dataUpdatedAt) : null} busy={query.isFetching} onRefresh={() => query.refetch()} />
        <FileButtons reading={reading} disabled={!query.data} />
        {canManage && <Button size="sm" onClick={() => setMaking(true)}>{tx('Generate statements')}</Button>}
      </div>
      <FilterBar active={!!(state.month || state.salespersonId || state.status)} onReset={reset}>
        <FilterField label={tx('Month')}><MonthSelect all value={state.month ?? ''} onChange={(month) => change({ month })} extra={all.map((s) => s.periodStart.slice(0, 7))} /></FilterField>
        <PickMany label={tx('Salesperson')} param="salespersonId" state={state} change={change} options={people} />
        <PickMany label={tx('Status')} param="status" state={state} change={change} options={STATUSES} />
      </FilterBar>
      <Answer query={query} failed={tx('Could not load the statements.')}>
        {all.length === 0
          ? <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground shadow-sm">{tx('No commission statements yet.')}{canManage && ` ${tx('Generate them once a month is over.')}`}</p>
          : <RowsOf reading={reading} onOpen={(r) => setOpen(String(r.id))} actions={canManage ? (r) => {
            const s = byId.get(String(r.id));
            if (!s) return null;
            const go = (action: 'approve' | 'cancel' | 'paid') => act.mutate({ id: s.id, action });
            return (
              <span className="inline-flex gap-1">
                {s.status === 'draft' && <Button size="sm" className="h-7" disabled={act.isPending} onClick={() => go('approve')}>{tx('Approve')}</Button>}
                {s.status === 'draft' && <Button size="sm" className="h-7" variant="outline" disabled={act.isPending} onClick={() => go('cancel')}>{tx('Cancel')}</Button>}
                {s.status === 'approved' && Number(s.total) > 0 && <Button size="sm" className="h-7" variant="outline" disabled={act.isPending} onClick={() => go('paid')}>{tx('Mark paid')}</Button>}
              </span>
            );
          } : undefined} />}
      </Answer>
      {open && <StatementDetail id={open} canManage={canManage} onClose={() => setOpen(null)} />}
      {making && <Generate first={state.month || months(1, 0)[1]} onClose={() => setMaking(false)} onDone={(month) => { setMaking(false); change({ month }); }} />}
    </div>
  );
}

function Generate({ first, onClose, onDone }: { first: string; onClose: () => void; onDone: (month: string) => void }) {
  const [month, setMonth] = useState(first);
  const make = useCommissionSave(() => api.post('/sales/commissions/statements', { month }), () => onDone(month), tx('Statements generated'));
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="w-[calc(100vw-2rem)] max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Generate statements')}</DialogTitle>
          <DialogDescription>{tx('Works out the commission of every salesperson for one month. Drafts of that month are worked out again, approved statements stay as they are.')}</DialogDescription>
        </DialogHeader>
        <Field label={tx('Month')}><MonthSelect value={month} onChange={setMonth} /></Field>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={make.isPending} onClick={() => make.mutate(undefined)}>{tx('Generate statements')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

interface StatementFull {
  id: string; number: string; status: string; salespersonName?: string; periodStart?: string; total: number; linesTotal: number | null; adjustmentTotal: number; carriedIn: number;
  lines: Array<{ number: string; description: string; revenue: number; rate: number; amount: number; basis: string; paymentId?: string | null; splitFrom?: string | null }> | null;
  adjustments: Array<{ id: string; amount: number; reason: string }>; disputes: Array<{ id: string; reason: string; status: string; resolution: string | null }>;
}

const num = 'py-1 text-end tabular-nums';

/** One statement: every line, adjustments, what was carried in, disputes and the PDF. */
function StatementDetail({ id, canManage, onClose }: { id: string; canManage: boolean; onClose: () => void }) {
  const qc = useQueryClient();
  const query = useQuery({ queryKey: ['sales', 'commission-statement', id], queryFn: async () => (await api.get<StatementFull>(`/sales/commissions/statements/${id}`)).data });
  const s = query.data;
  const { ask, dialog } = useAsk();
  const fail = (e: unknown) => notify.error(tx('Action failed'), apiMessage(e, ''));
  const send = async (path: string, body: Record<string, unknown>) => {
    try {
      await api.post(path, body);
      await qc.invalidateQueries({ queryKey: ['sales'] });
    } catch (e) { fail(e); }
  };
  const pdf = async () => {
    try {
      const r = await api.get(`/sales/commissions/statements/${id}/pdf`, { responseType: 'blob' });
      const url = URL.createObjectURL(r.data as Blob);
      const a = document.createElement('a');
      a.href = url; a.download = `${s?.number}.pdf`; a.click();
      // at once, some browsers would drop the download
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) { notify.error(tx('Action failed'), await blobErrorMessage(e, '')); }
  };
  const adjust = async () => {
    const amount = Number((await ask({ title: tx('Add adjustment'), label: tx('Adjustment amount (negative to reduce)'), input: 'number', confirmLabel: tx('Next') })) ?? 0);
    const reason = amount ? await ask({ title: tx('Add adjustment'), label: tx('Reason'), confirmLabel: tx('Add adjustment') }) : null;
    if (amount && reason) await send(`/sales/commissions/statements/${id}/adjustments`, { amount, reason });
  };
  const dispute = async () => {
    const reason = await ask({ title: tx('Dispute'), label: tx('What is wrong with this statement?'), confirmLabel: tx('Dispute') });
    if (reason) await send(`/sales/commissions/statements/${id}/disputes`, { reason });
  };
  const resolve = async (d: string) => {
    const resolution = await ask({ title: tx('Resolve dispute'), label: tx('How was this resolved?'), confirmLabel: tx('Resolve') });
    if (resolution) await send(`/sales/commissions/disputes/${d}/resolve`, { resolution });
  };
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-h-[85vh] w-[calc(100vw-2rem)] max-w-3xl overflow-y-auto">
        {dialog}
        <DialogHeader>
          <DialogTitle>{s?.number ?? tx('Commission statement')}</DialogTitle>
          <DialogDescription>{s ? [s.salespersonName, s.periodStart && monthName(s.periodStart.slice(0, 7)), statusText(s.status)].filter(Boolean).join(' · ') : ''}</DialogDescription>
        </DialogHeader>
        <Answer query={query} failed={tx('Could not load this statement.')}>
          {s && (
            <div className="space-y-3 text-sm">
              <div className="flex flex-wrap gap-2">
                <Button size="sm" variant="outline" onClick={pdf}>{tx('PDF')}</Button>
                {canManage && s.status === 'draft' && <Button size="sm" variant="outline" onClick={adjust}>{tx('Add adjustment')}</Button>}
                <Button size="sm" variant="outline" onClick={dispute}>{tx('Dispute')}</Button>
              </div>
              <p>{tx('Lines')} {money(s.linesTotal ?? 0)} + {tx('adjustments')} {money(s.adjustmentTotal)} + {tx('carried in')} {money(s.carriedIn)} = <strong>{money(s.total)}</strong></p>
              <div className="overflow-x-auto">
                <table className="w-full min-w-[520px]">
                  <thead className="text-start text-xs text-muted-foreground"><tr>
                    <th className="text-start">{tx('Document')}</th><th className="text-start">{tx('Description')}</th><th className="text-end">{tx('Base')}</th><th className="text-end">{tx('Rate')}</th><th className="text-end">{tx('Amount')}</th></tr></thead>
                  <tbody>
                    {(s.lines ?? []).map((l, i) => (
                      <tr key={i} className="border-t">
                        <td className="py-1">{l.number}
                          {l.paymentId && <span className="block text-[11px] text-muted-foreground">{tx('payment')} {l.paymentId.slice(0, 8)}</span>}
                          {l.splitFrom && <span className="block text-[11px] text-muted-foreground">{tx('split')}</span>}</td>
                        <td className="py-1">{l.description}</td><td className={num}>{money(l.revenue)}</td><td className={num}>{Number(l.rate)}</td><td className={num}>{money(l.amount)}</td>
                      </tr>
                    ))}
                    {(s.lines ?? []).length === 0 && <tr><td colSpan={5} className="py-6 text-center text-muted-foreground">{tx('No sales with commission in this month.')}</td></tr>}
                  </tbody>
                </table>
              </div>
              {s.adjustments.length > 0 && <div><h3 className="font-semibold">{tx('Adjustments')}</h3><ul className="list-disc ps-4">{s.adjustments.map((a) => <li key={a.id}>{money(a.amount)}: {a.reason}</li>)}</ul></div>}
              {s.disputes.length > 0 && (
                <div><h3 className="font-semibold">{tx('Disputes')}</h3>
                  <ul className="space-y-1">
                    {s.disputes.map((d) => (
                      <li key={d.id} className="flex items-center justify-between gap-2 rounded border p-2">
                        <span>{d.reason} · {statusText(d.status)}{d.resolution && ` · ${d.resolution}`}</span>
                        {canManage && d.status === 'open' && <Button size="sm" variant="outline" onClick={() => resolve(d.id)}>{tx('Resolve')}</Button>}
                      </li>
                    ))}
                  </ul>
                </div>
              )}
            </div>
          )}
        </Answer>
      </DialogContent>
    </Dialog>
  );
}
