import { customerBalancesKey } from './balance-keys';
import { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import {
  AlertTriangle, Ban, Building2, Eye, Lock, Mail, MoreHorizontal, Pencil, Phone, Plus, Search, Trash2, User, Users, Wallet, X,
} from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuSeparator, DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import {
  AlertDialog, AlertDialogAction, AlertDialogCancel, AlertDialogContent, AlertDialogDescription, AlertDialogFooter,
  AlertDialogHeader, AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import { DataTable, type Column, type DataTableSort } from '@/components/data-table';
import { StatCard, formatAmount } from '@/components/money/money-ui';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { notify } from '@/lib/notify';
import { apiErrorMessage } from '@/lib/api-error';
import { api } from '@/lib/api';
import { date, useOrgCurrency } from '@/lib/format';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { useDeletePartner, usePartners, type Partner } from '@/features/partners/api';
import { CustomerImportExport } from './CustomerImportExport';

type StatusFilter = 'all' | 'active' | 'inactive' | 'archived';

interface CustomerStats {
  total: number; active: number; inactive: number; suspended: number; onCreditHold: number; newThisMonth: number;
  outstanding: number | string; overdue: number | string; withBalance: number; withOverdue: number;
}

interface CustomerBalance {
  partnerId: string; outstanding: number | string; overdue: number | string; lastInvoiceDate: string | null;
  creditLimit: number | string | null; creditHold: boolean; suspendedAt: string | null; mergedIntoPartnerId: string | null;
}

const STATUS_TABS: Array<{ value: StatusFilter; label: string }> = [
  { value: 'all', label: tx('All') },
  { value: 'active', label: tx('Active') },
  { value: 'inactive', label: tx('Inactive') },
  { value: 'archived', label: tx('Archived') },
];

const num = (v: number | string | null | undefined) => Number(v ?? 0) || 0;

function initials(name: string) {
  const parts = name.trim().split(/\s+/).filter(Boolean);
  return ((parts[0]?.[0] ?? '') + (parts.length > 1 ? parts[parts.length - 1][0] : '')).toUpperCase() || '?';
}

function StatusBadge({ status, suspended, merged }: { status: string; suspended: boolean; merged: boolean }) {
  if (merged) return <Badge variant="secondary">{tx('Merged')}</Badge>;
  if (suspended) {
    return <Badge variant="outline" className="border-rose-300 text-rose-700 dark:border-rose-800 dark:text-rose-300">{tx('Suspended')}</Badge>;
  }
  if (status === 'active') {
    return <Badge variant="outline" className="border-emerald-300 text-emerald-700 dark:border-emerald-800 dark:text-emerald-300">{tx('Active')}</Badge>;
  }
  return <Badge variant="secondary" className="capitalize">{status === 'archived' ? tx('Archived') : tx('Inactive')}</Badge>;
}

/**
 * The customers list: KPI header, server-side type / status filter and sorting, receivable balance per row, and
 * row actions. Editing happens on the customer page, which edits contacts and addresses one at a time instead of
 * replacing them.
 */
export function CustomersList() {
  const navigate = useNavigate();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canView = hasPermission(PERMISSIONS.partners.view);
  const canCreate = hasPermission(PERMISSIONS.partners.create);
  const canEdit = hasPermission(PERMISSIONS.partners.edit);
  const canDelete = hasPermission(PERMISSIONS.partners.delete);
  const canFinance = hasPermission(PERMISSIONS.sales.customerRead);
  const canStatement = hasPermission(PERMISSIONS.report.ar);
  const currency = useOrgCurrency();

  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [status, setStatus] = useState<StatusFilter>('all');
  const [sort, setSort] = useState<DataTableSort | null>(null);
  const [searchInput, setSearchInput] = useState('');
  const search = useDebouncedValue(searchInput.trim(), 300);
  const [deleting, setDeleting] = useState<Partner | null>(null);

  useEffect(() => setPage(1), [search, status, pageSize, sort]);

  const { data, isLoading, isFetching, isError, refetch } = usePartners(
    {
      page, pageSize, search: search || undefined, type: 'customer', status: status === 'all' ? undefined : status,
      sortBy: sort?.by, sortOrder: sort?.order,
    },
    { enabled: canView },
  );
  const rows = data?.data ?? [];
  const meta = data?.meta;
  const ids = rows.map((r) => r.id).join(',');

  const stats = useQuery({
    queryKey: ['sales', 'customer-stats'],
    queryFn: async () => (await api.get<CustomerStats>('/sales/customers/stats')).data,
    enabled: canFinance,
    retry: false,
  });
  const balances = useQuery({
    queryKey: customerBalancesKey(ids),
    queryFn: async () => (await api.get<CustomerBalance[]>('/sales/customers/balances', { params: { ids } })).data,
    enabled: canFinance && ids.length > 0,
    retry: false,
  });
  const byId = useMemo(() => new Map((balances.data ?? []).map((b) => [b.partnerId, b])), [balances.data]);

  const deletePartner = useDeletePartner();
  const confirmDelete = async () => {
    if (!deleting) return;
    try {
      await deletePartner.mutateAsync(deleting.id);
      notify.success(tx('Customer deleted'));
      setDeleting(null);
      void stats.refetch();
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not delete customer')));
      setDeleting(null);
    }
  };

  const columns = useMemo<Column<Partner>[]>(() => {
    const cols: Column<Partner>[] = [
      {
        key: 'name',
        header: tx('Customer'),
        sortKey: 'name',
        render: (p) => (
          <div className="flex min-w-0 items-center gap-3">
            <div className={cn(
              'flex h-9 w-9 flex-shrink-0 items-center justify-center rounded-full text-xs font-semibold',
              p.isCompany ? 'bg-violet-100 text-violet-700 dark:bg-violet-500/15 dark:text-violet-300' : 'bg-primary/10 text-primary',
            )}>
              {p.isCompany ? <Building2 className="h-4 w-4" aria-hidden /> : initials(p.name)}
            </div>
            <div className="min-w-0">
              <div className="truncate font-medium text-foreground">{p.name}</div>
              <div className="flex items-center gap-1.5 text-xs text-muted-foreground">
                <span className="font-mono">{p.code}</span>
                <span aria-hidden>·</span>
                <span>{p.isCompany ? tx('Company') : tx('Individual')}</span>
              </div>
            </div>
          </div>
        ),
      },
      {
        key: 'contact',
        header: tx('Contact'),
        className: 'hidden md:table-cell',
        render: (p) => {
          const phone = p.phone ?? p.contacts?.find((c) => c.isPrimary)?.phone;
          const email = p.email ?? p.contacts?.find((c) => c.isPrimary)?.email;
          if (!phone && !email) return <span className="text-muted-foreground">—</span>;
          return (
            <div className="space-y-0.5 text-sm">
              {phone && <div className="flex items-center gap-1.5"><Phone className="h-3.5 w-3.5 text-muted-foreground" aria-hidden />{phone}</div>}
              {email && <div className="flex max-w-[16rem] items-center gap-1.5 truncate text-muted-foreground"><Mail className="h-3.5 w-3.5 flex-shrink-0" aria-hidden /><span className="truncate">{email}</span></div>}
            </div>
          );
        },
      },
    ];
    if (canFinance) {
      cols.push(
        {
          key: 'balance',
          header: tx('Balance due'),
          className: 'text-right',
          render: (p) => {
            const b = byId.get(p.id);
            if (!b) return <span className="block text-right text-muted-foreground">{balances.isLoading ? '…' : '—'}</span>;
            const out = num(b.outstanding);
            const over = num(b.overdue);
            return (
              <div className="text-right tabular-nums">
                <div className={cn('font-medium', out === 0 && 'text-muted-foreground')}>{formatAmount(out)}</div>
                {over > 0 && <div className="text-xs font-medium text-rose-600 dark:text-rose-400">{formatAmount(over)} {tx('overdue')}</div>}
              </div>
            );
          },
        },
        {
          key: 'credit',
          header: tx('Credit'),
          className: 'hidden lg:table-cell',
          render: (p) => {
            const b = byId.get(p.id);
            if (!b) return <span className="text-muted-foreground">—</span>;
            const limit = b.creditLimit == null ? null : num(b.creditLimit);
            const out = num(b.outstanding);
            const pct = limit && limit > 0 ? Math.min(100, Math.round((out / limit) * 100)) : null;
            return (
              <div className="min-w-[7rem] space-y-1 text-xs">
                {b.creditHold && <Badge variant="outline" className="gap-1 border-amber-300 text-amber-700 dark:border-amber-800 dark:text-amber-300"><Lock className="h-3 w-3" aria-hidden />{tx('On hold')}</Badge>}
                {limit != null && limit > 0 ? (
                  <>
                    <div className="text-muted-foreground">{tx('Limit')} {formatAmount(limit)}</div>
                    <div className="h-1.5 w-full overflow-hidden rounded-full bg-muted" title={`${pct}%`}>
                      <div className={cn('h-full rounded-full', pct! >= 100 ? 'bg-rose-500' : pct! >= 80 ? 'bg-amber-500' : 'bg-emerald-500')} style={{ width: `${pct}%` }} />
                    </div>
                  </>
                ) : !b.creditHold && <span className="text-muted-foreground">{tx('No limit')}</span>}
              </div>
            );
          },
        },
        {
          key: 'lastInvoice',
          header: tx('Last invoice'),
          className: 'hidden xl:table-cell',
          render: (p) => {
            const d = byId.get(p.id)?.lastInvoiceDate;
            return d ? <span className="text-sm">{date(d)}</span> : <span className="text-muted-foreground">—</span>;
          },
        },
      );
    }
    cols.push(
      {
        key: 'status',
        header: tx('Status'),
        sortKey: 'status',
        render: (p) => {
          const b = byId.get(p.id);
          return <StatusBadge status={p.status} suspended={!!b?.suspendedAt} merged={!!b?.mergedIntoPartnerId} />;
        },
      },
      {
        key: 'actions',
        header: '',
        className: 'w-10',
        render: (p) => (
          <div onClick={(e) => e.stopPropagation()}>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button size="sm" variant="ghost" className="h-8 w-8 p-0" aria-label={tx('Actions for {{name}}', { name: p.name })}>
                  <MoreHorizontal className="h-4 w-4" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuItem onClick={() => navigate(`/customers/${p.id}`)}><Eye className="mr-2 h-4 w-4" />{tx('Open')}</DropdownMenuItem>
                {canEdit && <DropdownMenuItem onClick={() => navigate(`/customers/${p.id}?edit=1`)}><Pencil className="mr-2 h-4 w-4" />{tx('Edit')}</DropdownMenuItem>}
                {canStatement && <DropdownMenuItem onClick={() => navigate(`/customers/${p.id}?tab=statement`)}><Wallet className="mr-2 h-4 w-4" />{tx('Statement')}</DropdownMenuItem>}
                {canDelete && (
                  <>
                    <DropdownMenuSeparator />
                    <DropdownMenuItem className="text-destructive focus:text-destructive" onClick={() => setDeleting(p)}>
                      <Trash2 className="mr-2 h-4 w-4" />{tx('Delete')}
                    </DropdownMenuItem>
                  </>
                )}
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        ),
      },
    );
    return cols;
  }, [byId, balances.isLoading, canFinance, canEdit, canDelete, canStatement, navigate]);

  if (!canView) {
    return (
      <div className="p-6">
        <div className="rounded-xl border border-destructive/20 bg-destructive/5 p-6 text-center">
          <h1 className="text-xl font-semibold text-destructive">{tx('Access Denied')}</h1>
          <p className="mt-2 text-sm text-muted-foreground">{tx('You do not have permission to view customers.')}</p>
        </div>
      </div>
    );
  }

  const s = stats.data;
  const total = meta?.total ?? 0;
  const from = total === 0 ? 0 : (page - 1) * pageSize + 1;
  const to = Math.min(page * pageSize, total);
  const totalPages = Math.max(1, Math.ceil(total / pageSize));

  return (
    <div className="space-y-5 px-2 py-3 md:px-4">
      <div className="flex flex-col gap-3 md:flex-row md:items-end md:justify-between">
        <div className="min-w-0">
          <h1 className="text-2xl font-semibold tracking-tight text-foreground">{tx('Customers')}</h1>
          <p className="mt-1 text-sm text-muted-foreground">{tx('Everyone you sell to: contacts, balances, credit and status.')}</p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <CustomerImportExport />
          {canCreate && (
            <Button size="sm" onClick={() => navigate('/customers/new')}>
              <Plus className="mr-1.5 h-4 w-4" />{tx('New customer')}
            </Button>
          )}
        </div>
      </div>

      {canFinance && (
        <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
          <StatCard
            label={tx('Customers')}
            icon={Users}
            value={s ? s.total.toLocaleString() : '…'}
            hint={s ? `${s.active} ${tx('active')} · ${s.newThisMonth} ${tx('new this month')}` : undefined}
            onClick={() => setStatus('active')}
          />
          <StatCard
            label={tx('Receivable')}
            icon={Wallet}
            tone="primary"
            value={s ? formatAmount(num(s.outstanding), currency) : '…'}
            hint={s ? `${s.withBalance} ${tx('customers with a balance')}` : undefined}
          />
          <StatCard
            label={tx('Overdue')}
            icon={AlertTriangle}
            value={s ? <span className={num(s.overdue) > 0 ? 'text-rose-600 dark:text-rose-400' : undefined}>{formatAmount(num(s.overdue), currency)}</span> : '…'}
            hint={s ? `${s.withOverdue} ${tx('customers overdue')}` : undefined}
            onClick={() => navigate('/sales/collections')}
          />
          <StatCard
            label={tx('Restricted')}
            icon={Ban}
            value={s ? (s.onCreditHold + s.suspended).toLocaleString() : '…'}
            hint={s ? `${s.onCreditHold} ${tx('on credit hold')} · ${s.suspended} ${tx('suspended')}` : undefined}
          />
        </div>
      )}

      <div className="rounded-xl border bg-card shadow-sm">
        <div className="flex flex-col gap-3 border-b p-3 lg:flex-row lg:items-center lg:justify-between">
          <div className="flex flex-wrap items-center gap-1 rounded-lg bg-muted/60 p-1" role="tablist" aria-label={tx('Status')}>
            {STATUS_TABS.map((t) => (
              <button
                key={t.value}
                type="button"
                role="tab"
                aria-selected={status === t.value}
                onClick={() => setStatus(t.value)}
                className={cn(
                  'rounded-md px-3 py-1.5 text-sm font-medium transition-colors',
                  status === t.value ? 'bg-background text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground',
                )}
              >
                {t.label}
                {s && t.value === 'all' && <span className="ml-1.5 text-xs text-muted-foreground">{s.total}</span>}
                {s && t.value === 'active' && <span className="ml-1.5 text-xs text-muted-foreground">{s.active}</span>}
              </button>
            ))}
          </div>
          <div className="flex flex-1 items-center gap-2 lg:max-w-md">
            <div className="relative flex-1">
              <Search className="absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" aria-hidden />
              <Input
                className="h-9 pl-9 pr-8"
                placeholder={tx('Search name, code, email, phone, TIN…')}
                aria-label={tx('Search customers')}
                value={searchInput}
                onChange={(e) => setSearchInput(e.target.value)}
              />
              {searchInput && (
                <button type="button" onClick={() => setSearchInput('')} className="absolute right-2 top-1/2 -translate-y-1/2 rounded p-0.5 text-muted-foreground hover:text-foreground" aria-label={tx('Clear search')}>
                  <X className="h-4 w-4" />
                </button>
              )}
            </div>
          </div>
        </div>

        {isError ? (
          <div className="flex flex-col items-center gap-3 py-12 text-center">
            <p className="text-sm text-muted-foreground">{tx('Could not load customers.')}</p>
            <Button size="sm" variant="outline" onClick={() => refetch()}>{tx('Try again')}</Button>
          </div>
        ) : (
          <DataTable
            className="rounded-none border-0"
            columns={columns}
            data={rows}
            loading={isLoading}
            getRowId={(p) => p.id}
            sort={sort}
            onSortChange={setSort}
            onRowClick={(p) => navigate(`/customers/${p.id}`)}
            emptyMessage={
              <div className="flex flex-col items-center justify-center py-12 text-center">
                <div className="mb-3 flex h-14 w-14 items-center justify-center rounded-full bg-muted">
                  <User className="h-7 w-7 text-muted-foreground" aria-hidden />
                </div>
                <h3 className="text-base font-semibold text-foreground">{tx('No customers found')}</h3>
                <p className="mt-1 text-sm text-muted-foreground">
                  {search || status !== 'all' ? tx('Try another search or status.') : tx('Create your first customer to get started.')}
                </p>
                {!search && status === 'all' && canCreate && (
                  <Button onClick={() => navigate('/customers/new')} className="mt-4" variant="outline" size="sm">
                    <Plus className="mr-1.5 h-4 w-4" />{tx('New customer')}
                  </Button>
                )}
              </div>
            }
          />
        )}

        <div className="flex flex-col gap-3 border-t px-3 py-2.5 text-sm sm:flex-row sm:items-center sm:justify-between">
          <div className="text-muted-foreground">
            {total === 0 ? tx('No customers') : <>{tx('Showing')} <span className="font-medium text-foreground">{from}–{to}</span> {tx('of')} <span className="font-medium text-foreground">{total}</span>{isFetching && !isLoading ? ' …' : ''}</>}
          </div>
          <div className="flex items-center gap-2">
            <select
              aria-label={tx('Rows per page')}
              className="h-8 rounded-md border bg-background px-2 text-sm"
              value={pageSize}
              onChange={(e) => setPageSize(Number(e.target.value))}
            >
              {[10, 20, 50, 100].map((n) => <option key={n} value={n}>{n} / {tx('page')}</option>)}
            </select>
            <Button size="sm" variant="outline" disabled={page <= 1} onClick={() => setPage((p) => p - 1)}>{tx('Previous')}</Button>
            <span className="tabular-nums text-muted-foreground">{page} / {totalPages}</span>
            <Button size="sm" variant="outline" disabled={page >= totalPages} onClick={() => setPage((p) => p + 1)}>{tx('Next')}</Button>
          </div>
        </div>
      </div>

      <AlertDialog open={!!deleting} onOpenChange={(v) => { if (!v) setDeleting(null); }}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>{tx('Delete {{name}}?', { name: deleting?.name ?? '' })}</AlertDialogTitle>
            <AlertDialogDescription>
              {tx('Only customers with no orders, invoices, payments or journal entries can be deleted. For a customer you have traded with, set the status to inactive or archived on the customer page instead.')}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
            <AlertDialogAction onClick={confirmDelete} disabled={deletePartner.isPending} className="bg-destructive text-destructive-foreground hover:bg-destructive/90">
              {tx('Delete')}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  );
}
