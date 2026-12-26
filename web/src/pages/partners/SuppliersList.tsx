import { supplierBalancesKey } from './balance-keys';
import { useEffect, useMemo, useState } from 'react';
import { useNavigate } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import {
  AlertTriangle, BookOpen, Building2, Eye, FileText, Mail, MoreHorizontal, Pencil, Phone, Plus, Search,
  ShieldAlert, ShoppingCart, Trash2, Truck, User, Wallet, X,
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

type StatusFilter = 'all' | 'active' | 'inactive' | 'archived';

export interface SupplierStats {
  total: number; active: number; inactive: number; newThisMonth: number; approved: number; blocked: number;
  unqualified: number; payable: number | string; overdue: number | string; dueSoon: number | string;
  unapplied: number | string; withBalance: number; withOverdue: number; openOrders: number;
  openOrdersValue: number | string; certificatesExpiring: number;
}

export interface SupplierBalance {
  partnerId: string; payable: number | string; overdue: number | string; dueSoon: number | string;
  unapplied: number | string; lastBillDate: string | null; lastOrderDate: string | null; openOrders: number;
  lifecycleStatus: string | null; riskClass: string | null; certificatesExpiring: number;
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

const QUALIFICATION: Record<string, { label: string; cls: string }> = {
  approved: { label: tx('Approved'), cls: 'border-emerald-300 text-emerald-700 dark:border-emerald-800 dark:text-emerald-300' },
  provisional: { label: tx('Provisional'), cls: 'border-sky-300 text-sky-700 dark:border-sky-800 dark:text-sky-300' },
  prospect: { label: tx('Prospect'), cls: 'border-border text-muted-foreground' },
  suspended: { label: tx('Suspended'), cls: 'border-amber-300 text-amber-700 dark:border-amber-800 dark:text-amber-300' },
  blacklisted: { label: tx('Blacklisted'), cls: 'border-rose-300 text-rose-700 dark:border-rose-800 dark:text-rose-300' },
};

/** Qualification state of a supplier (procurement lifecycle); "Not qualified" when no profile exists yet. */
export function QualificationBadge({ status }: { status: string | null | undefined }) {
  const q = status ? QUALIFICATION[status] : null;
  if (!q) return <Badge variant="outline" className="border-dashed text-muted-foreground">{tx('Not qualified')}</Badge>;
  return <Badge variant="outline" className={q.cls}>{q.label}</Badge>;
}

function StatusBadge({ status }: { status: string }) {
  if (status === 'active') {
    return <Badge variant="outline" className="border-emerald-300 text-emerald-700 dark:border-emerald-800 dark:text-emerald-300">{tx('Active')}</Badge>;
  }
  return <Badge variant="secondary" className="capitalize">{status === 'archived' ? tx('Archived') : tx('Inactive')}</Badge>;
}

/**
 * The suppliers list: KPI header (payables tie to the AP aging), server-side status filter and sorting, the payable
 * and qualification of each row, and row actions. Editing happens on the supplier page, which edits contacts and
 * addresses one at a time instead of replacing them.
 */
export function SuppliersList() {
  const navigate = useNavigate();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canView = hasPermission(PERMISSIONS.partners.view);
  const canCreate = hasPermission(PERMISSIONS.partners.create);
  const canEdit = hasPermission(PERMISSIONS.partners.edit);
  const canDelete = hasPermission(PERMISSIONS.partners.delete);
  const canFinance = hasPermission(PERMISSIONS.supplier.read);
  const canAging = hasPermission(PERMISSIONS.report.ar);
  const canStatement = canAging;
  const canPos = hasPermission(PERMISSIONS.procurement.purchaseOrder.read);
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
      page, pageSize, search: search || undefined, type: 'supplier', status: status === 'all' ? undefined : status,
      sortBy: sort?.by, sortOrder: sort?.order,
    },
    { enabled: canView },
  );
  const rows = data?.data ?? [];
  const meta = data?.meta;
  const ids = rows.map((r) => r.id).join(',');

  const stats = useQuery({
    queryKey: ['supplier-stats'],
    queryFn: async () => (await api.get<SupplierStats>('/procurement/suppliers/stats')).data,
    enabled: canFinance,
    retry: false,
  });
  const balances = useQuery({
    queryKey: supplierBalancesKey(ids),
    queryFn: async () => (await api.get<SupplierBalance[]>('/procurement/suppliers/balances', { params: { ids } })).data,
    enabled: canFinance && ids.length > 0,
    retry: false,
  });
  const byId = useMemo(() => new Map((balances.data ?? []).map((b) => [b.partnerId, b])), [balances.data]);

  const deletePartner = useDeletePartner();
  const confirmDelete = async () => {
    if (!deleting) return;
    try {
      await deletePartner.mutateAsync(deleting.id);
      notify.success(tx('Supplier deleted'));
      setDeleting(null);
      void stats.refetch();
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not delete supplier')));
      setDeleting(null);
    }
  };

  const columns = useMemo<Column<Partner>[]>(() => {
    const cols: Column<Partner>[] = [
      {
        key: 'name',
        header: tx('Supplier'),
        sortKey: 'name',
        render: (p) => (
          <div className="flex min-w-0 items-center gap-3">
            <div className={cn(
              'flex h-9 w-9 flex-shrink-0 items-center justify-center rounded-full text-xs font-semibold',
              p.isCompany ? 'bg-amber-100 text-amber-700 dark:bg-amber-500/15 dark:text-amber-300' : 'bg-primary/10 text-primary',
            )}>
              {p.isCompany ? <Building2 className="h-4 w-4" aria-hidden /> : initials(p.name)}
            </div>
            <div className="min-w-0">
              <div className="truncate font-medium text-foreground">{p.name}</div>
              <div className="flex items-center gap-1.5 text-xs text-muted-foreground">
                <span className="font-mono">{p.code}</span>
                {p.taxNumber && <><span aria-hidden>·</span><span>{tx('TIN')} {p.taxNumber}</span></>}
                {p.isCustomer && <><span aria-hidden>·</span><span>{tx('Also a customer')}</span></>}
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
          key: 'payable',
          header: tx('We owe'),
          className: 'text-right',
          render: (p) => {
            const b = byId.get(p.id);
            if (!b) return <span className="block text-right text-muted-foreground">{balances.isLoading ? '…' : '—'}</span>;
            const owed = num(b.payable);
            const over = num(b.overdue);
            const credit = num(b.unapplied);
            return (
              <div className="text-right tabular-nums">
                <div className={cn('font-medium', owed === 0 && 'text-muted-foreground')}>{formatAmount(owed)}</div>
                {over > 0 && <div className="text-xs font-medium text-rose-600 dark:text-rose-400">{formatAmount(over)} {tx('overdue')}</div>}
                {over === 0 && credit > 0 && <div className="text-xs text-muted-foreground">{formatAmount(credit)} {tx('unapplied')}</div>}
              </div>
            );
          },
        },
        {
          key: 'qualification',
          header: tx('Qualification'),
          className: 'hidden lg:table-cell',
          render: (p) => {
            const b = byId.get(p.id);
            if (!b) return <span className="text-muted-foreground">—</span>;
            return (
              <div className="flex flex-col items-start gap-1">
                <QualificationBadge status={b.lifecycleStatus} />
                {b.certificatesExpiring > 0 && (
                  <span className="flex items-center gap-1 text-xs text-amber-700 dark:text-amber-300">
                    <ShieldAlert className="h-3 w-3" aria-hidden />{tx('Certificate expiring')}
                  </span>
                )}
              </div>
            );
          },
        },
        {
          key: 'activity',
          header: tx('Activity'),
          className: 'hidden xl:table-cell',
          render: (p) => {
            const b = byId.get(p.id);
            if (!b || (!b.lastBillDate && !b.lastOrderDate && !b.openOrders)) return <span className="text-muted-foreground">—</span>;
            return (
              <div className="space-y-0.5 text-xs text-muted-foreground">
                {b.lastBillDate && <div>{tx('Last bill')} <span className="text-foreground">{date(b.lastBillDate)}</span></div>}
                {b.openOrders > 0 && <div><span className="font-medium text-foreground">{b.openOrders}</span> {b.openOrders === 1 ? tx('open order') : tx('open orders')}</div>}
                {!b.lastBillDate && b.lastOrderDate && <div>{tx('Last order')} <span className="text-foreground">{date(b.lastOrderDate)}</span></div>}
              </div>
            );
          },
        },
      );
    }
    cols.push(
      {
        key: 'status',
        header: tx('Status'),
        sortKey: 'status',
        render: (p) => <StatusBadge status={p.status} />,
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
                <DropdownMenuItem onClick={() => navigate(`/suppliers/${p.id}`)}><Eye className="mr-2 h-4 w-4" />{tx('Open')}</DropdownMenuItem>
                {canEdit && <DropdownMenuItem onClick={() => navigate(`/suppliers/${p.id}?edit=1`)}><Pencil className="mr-2 h-4 w-4" />{tx('Edit')}</DropdownMenuItem>}
                <DropdownMenuItem onClick={() => navigate(`/suppliers/${p.id}?tab=expenses-purchases`)}><FileText className="mr-2 h-4 w-4" />{tx('Bills and expenses')}</DropdownMenuItem>
                {canStatement && <DropdownMenuItem onClick={() => navigate(`/suppliers/${p.id}?tab=statement`)}><Wallet className="mr-2 h-4 w-4" />{tx('Statement')}</DropdownMenuItem>}
                <DropdownMenuItem onClick={() => navigate(`/suppliers/${p.id}?tab=ledger`)}><BookOpen className="mr-2 h-4 w-4" />{tx('Ledger')}</DropdownMenuItem>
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
          <p className="mt-2 text-sm text-muted-foreground">{tx('You do not have permission to view suppliers.')}</p>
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
          <h1 className="text-2xl font-semibold tracking-tight text-foreground">{tx('Suppliers')}</h1>
          <p className="mt-1 text-sm text-muted-foreground">{tx('Everyone you buy from: contacts, payables, qualification and status.')}</p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          {canFinance && (
            <Button size="sm" variant="outline" onClick={() => navigate('/procurement/suppliers')}>
              <ShieldAlert className="mr-1.5 h-4 w-4" />{tx('Qualification')}
            </Button>
          )}
          {canCreate && (
            <Button size="sm" onClick={() => navigate('/suppliers/new')}>
              <Plus className="mr-1.5 h-4 w-4" />{tx('New supplier')}
            </Button>
          )}
        </div>
      </div>

      {canFinance && (
        <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
          <StatCard
            label={tx('Suppliers')}
            icon={Truck}
            value={s ? s.total.toLocaleString() : '…'}
            hint={s ? `${s.approved} ${tx('approved')} · ${s.blocked} ${tx('blocked')}${s.certificatesExpiring ? ` · ${s.certificatesExpiring} ${tx('certificates expiring')}` : ''}` : undefined}
            onClick={() => setStatus('active')}
          />
          <StatCard
            label={tx('Payable')}
            icon={Wallet}
            tone="primary"
            value={s ? formatAmount(num(s.payable), currency) : '…'}
            hint={s ? `${s.withBalance} ${tx('suppliers to pay')}` : undefined}
            onClick={canAging ? () => navigate('/ap-aging') : undefined}
          />
          <StatCard
            label={tx('Overdue')}
            icon={AlertTriangle}
            value={s ? <span className={num(s.overdue) > 0 ? 'text-rose-600 dark:text-rose-400' : undefined}>{formatAmount(num(s.overdue), currency)}</span> : '…'}
            hint={s ? `${s.withOverdue} ${tx('suppliers overdue')} · ${formatAmount(num(s.dueSoon))} ${tx('due in 7 days')}` : undefined}
            onClick={canAging ? () => navigate('/ap-aging') : undefined}
          />
          <StatCard
            label={tx('Open orders')}
            icon={ShoppingCart}
            value={s ? s.openOrders.toLocaleString() : '…'}
            hint={s ? `${formatAmount(num(s.openOrdersValue), currency)} ${tx('awaiting delivery')}` : undefined}
            onClick={canPos ? () => navigate('/procurement/purchase-orders') : undefined}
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
                aria-label={tx('Search suppliers')}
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
            <p className="text-sm text-muted-foreground">{tx('Could not load suppliers.')}</p>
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
            onRowClick={(p) => navigate(`/suppliers/${p.id}`)}
            emptyMessage={
              <div className="flex flex-col items-center justify-center py-12 text-center">
                <div className="mb-3 flex h-14 w-14 items-center justify-center rounded-full bg-muted">
                  <User className="h-7 w-7 text-muted-foreground" aria-hidden />
                </div>
                <h3 className="text-base font-semibold text-foreground">{tx('No suppliers found')}</h3>
                <p className="mt-1 text-sm text-muted-foreground">
                  {search || status !== 'all' ? tx('Try another search or status.') : tx('Create your first supplier to get started.')}
                </p>
                {!search && status === 'all' && canCreate && (
                  <Button onClick={() => navigate('/suppliers/new')} className="mt-4" variant="outline" size="sm">
                    <Plus className="mr-1.5 h-4 w-4" />{tx('New supplier')}
                  </Button>
                )}
              </div>
            }
          />
        )}

        <div className="flex flex-col gap-3 border-t px-3 py-2.5 text-sm sm:flex-row sm:items-center sm:justify-between">
          <div className="text-muted-foreground">
            {total === 0 ? tx('No suppliers') : <>{tx('Showing')} <span className="font-medium text-foreground">{from}–{to}</span> {tx('of')} <span className="font-medium text-foreground">{total}</span>{isFetching && !isLoading ? ' …' : ''}</>}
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
              {tx('Only suppliers with no purchase orders, receipts, bills, payments or journal entries can be deleted. For a supplier you have traded with, set the status to inactive or archived on the supplier page instead.')}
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
