import { useMemo, useState } from 'react';
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { Pencil, Trash2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { AddIcon } from '@/components/ui/add-icon';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { useAsk } from '@/components/ask-dialog';
import { REPORT_TIMEOUT, useReportCatalog, useReportLookups } from '@/features/sales/report-center-api';
import { api } from '@/lib/api';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { Field } from '@/pages/crm/crm-ui';
import { FilterBar, FilterField, selectCls } from '../reports/ReportFilters';
import { reportHref } from '../reports/report-pages';
import { Answer, Freshness } from '../reports/ReportStatus';
import { useReading } from '../reports/ReportTable';
import { FileButtons, ReportLink } from '../reports/ReportViewer';
import { choices, chosen, useChoices } from '../reports/local-report';
import { monthName } from '../reports/report-format';
import { kindOf, METRICS, nameIn, PERIOD_TYPES, periodPatch, periodStart, pickTargets, scopeOf, targetsReport, thisMonth, type Target } from './commission-view';
import { MonthSelect, PickMany, RowsOf, useCommissionSave, type TabProps } from './commission-ui';

const STATUSES = [['achieved', tx('Achieved')], ['on_track', tx('On track')], ['behind', tx('Behind')], ['missed', tx('Missed')]].map(([value, label]) => ({ value, label }));

const MEASURES = METRICS.map(([value, label]) => ({ value, label }));

export function Targets({ state, change, reset }: TabProps) {
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.targetManage));
  const month = state.month || thisMonth();
  const query = useQuery({
    queryKey: ['sales', 'targets-2', month], placeholderData: keepPreviousData, // an answer kept on the device under `targets` has no status and no amount due
    queryFn: async () => (await api.get<Target[]>('/sales/targets/achievement', { params: { month }, timeout: REPORT_TIMEOUT })).data,
  });
  const { data: catalog } = useReportCatalog();
  const all = useMemo(() => query.data ?? [], [query.data]);
  const { data: known } = useReportLookups();
  const people = useChoices(useMemo(() => choices(all, (t) => t.salespersonId, (t) => t.salespersonName), [all]), state.salespersonId, known?.salespeople);
  const teams = useChoices(useMemo(() => choices(all, (t) => t.teamId, (t) => t.teamName), [all]), state.teamId, known?.teams);
  const branches = useChoices(useMemo(() => choices(all, (t) => t.branchId, (t) => t.branchName), [all]), state.branchId, known?.branches);
  const report = useMemo(() => targetsReport(pickTargets(all, state), [
    ...chosen({ month }, 'month', 'Month', [{ value: month, label: monthName(month) }]), ...chosen(state, 'metric', 'Measure', MEASURES), ...chosen(state, 'salespersonId', 'Salesperson', people),
    ...chosen(state, 'teamId', 'Sales team', teams), ...chosen(state, 'branchId', 'Branch', branches), ...chosen(state, 'status', 'Status', STATUSES),
  ]), [all, state, month, people, teams, branches]);
  const reading = useReading(report);
  const [edit, setEdit] = useState<Partial<Target> | null>(null);
  const { ask, dialog } = useAsk();
  const remove = useCommissionSave(async (id: string) => (await api.delete(`/sales/targets/${id}`)).data, undefined, tx('Deleted'));
  const byId = useMemo(() => new Map(all.map((t) => [t.id, t])), [all]);
  const del = async (t: Target) => {
    const sure = await ask({ title: tx('Delete this target?'), description: `${scopeOf(t)} · ${nameIn(METRICS, t.metric)} · ${date(t.month)} – ${date(t.periodEndDate)}`, confirmLabel: tx('Delete'), destructive: true });
    if (sure !== null) remove.mutate(t.id);
  };
  return (
    <div className="space-y-4">
      {dialog}
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <span className="me-auto text-sm"><ReportLink to={reportHref(catalog, 'target-vs-actual')}>{tx('Targets over a longer period')}</ReportLink></span>
        <Freshness at={query.dataUpdatedAt ? new Date(query.dataUpdatedAt) : null} busy={query.isFetching} onRefresh={() => query.refetch()} />
        <FileButtons reading={reading} disabled={!query.data || query.isPlaceholderData} />
        {canManage && <Button size="sm" onClick={() => setEdit({ metric: 'revenue', periodType: 'month', month: `${month}-01` })}><AddIcon className="me-1 h-4 w-4" />{tx('New target')}</Button>}
      </div>
      <FilterBar active={!!(state.month || state.metric || state.salespersonId || state.teamId || state.branchId || state.status)} onReset={reset}>
        <FilterField label={tx('Month')}><MonthSelect value={month} ahead={12} onChange={(m) => change({ month: m === thisMonth() ? '' : m })} /></FilterField>
        <PickMany label={tx('Measure')} param="metric" state={state} change={change} options={MEASURES} />
        <PickMany label={tx('Salesperson')} param="salespersonId" state={state} change={change} options={people} />
        <PickMany label={tx('Sales team')} param="teamId" state={state} change={change} options={teams} />
        <PickMany label={tx('Branch')} param="branchId" state={state} change={change} options={branches} />
        <PickMany label={tx('Status')} param="status" state={state} change={change} options={STATUSES} />
      </FilterBar>
      <Answer query={query} failed={tx('Could not load the targets.')}>
        {all.length === 0
          ? <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground shadow-sm">{tx('No targets for {{month}}.', { month: monthName(month) })}</p>
          : <RowsOf reading={reading} onOpen={canManage ? (r) => setEdit(byId.get(String(r.id)) ?? null) : undefined} actions={canManage ? (r) => {
            const t = byId.get(String(r.id));
            return t && (
              <span className="inline-flex">
                <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('Edit')} title={tx('Edit')} onClick={() => setEdit(t)}><Pencil className="h-4 w-4" /></Button>
                <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('Delete')} title={tx('Delete')} disabled={remove.isPending} onClick={() => { void del(t); }}><Trash2 className="h-4 w-4" /></Button>
              </span>
            );
          } : undefined} />}
      </Answer>
      {edit && <TargetDialog target={edit} onClose={() => setEdit(null)} />}
    </div>
  );
}

/** A new or an existing target. It keeps its own days, whatever month the page shows, until its period is changed. */
function TargetDialog({ target, onClose }: { target: Partial<Target>; onClose: () => void }) {
  const { data: lists } = useReportLookups();
  const seesCost = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.costRead));
  const [form, setForm] = useState({
    metric: target.metric ?? 'revenue', periodType: kindOf(target), from: (target.month ?? '').slice(0, 10), to: (target.periodEndDate ?? '').slice(0, 10),
    salespersonId: target.salespersonId ?? '', teamId: target.teamId ?? '', branchId: target.branchId ?? '', productCategoryId: target.productCategoryId ?? '',
    amount: target.amount === undefined ? '' : String(Number(target.amount)),
  });
  const patch = (p: Partial<typeof form>) => setForm((f) => ({ ...f, ...p }));
  const own = form.periodType === 'custom';
  const byCategory = form.metric === 'revenue' || form.metric === 'gross_profit';
  const start = form.from ? periodStart(form.periodType, form.from) : '';
  const wrongDates = own && !!form.from && !!form.to && form.from > form.to;
  const ready = !!start && (!own || !!form.to) && !wrongDates && form.amount !== '' && Number(form.amount) >= 0;
  const save = useCommissionSave(async () => {
    const body = {
      metric: form.metric, ...periodPatch(target, form), amount: Number(form.amount),
      salespersonId: form.salespersonId || null, teamId: form.teamId || null, branchId: form.branchId || null, productCategoryId: (byCategory && form.productCategoryId) || null,
    };
    return (target.id ? await api.put(`/sales/targets/${target.id}`, body) : await api.post('/sales/targets', body)).data;
  }, onClose);
  const select = (label: string, key: 'salespersonId' | 'teamId' | 'branchId' | 'productCategoryId', none: string, list: Array<{ id: string; name: string }>, now?: string | null) => (
    <Field label={label}>
      <select aria-label={label} className={selectCls} value={form[key]} onChange={(e) => patch({ [key]: e.target.value })}>
        <option value="">{none}</option>
        {form[key] && !list.some((o) => o.id === form[key]) && <option value={form[key]}>{now ?? form[key]}</option>}
        {list.map((o) => <option key={o.id} value={o.id}>{o.name}</option>)}
      </select>
    </Field>
  );
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-lg overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{target.id ? tx('Sales target') : tx('New target')}</DialogTitle>
          <DialogDescription>{tx('Leave everything open for a target of the whole company.')}</DialogDescription>
        </DialogHeader>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label={tx('Measure')}>
            <select aria-label={tx('Measure')} className={selectCls} value={form.metric} onChange={(e) => patch({ metric: e.target.value })}>
              {METRICS.filter(([k]) => k !== 'gross_profit' || seesCost || form.metric === k).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
            </select>
          </Field>
          <Field label={tx('Target')}><Input aria-label={tx('Target')} type="number" min={0} step="any" value={form.amount} onChange={(e) => patch({ amount: e.target.value })} /></Field>
          <Field label={tx('Period')}><select aria-label={tx('Period')} className={selectCls} value={form.periodType} onChange={(e) => patch({ periodType: e.target.value })}>{PERIOD_TYPES.map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></Field>
          <Field label={own ? tx('From') : tx('A day in it')}><Input aria-label={own ? tx('From') : tx('A day in it')} type="date" value={form.from} onChange={(e) => patch({ from: e.target.value })} /></Field>
          {own && <Field label={tx('To')}><Input aria-label={tx('To')} type="date" value={form.to} onChange={(e) => patch({ to: e.target.value })} /></Field>}
          {!own && start && <p className="self-end pb-2 text-xs text-muted-foreground sm:col-span-2">{tx('Starts on {{day}}.', { day: date(start) })}</p>}
          {wrongDates && <p role="alert" className="text-xs text-rose-600 sm:col-span-2 dark:text-rose-400">{tx('The first day is after the last day.')}</p>}
          {select(tx('Salesperson'), 'salespersonId', tx('Everyone'), lists?.salespeople ?? [], target.salespersonName)}
          {select(tx('Sales team'), 'teamId', tx('All teams'), lists?.teams ?? [], target.teamName)}
          {select(tx('Branch'), 'branchId', tx('All branches'), lists?.branches ?? [], target.branchName)}
          {byCategory && select(tx('Product category'), 'productCategoryId', tx('All products'), lists?.categories ?? [], target.productCategoryName)}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!ready || save.isPending} onClick={() => save.mutate(undefined)}>{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
