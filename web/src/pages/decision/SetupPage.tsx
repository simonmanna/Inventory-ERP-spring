import { useState } from 'react';
import { Link } from 'react-router';
import { ArrowLeft, CheckCircle2, Loader2, ShieldCheck, XCircle } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { apiMessage, notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { PERMISSIONS } from '@erp/shared';
import { HealthWeightsForm } from './HealthViews';
import { Panel } from '@/pages/sales/dashboard/widgets';
import {
  useBaselines, useCostClasses, useCreateBaseline, useDecisionSettings, useSetCostClass, useUpdateDecisionSettings,
  useVerifyBaseline, type CostClassRow, type Settings, type Verification,
} from '@/features/decision/api';

const BEHAVIOURS: Array<[CostClassRow['behaviour'], () => string]> = [
  ['variable_unit', () => tx('Moves with volume')],
  ['variable_revenue', () => tx('Moves with revenue')],
  ['fixed', () => tx('Fixed')],
  ['step_fixed', () => tx('Fixed up to a capacity')],
];

function behaviourLabel(b: string): string {
  return BEHAVIOURS.find(([k]) => k === b)?.[1]() ?? b;
}

function SettingsForm({ settings, canEdit }: { settings: Settings; canEdit: boolean }) {
  const [form, setForm] = useState({
    minimumCash: settings.minimumCash, discountRate: String(Number(settings.discountRate) * 100),
    historyMonths: String(settings.historyMonths), staleDays: String(settings.staleDays), retentionDays: String(settings.retentionDays),
  });
  const save = useUpdateDecisionSettings();
  const field = (key: keyof typeof form, label: string, hint: string) => (
    <label className="block text-sm">
      <span className="font-medium">{label}</span>
      <Input className="mt-1" inputMode="decimal" value={form[key]} disabled={!canEdit}
        onChange={(e) => setForm((f) => ({ ...f, [key]: e.target.value }))} />
      <span className="mt-0.5 block text-xs text-muted-foreground">{hint}</span>
    </label>
  );
  return (
    <form className="grid grid-cols-1 gap-4 sm:grid-cols-2" onSubmit={(e) => {
      e.preventDefault();
      save.mutate({
        minimumCash: form.minimumCash, discountRate: Number(form.discountRate) / 100, historyMonths: Number(form.historyMonths),
        staleDays: Number(form.staleDays), retentionDays: Number(form.retentionDays),
      }, { onSuccess: () => notify.success(tx('Settings saved')), onError: (err) => notify.error(apiMessage(err, tx('Could not save'))) });
    }}>
      {field('minimumCash', tx('Minimum cash'), tx('Cash below this counts as a shortfall in projections.'))}
      {field('discountRate', tx('Discount rate (% a year)'), tx('Used to value future cash flows of an investment.'))}
      {field('historyMonths', tx('Months of history'), tx('Between 12 and 60.'))}
      {field('staleDays', tx('Days before data is stale'), tx('No posting for longer than this is a data-quality warning.'))}
      {field('retentionDays', tx('Days a baseline is kept'), tx('Baselines used by a final scenario or a decision are kept longer.'))}
      {canEdit && <div className="sm:col-span-2"><Button type="submit" disabled={save.isPending}>{save.isPending && <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" />}{tx('Save')}</Button></div>}
    </form>
  );
}

function CostClassRowView({ r, canEdit }: { r: CostClassRow; canEdit: boolean }) {
  const set = useSetCostClass();
  const [pendingStep, setPendingStep] = useState(false);
  const [capacity, setCapacity] = useState(r.stepCapacity ?? '');
  const onError = (err: unknown) => notify.error(apiMessage(err, tx('Could not save')));
  const save = (behaviour: string, stepCapacity: number | null) => {
    const reset = behaviour === r.defaultBehaviour && r.directness === r.defaultDirectness;
    set.mutate(reset ? { accountId: r.accountId } : { accountId: r.accountId, behaviour, directness: r.directness, stepCapacity },
      { onSuccess: () => setPendingStep(false), onError });
  };
  const shown = pendingStep ? 'step_fixed' : r.behaviour;
  return (
    <tr className="border-t border-border/50">
      <td className="py-1.5"><span className="text-xs text-muted-foreground">{r.code}</span> {r.name}</td>
      <td className="py-1.5">
        {canEdit ? (
          <div className="flex flex-wrap items-center gap-2">
            <select className="rounded-md border bg-background px-2 py-1 text-sm" value={shown} aria-label={`${tx('Behaviour')} ${r.code}`}
              disabled={set.isPending}
              onChange={(e) => {
                const behaviour = e.target.value;
                if (behaviour === 'step_fixed') { setPendingStep(true); return; }
                setPendingStep(false);
                save(behaviour, null);
              }}>
              {BEHAVIOURS.map(([k, label]) => <option key={k} value={k}>{label()}</option>)}
            </select>
            {shown === 'step_fixed' && (
              <>
                <Input className="h-8 w-28" inputMode="decimal" value={capacity} placeholder={tx('% of today\'s volume')}
                  aria-label={`${tx('One step covers this % of today\'s volume')} ${r.code}`} onChange={(e) => setCapacity(e.target.value)} />
                <Button size="sm" variant="outline" disabled={set.isPending || !(Number(capacity) > 0)}
                  onClick={() => save('step_fixed', Number(capacity))}>{tx('Save')}</Button>
              </>
            )}
          </div>
        ) : behaviourLabel(r.behaviour)}
        {r.overridden && <span className="ms-2 text-xs text-muted-foreground">{tx('changed')}</span>}
      </td>
      <td className="py-1.5">{r.directness === 'direct' ? tx('Direct') : tx('Indirect')}</td>
    </tr>
  );
}

function CostClassTable({ canEdit }: { canEdit: boolean }) {
  const { data = [], isLoading } = useCostClasses();
  if (isLoading) return <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" />;
  return (
    <div className="overflow-x-auto">
      <table className="w-full text-sm">
        <thead><tr className="text-xs text-muted-foreground"><th className="pb-1 text-start font-medium">{tx('Account')}</th><th className="pb-1 text-start font-medium">{tx('Behaviour')}</th><th className="pb-1 text-start font-medium">{tx('Direct or indirect')}</th></tr></thead>
        <tbody>{data.map((r) => <CostClassRowView key={r.accountId} r={r} canEdit={canEdit} />)}</tbody>
      </table>
      <p className="mt-2 text-xs text-muted-foreground">{tx('Capacity: the volume up to which a step cost stays fixed, in the unit the simulations use.')}</p>
    </div>
  );
}

function VerificationLine({ v }: { v: Verification }) {
  const ok = v.intact && v.ledgerUnchanged;
  return (
    <div className={cn('mt-1 flex items-start gap-1.5 text-xs', ok ? 'text-emerald-700 dark:text-emerald-400' : 'text-amber-700 dark:text-amber-300')}>
      {ok ? <CheckCircle2 className="h-3.5 w-3.5 shrink-0" aria-hidden /> : <XCircle className="h-3.5 w-3.5 shrink-0" aria-hidden />}
      {!v.intact ? tx('The stored baseline does not match its fingerprint.')
        : v.ledgerUnchanged ? tx('Intact, and the books still give the same figures.')
          : `${tx('Intact, but the books changed since for')}: ${v.changedMonths.join(', ')}`}
    </div>
  );
}

/** Decision Center setup (ADR-S107 DC-0): settings, cost classes and frozen baselines. */
export function DecisionSetupPage() {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canConfigure = hasPermission(PERMISSIONS.decision.configure);
  const canFinance = hasPermission(PERMISSIONS.decision.finance);
  const canSimulate = hasPermission(PERMISSIONS.decision.simulate) && canFinance;
  const settings = useDecisionSettings();
  const baselines = useBaselines(canFinance);
  const create = useCreateBaseline();
  const verify = useVerifyBaseline();
  const [checked, setChecked] = useState<Record<string, Verification>>({});

  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex items-center gap-3">
        <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
        <div>
          <h1 className="text-xl font-semibold">{tx('Decision Center setup')}</h1>
          <p className="text-sm text-muted-foreground">{tx('Settings, how costs behave, and frozen baselines.')}</p>
        </div>
      </header>
      <div className="grid grid-cols-1 gap-4 xl:grid-cols-2">
        <Panel title={tx('Settings')} hint={tx('Proposed defaults until the owner signs them off.')}>
          {settings.data ? <SettingsForm settings={settings.data} canEdit={canConfigure} /> : <Loader2 className="h-4 w-4 animate-spin motion-reduce:animate-none" />}
        </Panel>
        {canFinance && (
          <Panel title={tx('Baselines')} hint={tx('A baseline freezes the figures a calculation starts from, with a fingerprint to check it later.')}>
            {canSimulate && (
              <Button size="sm" className="mb-3" disabled={create.isPending} onClick={() => create.mutate({}, {
                onSuccess: () => notify.success(tx('Baseline frozen')), onError: (err) => notify.error(apiMessage(err, tx('Could not save'))),
              })}>
                {create.isPending ? <Loader2 className="me-1 h-4 w-4 animate-spin motion-reduce:animate-none" /> : <ShieldCheck className="me-1 h-4 w-4" aria-hidden />}{tx('Freeze a baseline now')}
              </Button>
            )}
            <ul className="space-y-2 text-sm">
              {(baselines.data ?? []).map((b) => (
                <li key={b.id} className="rounded-lg border p-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span>{`${tx('To')} ${b.asOf} · ${b.fromMonth} – ${b.toMonth} · ${tx('Grade')} ${b.qualityGrade}`}</span>
                    <Button size="sm" variant="outline" disabled={verify.isPending} onClick={() => verify.mutate(b.id, {
                      onSuccess: (v) => setChecked((c) => ({ ...c, [b.id]: v })), onError: (err) => notify.error(apiMessage(err, tx('Could not save'))),
                    })}>{tx('Check')}</Button>
                  </div>
                  <div className="mt-0.5 font-mono text-[11px] text-muted-foreground" title={b.stateHash}>{b.stateHash.slice(0, 16)}…</div>
                  {checked[b.id] && <VerificationLine v={checked[b.id]} />}
                </li>
              ))}
              {baselines.data?.length === 0 && <li className="text-muted-foreground">{tx('No baseline yet.')}</li>}
            </ul>
          </Panel>
        )}
      </div>
      <Panel title={tx('Health scorecard weights')} hint={tx('How much each area counts in the overall health score.')}>
        <HealthWeightsForm canEdit={canConfigure} />
      </Panel>
      {canFinance && (
        <Panel title={tx('How costs behave')} hint={tx('Used by every simulation: a cost that moves with volume, with revenue, stays fixed, or is fixed up to a capacity. The defaults follow the account type.')}>
          <CostClassTable canEdit={canConfigure} />
        </Panel>
      )}
    </div>
  );
}
