/** IIP E3 — product-master import: upload CSV or .xlsx, preview row by row, then apply all rows at once. */
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { CheckCircle2, Download, FileUp } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent } from '@/components/ui/card';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { api } from '@/lib/api';
import { useIdempotencyKey } from '@/lib/idempotency';
import { apiMessage, notify } from '@/lib/notify';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import {
  isExcelFile, mapProductTable, parseProductCsv, PRODUCT_IMPORT_TEMPLATE, type ProductImportRow,
} from '@/features/products/product-import';

interface PreviewRow {
  rowNo: number; code: string | null; name: string | null; action: 'create' | 'update' | 'unchanged' | 'error';
  productId: string | null; changes: Record<string, { from: unknown; to: unknown }> | null; errors: string[];
}
interface Preview {
  valid: boolean; previewToken: string | null; rowCount: number; errorCount: number; createCount: number;
  updateCount: number; globalErrors: string[]; rows: PreviewRow[];
}
interface Run {
  id: string; runCode: string; fileName: string | null; rowCount: number; createdCount: number; updatedCount: number;
  createdAt?: string;
}

const BASE = '/products/import';

const ACTION_TONE: Record<PreviewRow['action'], string> = {
  create: 'bg-emerald-100 text-emerald-800',
  update: 'bg-blue-100 text-blue-800',
  unchanged: 'bg-slate-100 text-slate-700',
  error: 'bg-red-100 text-red-800',
};
const ACTION_LABEL: Record<PreviewRow['action'], string> = {
  create: 'New', update: 'Update', unchanged: 'No change', error: 'Error',
};

export default function ProductImportPage() {
  const qc = useQueryClient();
  const canUpdate = useAuthStore((s) => s.hasPermission(PERMISSIONS.product.update));
  const [rows, setRows] = useState<ProductImportRow[]>([]);
  const [fileName, setFileName] = useState<string | null>(null);
  const [fileErrors, setFileErrors] = useState<string[]>([]);
  const [preview, setPreview] = useState<Preview | null>(null);
  const applyKey = useIdempotencyKey();

  const runs = useQuery({
    queryKey: ['product-import-runs'],
    queryFn: async () => (await api.get<Run[]>(`${BASE}/runs`)).data,
  });

  const previewMut = useMutation({
    mutationFn: async () => (await api.post<Preview>(`${BASE}/preview`, { rows, fileName })).data,
    onSuccess: (p) => setPreview(p),
    onError: (e) => notify.error(apiMessage(e, tx('Preview failed'))),
  });

  const applyMut = useMutation({
    mutationFn: async () => (await api.post<Run>(`${BASE}/apply`, {
      rows, previewToken: preview?.previewToken, approve: true, fileName,
    }, applyKey.config())).data,
    onSuccess: (r) => {
      applyKey.settle();
      notify.success(tx('Products imported'), `${r.runCode} · ${r.createdCount} ${tx('new')}, ${r.updatedCount} ${tx('updated')}`);
      setPreview(null);
      setRows([]);
      setFileName(null);
      qc.invalidateQueries({ queryKey: ['product-import-runs'] });
      qc.invalidateQueries({ queryKey: ['products'] });
    },
    onError: (e) => {
      applyKey.settle(e);
      notify.error(apiMessage(e, tx('Import failed')));
      if ((e as { response?: { status?: number } })?.response?.status === 409) setPreview(null);
    },
  });

  const onFile = async (file: File | undefined) => {
    if (!file) return;
    setPreview(null);
    setFileName(file.name);
    try {
      let parsed;
      if (isExcelFile(file.name)) {
        const form = new FormData();
        form.append('file', file);
        const res = await api.post<{ table: string[][] }>(`${BASE}/read-xlsx`, form);
        parsed = mapProductTable(res.data.table);
      } else {
        parsed = parseProductCsv(await file.text());
      }
      setRows(parsed.rows);
      setFileErrors(parsed.errors);
    } catch (e) {
      setRows([]);
      setFileErrors([apiMessage(e, tx('The file could not be read'))]);
    }
  };

  const downloadTemplate = () => {
    const url = URL.createObjectURL(new Blob([PRODUCT_IMPORT_TEMPLATE], { type: 'text/csv;charset=utf-8' }));
    const a = document.createElement('a');
    a.href = url;
    a.download = 'product-import-template.csv';
    a.click();
    URL.revokeObjectURL(url);
  };

  const needsUpdate = (preview?.updateCount ?? 0) > 0 && !canUpdate;

  return (
    <div className="space-y-4 p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h1 className="text-xl font-semibold">{tx('Import products')}</h1>
          <p className="text-sm text-muted-foreground">
            {tx('Create new products and update names, prices, barcodes and categories from a CSV or Excel file. Nothing is saved until you apply the preview; the whole file applies or nothing does.')}
          </p>
        </div>
        <div className="flex gap-2">
          <Button variant="outline" size="sm" onClick={downloadTemplate}><Download className="mr-1 h-4 w-4" />{tx('Template')}</Button>
          <Button asChild variant="outline" size="sm"><Link to="/products">{tx('Back to products')}</Link></Button>
        </div>
      </div>

      <Card>
        <CardContent className="space-y-3 p-4">
          <label className="flex cursor-pointer items-center gap-2 text-sm font-medium">
            <FileUp className="h-4 w-4" />
            <span>{tx('Choose a .csv or .xlsx file')}</span>
            <input type="file" accept=".csv,.xlsx,text/csv" className="sr-only" aria-label={tx('Product file')}
              onChange={(e) => void onFile(e.target.files?.[0])} />
          </label>
          {fileName && <p className="text-sm">{fileName} · {rows.length} {tx('rows')}</p>}
          {fileErrors.map((e) => <p key={e} role="alert" className="text-sm text-destructive">{e}</p>)}
          <div className="flex gap-2">
            <Button size="sm" disabled={rows.length === 0 || fileErrors.length > 0 || previewMut.isPending}
              onClick={() => previewMut.mutate()}>{tx('Preview')}</Button>
            <Button size="sm" disabled={!preview?.valid || !preview.previewToken || applyMut.isPending || needsUpdate}
              onClick={() => applyMut.mutate()}>
              <CheckCircle2 className="mr-1 h-4 w-4" />{tx('Apply import')}
            </Button>
          </div>
          {needsUpdate && <p className="text-sm text-amber-700">{tx('This file updates existing products: you need permission to edit products.')}</p>}
        </CardContent>
      </Card>

      {preview && (
        <Card>
          <CardContent className="space-y-3 p-4">
            <div className="flex flex-wrap gap-3 text-sm">
              <span>{preview.rowCount} {tx('rows')}</span>
              <span className="text-emerald-700">{preview.createCount} {tx('new')}</span>
              <span className="text-blue-700">{preview.updateCount} {tx('updated')}</span>
              {preview.errorCount > 0 && <span className="text-destructive">{preview.errorCount} {tx('error(s)')}</span>}
            </div>
            {preview.globalErrors.map((e) => <p key={e} className="text-sm text-destructive">{e}</p>)}
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead>{tx('Row')}</TableHead><TableHead>{tx('Code')}</TableHead><TableHead>{tx('Name')}</TableHead>
                  <TableHead>{tx('Action')}</TableHead><TableHead>{tx('Changes / errors')}</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {preview.rows.map((r) => (
                  <TableRow key={r.rowNo}>
                    <TableCell>{r.rowNo}</TableCell>
                    <TableCell className="font-mono">{r.code ?? '—'}</TableCell>
                    <TableCell>{r.name ?? ''}</TableCell>
                    <TableCell><Badge variant="outline" className={ACTION_TONE[r.action]}>{tx(ACTION_LABEL[r.action])}</Badge></TableCell>
                    <TableCell className="text-xs">
                      {r.errors.length > 0
                        ? <span className="text-destructive">{r.errors.join('; ')}</span>
                        : Object.entries(r.changes ?? {}).map(([k, v]) => `${k}: ${String(v.from ?? '—')} → ${String(v.to)}`).join('; ')}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </CardContent>
        </Card>
      )}

      <Card>
        <CardContent className="p-4">
          <h2 className="mb-2 text-sm font-semibold">{tx('Earlier imports')}</h2>
          {runs.isError ? <p className="text-sm text-destructive">{tx('Could not load the imports')}</p>
            : (runs.data ?? []).length === 0 ? <p className="text-sm text-muted-foreground">{tx('No imports yet.')}</p>
            : (
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('Run')}</TableHead><TableHead>{tx('File')}</TableHead><TableHead>{tx('Date')}</TableHead>
                    <TableHead className="text-right">{tx('New')}</TableHead><TableHead className="text-right">{tx('Updated')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {runs.data!.map((r) => (
                    <TableRow key={r.id}>
                      <TableCell className="font-mono">{r.runCode}</TableCell>
                      <TableCell>{r.fileName ?? '—'}</TableCell>
                      <TableCell>{r.createdAt ? dateTime(r.createdAt) : '—'}</TableCell>
                      <TableCell className="text-right">{r.createdCount}</TableCell>
                      <TableCell className="text-right">{r.updatedCount}</TableCell>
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
