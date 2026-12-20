import { useMemo, useState } from 'react';
import { Link } from 'react-router';
import { Plus, Wrench } from 'lucide-react';
import { useRepairOrders } from '@/features/repair/api';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { formatCurrency } from '@/lib/utils';

const fmt = (n: number | string) => formatCurrency(n || 0);

const STATUS_FILTERS = [
  { value: '', label: tx('All') },
  { value: 'received', label: tx('Received') },
  { value: 'diagnosis', label: tx('Diagnosis') },
  { value: 'waiting_approval', label: tx('Waiting approval') },
  { value: 'approved', label: tx('Approved') },
  { value: 'repairing', label: tx('Repairing') },
  { value: 'testing', label: tx('Testing') },
  { value: 'ready_pickup', label: tx('Ready for pickup') },
  { value: 'delivered', label: tx('Delivered') },
  { value: 'closed', label: tx('Closed') },
  { value: 'cancelled', label: tx('Cancelled') },
];

const STATUS_STYLES: Record<string, string> = {
  received: 'bg-blue-100 text-blue-800',
  diagnosis: 'bg-violet-100 text-violet-800',
  waiting_approval: 'bg-amber-100 text-amber-800',
  approved: 'bg-cyan-100 text-cyan-800',
  repairing: 'bg-emerald-100 text-emerald-800',
  testing: 'bg-teal-100 text-teal-800',
  ready_pickup: 'bg-indigo-100 text-indigo-800',
  delivered: 'bg-sky-100 text-sky-800',
  closed: 'bg-muted text-muted-foreground',
  cancelled: 'bg-muted text-muted-foreground',
};

export function RepairOrdersPage() {
  const [status, setStatus] = useState('');
  const [search, setSearch] = useState('');
  const { data } = useRepairOrders({ status: status || undefined, search: search || undefined, pageSize: 50 });

  const rows = useMemo(() => data?.items ?? [], [data]);

  return (
    <div className="space-y-4 p-6">
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-xl font-semibold">{tx('Repair Orders')}</h1>
          <p className="text-sm text-muted-foreground">{tx('Receive → diagnose → quote → repair → test → deliver → close.')}</p>
        </div>
        <Link to="/repair/orders/new">
          <Button><Plus className="h-4 w-4" /> {tx('New repair order')}</Button>
        </Link>
      </div>

      <div className="flex items-center gap-2">
        <input
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          placeholder={tx('Search repair number, serial, IMEI…')}
          className="w-64 rounded-md border bg-card px-3 py-2 text-sm"
        />
        <select value={status} onChange={(e) => setStatus(e.target.value)} className="rounded-md border bg-card px-3 py-2 text-sm">
          {STATUS_FILTERS.map((f) => (
            <option key={f.value} value={f.value}>{f.label}</option>
          ))}
        </select>
      </div>

      <Card>
        <CardHeader className="bg-muted/30 border-b rounded-t-lg">
          <CardTitle className="text-sm">{rows.length} {tx('repair orders')}</CardTitle>
        </CardHeader>
        <CardContent className="p-0">
          <div className="divide-y">
            {rows.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No repair orders match the filters.')}</p>}
            {rows.map((o: any) => (
              <Link key={o.id} to={`/repair/orders/${o.id}`} className="flex items-center justify-between px-4 py-3 hover:bg-muted/40">
                <div className="flex items-center gap-3">
                  <Wrench className="h-4 w-4 text-muted-foreground" />
                  <div>
                    <p className="text-sm font-medium">{o.repairNumber}</p>
                    <p className="text-xs text-muted-foreground">
                      {o.itemType ?? tx('Item')} {o.brand && o.model ? `· ${o.brand} ${o.model}` : o.brand ? `· ${o.brand}` : ''} · {o.partner?.name ?? tx('Walk-in')}
                      {o.serialNumber ? tx(' · SN {{serialNumber}}', { serialNumber: o.serialNumber }) : ''}
                    </p>
                  </div>
                </div>
                <div className="flex items-center gap-3">
                  {o.dueDate && <span className="hidden text-xs text-muted-foreground md:inline">{date(o.dueDate)}</span>}
                  <span className="text-sm font-medium">{fmt(o.totalAmount)}</span>
                  <Badge variant="outline" className={STATUS_STYLES[o.status] ?? ''}>{o.status.replace(/_/g, ' ')}</Badge>
                </div>
              </Link>
            ))}
          </div>
        </CardContent>
      </Card>
    </div>
  );
}
