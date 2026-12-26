import { useState } from 'react';
import { Link } from 'react-router';
import { Loader2, Pencil, Plus, Trash2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { StatusPill } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Skeleton } from '@/components/ui/skeleton';
import { useBuilderMeta } from '@/features/approvals/api';
import {
  useApprovalGrid, useSaveApprovalGrid, type ApprovalDocument, type ApprovalGrid, type Approver, type GridCell, type GridStep, type Level,
} from '@/features/performance/api';
import { Field, Section, selectClass } from '@/pages/hr/hr-ui';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { APPROVER_LABEL, DOCUMENT_LABEL, LEVEL_LABEL } from '../perf-format';
import { Note } from '../perf-ui';

const LEVELS: Level[] = ['employee', 'team', 'department', 'company'];
const DOCUMENTS = Object.keys(DOCUMENT_LABEL) as ApprovalDocument[];

/** Who approves what, level by level (APR-4, APR-12, APR-13). */
export function ApprovalsTab() {
  const { data, isLoading, error } = useApprovalGrid();
  const canSave = useAuthStore((s) => s.hasPermission)(PERMISSIONS.approvals.manage);
  const [cell, setCell] = useState<GridCell | null>(null);
  if (isLoading) return <Skeleton className="h-64" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The approvals could not be loaded.'))}</p>;
  return (
    <div className="space-y-4">
      <Problems grid={data} />
      <Section title={tx('Who approves')}>
        <div className="space-y-1 text-sm text-muted-foreground">
          <p>{tx('If the approver is the person who asks, it goes to that person’s own line manager, unless they may approve their own proposals.')}</p>
          <Everything approvers={data.approvers} />
          {!canSave && <p>{tx('To change it you also need the permission to manage approval workflows.')}</p>}
        </div>
        <div className="grid gap-3 lg:grid-cols-2">
          {LEVELS.map((level) => (
            <div key={level} className="rounded-xl border p-3">
              <h3 className="text-sm font-semibold">{LEVEL_LABEL[level]}</h3>
              <ul className="mt-2 divide-y">
                {DOCUMENTS.map((type) => {
                  const c = data.cells.find((x) => x.level === level && x.entityType === type);
                  return c && (
                    <li key={type} className="flex items-start justify-between gap-3 py-2">
                      <div className="min-w-0">
                        <div className="text-xs text-muted-foreground">{DOCUMENT_LABEL[type]}</div>
                        <CellText cell={c} />
                      </div>
                      {canSave && <Button variant="ghost" size="icon" className="h-8 w-8 shrink-0" aria-label={tx('Change approver')} onClick={() => setCell(c)}><Pencil className="h-4 w-4" /></Button>}
                    </li>
                  );
                })}
              </ul>
            </div>
          ))}
        </div>
      </Section>
      {cell && <CellDialog cell={cell} onClose={() => setCell(null)} />}
    </div>
  );
}

/** The people who decide beside the rules below and wherever these name nobody (APR-14). */
function Everything({ approvers }: { approvers: ApprovalGrid['approvers'] }) {
  if (!approvers.length) return <p>{tx('Nobody has the permission to approve everything. Where nobody below can decide, nothing can be submitted.')}</p>;
  const some = approvers.slice(0, 8).map((a) => (a.own ? tx('{{name}} (also their own proposals)', { name: a.name }) : a.name));
  if (approvers.length > some.length) some.push(tx('and {{n}} more', { n: approvers.length - some.length }));
  return (
    <p>
      {tx('These people may decide on everything, also where nobody below can:')}{' '}
      <span className="font-medium text-foreground">{some.join(', ')}</span>.{' '}
      <Link className="underline" to="/performance/setup?tab=permissions">{tx('Change the permissions')}</Link>
    </p>
  );
}

/** A rule made on the Approval Workflows screen may name other permissions. */
const otherPermissions = (s: GridStep) => (s.approver === 'permission' ? (s.permissions ?? []).filter((k) => k !== PERMISSIONS.performance.approve) : []);

function CellText({ cell }: { cell: GridCell }) {
  if (!cell.steps.length) return <StatusPill tone="warning">{tx('To be chosen')}</StatusPill>;
  return (
    <div className="space-y-0.5 text-sm">
      {cell.steps.map((s, i) => (
        <div key={i}>
          {cell.steps.length > 1 && `${i + 1}. `}{APPROVER_LABEL[s.approver]}
          {(s.approver === 'role' || s.approver === 'user') && <Chosen step={s} type={cell.entityType} />}
          {otherPermissions(s).length > 0 && <span className="text-muted-foreground">: {s.permissions?.join(', ')}</span>}
          {s.requiredCount > 1 && ` · ${tx('{{n}} approvals', { n: s.requiredCount })}`}
        </div>
      ))}
      {cell.problem && <StatusPill tone="danger">{tx('Nobody can approve this')}</StatusPill>}
    </div>
  );
}

/** Names of the chosen roles or people. */
function Chosen({ step, type }: { step: GridStep; type: ApprovalDocument }) {
  const { data } = useBuilderMeta(type);
  const names = step.approver === 'role' ? step.roleIds.map((id) => data?.roles.find((r) => r.id === id)?.name)
    : step.userIds.map((id) => data?.users.find((u) => u.id === id)?.name);
  return <span className="text-muted-foreground">: {names.map((n) => n ?? '…').join(', ') || '—'}</span>;
}

/** What has to be arranged before everybody's targets can be approved. */
function Problems({ grid }: { grid: ApprovalGrid }) {
  const { departments, teams, employeesWithoutLineManager } = grid.missing;
  if (!departments.length && !teams.length && !employeesWithoutLineManager && !grid.stuck.length && !grid.otherRules.length) return null;
  return (
    <Note tone="warning">
      <ul className="space-y-1">
        {departments.length > 0 && <li>{tx('Departments without a manager who can sign in: {{names}}.', { names: departments.map((d) => d.name).join(', ') })} <Link className="underline" to="/hr/departments">{tx('Departments')}</Link></li>}
        {teams.length > 0 && <li>{tx('Teams without a leader: {{names}}.', { names: teams.map((t) => t.name).join(', ') })} <Link className="underline" to="/hr/teams">{tx('Teams')}</Link></li>}
        {employeesWithoutLineManager > 0 && <li>{tx('Employees without a line manager: {{n}}.', { n: employeesWithoutLineManager })} <Link className="underline" to="/hr/employees">{tx('Employees')}</Link></li>}
        {grid.stuck.map((s) => <li key={s.requestId}>{tx('{{name}} waits, but nobody can decide it.', { name: s.reference ?? '—' })} <Link className="underline" to={`/performance/scorecards/${s.entityId}`}>{tx('Open scorecard')}</Link></li>)}
        {grid.otherRules.length > 0 && <li>{tx('Other rules for these documents exist and may apply first: {{names}}.', { names: grid.otherRules.map((r) => r.name).join(', ') })} <Link className="underline" to="/approval-workflows">{tx('Approval workflows')}</Link></li>}
      </ul>
    </Note>
  );
}

const emptyStep = (): GridStep => ({ approver: 'department_manager', roleIds: [], userIds: [], requiredCount: 1 });

function CellDialog({ cell, onClose }: { cell: GridCell; onClose: () => void }) {
  const [steps, setSteps] = useState<GridStep[]>(cell.steps.length ? cell.steps : [emptyStep()]);
  const meta = useBuilderMeta(cell.entityType);
  const save = useSaveApprovalGrid();
  const put = (i: number, patch: Partial<GridStep>) => setSteps(steps.map((s, x) => (x === i ? { ...s, ...patch } : s)));
  const ready = steps.every((s) => (s.approver !== 'role' || s.roleIds.length > 0) && (s.approver !== 'user' || s.userIds.length > 0));
  const send = () => save.mutate([{
    level: cell.level, entityType: cell.entityType, steps: steps.map((s) => ({
      approver: s.approver, requiredCount: s.requiredCount, roleIds: s.approver === 'role' ? s.roleIds : [], userIds: s.approver === 'user' ? s.userIds : [],
    })),
  }], {
    onSuccess: (grid) => {
      if (grid.held) notify.info(tx('Sent for approval'), tx('Changes of approval rules need a second person in this company.'));
      else notify.success(tx('Approver saved'));
      onClose();
    },
    onError: (err) => notify.error(apiMessage(err, tx('The approver could not be saved'))),
  });
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{LEVEL_LABEL[cell.level]} · {DOCUMENT_LABEL[cell.entityType]}</DialogTitle>
          <DialogDescription>{tx('Steps are decided one after the other.')}</DialogDescription>
        </DialogHeader>
        <ol className="space-y-3">
          {steps.map((s, i) => (
            <li key={i} className="space-y-3 rounded-lg border p-3">
              <div className="flex items-end gap-2">
                <div className="min-w-0 flex-1">
                  <Field label={tx('Step {{n}}: who approves', { n: i + 1 })} htmlFor={`step-${i}`}>
                    <select id={`step-${i}`} className={`${selectClass} w-full`} value={s.approver} onChange={(e) => put(i, { approver: e.target.value as Approver, requiredCount: 1 })}>
                      {(Object.keys(APPROVER_LABEL) as Approver[]).map((a) => <option key={a} value={a}>{APPROVER_LABEL[a]}</option>)}
                    </select>
                  </Field>
                </div>
                <Button type="button" variant="ghost" size="icon" className="text-destructive" aria-label={tx('Remove step')} disabled={steps.length === 1} onClick={() => setSteps(steps.filter((_, x) => x !== i))}><Trash2 className="h-4 w-4" /></Button>
              </div>
              {s.approver === 'role' && <Choices loading={meta.isLoading} options={(meta.data?.roles ?? []).map((r) => ({ id: r.id, name: r.name }))} chosen={s.roleIds} onChange={(roleIds) => put(i, { roleIds })} label={tx('Anybody with one of these roles')} />}
              {s.approver === 'user' && <Choices loading={meta.isLoading} options={(meta.data?.users ?? []).map((u) => ({ id: u.id, name: u.name }))} chosen={s.userIds} onChange={(userIds) => put(i, { userIds, requiredCount: Math.min(s.requiredCount, Math.max(1, userIds.length)) })} label={tx('These people')} />}
              {(s.approver === 'role' || s.approver === 'permission' || s.userIds.length > 1 && s.approver === 'user') && (
                <Field label={tx('Approvals needed')} htmlFor={`count-${i}`}>
                  <select id={`count-${i}`} className={selectClass} value={s.requiredCount} onChange={(e) => put(i, { requiredCount: Number(e.target.value) })}>
                    {Array.from({ length: s.approver === 'user' ? s.userIds.length : 5 }, (_, n) => n + 1).map((n) => <option key={n} value={n}>{n}</option>)}
                  </select>
                </Field>
              )}
            </li>
          ))}
        </ol>
        <Button type="button" variant="outline" size="sm" className="justify-self-start" disabled={steps.length >= 10} onClick={() => setSteps([...steps, emptyStep()])}><Plus className="me-1.5 h-4 w-4" />{tx('Add step')}</Button>
        <DialogFooter className="gap-2">
          <Button variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!ready || save.isPending} onClick={send}>{save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function Choices({ options, chosen, onChange, label, loading }: { options: { id: string; name: string }[]; chosen: string[]; onChange: (ids: string[]) => void; label: string; loading: boolean }) {
  return (
    <fieldset className="space-y-1">
      <legend className="text-sm font-medium">{label}</legend>
      {loading && <Skeleton className="h-16" />}
      <div className="max-h-44 space-y-1 overflow-y-auto rounded-md border p-2">
        {options.map((o) => (
          <label key={o.id} className="flex items-center gap-2 text-sm">
            <input type="checkbox" className="h-4 w-4 accent-primary" checked={chosen.includes(o.id)} onChange={(e) => onChange(e.target.checked ? [...chosen, o.id] : chosen.filter((x) => x !== o.id))} />
            {o.name}
          </label>
        ))}
      </div>
    </fieldset>
  );
}
