import { useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { Loader2, Plus } from 'lucide-react';
import { DataTable, type Column } from '@/components/data-table';
import { FilterSelect, ListCard, ListToolbar, SearchInput, StatusPill } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { EmployeePicker } from '@/features/hr/EmployeePicker';
import { useKpis, useSaveKpi, type Kpi, type KpiForm, type Method, type PeriodType, type Unit } from '@/features/performance/api';
import { Field, selectClass } from '@/pages/hr/hr-ui';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { isNumber, numberText } from '../goal-editor';
import { AREA_LABEL, METHOD_HINT, METHOD_LABEL, PERIOD_LABEL, UNIT_LABEL, areaLabel, figure } from '../perf-format';
import { Note } from '../perf-ui';

/** The KPI library (KPI-1 to KPI-7). */
export function KpisTab() {
  const [typed, setTyped] = useState('');
  const search = useDebouncedValue(typed, 300).trim();
  const [area, setArea] = useState('');
  const [editing, setEditing] = useState<Kpi | 'new' | null>(null);
  const { data, isLoading, isError, error } = useKpis({ search: search || undefined, area: area || undefined, pageSize: 200 });
  const rows = data?.data ?? [];
  const columns: Column<Kpi>[] = [
    {
      key: 'name', header: tx('KPI'), render: (k) => (
        <div className="max-w-md">
          <div className="font-medium">{tx(k.name)} {!k.isActive && <StatusPill tone="neutral">{tx('Off')}</StatusPill>}</div>
          {k.description && <div className="text-xs text-muted-foreground">{tx(k.description)}</div>}
          {k.closed && <div className="text-xs text-amber-700 dark:text-amber-400">{tx(k.closed)}</div>}
        </div>
      ),
    },
    { key: 'area', header: tx('KPI area'), render: (k) => areaLabel(k.area) },
    { key: 'method', header: tx('Method'), render: (k) => <div>{METHOD_LABEL[k.method]}<div className="text-xs text-muted-foreground">{k.lowerIsBetter ? tx('lower is better') : tx('higher is better')}</div></div> },
    {
      key: 'source', header: tx('Source'), render: (k) => (k.automatic ? (
        <div>{tx('Automatic')}{k.report && <div className="text-xs text-muted-foreground">{k.reportRoute
          ? <Link className="hover:underline" to={k.reportRoute} onClick={(e) => e.stopPropagation()}>{tx(k.report)}</Link> : tx(k.report)}</div>}</div>
      ) : tx('Typed in')),
    },
    { key: 'owner', header: tx('Responsible'), render: (k) => k.owner?.name ?? '—' },
    { key: 'target', header: tx('Default target'), className: 'text-end', render: (k) => <span className="tabular-nums">{figure(k.defaultTarget, k)}</span> },
  ];
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <ListToolbar>
          <SearchInput value={typed} onChange={setTyped} placeholder={tx('Search KPIs…')} />
          <FilterSelect value={area} onChange={setArea} allLabel={tx('Every area')} options={Object.entries(AREA_LABEL).map(([value, label]) => ({ value, label }))} />
        </ListToolbar>
        <Button onClick={() => setEditing('new')}><Plus className="me-1.5 h-4 w-4" />{tx('New KPI')}</Button>
      </div>
      {isError && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The KPIs could not be loaded.'))}</p>}
      <ListCard><DataTable columns={columns} data={rows} loading={isLoading} getRowId={(k) => k.id} onRowClick={setEditing} emptyMessage={tx('No KPI matches.')} /></ListCard>
      {editing && <KpiDialog kpi={editing === 'new' ? null : editing} onClose={() => setEditing(null)} />}
    </div>
  );
}

const text = (v: number | null | undefined) => (v === null || v === undefined ? '' : String(v));

function KpiDialog({ kpi, onClose }: { kpi: Kpi | null; onClose: () => void }) {
  const [f, setF] = useState({
    code: kpi?.code ?? '', name: kpi?.name ?? '', description: kpi?.description ?? '', area: kpi?.area ?? 'sales',
    method: (kpi?.method ?? 'sum') as Method, unit: (kpi?.unit ?? 'number') as Unit, unitLabel: kpi?.unitLabel ?? '',
    lowerIsBetter: kpi?.lowerIsBetter ?? false, minPeriod: (kpi?.minPeriod ?? 'week') as PeriodType,
    defaultTarget: text(kpi?.defaultTarget), defaultWeight: text(kpi?.defaultWeight),
    ownerId: kpi?.owner?.id ?? '', ownerName: kpi?.owner?.name ?? '',
    aheadLimit: text(kpi?.aheadLimit ?? 110), onTrackLimit: text(kpi?.onTrackLimit ?? 90), atRiskLimit: text(kpi?.atRiskLimit ?? 70),
    isActive: kpi?.isActive ?? true,
  });
  const save = useSaveKpi();
  const put = (patch: Partial<typeof f>) => setF((old) => ({ ...old, ...patch }));
  // the source, or the first submitted scorecard, fixes what is measured (KPI-4, KPI-6)
  const fixed = !!kpi && (kpi.automatic || kpi.used);
  const limits = [f.aheadLimit, f.onTrackLimit, f.atRiskLimit].every(isNumber)
    && Number(numberText(f.aheadLimit)) > Number(numberText(f.onTrackLimit)) && Number(numberText(f.onTrackLimit)) > Number(numberText(f.atRiskLimit));
  const optional = (v: string) => !v.trim() || isNumber(v);
  const ready = !!f.name.trim() && !!f.area.trim() && limits && optional(f.defaultTarget) && optional(f.defaultWeight)
    && (f.unit !== 'other' || !!f.unitLabel.trim());
  const send = () => {
    const form: KpiForm = {
      ...(f.code.trim() ? { code: f.code.trim() } : {}), name: f.name.trim(), description: f.description.trim() || null, area: f.area.trim(),
      method: f.method, unit: f.unit, unitLabel: f.unit === 'other' ? f.unitLabel.trim() : null, lowerIsBetter: f.lowerIsBetter, minPeriod: f.minPeriod,
      defaultTarget: numberText(f.defaultTarget), defaultWeight: numberText(f.defaultWeight), ownerId: f.ownerId || null,
      aheadLimit: numberText(f.aheadLimit), onTrackLimit: numberText(f.onTrackLimit), atRiskLimit: numberText(f.atRiskLimit), isActive: f.isActive,
    };
    save.mutate({ id: kpi?.id, form }, {
      onSuccess: () => { notify.success(tx('KPI saved')); onClose(); },
      onError: (err) => notify.error(apiMessage(err, tx('The KPI could not be saved'))),
    });
  };
  const select = (id: string, value: string, options: [string, string][], change: (v: string) => void, disabled = fixed) => (
    <select id={id} className={`${selectClass} disabled:opacity-60`} value={value} disabled={disabled} onChange={(e) => change(e.target.value)}>
      {options.map(([v, label]) => <option key={v} value={v}>{label}</option>)}
    </select>
  );
  const areas = Object.entries(AREA_LABEL).concat(f.area in AREA_LABEL ? [] : [[f.area, f.area]]);
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-2xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{kpi ? tx(kpi.name) : tx('New KPI')}</DialogTitle>
          <DialogDescription>
            {kpi?.automatic ? tx('The figure comes from the system: {{report}}', { report: kpi.report ? tx(kpi.report) : '—' }) : tx('Somebody types the figure of this KPI in.')}
          </DialogDescription>
        </DialogHeader>
        {kpi?.used && !kpi.automatic && <Note>{tx('This KPI is on a submitted scorecard, so its method, unit and direction stay as they are. Create a new KPI to measure something else.')}</Note>}
        <div className="grid items-start gap-3 sm:grid-cols-2">
          <Field label={`${tx('Name')} *`} htmlFor="kpi-name"><Input id="kpi-name" maxLength={120} value={f.name} onChange={(e) => put({ name: e.target.value })} /></Field>
          <Field label={tx('Code')} htmlFor="kpi-code"><Input id="kpi-code" maxLength={40} placeholder={tx('automatic')} disabled={!!kpi} value={f.code} onChange={(e) => put({ code: e.target.value })} /></Field>
          <Wide><Field label={tx('What is measured')} htmlFor="kpi-description"><Textarea id="kpi-description" rows={2} maxLength={1000} value={f.description} onChange={(e) => put({ description: e.target.value })} /></Field></Wide>
          <Field label={tx('KPI area')} htmlFor="kpi-area">{select('kpi-area', f.area, areas, (v) => put({ area: v }), !!kpi?.automatic)}</Field>
          <Field label={tx('Shortest period')} htmlFor="kpi-min">{select('kpi-min', f.minPeriod, Object.entries(PERIOD_LABEL), (v) => put({ minPeriod: v as PeriodType }), !!kpi?.automatic)}</Field>
          <Field label={tx('Method')} htmlFor="kpi-method">
            {select('kpi-method', f.method, Object.entries(METHOD_LABEL), (v) => put({ method: v as Method }))}
            <p className="text-xs text-muted-foreground">{METHOD_HINT[f.method]}</p>
          </Field>
          <Field label={tx('Unit')} htmlFor="kpi-unit">{select('kpi-unit', f.unit, Object.entries(UNIT_LABEL), (v) => put({ unit: v as Unit }))}</Field>
          {f.unit === 'other' && <Field label={`${tx('Name of the unit')} *`} htmlFor="kpi-label"><Input id="kpi-label" maxLength={30} disabled={fixed} value={f.unitLabel} onChange={(e) => put({ unitLabel: e.target.value })} /></Field>}
          <Field label={tx('Direction')} htmlFor="kpi-direction">
            {select('kpi-direction', f.lowerIsBetter ? 'lower' : 'higher', [['higher', tx('Higher is better')], ['lower', tx('Lower is better')]], (v) => put({ lowerIsBetter: v === 'lower' }))}
          </Field>
          <Field label={tx('Default target')} htmlFor="kpi-target"><Input id="kpi-target" inputMode="decimal" value={f.defaultTarget} onChange={(e) => put({ defaultTarget: e.target.value })} /></Field>
          <Field label={tx('Default weight in %')} htmlFor="kpi-weight"><Input id="kpi-weight" inputMode="decimal" value={f.defaultWeight} onChange={(e) => put({ defaultWeight: e.target.value })} /></Field>
          <Field label={tx('Looks after the KPI')} htmlFor="kpi-owner">
            <EmployeePicker id="kpi-owner" value={f.ownerId} label={f.ownerName} clearLabel={tx('Nobody')} onPick={(id, name) => put({ ownerId: id, ownerName: name })} />
          </Field>
        </div>
        <fieldset className="space-y-2 rounded-lg border p-3">
          <legend className="px-1 text-sm font-medium">{tx('During the period, in % of what is expected by now')}</legend>
          <div className="grid items-start gap-3 sm:grid-cols-3">
            <Field label={tx('Ahead from')} htmlFor="kpi-ahead"><Input id="kpi-ahead" inputMode="decimal" value={f.aheadLimit} onChange={(e) => put({ aheadLimit: e.target.value })} /></Field>
            <Field label={tx('On track from')} htmlFor="kpi-track"><Input id="kpi-track" inputMode="decimal" value={f.onTrackLimit} onChange={(e) => put({ onTrackLimit: e.target.value })} /></Field>
            <Field label={tx('At risk from')} htmlFor="kpi-risk"><Input id="kpi-risk" inputMode="decimal" value={f.atRiskLimit} onChange={(e) => put({ atRiskLimit: e.target.value })} /></Field>
          </div>
          {!limits && <p className="text-xs text-destructive">{tx('Ahead must be above on track, and on track above at risk.')}</p>}
        </fieldset>
        <label className="flex items-center gap-2 text-sm">
          <input type="checkbox" className="h-4 w-4 accent-primary" checked={f.isActive} onChange={(e) => put({ isActive: e.target.checked })} />
          {tx('Can be added to scorecards')}
        </label>
        <DialogFooter className="gap-2">
          <Button variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!ready || save.isPending} onClick={send}>{save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

const Wide = ({ children }: { children: ReactNode }) => <div className="sm:col-span-2">{children}</div>;
