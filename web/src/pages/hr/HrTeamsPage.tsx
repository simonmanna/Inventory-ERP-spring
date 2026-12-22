import { useEffect, useState } from 'react';
import { Link } from 'react-router';
import { Loader2, Pencil, Plus, Trash2, UserMinus, UsersRound } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent } from '@/components/ui/card';
import { ConfirmDialog } from '@/components/confirm-dialog';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { DataTablePagination } from '@/components/list/data-table-pagination';
import { useHrDepartments } from '@/features/hr/api';
import { EmployeePicker } from '@/features/hr/EmployeePicker';
import {
  type HrTeamDetail,
  type HrTeamForm,
  type HrTeamMember,
  useAddHrTeamMembers,
  useChangeHrTeamMember,
  useDeleteHrTeam,
  useHrTeam,
  useHrTeams,
  useRemoveHrTeamMember,
  useSaveHrTeam,
} from '@/features/hr/teams-api';
import { Field, selectClass } from '@/pages/hr/hr-ui';
import { addDays, localDay } from '@/lib/dates';
import { wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';

const PAGE_SIZE = 50;

/**
 * Teams of any department (ADR-S104): who leads them and who belongs to them, with the days. Targets for a team count
 * its members of the last day of the period. Sales teams appear here too and are changed on their own screen.
 */
export function HrTeamsPage() {
  const canEdit = useAuthStore((s) => s.hasPermission(PERMISSIONS.hr.employee));
  const [search, setSearch] = useState('');
  const [departmentId, setDepartmentId] = useState('');
  const [page, setPage] = useState(1);
  const [creating, setCreating] = useState(false);
  const [openId, setOpenId] = useState<string | null>(null);
  const { data: departments } = useHrDepartments();
  const teams = useHrTeams({
    search: search.trim() || undefined,
    departmentId: departmentId || undefined,
    page,
    pageSize: PAGE_SIZE,
  });
  const rows = teams.data?.data ?? [];

  return (
    <div className="space-y-4 p-4 sm:p-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h1 className="text-xl font-semibold">{tx('Teams')}</h1>
          <p className="text-sm text-muted-foreground">
            {tx('Teams of any department, their leaders and members. Performance targets can be set per team.')}
          </p>
        </div>
        {canEdit && (
          <Button onClick={() => setCreating(true)}>
            <Plus className="h-4 w-4" /> {tx('New team')}
          </Button>
        )}
      </div>

      <div className="flex flex-wrap gap-2">
        <Input
          className="w-full sm:w-64"
          aria-label={tx('Search teams')}
          placeholder={tx('Search name or code…')}
          value={search}
          onChange={(e) => {
            setSearch(e.target.value);
            setPage(1);
          }}
        />
        <select
          className={selectClass}
          aria-label={tx('Department')}
          value={departmentId}
          onChange={(e) => {
            setDepartmentId(e.target.value);
            setPage(1);
          }}
        >
          <option value="">{tx('All departments')}</option>
          {(departments?.rows ?? []).map((d: { id: string; name: string }) => (
            <option key={d.id} value={d.id}>{d.name}</option>
          ))}
        </select>
      </div>

      <Card>
        <CardContent className="p-0">
          {teams.isLoading && <Skeleton className="m-4 h-24" />}
          {teams.isError && <p className="p-6 text-sm text-destructive">{tx('The teams could not be loaded.')}</p>}
          {teams.data && rows.length === 0 && (
            <p className="p-6 text-sm text-muted-foreground">{tx('No teams match. A team can belong to any department.')}</p>
          )}
          <ul className="divide-y">
            {rows.map((t) => (
              <li key={t.id}>
                <button
                  type="button"
                  className="flex w-full flex-wrap items-center justify-between gap-3 px-4 py-3 text-left hover:bg-muted/40"
                  onClick={() => setOpenId(t.id)}
                >
                  <span className="flex min-w-0 items-center gap-3">
                    <UsersRound className="h-4 w-4 shrink-0 text-muted-foreground" />
                    <span className="min-w-0">
                      <span className="block truncate text-sm font-medium">{t.code} · {t.name}</span>
                      <span className="block truncate text-xs text-muted-foreground">
                        {t.department?.name ?? tx('No department')} · {t.leader ? tx('Leader: {{name}}', { name: t.leader.name }) : tx('No leader')}
                      </span>
                    </span>
                  </span>
                  <span className="flex items-center gap-2">
                    {t.salesTeamId && <Badge variant="secondary">{tx('Sales team')}</Badge>}
                    {!t.isActive && <Badge variant="outline">{tx('Inactive')}</Badge>}
                    <span className="text-sm text-muted-foreground">{tx('{{n}} members', { n: t.memberCount })}</span>
                  </span>
                </button>
              </li>
            ))}
          </ul>
          {teams.data && teams.data.meta.totalPages > 1 && (
            <DataTablePagination
              page={page}
              pageSize={PAGE_SIZE}
              total={teams.data.meta.total}
              totalPages={teams.data.meta.totalPages}
              onPageChange={setPage}
            />
          )}
        </CardContent>
      </Card>

      {creating && (
        <TeamForm
          onClose={() => setCreating(false)}
          onSaved={(id) => {
            setCreating(false);
            setOpenId(id);
          }}
        />
      )}
      {openId && <TeamDialog id={openId} canEdit={canEdit} onClose={() => setOpenId(null)} />}
    </div>
  );
}

/** Name, department and leader of a team. */
function TeamForm({ team, onClose, onSaved }: { team?: HrTeamDetail; onClose: () => void; onSaved: (id: string) => void }) {
  const { data: departments } = useHrDepartments();
  const save = useSaveHrTeam();
  const [form, setForm] = useState<HrTeamForm>({
    code: team?.code ?? '',
    name: team?.name ?? '',
    description: team?.description ?? '',
    departmentId: team?.department && !team.department.inherited ? team.department.id : '',
    leaderId: team?.leader?.id ?? '',
    isActive: team?.isActive ?? true,
  });
  const [leaderName, setLeaderName] = useState(team?.leader?.name ?? '');
  const set = (patch: Partial<HrTeamForm>) => setForm((f) => ({ ...f, ...patch }));

  const submit = () =>
    save.mutate(
      { id: team?.id, form },
      {
        onSuccess: (saved) => {
          notify.success(team ? tx('Team saved') : tx('Team created'));
          onSaved(saved.id);
        },
        onError: (err) => notify.error(apiMessage(err, tx('The team could not be saved'))),
      },
    );

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[90vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{team ? tx('Edit team') : tx('New team')}</DialogTitle>
          <DialogDescription>{tx('The leader is a member too, so their own results count for the team.')}</DialogDescription>
        </DialogHeader>
        <div className="grid gap-3">
          <div className="grid gap-3 sm:grid-cols-2">
            <Field label={tx('Name')} htmlFor="team-name">
              <Input id="team-name" maxLength={120} value={form.name} onChange={(e) => set({ name: e.target.value })} />
            </Field>
            <Field label={tx('Code')} htmlFor="team-code">
              <Input id="team-code" maxLength={30} value={form.code} placeholder={tx('Given automatically')} onChange={(e) => set({ code: e.target.value })} />
            </Field>
          </div>
          <Field label={tx('Leader')} htmlFor="team-leader">
            <EmployeePicker
              id="team-leader"
              value={form.leaderId ?? ''}
              label={leaderName}
              clearLabel={tx('No leader')}
              onPick={(id, name) => {
                set({ leaderId: id });
                setLeaderName(name);
              }}
            />
          </Field>
          <Field label={tx('Department')} htmlFor="team-department">
            <select id="team-department" className={selectClass} value={form.departmentId} onChange={(e) => set({ departmentId: e.target.value })}>
              <option value="">{tx("The leader's department")}</option>
              {(departments?.rows ?? []).map((d: { id: string; name: string }) => (
                <option key={d.id} value={d.id}>{d.name}</option>
              ))}
            </select>
          </Field>
          <Field label={tx('Description')} htmlFor="team-description">
            <Input id="team-description" maxLength={500} value={form.description} onChange={(e) => set({ description: e.target.value })} />
          </Field>
          <label className="flex items-center gap-2 text-sm">
            <input type="checkbox" className="h-4 w-4 accent-primary" checked={form.isActive} onChange={(e) => set({ isActive: e.target.checked })} />
            {tx('Active')}
          </label>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!form.name.trim() || save.isPending} onClick={submit}>
            {save.isPending && <Loader2 className="mr-2 h-4 w-4 animate-spin" />}
            {tx('Save')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

const days = (m: Pick<HrTeamMember, 'startDate' | 'endDate'>) =>
  m.startDate || m.endDate
    ? `${m.startDate ? wallDate(m.startDate) : tx('From the beginning')} – ${m.endDate ? wallDate(m.endDate) : tx('today')}`
    : tx('From the beginning');

/** One team: its people with the days they belonged to it. */
function TeamDialog({ id, canEdit, onClose }: { id: string; canEdit: boolean; onClose: () => void }) {
  const team = useHrTeam(id);
  const add = useAddHrTeamMembers();
  const change = useChangeHrTeamMember();
  const remove = useRemoveHrTeamMember();
  const drop = useDeleteHrTeam();
  const [ask, setAsk] = useState<{ title: string; description: string; label: string; run: () => void } | null>(null);
  const [editing, setEditing] = useState(false);
  const [person, setPerson] = useState<{ id: string; name: string }>({ id: '', name: '' });
  const [firstDay, setFirstDay] = useState(localDay());
  const [member, setMember] = useState<HrTeamMember | null>(null);
  const t = team.data;
  const writable = canEdit && !!t && !t.salesTeamId;
  const failed = (err: unknown) => notify.error(apiMessage(err, tx('The change could not be saved')));

  const addPerson = () =>
    add.mutate({ id, employeeIds: [person.id], startDate: firstDay || null }, {
      onSuccess: () => {
        notify.success(tx('{{name}} joined the team', { name: person.name }));
        setPerson({ id: '', name: '' });
      },
      onError: failed,
    });

  const leave = (m: HrTeamMember) => {
    const last = addDays(localDay(), -1);
    const never = !!m.startDate && m.startDate > last;
    const done = { onSuccess: () => setAsk(null), onError: failed };
    setAsk({
      title: tx('Take {{name}} off the team?', { name: m.employee.name }),
      description: never
        ? tx('This person joined today, so the membership is removed.')
        : tx('Yesterday becomes the last day. Results of earlier periods stay with the team.'),
      label: tx('Take off the team'),
      run: () =>
        never
          ? remove.mutate({ id, memberId: m.id }, done)
          : change.mutate({ id, memberId: m.id, startDate: m.startDate, endDate: last }, done),
    });
  };

  const deleteTeam = () =>
    setAsk({
      title: tx('Delete team {{name}}?', { name: t?.name ?? '' }),
      description: tx('Only for a team entered by mistake. A team with targets can only be switched off.'),
      label: tx('Delete team'),
      run: () =>
        drop.mutate(id, {
          onSuccess: () => {
            notify.success(tx('Team deleted'));
            onClose();
          },
          onError: (err) => notify.error(apiMessage(err, tx('The team could not be deleted'))),
        }),
    });

  if (editing && t) return <TeamForm team={t} onClose={() => setEditing(false)} onSaved={() => setEditing(false)} />;

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[90vh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{t ? `${t.code} · ${t.name}` : tx('Team')}</DialogTitle>
          <DialogDescription>
            {t && `${t.department?.name ?? tx('No department')} · ${t.leader ? tx('Leader: {{name}}', { name: t.leader.name }) : tx('No leader')}`}
          </DialogDescription>
        </DialogHeader>
        {team.isLoading && <Skeleton className="h-32" />}
        {team.isError && <p className="text-sm text-destructive">{tx('The team could not be loaded.')}</p>}
        {t && (
          <div className="space-y-4">
            {t.description && <p className="text-sm">{t.description}</p>}
            {t.salesTeamId && (
              <p className="rounded-md border bg-muted/40 p-3 text-sm">
                {tx('This team follows a sales team. Change its leader and members on the')}{' '}
                <Link className="font-medium underline" to="/crm/sales-teams">{tx('Sales Teams screen')}</Link>.
              </p>
            )}
            {t.withoutEmployee.length > 0 && (
              <p role="alert" className="rounded-md border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900 dark:border-amber-800 dark:bg-amber-950/40 dark:text-amber-200">
                {tx('These people have a login but no employee record, so they do not count: {{names}}', { names: t.withoutEmployee.join(', ') })}
              </p>
            )}
            {writable && (
              <div className="grid items-end gap-3 rounded-lg border p-3 sm:grid-cols-[1fr_auto_auto]">
                <Field label={tx('Add a member')} htmlFor="team-add">
                  <EmployeePicker id="team-add" value={person.id} label={person.name} onPick={(pid, name) => setPerson({ id: pid, name })} />
                </Field>
                <Field label={tx('First day')} htmlFor="team-add-day">
                  <Input id="team-add-day" type="date" value={firstDay} onChange={(e) => setFirstDay(e.target.value)} />
                </Field>
                <Button disabled={!person.id || add.isPending} onClick={addPerson}>{tx('Add')}</Button>
              </div>
            )}
            {t.members.length === 0 ? (
              <p className="text-sm text-muted-foreground">{tx('No members yet.')}</p>
            ) : (
              <ul className="divide-y rounded-lg border">
                {t.members.map((m) => (
                  <li key={m.id} className="flex flex-wrap items-center justify-between gap-2 px-3 py-2 text-sm">
                    <div className="min-w-0">
                      <div className={m.current ? 'font-medium' : 'text-muted-foreground'}>
                        {m.employee.employeeCode} · {m.employee.name}
                        {m.leader && <Badge className="ms-2">{tx('Leader')}</Badge>}
                        {!m.current && <Badge variant="outline" className="ms-2">{tx('Not today')}</Badge>}
                      </div>
                      <div className="text-xs text-muted-foreground">
                        {m.employee.department ?? tx('No department')} · {days(m)}
                      </div>
                    </div>
                    {writable && (
                      <div className="flex gap-1">
                        <Button variant="ghost" size="icon" className="h-8 w-8" aria-label={tx('Change the days of {{name}}', { name: m.employee.name })} onClick={() => setMember(m)}>
                          <Pencil className="h-4 w-4" />
                        </Button>
                        {m.current && !m.leader && (
                          <Button variant="ghost" size="icon" className="h-8 w-8" aria-label={tx('Take {{name}} off the team', { name: m.employee.name })} onClick={() => leave(m)}>
                            <UserMinus className="h-4 w-4" />
                          </Button>
                        )}
                      </div>
                    )}
                  </li>
                ))}
              </ul>
            )}
            {writable && (
              <div className="flex flex-wrap justify-between gap-2">
                <Button variant="ghost" className="text-destructive" disabled={drop.isPending} onClick={deleteTeam}>
                  <Trash2 className="mr-1 h-4 w-4" /> {tx('Delete team')}
                </Button>
                <Button variant="outline" onClick={() => setEditing(true)}>
                  <Pencil className="mr-1 h-4 w-4" /> {tx('Edit team')}
                </Button>
              </div>
            )}
          </div>
        )}
        {member && t && <DaysDialog teamId={t.id} member={member} onClose={() => setMember(null)} />}
        {ask && (
          <ConfirmDialog
            open
            destructive
            title={ask.title}
            description={ask.description}
            confirmLabel={ask.label}
            pending={remove.isPending || change.isPending || drop.isPending}
            onConfirm={ask.run}
            onOpenChange={(o) => !o && setAsk(null)}
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

/** First and last day of one membership; or removes one that was entered by mistake. */
function DaysDialog({ teamId, member, onClose }: { teamId: string; member: HrTeamMember; onClose: () => void }) {
  const change = useChangeHrTeamMember();
  const remove = useRemoveHrTeamMember();
  const [startDate, setStartDate] = useState(member.startDate ?? '');
  const [endDate, setEndDate] = useState(member.endDate ?? '');
  useEffect(() => {
    setStartDate(member.startDate ?? '');
    setEndDate(member.endDate ?? '');
  }, [member]);
  const done = {
    onSuccess: () => {
      notify.success(tx('Membership saved'));
      onClose();
    },
    onError: (err: unknown) => notify.error(apiMessage(err, tx('The change could not be saved'))),
  };
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{member.employee.name}</DialogTitle>
          <DialogDescription>{tx('A team counts the people who belong to it on the last day of a period.')}</DialogDescription>
        </DialogHeader>
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label={tx('First day')} htmlFor="member-start">
            <Input id="member-start" type="date" value={startDate} onChange={(e) => setStartDate(e.target.value)} />
            <p className="text-xs text-muted-foreground">{tx('Empty: from the beginning')}</p>
          </Field>
          <Field label={tx('Last day')} htmlFor="member-end">
            <Input id="member-end" type="date" min={startDate || undefined} value={endDate} disabled={member.leader} onChange={(e) => setEndDate(e.target.value)} />
            <p className="text-xs text-muted-foreground">
              {member.leader ? tx('Choose another leader first.') : tx('Empty: still a member')}
            </p>
          </Field>
        </div>
        <DialogFooter className="sm:justify-between">
          {member.leader ? <span /> : (
            <Button variant="ghost" className="text-destructive" disabled={remove.isPending} onClick={() => remove.mutate({ id: teamId, memberId: member.id }, done)}>
              {tx('Remove entry')}
            </Button>
          )}
          <Button
            disabled={change.isPending || (!!startDate && !!endDate && endDate < startDate)}
            onClick={() => change.mutate({ id: teamId, memberId: member.id, startDate: startDate || null, endDate: endDate || null }, done)}
          >
            {tx('Save')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
