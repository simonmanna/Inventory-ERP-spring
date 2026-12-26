import { useState } from 'react';
import { Link } from 'react-router';
import { Loader2, Pencil } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { StatusPill } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Skeleton } from '@/components/ui/skeleton';
import { useRolePermissions, useSaveRolePermissions, type RolePermissions } from '@/features/performance/api';
import { PERF_PERMISSIONS, perfPermissionName } from '@/features/performance/permissions';
import { Section } from '@/pages/hr/hr-ui';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { afterSave } from '../after-save';
import { Note } from '../perf-ui';
import { changeOf, lastHolder } from './rights';

const p = PERMISSIONS.performance;

/** Which role may do what in Performance & Goals (SEC-9). The same permissions are part of the roles under Staff. */
export function PermissionsTab() {
  const { data, isLoading, error } = useRolePermissions();
  const canSave = useAuthStore((s) => s.hasPermission)(PERMISSIONS.role.update);
  const [role, setRole] = useState<RolePermissions | null>(null);
  if (isLoading) return <Skeleton className="h-64" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The permissions could not be loaded.'))}</p>;
  return (
    <Section title={tx('Who may do what')}>
      <p className="text-sm text-muted-foreground">
        {tx('At first only administrators work with performance and goals. Give every other role what it needs; a change counts at once for everybody with that role.')}
        {' '}{canSave ? <Link className="underline" to="/staff/roles">{tx('New roles are made under Roles & Permissions.')}</Link>
          : tx('To change it you also need the permission to change roles.')}
      </p>
      <ul className="divide-y rounded-xl border">
        {data.map((r) => (
          <li key={r.id} className="flex items-start justify-between gap-3 p-3">
            <div className="min-w-0 space-y-1.5">
              <div className="flex flex-wrap items-baseline gap-x-2">
                <span className="break-words font-medium">{r.name}</span>
                <span className="text-xs text-muted-foreground">{r.users === 1 ? tx('1 person') : tx('{{n}} people', { n: r.users })}</span>
              </div>
              <Summary permissions={r.permissions} />
            </div>
            {canSave && (
              <Button variant="ghost" size="icon" className="h-8 w-8 shrink-0" aria-label={tx('Change what {{role}} may do', { role: r.name })} onClick={() => setRole(r)}>
                <Pencil className="h-4 w-4" />
              </Button>
            )}
          </li>
        ))}
      </ul>
      <ul className="space-y-1 text-sm text-muted-foreground">
        <li>{tx('Whoever should open the performance reports also needs the permission to read reports.')}</li>
        <li>{tx('Somebody who is limited to branches keeps only what they own or manage, whatever their role may do here.')}</li>
      </ul>
      {role && <RightsDialog role={role} roles={data} onClose={() => setRole(null)} />}
    </Section>
  );
}

function Summary({ permissions }: { permissions: string[] }) {
  if (!permissions.length) return <p className="text-sm text-muted-foreground">{tx('Nothing')}</p>;
  if (permissions.length === PERF_PERMISSIONS.length) return <StatusPill tone="success">{tx('Everything')}</StatusPill>;
  return (
    <div className="flex flex-wrap gap-1.5">
      {permissions.map((k) => <StatusPill key={k} dot={false}>{perfPermissionName(k) ?? k}</StatusPill>)}
    </div>
  );
}

function RightsDialog({ role, roles, onClose }: { role: RolePermissions; roles: RolePermissions[]; onClose: () => void }) {
  const [chosen, setChosen] = useState<string[]>(role.permissions);
  const save = useSaveRolePermissions();
  const change = changeOf(role, chosen);
  const same = !change.add.length && !change.remove.length;
  const send = () => afterSave(save.mutateAsync([change]), () => {
    notify.success(tx('Permissions saved'));
    onClose();
  }, (err) => notify.error(apiMessage(err, tx('The permissions could not be saved'))));
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-2rem)] max-w-xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{role.name}</DialogTitle>
          <DialogDescription>{tx('What this role may do in Performance & Goals. Its other permissions stay as they are.')}</DialogDescription>
        </DialogHeader>
        <ul className="space-y-1">
          {PERF_PERMISSIONS.map(({ key, name, hint }) => (
            <li key={key}>
              <label className="flex cursor-pointer items-start gap-3 rounded-lg p-2 hover:bg-muted/50">
                <input type="checkbox" className="mt-0.5 h-4 w-4 shrink-0 accent-primary" checked={chosen.includes(key)}
                  onChange={(e) => setChosen(e.target.checked ? [...chosen, key] : chosen.filter((k) => k !== key))} />
                <span className="min-w-0">
                  <span className="block text-sm font-medium">{name}</span>
                  <span className="block text-xs text-muted-foreground">{hint}</span>
                </span>
              </label>
            </li>
          ))}
        </ul>
        {lastHolder(roles, role.id, p.configure, chosen) && (
          <Note tone="warning">{tx('Nobody could open this page any more. The permission can be given back under Roles & Permissions.')}</Note>
        )}
        {lastHolder(roles, role.id, p.approve, chosen) && (
          <Note tone="warning">{tx('Nobody could approve any more where “Anybody with the permission to approve” is chosen, or where the chosen approver is missing.')}</Note>
        )}
        <DialogFooter className="gap-2">
          <Button variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={same || save.isPending} onClick={send}>{save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
