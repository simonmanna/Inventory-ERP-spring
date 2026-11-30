/** IIP E1 — the Lots & Serials tab of the inventory item page: active lots (from the item detail) and serial numbers. */
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { Search } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { date, dateTime } from '@/lib/format';
import { formatCurrency } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { costText } from '@/features/inventory/cost-visibility';
import type { BatchInfo } from '@/features/inventory/api';
import { SERIAL_STATUS_LABEL, useProductSerials, type SerialRow } from '@/features/inventory/serials';

const STATUS_CLASS: Record<SerialRow['status'], string> = {
  in_stock: 'bg-emerald-100 text-emerald-800',
  issued: 'bg-slate-100 text-slate-700',
  returned: 'bg-blue-100 text-blue-800',
  scrapped: 'bg-red-100 text-red-800',
};

export function SerialStatusBadge({ status }: { status: SerialRow['status'] }) {
  return <Badge variant="outline" className={STATUS_CLASS[status]}>{tx(SERIAL_STATUS_LABEL[status])}</Badge>;
}

function expiryClass(expiry: string | null): string {
  if (!expiry) return '';
  const days = (new Date(expiry).getTime() - Date.now()) / 86_400_000;
  if (days < 0) return 'text-red-600 font-semibold';
  if (days <= 30) return 'text-amber-600 font-semibold';
  return '';
}

export function LotsSerialsTab({ productId, batches }: { productId: string; batches: BatchInfo[] }) {
  const [status, setStatus] = useState('');
  const serials = useProductSerials(productId, status || undefined);
  const rows = serials.data ?? [];
  return (
    <div className="space-y-4">
      <Card>
        <CardHeader className="pb-2"><CardTitle className="text-base">{tx('Lots')}</CardTitle></CardHeader>
        <CardContent>
          {batches.length === 0 ? (
            <p className="text-sm text-muted-foreground">{tx('No active lots for this item.')}</p>
          ) : (
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead>{tx('Lot')}</TableHead><TableHead>{tx('Location')}</TableHead>
                  <TableHead className="text-right">{tx('Quantity')}</TableHead><TableHead>{tx('Expiry')}</TableHead>
                  <TableHead>{tx('Received')}</TableHead><TableHead className="text-right">{tx('Unit cost')}</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {batches.map((b) => (
                  <TableRow key={b.id}>
                    <TableCell className="font-mono">{b.batchNumber}</TableCell>
                    <TableCell>{b.location?.name ?? '—'}</TableCell>
                    <TableCell className="text-right">{Number(b.quantity).toLocaleString()}</TableCell>
                    <TableCell className={expiryClass(b.expiryDate)}>{b.expiryDate ? date(b.expiryDate) : '—'}</TableCell>
                    <TableCell>{date(b.receivedAt)}</TableCell>
                    <TableCell className="text-right">{costText(b.unitCost, true, formatCurrency)}</TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          )}
        </CardContent>
      </Card>
      <Card>
        <CardHeader className="pb-2 flex flex-row items-center justify-between gap-2">
          <CardTitle className="text-base">{tx('Serial numbers')}</CardTitle>
          <div className="flex items-center gap-2">
            <select aria-label={tx('Serial status')} className="h-8 rounded-md border bg-background px-2 text-sm"
              value={status} onChange={(e) => setStatus(e.target.value)}>
              <option value="">{tx('All statuses')}</option>
              {(Object.keys(SERIAL_STATUS_LABEL) as SerialRow['status'][]).map((s) => (
                <option key={s} value={s}>{tx(SERIAL_STATUS_LABEL[s])}</option>
              ))}
            </select>
            <Link to="/inventory/serial-lookup" className="inline-flex items-center gap-1 text-sm text-primary hover:underline">
              <Search className="h-4 w-4" />{tx('Find a serial')}
            </Link>
          </div>
        </CardHeader>
        <CardContent>
          {serials.isLoading ? <p className="text-sm text-muted-foreground">{tx('Loading…')}</p>
            : rows.length === 0 ? <p className="text-sm text-muted-foreground">{tx('No serial numbers recorded for this item.')}</p>
            : (
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('Serial')}</TableHead><TableHead>{tx('Status')}</TableHead>
                    <TableHead>{tx('Location')}</TableHead><TableHead>{tx('Lot')}</TableHead>
                    <TableHead>{tx('Received')}</TableHead><TableHead>{tx('Issued')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {rows.map((s) => (
                    <TableRow key={s.id}>
                      <TableCell className="font-mono">
                        <Link to={`/inventory/serial-lookup?serial=${encodeURIComponent(s.serialNumber)}`} className="hover:underline">
                          {s.serialNumber}
                        </Link>
                      </TableCell>
                      <TableCell><SerialStatusBadge status={s.status} /></TableCell>
                      <TableCell>{s.location?.name ?? '—'}</TableCell>
                      <TableCell className="font-mono">{s.batch?.batchNumber ?? '—'}</TableCell>
                      <TableCell>{dateTime(s.receivedAt)}</TableCell>
                      <TableCell>{s.issuedAt ? dateTime(s.issuedAt) : '—'}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            )}
        </CardContent>
      </Card>
    </div>
  );
}
