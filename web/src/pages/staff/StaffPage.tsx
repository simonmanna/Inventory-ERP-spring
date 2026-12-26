import { useEffect, useState } from 'react';
import {
  Plus,
  Pencil,
  Trash2,
  KeyRound,
  Lock,
  Unlock,
  Search,
  Hash,
  Users as UsersIcon,
  Building2,
} from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Card } from '@/components/ui/card';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Link } from 'react-router';
import { DataTable, type Column } from '@/components/data-table';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { useAuthStore } from '@/stores/auth.store';
import {
  useClearUserPin,
  useDeleteUser,
  useResetUserPassword,
  useSetUserPin,
  useUnlockUser,
  useUsers,
} from '@/features/staff/api';
import type { UserSummary } from '@/features/staff/types';
import { UserDialog } from './UserDialog';
import { SetPinDialog } from './SetPinDialog';
import { DataAccessDialog } from './DataAccessDialog';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';

type LinkFilter = 'all' | 'linked' | 'unlinked';

/** First and last name: a password or PIN must go to the right one of two people called Sarah. */
const fullName = (u: UserSummary) => [u.firstName, u.lastName].filter(Boolean).join(' ');

export function StaffPage() {
  const [page, setPage] = useState(1);
  const [searchInput, setSearchInput] = useState('');
  const search = useDebouncedValue(searchInput, 300);
  const [dialogOpen, setDialogOpen] = useState(false);
  const [editing, setEditing] = useState<UserSummary | null>(null);
  const [deleting, setDeleting] = useState<UserSummary | null>(null);
  const [resetTarget, setResetTarget] = useState<UserSummary | null>(null);
  const [resetPassword, setResetPassword] = useState('');
  const [pinTarget, setPinTarget] = useState<UserSummary | null>(null);
  const [scopeTarget, setScopeTarget] = useState<UserSummary | null>(null);
  const [linkFilter, setLinkFilter] = useState<LinkFilter>('all');

  const auth = useAuthStore();
  const meId = auth.user?.id;

  const canCreate = auth.hasPermission(PERMISSIONS.user.create);
  const canUpdate = auth.hasPermission(PERMISSIONS.user.update);
  const canDelete = auth.hasPermission(PERMISSIONS.user.delete);
  const canOpenEmployee = auth.hasPermission(PERMISSIONS.hr.read);

  const users = useUsers({
    page,
    pageSize: 10,
    search: search || undefined,
    linked: linkFilter === 'all' ? undefined : linkFilter === 'linked',
  });
  const deleteUser = useDeleteUser();
  const setPin = useSetUserPin();
  const clearPin = useClearUserPin();
  const resetUser = useResetUserPassword();
  const unlockUser = useUnlockUser();

  useEffect(() => setPage(1), [search, linkFilter]);

  const openCreate = () => {
    setEditing(null);
    setDialogOpen(true);
  };
  const openEdit = (u: UserSummary) => {
    setEditing(u);
    setDialogOpen(true);
  };

  const confirmDelete = async () => {
    if (!deleting) return;
    try {
      await deleteUser.mutateAsync(deleting.id);
      setDeleting(null);
    } catch {
      /* toast in mutation */
    }
  };

  const confirmReset = async () => {
    if (!resetTarget || resetPassword.length < 10) return;
    try {
      await resetUser.mutateAsync({ id: resetTarget.id, input: { newPassword: resetPassword } });
      setResetTarget(null);
      setResetPassword('');
    } catch {
      /* toast in mutation */
    }
  };

  const doUnlock = async (u: UserSummary) => {
    try {
      await unlockUser.mutateAsync(u.id);
    } catch {
      /* toast in mutation */
    }
  };

  const columns: Column<UserSummary>[] = [
    {
      key: 'name',
      header: tx('Name'),
      render: (u) => (
        <div className="space-y-0.5">
          <div className="flex items-center gap-2">
            <span className="font-medium">
              {fullName(u)}
            </span>
            {u.id === meId && (
              <Badge variant="outline" className="text-[10px]">
                {tx('You')}
              </Badge>
            )}
          </div>
          <span className="text-xs text-muted-foreground">{u.email}</span>
        </div>
      ),
    },
    {
      key: 'roles',
      header: tx('Roles'),
      render: (u) => (
        <div className="flex flex-wrap gap-1">
          {u.roles.length === 0 && <span className="text-xs text-muted-foreground">{tx('No roles')}</span>}
          {u.roles.map((r) => (
            <Badge key={r.id} variant="secondary" className="text-[10px]">
              {r.name}
            </Badge>
          ))}
        </div>
      ),
    },
    {
      key: 'employee',
      header: tx('Employee'),
      // The Staff screen and the HR employee list used to be two unrelated
      // lists of the same people. This column is the join made visible: it says
      // which workforce record a login belongs to, or that it belongs to none.
      render: (u) => {
        if (!u.employee) return <span className="text-xs text-muted-foreground">{tx('Not linked')}</span>;
        const record = (
          <>
            <div className="text-sm">
              {u.employee.firstName} {u.employee.lastName ?? ''}
            </div>
            <div className="text-xs text-muted-foreground">{u.employee.employeeCode}</div>
          </>
        );
        return canOpenEmployee ? (
          <Link
            to={`/hr/employees/${u.employee.id}`}
            className="space-y-0.5 hover:underline"
            title={tx('Open the Employee 360 record')}
          >
            {record}
          </Link>
        ) : (
          <div className="space-y-0.5">{record}</div>
        );
      },
    },
    {
      key: 'status',
      header: tx('Status'),
      render: (u) => {
        const locked = u.lockedUntil && new Date(u.lockedUntil).getTime() > Date.now();
        if (!u.isActive) return <Badge variant="secondary">{tx('Disabled')}</Badge>;
        if (locked) {
          return (
            <Badge variant="destructive" className="gap-1">
              <Lock className="h-3 w-3" /> {tx('Locked')}
            </Badge>
          );
        }
        return <Badge variant="default">{tx('Active')}</Badge>;
      },
    },
    {
      key: 'pin',
      header: tx('POS PIN'),
      render: (u) =>
        u.hasPin ? (
          <Badge variant="outline" className="text-[10px]">
            {tx('Set')}
          </Badge>
        ) : (
          <span className="text-xs text-muted-foreground">{tx('Not set')}</span>
        ),
    },
    {
      key: 'mfa',
      header: 'MFA',
      render: (u) =>
        u.mfaEnrolled ? (
          <Badge variant="outline" className="text-[10px]">
            {tx('On')}
          </Badge>
        ) : (
          <span className="text-xs text-muted-foreground">{tx('Off')}</span>
        ),
    },
    {
      key: 'lastLogin',
      header: tx('Last login'),
      render: (u) =>
        u.lastLoginAt ? (
          <span className="text-xs">{dateTime(u.lastLoginAt)}</span>
        ) : (
          <span className="text-xs text-muted-foreground">{tx('Never')}</span>
        ),
    },
    {
      key: 'actions',
      header: '',
      className: 'w-60 text-right',
      render: (u) => {
        const locked = u.lockedUntil && new Date(u.lockedUntil).getTime() > Date.now();
        return (
          <div className="flex justify-end gap-1">
            {canUpdate && locked && (
              <Button
                variant="ghost"
                size="icon"
                onClick={() => doUnlock(u)}
                aria-label={tx('Unlock account')}
                title={tx('Unlock account')}
              >
                <Unlock className="h-4 w-4 text-amber-500" />
              </Button>
            )}
            {canUpdate && (
              <Button
                variant="ghost"
                size="icon"
                onClick={() => setPinTarget(u)}
                aria-label={u.hasPin ? tx('Reset POS PIN') : tx('Set POS PIN')}
                title={u.hasPin ? tx('Reset POS PIN') : tx('Set POS PIN')}
              >
                <Hash className="h-4 w-4" />
              </Button>
            )}
            {canUpdate && u.id !== meId && (
              <Button
                variant="ghost"
                size="icon"
                onClick={() => setScopeTarget(u)}
                aria-label={tx('Data access')}
                title={tx('Data access')}
              >
                <Building2 className="h-4 w-4" />
              </Button>
            )}
            {canUpdate && (
              <Button
                variant="ghost"
                size="icon"
                onClick={() => setResetTarget(u)}
                aria-label={tx('Reset password')}
                title={tx('Reset password')}
              >
                <KeyRound className="h-4 w-4" />
              </Button>
            )}
            <Button
              variant="ghost"
              size="icon"
              disabled={!canUpdate}
              onClick={() => openEdit(u)}
              aria-label={tx('Edit user')}
              title={tx('Edit user')}
            >
              <Pencil className="h-4 w-4" />
            </Button>
            <Button
              variant="ghost"
              size="icon"
              disabled={!canDelete || u.id === meId}
              onClick={() => setDeleting(u)}
              aria-label={tx('Delete user')}
              title={u.id === meId ? tx('You cannot delete your own account') : tx('Delete user')}
            >
              <Trash2 className="h-4 w-4 text-destructive" />
            </Button>
          </div>
        );
      },
    },
  ];

  const meta = users.data?.meta;

  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between">
        <div>
          <h1 className="flex items-center gap-2 text-2xl font-semibold">
            <UsersIcon className="h-6 w-6" /> {tx('Staff')}
          </h1>
          <p className="text-sm text-muted-foreground">
            {tx('Manage user accounts, role assignments, passwords and POS PINs.')}
          </p>
        </div>
        {canCreate && (
          <Button onClick={openCreate}>
            <Plus className="h-4 w-4" /> {tx('New User')}
          </Button>
        )}
      </div>

      <Card className="flex flex-wrap items-center gap-3 p-3">
        <div className="relative w-full max-w-sm">
          <Search className="absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
          <Input
            className="pl-9"
            placeholder={tx('Search by name or email...')}
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
          />
        </div>
        {/* "Not linked to HR" is the worklist for keeping the two lists as one. */}
        <div className="flex gap-1" role="group" aria-label={tx('Filter by HR link')}>
          {(
            [
              ['all', tx('All')],
              ['linked', tx('Linked to HR')],
              ['unlinked', tx('Not linked')],
            ] as [LinkFilter, string][]
          ).map(([value, label]) => (
            <Button
              key={value}
              size="sm"
              variant={linkFilter === value ? 'default' : 'outline'}
              onClick={() => setLinkFilter(value)}
            >
              {label}
            </Button>
          ))}
        </div>
      </Card>

      <DataTable
        columns={columns}
        data={users.data?.data ?? []}
        loading={users.isLoading}
        getRowId={(u) => u.id}
        emptyMessage={
          search ? tx('No users match your search.') : tx('No users yet — invite your first staff member.')
        }
      />

      {meta && (
        <div className="flex items-center justify-between text-sm text-muted-foreground">
          <span>{meta.total} {tx('record(s)')}</span>
          <div className="flex items-center gap-2">
            <Button variant="outline" size="sm" disabled={page <= 1} onClick={() => setPage((p) => p - 1)}>
              {tx('Previous')}
            </Button>
            <span>
              {tx('Page')} {meta.page} {tx('of')} {meta.totalPages}
            </span>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= meta.totalPages}
              onClick={() => setPage((p) => p + 1)}
            >
              {tx('Next')}
            </Button>
          </div>
        </div>
      )}

      <UserDialog open={dialogOpen} onOpenChange={setDialogOpen} user={editing} />

      {scopeTarget && (
        <DataAccessDialog
          userId={scopeTarget.id}
          name={fullName(scopeTarget)}
          onClose={() => setScopeTarget(null)}
        />
      )}

      <SetPinDialog
        open={!!pinTarget}
        onOpenChange={(open) => !open && setPinTarget(null)}
        personName={pinTarget ? fullName(pinTarget) : ''}
        hasPin={!!pinTarget?.hasPin}
        pending={setPin.isPending || clearPin.isPending}
        onSave={(pin) => setPin.mutateAsync({ id: pinTarget!.id, pin })}
        onClear={() => clearPin.mutateAsync(pinTarget!.id)}
      />

      <Dialog open={!!deleting} onOpenChange={(open) => !open && setDeleting(null)}>
        <DialogContent className="max-w-md">
          <DialogHeader>
            <DialogTitle>{tx('Delete user?')}</DialogTitle>
            <DialogDescription>
              {deleting
                ? tx('{{firstName}} ({{email}}) will be deactivated. Their sessions will be revoked.', { firstName: fullName(deleting), email: deleting.email })
                : ''}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setDeleting(null)}>
              {tx('Cancel')}
            </Button>
            <Button variant="destructive" disabled={deleteUser.isPending} onClick={confirmDelete}>
              {deleteUser.isPending ? tx('Deleting…') : tx('Delete user')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={!!resetTarget} onOpenChange={(open) => !open && setResetTarget(null)}>
        <DialogContent className="max-w-md">
          <DialogHeader>
            <DialogTitle>{tx('Reset password')}</DialogTitle>
            <DialogDescription>
              {resetTarget
                ? tx('Set a new password for {{firstName}} ({{email}}). All active sessions will be revoked.', { firstName: fullName(resetTarget), email: resetTarget.email })
                : ''}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-2">
            <Label htmlFor="reset-pw">{tx('New password')}</Label>
            <Input
              id="reset-pw"
              type="password"
              autoComplete="new-password"
              value={resetPassword}
              onChange={(e) => setResetPassword(e.target.value)}
              placeholder={tx('At least 10 characters')}
            />
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setResetTarget(null)}>
              {tx('Cancel')}
            </Button>
            <Button
              disabled={resetPassword.length < 10 || resetUser.isPending}
              onClick={confirmReset}
            >
              {resetUser.isPending ? tx('Resetting…') : tx('Reset password')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
