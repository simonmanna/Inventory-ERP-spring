import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { AddIcon } from '@/components/ui/add-icon';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { useCategoryOptions, useCrmLookups } from '@/features/crm/suite-api';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { Field } from '@/pages/crm/crm-ui';
import { FilterBar, FilterField, selectCls } from '../reports/ReportFilters';
import { Answer, Freshness } from '../reports/ReportStatus';
import { useReading } from '../reports/ReportTable';
import { FileButtons } from '../reports/ReportViewer';
import { choices, chosen, useChoices } from '../reports/local-report';
import { METHODS, parseTiers, pickRules, rulesReport, tierText, type Rule } from './commission-view';
import { PickMany, RowsOf, useCommissionSave, type TabProps } from './commission-ui';

const BASES = [{ value: 'invoiced', label: tx('Invoiced') }, { value: 'paid', label: tx('Paid') }];
const STATUSES = [{ value: 'active', label: tx('Active') }, { value: 'inactive', label: tx('Inactive') }];

export function Rules({ state, change, reset }: TabProps) {
  const query = useQuery({ queryKey: ['sales', 'commission-rules'], queryFn: async () => (await api.get<Rule[]>('/sales/commissions/rules')).data });
  const all = useMemo(() => query.data ?? [], [query.data]);
  const people = useChoices(useMemo(() => choices(all, (r) => r.salespersonId, (r) => r.salespersonName), [all]), state.salespersonId);
  const report = useMemo(() => rulesReport(pickRules(all, state), [
    ...chosen(state, 'salespersonId', 'Salesperson', people), ...chosen(state, 'basis', 'Basis', BASES), ...chosen(state, 'status', 'Status', STATUSES),
  ]), [all, state, people]);
  const reading = useReading(report);
  const [edit, setEdit] = useState<Partial<Rule> | null>(null);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <Freshness at={query.dataUpdatedAt ? new Date(query.dataUpdatedAt) : null} busy={query.isFetching} onRefresh={() => query.refetch()} />
        <FileButtons reading={reading} disabled={!query.data} />
        <Button size="sm" onClick={() => setEdit({ basis: 'invoiced', method: 'percent_revenue', rate: 0, priority: 0, isActive: true })}><AddIcon className="me-1 h-4 w-4" />{tx('New rule')}</Button>
      </div>
      <FilterBar active={!!(state.salespersonId || state.basis || state.status)} onReset={reset}>
        <PickMany label={tx('Salesperson')} param="salespersonId" state={state} change={change} options={people} />
        <PickMany label={tx('Basis')} param="basis" state={state} change={change} options={BASES} />
        <FilterField label={tx('Status')}>
          <select aria-label={tx('Status')} className={selectCls} value={state.status ?? ''} onChange={(e) => change({ status: e.target.value })}>
            <option value="">{tx('All')}</option>{STATUSES.map((s) => <option key={s.value} value={s.value}>{s.label}</option>)}
          </select>
        </FilterField>
      </FilterBar>
      <Answer query={query} failed={tx('Could not load the rules.')}>
        {all.length === 0
          ? <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground shadow-sm">{tx('No commission rules yet. Without a rule nobody earns a commission.')}</p>
          : <RowsOf reading={reading} onOpen={(r) => setEdit(all.find((x) => x.id === r.id) ?? null)} />}
      </Answer>
      {edit && <RuleDialog rule={edit} onClose={() => setEdit(null)} />}
    </div>
  );
}

function RuleDialog({ rule, onClose }: { rule: Partial<Rule>; onClose: () => void }) {
  const { data: people } = useCrmLookups();
  const { data: categories } = useCategoryOptions('product');
  const [form, setForm] = useState(rule);
  const [tiers, setTiers] = useState(tierText(rule.tiers ?? null));
  const parsed = parseTiers(tiers);
  const patch = (p: Partial<Rule>) => setForm((f) => ({ ...f, ...p }));
  // fixed on the rule elsewhere: shown, and left as they are
  const also = [form.productName, form.partnerName, form.partnerCategoryName].filter(Boolean);
  const reversed = !!form.validFrom && !!form.validTo && form.validFrom > form.validTo;
  const save = useCommissionSave(async () => {
    const body = {
      name: form.name?.trim(), salespersonId: form.salespersonId ?? null, teamId: form.teamId ?? null, productCategoryId: form.productCategoryId ?? null, basis: form.basis, method: form.method,
      rate: Number(form.rate), priority: Number(form.priority ?? 0), isActive: form.isActive !== false, validFrom: form.validFrom || null, validTo: form.validTo || null,
      ...(tiers !== tierText(rule.tiers ?? null) ? { tiers: parsed } : {}),
    };
    return (rule.id ? await api.put(`/sales/commissions/rules/${rule.id}`, body) : await api.post('/sales/commissions/rules', body)).data;
  }, onClose);
  const select = (label: string, value: string | null | undefined, onChange: (v: string | null) => void, none: string, list: Array<{ id: string; name: string }>, now?: string | null) => (
    <Field label={label}>
      <select aria-label={label} className={selectCls} value={value ?? ''} onChange={(e) => onChange(e.target.value || null)}>
        <option value="">{none}</option>
        {value && !list.some((o) => o.id === value) && <option value={value}>{now ?? value}</option>}
        {list.map((o) => <option key={o.id} value={o.id}>{o.name}</option>)}
      </select>
    </Field>
  );
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-lg overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{rule.id ? tx('Commission rule') : tx('New rule')}</DialogTitle>
          <DialogDescription>{tx('Of all rules that fit a sale, the one with the highest priority counts.')}{also.length > 0 && ` ${tx('This rule is also limited to:')} ${also.join(', ')}.`}</DialogDescription>
        </DialogHeader>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label={tx('Name')} className="sm:col-span-2"><Input aria-label={tx('Name')} value={form.name ?? ''} onChange={(e) => patch({ name: e.target.value })} /></Field>
          {select(tx('Salesperson'), form.salespersonId, (v) => patch({ salespersonId: v }), tx('Everyone'), people?.users ?? [], rule.salespersonName)}
          {select(tx('Sales team'), form.teamId, (v) => patch({ teamId: v }), tx('All teams'), people?.teams ?? [], rule.teamName)}
          {select(tx('Product category'), form.productCategoryId, (v) => patch({ productCategoryId: v }), tx('All products'), categories ?? [], rule.productCategoryName)}
          <Field label={tx('Basis')}><select aria-label={tx('Basis')} className={selectCls} value={form.basis} onChange={(e) => patch({ basis: e.target.value as Rule['basis'] })}><option value="invoiced">{tx('Invoiced')}</option><option value="paid">{tx('Paid')}</option></select></Field>
          <Field label={tx('Method')}><select aria-label={tx('Method')} className={selectCls} value={form.method} onChange={(e) => patch({ method: e.target.value })}>{METHODS.map(([k, v]) => <option key={k} value={k}>{v}</option>)}</select></Field>
          <Field label={tx('Rate')}><Input aria-label={tx('Rate')} type="number" min={0} step="any" value={form.rate ?? ''} onChange={(e) => patch({ rate: e.target.value as unknown as number })} /></Field>
          <Field label={tx('Valid from')}><Input aria-label={tx('Valid from')} type="date" value={form.validFrom ?? ''} onChange={(e) => patch({ validFrom: e.target.value })} /></Field>
          <Field label={tx('Valid to')}><Input aria-label={tx('Valid to')} type="date" value={form.validTo ?? ''} onChange={(e) => patch({ validTo: e.target.value })} /></Field>
          <Field label={tx('Priority')}><Input aria-label={tx('Priority')} type="number" value={form.priority ?? 0} onChange={(e) => patch({ priority: e.target.value as unknown as number })} /></Field>
          <label className="flex items-center gap-2 self-end pb-2 text-sm"><input type="checkbox" checked={form.isActive !== false} onChange={(e) => patch({ isActive: e.target.checked })} />{tx('Active')}</label>
          <Field label={tx('Tiers: from:rate, from:rate (optional)')} className="sm:col-span-2">
            <Input aria-label={tx('Tiers: from:rate, from:rate (optional)')} placeholder="0:1, 1000000:2" value={tiers} aria-invalid={parsed === null || undefined} onChange={(e) => setTiers(e.target.value)} />
          </Field>
          {parsed === null && <p role="alert" className="text-xs text-rose-600 sm:col-span-2 dark:text-rose-400">{tx('Write tiers as amount:rate, separated by commas, for example 0:1, 1000000:2.')}</p>}
          {reversed && <p role="alert" className="text-xs text-rose-600 sm:col-span-2 dark:text-rose-400">{tx('The first day is after the last day.')}</p>}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!form.name?.trim() || parsed === null || reversed || form.rate === undefined || String(form.rate) === '' || save.isPending} onClick={() => save.mutate(undefined)}>{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
