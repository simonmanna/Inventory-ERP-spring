/** ADR-S110 — import the lists of a QuickBooks Desktop company: choose files, decide, import. */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { CheckCircle2, FileUp, Loader2, X } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent } from '@/components/ui/card';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { checkList, chunks, sendRows, startRun, useQbRuns, type QbCheck, type QbDecision, type QbResult } from '@/features/quickbooks/api';
import { openQuestions, proposal, tally } from '@/features/quickbooks/decide';
import { decodeIif, mergeLists, parseIif, QB_KINDS, type ParsedIif, type QbKind, type QbLists, type QbRow } from '@/features/quickbooks/iif';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { KIND_LABEL, KIND_PERMISSION, QuickbooksListTable } from './list-table';

const MAX_BYTES = 50 * 1024 * 1024;

interface PickedFile { name: string; parsed: ParsedIif }
type Checks = Partial<Record<QbKind, QbCheck>>;
type Decisions = Partial<Record<QbKind, Record<string, QbDecision | null>>>;

export function QuickbooksImportPage() {
  const qc = useQueryClient();
  const permissions = useAuthStore((s) => s.permissions);
  const [files, setFiles] = useState<PickedFile[]>([]);
  const [fileErrors, setFileErrors] = useState<string[]>([]);
  const [checks, setChecks] = useState<Checks | null>(null);
  const [decisions, setDecisions] = useState<Decisions>({});
  const [tab, setTab] = useState<QbKind>('account');
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState<'reading' | 'checking' | 'importing' | null>(null);
  const [progress, setProgress] = useState({ done: 0, total: 0 });
  const [result, setResult] = useState<QbResult | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  // one run for the files chosen: an import that is continued belongs to the one that stopped
  const runId = useRef<string | null>(null);
  const runs = useQbRuns();

  const lists: QbLists = useMemo(() => mergeLists(files.map((f) => f.parsed.lists)), [files]);
  const kinds = QB_KINDS.filter((k) => lists[k].length > 0);
  const allowed = useCallback((k: QbKind) => permissions.includes(KIND_PERMISSION[k]), [permissions]);
  const sources = useMemo(() => Object.fromEntries(QB_KINDS.map((k) => [k, new Map(lists[k].map((r) => [r.name, r]))])) as Record<QbKind, Map<string, QbRow>>, [lists]);
  const questions = useMemo(() => Object.fromEntries(QB_KINDS.map((k) => [k, openQuestions(k, checks?.[k]?.rows ?? [], decisions[k] ?? {})])) as Record<QbKind, Map<string, string>>, [checks, decisions]);
  const open = QB_KINDS.reduce((n, k) => n + questions[k].size, 0);
  const tallies = useMemo(() => Object.fromEntries(QB_KINDS.map((k) => [k, tally(checks?.[k]?.rows ?? [], decisions[k] ?? {})])) as Record<QbKind, ReturnType<typeof tally>>, [checks, decisions]);
  const toWrite = QB_KINDS.reduce((n, k) => n + tallies[k].create + tallies[k].match, 0);

  // leaving the page while rows are being sent would stop the import half-way
  useEffect(() => {
    if (busy !== 'importing') return undefined;
    const warn = (e: BeforeUnloadEvent) => { e.preventDefault(); };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [busy]);

  const startAgain = (next: PickedFile[]) => {
    setFiles(next);
    setChecks(null);
    setDecisions({});
    setConfirmed(false);
    setResult(null);
    setFailed(null);
    runId.current = null;
  };

  const onFiles = async (picked: File[]) => {
    if (picked.length === 0) return;
    setBusy('reading');
    const errors: string[] = [];
    const next = [...files];
    for (const f of picked) {
      try {
        if (f.size > MAX_BYTES) { errors.push(`${f.name}: ${tx('The file is larger than 50 MB')}`); continue; }
        const parsed = parseIif(decodeIif(await f.arrayBuffer()));
        if (!parsed.recognised) { errors.push(`${f.name}: ${tx('This is not a QuickBooks list file (.iif)')}`); continue; }
        const same = next.findIndex((n) => n.name === f.name);
        if (same >= 0) next.splice(same, 1);
        next.push({ name: f.name, parsed });
      } catch {
        errors.push(`${f.name}: ${tx('The file could not be read')}`);
      }
    }
    setFileErrors(errors);
    startAgain(next);
    setBusy(null);
  };

  /** Ask the server about every row; decisions already made stay. */
  const runCheck = async (keep: Decisions) => {
    const nextChecks: Checks = {};
    const nextDecisions: Decisions = {};
    for (const kind of kinds.filter(allowed)) {
      const check = await checkList(kind, lists[kind]);
      nextChecks[kind] = check;
      nextDecisions[kind] = Object.fromEntries(check.rows.map((r) => [r.name, r.status === 'new' && keep[kind]?.[r.name] ? keep[kind]![r.name] : proposal(r)]));
    }
    setChecks(nextChecks);
    setDecisions(nextDecisions);
  };

  const check = async () => {
    setBusy('checking');
    setResult(null);
    setFailed(null);
    try {
      await runCheck({});
      setTab(kinds.find(allowed) ?? 'account');
    } catch (e) {
      notify.error(apiMessage(e, tx('The lists could not be checked')));
    } finally {
      setBusy(null);
    }
  };

  const importAll = async () => {
    if (!checks) return;
    const work = QB_KINDS.flatMap((kind) => {
      const rows = (checks[kind]?.rows ?? []).filter((r) => r.status === 'job' || (r.status === 'new' && decisions[kind]?.[r.name]?.action !== 'skip'));
      return chunks(rows.map((r) => ({ ...sources[kind].get(r.name)!, ...(decisions[kind]?.[r.name] ?? { action: 'skip' as const }) })))
        .map((rowsOfPart) => ({ kind, rows: rowsOfPart }));
    });
    setBusy('importing');
    setFailed(null);
    setResult(null);
    setProgress({ done: 0, total: work.reduce((n, w) => n + w.rows.length, 0) });
    const sum: QbResult = { created: 0, matched: 0, alreadyDone: 0, skipped: 0 };
    try {
      runId.current ??= (await startRun(files.map((f) => f.name).join(', ').slice(0, 1000))).id;
      for (const part of work) {
        const r = await sendRows(runId.current, part.kind, part.rows);
        for (const k of Object.keys(sum) as Array<keyof QbResult>) sum[k] += r[k];
        setProgress((p) => ({ ...p, done: p.done + part.rows.length }));
      }
      setResult(sum);
      notify.success(tx('QuickBooks lists imported'));
    } catch (e) {
      setFailed(apiMessage(e, tx('The import stopped')));
    }
    try {
      await runCheck(decisions);
    } catch {
      setChecks(null);
    }
    for (const key of ['quickbooks-runs', 'accounts', 'partners', 'customers', 'suppliers', 'products']) void qc.invalidateQueries({ queryKey: [key] });
    setConfirmed(false);
    setBusy(null);
  };

  const others = files.flatMap((f) => Object.entries(f.parsed.other)).reduce<Record<string, number>>((all, [k, n]) => ({ ...all, [k]: (all[k] ?? 0) + n }), {});
  const transactions = files.reduce((n, f) => n + f.parsed.transactions, 0);
  const locked = busy !== null;

  return (
    <div className="space-y-4 p-4">
      <div>
        <h1 className="text-xl font-semibold">{tx('Import from QuickBooks')}</h1>
        <p className="max-w-3xl text-sm text-muted-foreground">
          {tx('Bring the accounts, customers, suppliers and items of a QuickBooks Desktop company into this one. Nothing is saved until you import, and importing the same list again creates nothing twice.')}
        </p>
      </div>

      <Card>
        <CardContent className="space-y-3 p-4">
          <h2 className="text-sm font-semibold">{tx('1. Choose the files')}</h2>
          <ol className="list-decimal space-y-1 ps-5 text-sm text-muted-foreground">
            <li>{tx('In QuickBooks Desktop open File → Utilities → Export → Lists to IIF Files.')}</li>
            <li>{tx('Tick Chart of Accounts, Customer List, Vendor List and Item List, and save the file.')}</li>
            <li>{tx('Choose the .iif file here. Several files are possible.')}</li>
          </ol>
          <label className="flex cursor-pointer flex-col items-center gap-1 rounded-md border border-dashed p-6 text-center text-sm hover:bg-muted/50 focus-within:ring-2 focus-within:ring-ring"
            onDragOver={(e) => e.preventDefault()}
            onDrop={(e) => { e.preventDefault(); if (!locked) void onFiles([...e.dataTransfer.files]); }}>
            <FileUp className="h-5 w-5 text-muted-foreground" />
            <span className="font-medium">{tx('Choose files, or drop them here')}</span>
            <span className="text-xs text-muted-foreground">.iif</span>
            <input type="file" accept=".iif,.IIF,.txt" multiple className="sr-only" disabled={locked} aria-label={tx('QuickBooks list files')}
              onChange={(e) => { const picked = [...(e.target.files ?? [])]; e.target.value = ''; void onFiles(picked); }} />
          </label>
          {fileErrors.map((e) => <p key={e} role="alert" className="text-sm text-destructive">{e}</p>)}
          {files.length > 0 && (
            <>
              <ul className="space-y-1 text-sm">
                {files.map((f) => (
                  <li key={f.name} className="flex items-center gap-2">
                    <span className="font-medium">{f.name}</span>
                    <Button variant="ghost" size="sm" className="h-7 px-2" disabled={locked} aria-label={`${tx('Remove')} ${f.name}`}
                      onClick={() => startAgain(files.filter((x) => x !== f))}><X className="h-4 w-4" /></Button>
                  </li>
                ))}
              </ul>
              <div className="flex flex-wrap gap-2">
                {QB_KINDS.map((k) => <Badge key={k} variant="outline">{lists[k].length} {KIND_LABEL[k]}</Badge>)}
              </div>
              {kinds.filter((k) => !allowed(k)).map((k) => (
                <p key={k} className="text-sm text-amber-700">{KIND_LABEL[k]}: {tx('you do not have the permission to create these, so they are left out')}</p>
              ))}
              {Object.keys(others).length > 0 && (
                <p className="text-xs text-muted-foreground">{tx('Not imported from this file:')} {Object.entries(others).map(([k, n]) => `${k} (${n})`).join(', ')}</p>
              )}
              {transactions > 0 && <p className="text-sm text-amber-700">{transactions} {tx('transactions in the file are not imported here')}</p>}
              {kinds.length === 0
                ? <p className="text-sm text-destructive">{tx('The files hold no accounts, customers, suppliers or items')}</p>
                : !checks && (
                  <Button onClick={() => void check()} disabled={locked || !kinds.some(allowed)}>
                    {busy === 'checking' && <Loader2 className="me-1.5 h-4 w-4 animate-spin" />}{busy === 'checking' ? tx('Checking…') : tx('Check the lists')}
                  </Button>
                )}
            </>
          )}
          <p className="text-xs text-muted-foreground">
            {tx('Balances, unpaid invoices and bills, stock quantities and old transactions are not part of these files. Tax numbers and bank account numbers are not taken over.')}
          </p>
        </CardContent>
      </Card>

      {checks && (
        <Card>
          <CardContent className="space-y-3 p-4">
            <h2 className="text-sm font-semibold">{tx('2. Decide what happens to each row')}</h2>
            <Tabs value={tab} onValueChange={(v) => setTab(v as QbKind)}>
              <TabsList className="h-auto flex-wrap justify-start">
                {QB_KINDS.filter((k) => checks[k]).map((k) => (
                  <TabsTrigger key={k} value={k}>
                    {KIND_LABEL[k]} ({checks[k]!.rows.length})
                    {questions[k].size > 0 && <Badge variant="outline" className="ms-1.5 bg-red-100 text-red-800">{questions[k].size}</Badge>}
                  </TabsTrigger>
                ))}
              </TabsList>
              {QB_KINDS.filter((k) => checks[k]).map((k) => (
                <TabsContent key={k} value={k}>
                  <QuickbooksListTable kind={k} source={sources[k]} check={checks[k]!} decisions={decisions[k] ?? {}} questions={questions[k]} disabled={locked}
                    onDecide={(name, d) => { setConfirmed(false); setDecisions((all) => ({ ...all, [k]: { ...all[k], [name]: d } })); }} />
                </TabsContent>
              ))}
            </Tabs>
          </CardContent>
        </Card>
      )}

      {checks && (
        <Card>
          <CardContent className="space-y-3 p-4">
            <h2 className="text-sm font-semibold">{tx('3. Import')}</h2>
            <div className="overflow-x-auto">
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('List')}</TableHead><TableHead className="text-end">{tx('Create new')}</TableHead><TableHead className="text-end">{tx('Use existing')}</TableHead>
                    <TableHead className="text-end">{tx('Not imported')}</TableHead><TableHead className="text-end">{tx('Already imported')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {QB_KINDS.filter((k) => checks[k]).map((k) => (
                    <TableRow key={k}>
                      <TableCell>{KIND_LABEL[k]}</TableCell><TableCell className="text-end">{tallies[k].create}</TableCell><TableCell className="text-end">{tallies[k].match}</TableCell>
                      <TableCell className="text-end">{tallies[k].skip}</TableCell><TableCell className="text-end">{tallies[k].done}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
            {failed && (
              <div role="alert" className="rounded-md border border-destructive/40 p-3 text-sm">
                <p className="font-medium text-destructive">{failed}</p>
                <p className="text-muted-foreground">{tx('What was imported before this stays. Correct the row and import again: it goes on where it stopped.')}</p>
              </div>
            )}
            {result && (
              <p role="status" className="flex items-center gap-1.5 text-sm text-emerald-700">
                <CheckCircle2 className="h-4 w-4" />{result.created} {tx('created')}, {result.matched} {tx('matched to existing records')}
              </p>
            )}
            {busy === 'importing' && (
              <div className="space-y-1">
                <div className="h-2 overflow-hidden rounded bg-muted" role="progressbar" aria-label={tx('Import')} aria-valuemin={0} aria-valuemax={progress.total} aria-valuenow={progress.done}>
                  <div className="h-full bg-primary" style={{ width: `${progress.total ? (progress.done / progress.total) * 100 : 0}%` }} />
                </div>
                <p className="text-sm text-muted-foreground">{progress.done} / {progress.total}. {tx('Keep this page open.')}</p>
              </div>
            )}
            {open > 0 && <p className="text-sm text-destructive">{open} {tx('rows need a decision first')}</p>}
            {toWrite > 0 && (
              <label className="flex items-start gap-2 text-sm">
                <input type="checkbox" className="mt-0.5 h-4 w-4" checked={confirmed} disabled={locked} onChange={(e) => setConfirmed(e.target.checked)} />
                <span>{tx('I have checked which accounts and names are matched to existing ones')}</span>
              </label>
            )}
            {toWrite > 0
              ? <Button disabled={locked || open > 0 || !confirmed} onClick={() => void importAll()}>{busy === 'importing' ? tx('Importing…') : `${tx('Import')} (${toWrite})`}</Button>
              : <p className="text-sm text-muted-foreground">{tx('There is nothing left to import from these files.')}</p>}
          </CardContent>
        </Card>
      )}

      <Card>
        <CardContent className="p-4">
          <h2 className="mb-2 text-sm font-semibold">{tx('Earlier imports')}</h2>
          {runs.isPending ? <p className="text-sm text-muted-foreground">{tx('Loading…')}</p>
            : runs.isError ? <p className="text-sm text-destructive">{tx('Could not load the imports')}</p>
            : runs.data.length === 0 ? <p className="text-sm text-muted-foreground">{tx('No imports yet.')}</p>
            : (
              <div className="overflow-x-auto">
                <Table>
                  <TableHeader>
                    <TableRow>
                      <TableHead>{tx('Date')}</TableHead><TableHead>{tx('File')}</TableHead><TableHead>{tx('User')}</TableHead>
                      {QB_KINDS.map((k) => <TableHead key={k} className="text-end">{KIND_LABEL[k]}</TableHead>)}
                      <TableHead className="text-end">{tx('Of these new')}</TableHead>
                    </TableRow>
                  </TableHeader>
                  <TableBody>
                    {runs.data.map((r) => (
                      <TableRow key={r.id}>
                        <TableCell className="whitespace-nowrap">{dateTime(r.createdAt)}</TableCell><TableCell>{r.fileNames}</TableCell><TableCell>{r.createdBy ?? '—'}</TableCell>
                        <TableCell className="text-end">{r.accounts}</TableCell><TableCell className="text-end">{r.customers}</TableCell>
                        <TableCell className="text-end">{r.vendors}</TableCell><TableCell className="text-end">{r.items}</TableCell>
                        <TableCell className="text-end">{r.created}</TableCell>
                      </TableRow>
                    ))}
                  </TableBody>
                </Table>
              </div>
            )}
        </CardContent>
      </Card>
    </div>
  );
}
