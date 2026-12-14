import { useEffect, useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { Search, Eye } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { PERMISSIONS } from '@erp/shared';
import { Input } from '@/components/ui/input';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import { DataTable, type Column } from '@/components/data-table';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { money, date, statusLabel } from '@/lib/format';
import { usePayments, type Payment } from '@/features/invoicing/api';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';

export function PaymentsPage() {
  const navigate = useNavigate();
  const canReceive = useAuthStore((s) => s.permissions.includes(PERMISSIONS.payment.create));
  const [page, setPage] = useState(1);
  const [searchInput, setSearchInput] = useState('');
  const search = useDebouncedValue(searchInput, 300);

  useEffect(() => setPage(1), [search]);
  const { data, isLoading } = usePayments({ page, pageSize: 12, search: search || undefined });

  const columns: Column<Payment>[] = [
    {
      key: 'paymentNumber',
      header: tx('Receipt #'),
      render: (p) => (
        <Link to={`/payments/${p.id}`} className="font-medium text-primary hover:underline">
          {p.paymentNumber}
        </Link>
      ),
    },
    { key: 'partner', header: tx('Customer'), render: (p) => p.partner?.name ?? '-' },
    { key: 'paymentDate', header: tx('Date'), render: (p) => date(p.paymentDate) },
    { key: 'paymentMethod', header: tx('Method'), render: (p) => <Badge variant="secondary">{statusLabel(p.paymentMethod)}</Badge> },
    { key: 'amount', header: tx('Amount'), className: 'text-right', render: (p) => money(p.amount) },
    { key: 'unallocatedAmount', header: tx('Unapplied'), className: 'text-right', render: (p) => money(p.unallocatedAmount) },
    {
      key: 'actions',
      header: '',
      className: 'w-12 text-right',
      render: (p) => (
        <Button variant="ghost" size="sm" onClick={() => navigate(`/payments/${p.id}`)}>
          <Eye className="h-4 w-4" />
        </Button>
      ),
    },
  ];

  const meta = data?.meta;

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h1 className="text-2xl font-semibold">{tx('Customer Receipts')}</h1>
          <p className="text-sm text-muted-foreground">
            {tx('Money received from customers, the invoices it paid and what is still unapplied.')}
          </p>
        </div>
        {canReceive && <Button asChild><Link to="/payments/new"><AddIcon className="mr-1 h-4 w-4" />{tx('Receive payment')}</Link></Button>}
      </div>

      <div className="relative max-w-sm">
        <Search className="absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
        <Input
          className="pl-9"
          placeholder={tx('Search receipts...')}
          value={searchInput}
          onChange={(e) => setSearchInput(e.target.value)}
        />
      </div>

      <DataTable columns={columns} data={data?.data ?? []} loading={isLoading} getRowId={(p) => p.id} />

      {meta && (
        <div className="flex items-center justify-between text-sm text-muted-foreground">
          <span>{meta.total} {tx('receipt(s)')}</span>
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
    </div>
  );
}
