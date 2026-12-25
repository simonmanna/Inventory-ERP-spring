import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ArrowLeft, GitCompare, Loader2, Plus } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { date } from '@/lib/format';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { apiMessage, notify } from '@/lib/notify';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { Panel } from '@/pages/sales/dashboard/widgets';
import {
  useBaselines, useCreateBaseline, useCreateScenario, usePricingProducts, useScenarios, useScenarioTemplates,
  type ScenarioKind,
} from '@/features/decision/api';
import { NativeSelect, Pill, kindLabel, statusLabel, statusTone, useDecisionRights, baselineNote } from './shared';

export function NewScenarioDialog({ open, onClose, initialKind = 'business', initialBaseline = '' }: { open: boolean; onClose: () => void; initialKind?: ScenarioKind; initialBaseline?: string }) {
  const navigate = useNavigate();
  const templates = useScenarioTemplates();
  const baselines = useBaselines(open);
  const createBaseline = useCreateBaseline();
  const create = useCreateScenario();
  const [name, setName] = useState('');
  const [kind, setKind] = useState<ScenarioKind>(initialKind);
  const [template, setTemplate] = useState('realistic');
  const [baselineId, setBaselineId] = useState(initialBaseline);
  const [search, setSearch] = useState('');
  const [productId, setProductId] = useState('');
  const debounced = useDebouncedValue(search, 300);
  const products = usePricingProducts(kind === 'pricing' && baselineId ? baselineId : undefined, debounced);
  const busy = create.isPending || createBaseline.isPending;

  const submit = () => {
    const business = kind === 'business'
      ? (template === 'blank' ? { horizonMonths: 12, profile: 'average' as const, baseMonths: 12, drivers: [] } : templates.data?.[template])
      : undefined;
    const planning = kind === 'cashflow' ? { cashflow: { horizonMonths: 12, items: [] } }
      : kind === 'working_capital' ? { workingCapital: { lookbackMonths: 12, rampMonths: 3, horizonMonths: 12 } }
        : kind === 'expansion' ? { expansion: { type: 'branch' as const, label: name.trim(), investment: 0, monthlyRevenue: 0, grossMarginPct: 30, horizonMonths: 60, rampMonths: 6 } }
          : {};
    create.mutateAsync({ name: name.trim(), kind, baselineId: baselineId || undefined, business, pricing: kind === 'pricing' ? { lookbackMonths: 12, items: [{ productId }] } : undefined, ...planning })
      .then((d) => { onClose(); navigate(`/decision/scenarios/${d.scenario.id}`); },
        (err) => notify.error(apiMessage(err, tx('Could not create the scenario'))));
  };

  return (
    <Dialog open={open} onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent className="max-w-lg">
        <DialogHeader><DialogTitle>{tx('New scenario')}</DialogTitle></DialogHeader>
        <div className="space-y-3 text-sm">
          <label className="block"><span className="font-medium">{tx('Name')}</span>
            <Input className="mt-1" value={name} maxLength={120} onChange={(e) => setName(e.target.value)} /></label>
          <label className="block"><span className="font-medium">{tx('Kind')}</span>
            <NativeSelect className="mt-1 w-full" label={tx('Kind')} value={kind} onChange={(v) => setKind(v as ScenarioKind)}>
              <option value="business">{tx('Business: volume, prices, costs')}</option>
              <option value="pricing">{tx('Pricing: products, margins, discounts')}</option>
              <option value="cashflow">{tx('Cash flow: the next months\' bank balance')}</option>
              <option value="working_capital">{tx('Working capital: collect, stock and pay days')}</option>
              <option value="expansion">{tx('Expansion: a branch, staff, equipment or product line')}</option>
            </NativeSelect></label>
          <label className="block"><span className="font-medium">{tx('Baseline')}</span>
            <NativeSelect className="mt-1 w-full" label={tx('Baseline')} value={baselineId} onChange={setBaselineId}>
              <option value="">{tx('Freeze the books now')}</option>
              {(baselines.data ?? []).map((b) => <option key={b.id} value={b.id}>{`${b.asOf} · ${tx('Grade')} ${b.qualityGrade}${b.note ? ` · ${baselineNote(b.note)}` : ''}`}</option>)}
            </NativeSelect></label>
          {kind === 'business' && (
            <label className="block"><span className="font-medium">{tx('Start from')}</span>
              <NativeSelect className="mt-1 w-full" label={tx('Start from')} value={template} onChange={setTemplate}>
                <option value="blank">{tx('No changes')}</option>
                <option value="optimistic">{tx('Optimistic')}</option>
                <option value="realistic">{tx('Realistic')}</option>
                <option value="pessimistic">{tx('Pessimistic')}</option>
              </NativeSelect>
              <span className="mt-1 block text-xs text-muted-foreground">{tx('Starting values are proposals; change every driver to your own view.')}</span>
            </label>
          )}
          {kind === 'pricing' && (
            !baselineId ? (
              <div className="rounded-lg border p-3">
                <p className="mb-2 text-xs text-muted-foreground">{tx('A pricing scenario starts from a baseline: freeze one, then choose the first product.')}</p>
                <Button size="sm" variant="outline" disabled={createBaseline.isPending} onClick={() => createBaseline.mutate({ note: tx('For pricing') }, {
                  onSuccess: (b) => setBaselineId(b.id), onError: (err) => notify.error(apiMessage(err, tx('Could not freeze the baseline'))),
                })}>{createBaseline.isPending && <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" />}{tx('Freeze a baseline now')}</Button>
              </div>
            ) : (
              <div>
                <span className="font-medium">{tx('First product')}</span>
                <Input className="mt-1" placeholder={tx('Search products…')} value={search} onChange={(e) => setSearch(e.target.value)} />
                <ul className="mt-1 max-h-40 overflow-y-auto rounded-md border">
                  {(products.data ?? []).map((p) => (
                    <li key={p.productId}>
                      <button type="button" className={`flex w-full justify-between px-2 py-1 text-start hover:bg-muted ${productId === p.productId ? 'bg-muted font-medium' : ''}`} onClick={() => setProductId(p.productId)}>
                        <span className="truncate">{p.code} · {p.name}</span><span className="text-xs text-muted-foreground">{Number(p.soldQty).toLocaleString()}</span>
                      </button>
                    </li>
                  ))}
                  {products.data?.length === 0 && <li className="px-2 py-1 text-muted-foreground">{tx('No products found.')}</li>}
                </ul>
              </div>
            )
          )}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={busy || !name.trim() || (kind === 'pricing' && !productId)} onClick={submit}>
            {busy && <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" />}{tx('Create')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** Decision Center scenarios (ADR-S107 DC-1): list, new, compare. */
export function ScenariosPage() {
  const rights = useDecisionRights();
  const navigate = useNavigate();
  const [status, setStatus] = useState('');
  const [kind, setKind] = useState('');
  const [picked, setPicked] = useState<string[]>([]);
  const [open, setOpen] = useState(false);
  const { data = [], isLoading } = useScenarios({ status: status || undefined, kind: kind || undefined });
  const toggle = (id: string) => setPicked((p) => (p.includes(id) ? p.filter((x) => x !== id) : p.length >= 5 ? p : [...p, id]));

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Simulations')}</h1>
            <p className="text-sm text-muted-foreground">{tx('Try a decision on a copy of the books before you make it. Nothing here changes the books.')}</p>
          </div>
        </div>
        <div className="flex gap-2">
          <Button variant="outline" disabled={picked.length < 2} onClick={() => navigate(`/decision/scenarios/compare?ids=${picked.join(',')}`)}>
            <GitCompare className="me-1 h-4 w-4" aria-hidden />{`${tx('Compare')} (${picked.length})`}
          </Button>
          {rights.simulate && <Button onClick={() => setOpen(true)}><Plus className="me-1 h-4 w-4" aria-hidden />{tx('New scenario')}</Button>}
        </div>
      </header>
      <Panel title={tx('Scenarios')} hint={tx('Pick two to five scenarios that have been run to compare them.')}>
        <div className="mb-3 flex flex-wrap gap-2">
          <NativeSelect label={tx('Status')} value={status} onChange={setStatus}>
            <option value="">{tx('All statuses')}</option>
            <option value="draft">{tx('Draft')}</option>
            <option value="final">{tx('Final')}</option>
            <option value="archived">{tx('Archived')}</option>
          </NativeSelect>
          <NativeSelect label={tx('Kind')} value={kind} onChange={setKind}>
            <option value="">{tx('All kinds')}</option>
            <option value="business">{tx('Business')}</option>
            <option value="pricing">{tx('Pricing')}</option>
            <option value="cashflow">{tx('Cash flow')}</option>
            <option value="working_capital">{tx('Working capital')}</option>
            <option value="expansion">{tx('Expansion')}</option>
          </NativeSelect>
        </div>
        {isLoading ? <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" /> : data.length === 0 ? (
          <p className="py-8 text-center text-sm text-muted-foreground">{tx('No scenarios yet.')}</p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead><tr className="text-xs text-muted-foreground">
                <th className="w-8 pb-1" /><th className="pb-1 text-start font-medium">{tx('Name')}</th><th className="pb-1 text-start font-medium">{tx('Kind')}</th>
                <th className="pb-1 text-start font-medium">{tx('Status')}</th><th className="pb-1 text-start font-medium">{tx('Baseline')}</th>
                <th className="pb-1 text-end font-medium">{tx('Version')}</th><th className="pb-1 text-end font-medium">{tx('Last run')}</th>
              </tr></thead>
              <tbody>
                {data.map((s) => (
                  <tr key={s.id} className="border-t border-border/50">
                    <td className="py-1.5"><input type="checkbox" aria-label={`${tx('Compare')} ${s.name}`} checked={picked.includes(s.id)} disabled={!s.lastRunId} onChange={() => toggle(s.id)} /></td>
                    <td className="py-1.5"><Link className="font-medium text-primary hover:underline" to={`/decision/scenarios/${s.id}`}>{s.name}</Link></td>
                    <td className="py-1.5">{kindLabel(s.kind)}</td>
                    <td className="py-1.5"><Pill tone={statusTone(s.status)}>{statusLabel(s.status)}</Pill></td>
                    <td className="py-1.5">{s.baselineAsOf}</td>
                    <td className="py-1.5 text-end tabular-nums">{s.currentVersion}</td>
                    <td className="py-1.5 text-end">{s.lastRunAt ? date(s.lastRunAt) : <span className="text-muted-foreground">{tx('Not run')}</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Panel>
      {open && <NewScenarioDialog open={open} onClose={() => setOpen(false)} />}
    </div>
  );
}
