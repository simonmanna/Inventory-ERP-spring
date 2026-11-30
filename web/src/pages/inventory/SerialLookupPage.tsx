/** IIP E1 — "where is serial X": current location, status, lot and the last movements of a serial number. */
import { useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { Search } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Input } from '@/components/ui/input';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { apiErrorMessage } from '@/lib/api-error';
import { date, dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useSerialLookup } from '@/features/inventory/serials';
import { SerialStatusBadge } from '@/features/inventory/lots-serials-tab';

export default function SerialLookupPage() {
  const [params, setParams] = useSearchParams();
  const serial = params.get('serial') ?? '';
  const [value, setValue] = useState(serial);
  const lookup = useSerialLookup(serial);
  const submit = (code: string) => {
    const v = code.trim();
    if (v) setParams({ serial: v });
  };
  return (
    <div className="p-6 space-y-4">
      <div>
        <h1 className="text-2xl font-bold">{tx('Serial lookup')}</h1>
        <p className="text-sm text-muted-foreground">{tx('Scan or type a serial number to see where it is and what happened to it.')}</p>
      </div>
      <form className="flex gap-2 max-w-xl" onSubmit={(e) => { e.preventDefault(); submit(value); }}>
        <Input autoFocus aria-label={tx('Serial number')} placeholder={tx('Serial number')} value={value}
          onChange={(e) => setValue(e.target.value)} />
        <Button type="submit"><Search className="h-4 w-4 mr-1" />{tx('Find')}</Button>
      </form>
      {lookup.isError && <p role="alert" className="text-sm text-destructive">{apiErrorMessage(lookup.error, tx('Lookup failed'))}</p>}
      {serial && lookup.data && lookup.data.length === 0 && (
        <p className="text-sm text-muted-foreground">{tx('No serial number matches.')}</p>
      )}
      {lookup.data?.map((s) => (
        <Card key={s.id}>
          <CardHeader className="pb-2">
            <CardTitle className="text-base flex flex-wrap items-center gap-2">
              <span className="font-mono">{s.serialNumber}</span>
              <SerialStatusBadge status={s.status} />
              <Link to={`/inventory/items/${s.productId}`} className="text-sm font-normal text-primary hover:underline">
                {s.product.code} — {s.product.name}
              </Link>
            </CardTitle>
          </CardHeader>
          <CardContent className="space-y-3">
            <div className="grid grid-cols-2 md:grid-cols-4 gap-3 text-sm">
              <div><p className="text-xs text-muted-foreground">{tx('Location')}</p><p className="font-medium">{s.location?.name ?? '—'}</p></div>
              <div><p className="text-xs text-muted-foreground">{tx('Lot')}</p><p className="font-mono">{s.batch?.batchNumber ?? '—'}</p>
                {s.batch?.expiryDate && <p className="text-xs">{tx('Expires')} {date(s.batch.expiryDate)}</p>}</div>
              <div><p className="text-xs text-muted-foreground">{tx('Received')}</p><p>{dateTime(s.receivedAt)}</p>
                {s.receiptRef && <p className="text-xs text-muted-foreground">{s.receiptRef}</p>}</div>
              <div><p className="text-xs text-muted-foreground">{tx('Issued')}</p><p>{s.issuedAt ? dateTime(s.issuedAt) : '—'}</p>
                {s.issueRef && <p className="text-xs text-muted-foreground">{s.issueRef}</p>}</div>
            </div>
            {(s.movements?.length ?? 0) > 0 && (
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('Date')}</TableHead><TableHead>{tx('Movement')}</TableHead>
                    <TableHead>{tx('Location')}</TableHead><TableHead className="text-right">{tx('Qty')}</TableHead>
                    <TableHead>{tx('Reference')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {s.movements!.map((m) => (
                    <TableRow key={m.id}>
                      <TableCell>{dateTime(m.createdAt)}</TableCell>
                      <TableCell>{m.type}</TableCell>
                      <TableCell>{m.locationName ?? '—'}</TableCell>
                      <TableCell className="text-right">{Number(m.quantityChange).toLocaleString()}</TableCell>
                      <TableCell className="text-xs text-muted-foreground">{m.referenceType ?? m.ledgerCode}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            )}
          </CardContent>
        </Card>
      ))}
    </div>
  );
}
