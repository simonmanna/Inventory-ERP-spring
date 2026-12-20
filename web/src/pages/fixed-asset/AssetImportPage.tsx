import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ArrowLeft, Download } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Textarea } from '@/components/ui/textarea';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { AlertDialog, AlertDialogAction, AlertDialogCancel, AlertDialogContent, AlertDialogDescription, AlertDialogFooter, AlertDialogHeader, AlertDialogTitle } from '@/components/ui/alert-dialog';
import { useAuthStore } from '@/stores/auth.store';
import { notify } from '@/lib/notify';
import { formatCurrency } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { date } from '@/lib/format';
import { useAssetImports, useImportAssets, usePreviewAssetImport, useReverseAssetImport, type AssetImportInput } from '@/features/fixed-asset/api';
import type { AssetImportPreview, AssetImportRow } from '@/features/fixed-asset/types';
import { errorText, lastMonthEnd } from './fa-ui';

/** The file's columns, in template order: [field, kind]. */
const COLUMNS: Array<[keyof AssetImportRow, 'text' | 'number' | 'integer' | 'date']> = [
  ['assetCode', 'text'], ['name', 'text'], ['category', 'text'], ['cost', 'number'], ['accumulatedDepreciation', 'number'],
  ['inServiceDate', 'date'], ['usefulLife', 'integer'], ['salvageValue', 'number'], ['monthsUsed', 'integer'],
  ['totalUnits', 'number'], ['unitsUsed', 'number'], ['serialNumber', 'text'], ['location', 'text'], ['branchId', 'text'],
  ['description', 'text'],
];
const TEMPLATE = `${COLUMNS.map(([c]) => c).join(',')}\nFA-0001,Delivery truck,Vehicles,120000000,30000000,2024-01-15,60,0,,,,,Head office,,\n`;
const MAX_ROWS = 500;

/** Split CSV text into rows of cells (quotes, escaped quotes, separators and line breaks inside quotes). */
function parseCsv(text: string): string[][] {
  // The separator is the header's: comma, else semicolon (spreadsheets in comma-decimal locales), else tab.
  const head = text.split(/\r?\n/, 1)[0] ?? '';
  const sep = head.includes(',') ? ',' : head.includes(';') ? ';' : '\t';
  const rows: string[][] = [];
  let row: string[] = [];
  let cell = '';
  let quoted = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (quoted) {
      if (ch === '"' && text[i + 1] === '"') { cell += '"'; i++; }
      else if (ch === '"') quoted = false;
      else cell += ch;
    } else if (ch === '"') quoted = true;
    else if (ch === sep) { row.push(cell); cell = ''; }
    else if (ch === '\n' || ch === '\r') {
      if (ch === '\r' && text[i + 1] === '\n') i++;
      row.push(cell); cell = '';
      if (row.some((c) => c.trim() !== '')) rows.push(row);
      row = [];
    } else cell += ch;
  }
  row.push(cell);
  if (row.some((c) => c.trim() !== '')) rows.push(row);
  return rows;
}

const norm = (s: string) => s.toLowerCase().replace(/[^a-z]/g, '');

/** The rows of the file, or the problems that stop it from being sent. */
function toRows(text: string): { rows: AssetImportRow[]; problems: string[] } {
  const cells = parseCsv(text.replace(/^﻿/, ''));
  if (cells.length < 2) return { rows: [], problems: [tx('The file needs a header row and at least one asset.')] };
  const header = cells[0].map(norm);
  const index = new Map<string, number>();
  header.forEach((h, i) => index.set(h, i));
  const problems: string[] = [];
  const unknown = cells[0].filter((h, i) => h.trim() && !COLUMNS.some(([c]) => norm(c) === header[i]));
  if (unknown.length) problems.push(tx('Unknown columns: {{c}}', { c: unknown.join(', ') }));
  const rows: AssetImportRow[] = [];
  cells.slice(1).forEach((line, n) => {
    const row: AssetImportRow = {};
    for (const [field, kind] of COLUMNS) {
      const i = index.get(norm(field));
      const raw = i === undefined ? '' : (line[i] ?? '').trim();
      if (!raw) continue;
      if (kind === 'number' || kind === 'integer') {
        const v = Number(raw.replace(/[\s,](?=\d{3}\b)/g, ''));
        if (!Number.isFinite(v) || (kind === 'integer' && !Number.isInteger(v))) {
          problems.push(tx('Line {{l}}: {{f}} must be a {{k}} ({{v}})', { l: n + 2, f: field, k: kind === 'integer' ? tx('whole number') : tx('number'), v: raw }));
          continue;
        }
        (row as Record<string, unknown>)[field] = v;
      } else if (kind === 'date') {
        if (!/^\d{4}-\d{2}-\d{2}$/.test(raw)) {
          problems.push(tx('Line {{l}}: {{f}} must be a YYYY-MM-DD date ({{v}})', { l: n + 2, f: field, v: raw }));
          continue;
        }
        (row as Record<string, unknown>)[field] = raw;
      } else {
        (row as Record<string, unknown>)[field] = raw;
      }
    }
    rows.push(row);
  });
  if (rows.length > MAX_ROWS) problems.push(tx('A file holds at most {{n}} assets; split it.', { n: MAX_ROWS }));
  return { rows, problems };
}

/**
 * ADR-S103 go-live: assets already in use come in with their cost and accumulated depreciation as at the opening date.
 * Preview → approve → one journal entry (Dr cost, Cr accumulated depreciation, Cr retained earnings for the net book
 * value) unless the general ledger already holds the balances. A batch is reversible until one of its assets moves.
 */
export function AssetImportPage() {
  const navigate = useNavigate();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canImport = hasPermission(PERMISSIONS.fixedAsset.create);
  const canReverse = hasPermission(PERMISSIONS.fixedAsset.delete);
  const [openingDate, setOpeningDate] = useState(lastMonthEnd());
  const [through, setThrough] = useState('');
  const [alreadyPosted, setAlreadyPosted] = useState(false);
  const [text, setText] = useState('');
  const [problems, setProblems] = useState<string[]>([]);
  const [input, setInput] = useState<AssetImportInput | null>(null);
  const [preview, setPreview] = useState<AssetImportPreview | null>(null);
  const [confirm, setConfirm] = useState(false);
  const [reversing, setReversing] = useState<string | null>(null);
  const previewMut = usePreviewAssetImport();
  const importMut = useImportAssets();
  const reverseMut = useReverseAssetImport();
  const { data: batches } = useAssetImports();

  const reset = () => { setPreview(null); setInput(null); };

  const doPreview = async () => {
    reset();
    const { rows, problems: p } = toRows(text);
    setProblems(p);
    if (p.length || rows.length === 0) return;
    const body: AssetImportInput = { openingDate, depreciatedThrough: through || undefined, costAlreadyPosted: alreadyPosted, rows };
    try {
      setPreview(await previewMut.mutateAsync(body));
      setInput(body);
    } catch (e) { notify.error(errorText(e)); }
  };

  const doImport = async () => {
    setConfirm(false);
    if (!input || !preview?.previewToken) return;
    try {
      await importMut.mutateAsync({ ...input, previewToken: preview.previewToken, approve: true });
      notify.success(tx('{{n}} assets imported', { n: input.rows.length }));
      reset();
      setText('');
    } catch (e) { notify.error(errorText(e)); }
  };

  const doReverse = async () => {
    const id = reversing;
    setReversing(null);
    if (!id) return;
    try {
      await reverseMut.mutateAsync(id);
      notify.success(tx('Import reversed'));
    } catch (e) { notify.error(errorText(e)); }
  };

  const onFile = async (f: File | undefined) => {
    if (!f) return;
    setText(await f.text());
    reset();
  };

  const downloadTemplate = () => {
    const url = URL.createObjectURL(new Blob([TEMPLATE], { type: 'text/csv' }));
    const a = document.createElement('a');
    a.href = url;
    a.download = 'fixed-asset-opening-balances.csv';
    a.click();
    URL.revokeObjectURL(url);
  };

  return (
    <div className="space-y-6">
      <div className="flex items-center gap-4">
        <Button variant="ghost" size="icon" onClick={() => navigate('/fixed-assets')}><ArrowLeft className="h-5 w-5" /></Button>
        <div>
          <h1 className="text-2xl font-bold">{tx('Opening Balances Import')}</h1>
          <p className="text-sm text-muted-foreground">{tx('Bring assets already in use onto the books with their cost and accumulated depreciation at go-live.')}</p>
        </div>
      </div>

      {canImport && (
        <Card>
          <CardContent className="space-y-4 pt-6">
            <div className="grid grid-cols-1 gap-3 md:grid-cols-3">
              <div><Label>{tx('Balance date')}</Label><Input type="date" value={openingDate} onChange={(e) => { setOpeningDate(e.target.value); reset(); }} /></div>
              <div>
                <Label>{tx('Depreciated through (month)')}</Label>
                <Input type="month" value={through} onChange={(e) => { setThrough(e.target.value); reset(); }} />
                <p className="mt-1 text-xs text-muted-foreground">{tx('Empty: the balance date\'s month when it is a month end, else the month before.')}</p>
              </div>
              <label className="flex items-start gap-2 pt-6 text-sm">
                <input type="checkbox" className="mt-1" checked={alreadyPosted} onChange={(e) => { setAlreadyPosted(e.target.checked); reset(); }} />
                <span>{tx('The general ledger already holds these balances (record the register only, no journal entry)')}</span>
              </label>
            </div>
            <div className="flex flex-wrap items-center gap-3">
              <Input type="file" accept=".csv,text/csv" className="max-w-xs" onChange={(e) => void onFile(e.target.files?.[0])} />
              <Button variant="outline" size="sm" onClick={downloadTemplate}><Download className="mr-2 h-4 w-4" />{tx('Template')}</Button>
            </div>
            <div>
              <Label>{tx('Or paste the rows (CSV, first row = column names)')}</Label>
              <Textarea rows={6} value={text} onChange={(e) => { setText(e.target.value); reset(); }} className="font-mono text-xs" />
              <p className="mt-1 text-xs text-muted-foreground">
                {tx('Columns: {{c}}. Required: name, category (name or id), cost, accumulatedDepreciation, inServiceDate, usefulLife (months).', { c: COLUMNS.map(([c]) => c).join(', ') })}
              </p>
            </div>
            {problems.length > 0 && (
              <div className="rounded-md border border-red-200 bg-red-50 p-3 text-sm text-red-800">
                {problems.map((p) => <p key={p}>{p}</p>)}
              </div>
            )}
            <div className="flex gap-2">
              <Button variant="outline" onClick={() => void doPreview()} disabled={!text.trim() || !openingDate || previewMut.isPending}>{tx('Preview')}</Button>
              <Button onClick={() => setConfirm(true)} disabled={!preview?.valid || !preview.previewToken || importMut.isPending}>{tx('Import')}</Button>
            </div>
          </CardContent>
        </Card>
      )}

      {preview && <PreviewView preview={preview} />}

      <Card>
        <CardHeader><CardTitle>{tx('Imports')}</CardTitle></CardHeader>
        <CardContent>
          {!batches?.length ? <p className="text-muted-foreground">{tx('No imports yet.')}</p> : (
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <thead><tr className="border-b text-left text-muted-foreground">
                  <th className="py-2 pr-3">{tx('Balance date')}</th><th className="py-2 pr-3">{tx('Through')}</th><th className="py-2 pr-3 text-right">{tx('Assets')}</th>
                  <th className="py-2 pr-3 text-right">{tx('Cost')}</th><th className="py-2 pr-3 text-right">{tx('Accumulated depreciation')}</th><th className="py-2 pr-3">{tx('Journal entry')}</th><th className="py-2" />
                </tr></thead>
                <tbody>
                  {batches.map((b) => (
                    <tr key={b.id} className="border-b last:border-0">
                      <td className="py-2 pr-3">{b.openingDate ? date(b.openingDate) : '-'}</td>
                      <td className="py-2 pr-3">{b.depreciatedThrough ?? '-'}</td>
                      <td className="py-2 pr-3 text-right">{b.assets}</td>
                      <td className="py-2 pr-3 text-right">{formatCurrency(b.cost)}</td>
                      <td className="py-2 pr-3 text-right">{formatCurrency(b.accumulatedDepreciation)}</td>
                      <td className="py-2 pr-3">{b.journalEntryId ? <Link className="text-primary hover:underline" to={`/journal-entries/${b.journalEntryId}`}>{b.entryNumber ?? tx('View')}</Link> : tx('None (already in the GL)')}</td>
                      <td className="py-2 text-right">
                        {b.reversed ? <Badge variant="outline">{tx('Reversed')}</Badge>
                          : canReverse && <Button size="sm" variant="outline" onClick={() => setReversing(b.id)} disabled={reverseMut.isPending}>{tx('Reverse')}</Button>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </CardContent>
      </Card>

      <AlertDialog open={confirm} onOpenChange={setConfirm}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>{tx('Import {{n}} assets?', { n: input?.rows.length ?? 0 })}</AlertDialogTitle>
            <AlertDialogDescription>
              {alreadyPosted
                ? tx('The assets are created on the books at the previewed balances. No journal entry is posted: the general ledger already holds them.')
                : tx('The assets are created on the books and one journal entry posts the previewed lines, dated {{d}}.', { d: openingDate })}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
            <AlertDialogAction onClick={() => void doImport()}>{tx('Import')}</AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>

      <AlertDialog open={!!reversing} onOpenChange={(o) => !o && setReversing(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>{tx('Reverse this import?')}</AlertDialogTitle>
            <AlertDialogDescription>{tx('Its journal entry is reversed and its assets are removed. Refused once one of them has been depreciated, revalued, impaired or disposed of.')}</AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
            <AlertDialogAction onClick={() => void doReverse()}>{tx('Reverse')}</AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  );
}

function PreviewView({ preview }: { preview: AssetImportPreview }) {
  const totals = preview.totals;
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 gap-4 md:grid-cols-4">
        <Card><CardHeader className="pb-2"><CardTitle className="text-sm font-medium">{tx('Assets')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{totals.assets}</p></CardContent></Card>
        <Card><CardHeader className="pb-2"><CardTitle className="text-sm font-medium">{tx('Cost')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{formatCurrency(totals.cost ?? 0)}</p></CardContent></Card>
        <Card><CardHeader className="pb-2"><CardTitle className="text-sm font-medium">{tx('Accumulated depreciation')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{formatCurrency(totals.accumulatedDepreciation ?? 0)}</p></CardContent></Card>
        <Card><CardHeader className="pb-2"><CardTitle className="text-sm font-medium">{tx('Net book value')}</CardTitle></CardHeader><CardContent><p className="text-2xl font-bold">{formatCurrency(totals.bookValue ?? 0)}</p></CardContent></Card>
      </div>
      {!preview.valid && (
        <div className="rounded-md border border-red-200 bg-red-50 p-3 text-sm text-red-800">
          <p className="font-medium">{tx('The file has errors: correct them and preview again.')}</p>
          {preview.errors.map((e) => <p key={e}>{e}</p>)}
        </div>
      )}
      <Card>
        <CardHeader><CardTitle>{tx('Assets as at {{d}}, depreciated through {{m}}', { d: preview.openingDate, m: preview.depreciatedThrough })}</CardTitle></CardHeader>
        <CardContent className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead><tr className="border-b text-left text-muted-foreground">
              <th className="py-2 pr-3">{tx('Line')}</th><th className="py-2 pr-3">{tx('Code')}</th><th className="py-2 pr-3">{tx('Name')}</th><th className="py-2 pr-3">{tx('Category')}</th>
              <th className="py-2 pr-3 text-right">{tx('Cost')}</th><th className="py-2 pr-3 text-right">{tx('Accumulated')}</th><th className="py-2 pr-3 text-right">{tx('Book value')}</th>
              <th className="py-2 pr-3 text-right">{tx('Months used / life')}</th><th className="py-2">{tx('Errors')}</th>
            </tr></thead>
            <tbody>
              {preview.rows.map((r) => (
                <tr key={r.line} className={`border-b last:border-0 ${r.errors.length ? 'bg-red-50' : ''}`}>
                  <td className="py-2 pr-3">{r.line}</td>
                  <td className="py-2 pr-3">{r.assetCode ?? tx('(next number)')}</td>
                  <td className="py-2 pr-3">{r.name}</td>
                  <td className="py-2 pr-3">{r.categoryName ?? '-'}</td>
                  <td className="py-2 pr-3 text-right">{r.cost != null ? formatCurrency(r.cost) : '-'}</td>
                  <td className="py-2 pr-3 text-right">{r.accumulatedDepreciation != null ? formatCurrency(r.accumulatedDepreciation) : '-'}</td>
                  <td className="py-2 pr-3 text-right">{r.bookValue != null ? formatCurrency(r.bookValue) : '-'}</td>
                  <td className="py-2 pr-3 text-right">{r.monthsUsed ?? '-'} / {r.usefulLife ?? '-'}</td>
                  <td className="py-2 text-red-700">{r.errors.join('; ')}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </CardContent>
      </Card>
      {preview.valid && (
        <Card>
          <CardHeader><CardTitle>{tx('Journal entry')}</CardTitle></CardHeader>
          <CardContent>
            {preview.costAlreadyPosted ? <p className="text-muted-foreground">{tx('None: the general ledger already holds these balances.')}</p> : (
              <table className="w-full text-sm">
                <thead><tr className="border-b text-left text-muted-foreground"><th className="py-2 pr-3">{tx('Account')}</th><th className="py-2 pr-3 text-right">{tx('Debit')}</th><th className="py-2 text-right">{tx('Credit')}</th></tr></thead>
                <tbody>
                  {preview.journal.map((l, i) => (
                    <tr key={`${l.accountId}-${l.branchId ?? ''}-${i}`} className="border-b last:border-0">
                      <td className="py-2 pr-3">{l.accountCode} · {l.accountName}</td>
                      <td className="py-2 pr-3 text-right">{Number(l.debit) ? formatCurrency(l.debit) : ''}</td>
                      <td className="py-2 text-right">{Number(l.credit) ? formatCurrency(l.credit) : ''}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </CardContent>
        </Card>
      )}
    </div>
  );
}
