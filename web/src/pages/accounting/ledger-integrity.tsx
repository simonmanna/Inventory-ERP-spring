import { useState } from 'react';
import { Link } from 'react-router';
import { toast } from 'sonner';
import { Play, RefreshCw, ShieldAlert, ShieldCheck } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import {
  useLedgerFindings,
  useLedgerIntegrityReport,
  usePostingKeyConflicts,
  useResolvePostingKeyConflict,
  useRunLedgerIntegrity,
  type LedgerFinding,
  type PostingKeyConflict,
} from '@/features/accounting/api';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

/**
 * Wave C (C3): the nightly ledger integrity check's findings (an unbalanced entry, a broken period, or a sub-ledger
 * that no longer ties to its GL account), a "check now" action, and the posting-key conflicts (I13) to review.
 * An open finding holds the period close.
 */
export function LedgerIntegrityPage() {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const findings = useLedgerFindings();
  const conflicts = usePostingKeyConflicts();
  const run = useRunLedgerIntegrity();
  const [showReport, setShowReport] = useState(false);
  // Wave D (D7): the report of the last recorded run (nightly, or "Check now"), not a scan per page view
  const report = useLedgerIntegrityReport(true);
  const checkedAt = report.data?.checkedAt ?? null;
  const stale = checkedAt !== null && isOlderThan(checkedAt, 36);

  const open = (findings.data ?? []).filter((f) => f.status === 'open');
  const resolved = (findings.data ?? []).filter((f) => f.status === 'resolved');

  const runNow = () =>
    run.mutate(undefined, {
      onSuccess: (r) =>
        toast.success(
          r.ok
            ? tx('Every check passes')
            : tx('Check finished: {{opened}} new, {{resolved}} resolved', {
                opened: r.opened.length,
                resolved: r.resolved.length,
              }),
        ),
      onError: (e) => toast.error(apiErrorMessage(e, tx('The check could not run'))),
    });

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="border-l-4 border-[#3b82f6] pl-4 space-y-1">
          <h1 className="text-3xl font-bold tracking-tight text-gray-900">{tx('Ledger Integrity')}</h1>
          <p className="text-sm text-gray-500">
            {tx(
              'Nightly checks of the general ledger and of every sub-ledger that posts to it. An open finding holds the period close.',
            )}
          </p>
        </div>
        <div className="flex gap-2">
          <Button variant="outline" size="sm" onClick={() => findings.refetch()} className="gap-1.5">
            <RefreshCw className="h-3.5 w-3.5" /> {tx('Refresh')}
          </Button>
          {hasPermission(PERMISSIONS.fiscalPeriod.update) && (
            <Button size="sm" onClick={runNow} disabled={run.isPending} className="gap-1.5">
              <Play className="h-3.5 w-3.5" /> {run.isPending ? tx('Checking…') : tx('Check now')}
            </Button>
          )}
        </div>
      </div>

      <Card>
        <CardHeader className="pb-2">
          <CardTitle className="flex items-center gap-2 text-base">
            {open.length === 0 ? (
              <ShieldCheck className="h-4 w-4 text-green-600" />
            ) : (
              <ShieldAlert className="h-4 w-4 text-red-600" />
            )}
            {open.length === 0 ? tx('No open findings') : tx('{{n}} open finding(s)', { n: open.length })}
          </CardTitle>
        </CardHeader>
        <CardContent>
          {findings.isLoading ? (
            <Skeleton className="h-24 w-full" />
          ) : findings.isError ? (
            <p className="text-sm text-red-600">{apiErrorMessage(findings.error, tx('Could not load the findings'))}</p>
          ) : open.length === 0 ? (
            <p className="text-sm text-gray-500">{tx('The last check found nothing to correct.')}</p>
          ) : (
            <div className="space-y-3">
              {open.map((f) => (
                <FindingCard key={f.id} finding={f} />
              ))}
            </div>
          )}
        </CardContent>
      </Card>

      <ConflictsCard
        conflicts={conflicts.data ?? []}
        loading={conflicts.isLoading}
        canResolve={hasPermission(PERMISSIONS.journalEntry.post)}
      />

      {resolved.length > 0 && (
        <Card>
          <CardHeader className="pb-2">
            <CardTitle className="text-base">{tx('Resolved in the last 30 days')}</CardTitle>
          </CardHeader>
          <CardContent>
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead>{tx('Check')}</TableHead>
                  <TableHead>{tx('First seen')}</TableHead>
                  <TableHead>{tx('Resolved')}</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {resolved.map((f) => (
                  <TableRow key={f.id}>
                    <TableCell className="font-mono text-xs">{f.checkKey}</TableCell>
                    <TableCell>{dateTime(f.firstSeenAt)}</TableCell>
                    <TableCell>{dateTime(f.resolvedAt)}</TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </CardContent>
        </Card>
      )}

      <Card>
        <CardHeader className="flex flex-row items-center justify-between pb-2">
          <div className="space-y-0.5">
            <CardTitle className="text-base">{tx('All checks (last run)')}</CardTitle>
            {!report.isLoading && !report.isError && (
              <p className={stale ? 'text-xs text-amber-700' : 'text-xs text-gray-500'}>
                {checkedAt === null
                  ? tx('The check has not run for this company yet. It runs every night.')
                  : stale
                    ? tx('Last run {{at}}: more than a day ago. The nightly check may not be running.', {
                        at: dateTime(checkedAt),
                      })
                    : tx('Last run {{at}}', { at: dateTime(checkedAt) })}
              </p>
            )}
          </div>
          {!showReport && (
            <Button variant="outline" size="sm" onClick={() => setShowReport(true)}>
              {tx('Show every check')}
            </Button>
          )}
        </CardHeader>
        {showReport && (
          <CardContent>
            {report.isLoading ? (
              <Skeleton className="h-40 w-full" />
            ) : report.isError ? (
              <p className="text-sm text-red-600">{apiErrorMessage(report.error, tx('Could not load the last run'))}</p>
            ) : (
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('Check')}</TableHead>
                    <TableHead>{tx('Result')}</TableHead>
                    <TableHead>{tx('What it checks')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {(report.data?.checks ?? []).map((c) => (
                    <TableRow key={c.key}>
                      <TableCell className="font-mono text-xs">{c.key}</TableCell>
                      <TableCell>
                        {c.skipped ? (
                          <Badge variant="secondary">{tx('Skipped')}</Badge>
                        ) : c.ok ? (
                          <Badge variant="outline" className="border-green-600 text-green-700">
                            {tx('Pass')}
                          </Badge>
                        ) : (
                          <Badge variant="destructive">
                            {c.failures > 0 ? tx('{{n}} failing', { n: c.failures }) : tx('Fail')}
                          </Badge>
                        )}
                      </TableCell>
                      <TableCell className="text-xs text-gray-600">
                        {c.invariant}
                        {c.note ? <span className="block text-gray-400">{c.note}</span> : null}
                      </TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            )}
          </CardContent>
        )}
      </Card>
    </div>
  );
}

/** True when `iso` is more than `hours` hours in the past. */
function isOlderThan(iso: string, hours: number): boolean {
  return Date.now() - new Date(iso).getTime() > hours * 3_600_000;
}

function FindingCard({ finding }: { finding: LedgerFinding }) {
  const sample = finding.sample ?? [];
  const cols = sample.length > 0 ? Object.keys(sample[0]) : [];
  return (
    <div className="rounded-md border border-red-200 bg-red-50/40 p-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="font-mono text-sm font-semibold">{finding.checkKey}</span>
        <span className="text-xs text-gray-500">
          {tx('{{n}} row(s) · first seen {{first}} · last seen {{last}}', {
            n: finding.failures,
            first: dateTime(finding.firstSeenAt),
            last: dateTime(finding.lastSeenAt),
          })}
        </span>
      </div>
      <p className="mt-1 text-sm text-gray-700">{finding.invariant}</p>
      {cols.length > 0 && (
        <div className="mt-2 overflow-x-auto">
          <Table>
            <TableHeader>
              <TableRow>
                {cols.map((c) => (
                  <TableHead key={c} className="text-xs">
                    {c}
                  </TableHead>
                ))}
              </TableRow>
            </TableHeader>
            <TableBody>
              {sample.map((r, i) => (
                <TableRow key={i}>
                  {cols.map((c) => (
                    <TableCell key={c} className="font-mono text-xs">
                      {c === 'journalEntryId' || c === 'entryId' ? (
                        <Link className="text-blue-600 hover:underline" to={`/journal-entries/${String(r[c])}`}>
                          {String(r[c])}
                        </Link>
                      ) : (
                        String(r[c] ?? '')
                      )}
                    </TableCell>
                  ))}
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </div>
  );
}

function ConflictsCard({
  conflicts,
  loading,
  canResolve,
}: {
  conflicts: PostingKeyConflict[];
  loading: boolean;
  canResolve: boolean;
}) {
  return (
    <Card>
      <CardHeader className="pb-2">
        <CardTitle className="text-base">{tx('Posting-key conflicts to review')}</CardTitle>
        <p className="text-xs text-gray-500">
          {tx(
            'A source posted again under a key it had used, with different lines. The second posting was not made: check whether it is missing and post it by hand, then mark the conflict resolved.',
          )}
        </p>
      </CardHeader>
      <CardContent>
        {loading ? (
          <Skeleton className="h-16 w-full" />
        ) : conflicts.length === 0 ? (
          <p className="text-sm text-gray-500">{tx('None open.')}</p>
        ) : (
          <Table>
            <TableHeader>
              <TableRow>
                <TableHead>{tx('Posting key')}</TableHead>
                <TableHead>{tx('Entry kept')}</TableHead>
                <TableHead>{tx('Source')}</TableHead>
                <TableHead>{tx('When')}</TableHead>
                {canResolve && <TableHead>{tx('Resolution')}</TableHead>}
              </TableRow>
            </TableHeader>
            <TableBody>
              {conflicts.map((c) => (
                <ConflictRow key={c.id} conflict={c} canResolve={canResolve} />
              ))}
            </TableBody>
          </Table>
        )}
      </CardContent>
    </Card>
  );
}

function ConflictRow({ conflict, canResolve }: { conflict: PostingKeyConflict; canResolve: boolean }) {
  const [text, setText] = useState('');
  const resolve = useResolvePostingKeyConflict();
  return (
    <TableRow>
      <TableCell className="font-mono text-xs">{conflict.postingKey}</TableCell>
      <TableCell>
        <Link className="text-blue-600 hover:underline" to={`/journal-entries/${conflict.journalEntryId}`}>
          {conflict.entryNumber ?? conflict.journalEntryId}
        </Link>
      </TableCell>
      <TableCell className="text-xs">{[conflict.sourceType, conflict.sourceId].filter(Boolean).join(' · ')}</TableCell>
      <TableCell className="text-xs">{dateTime(conflict.createdAt)}</TableCell>
      {canResolve && (
        <TableCell>
          <div className="flex gap-2">
            <Input
              value={text}
              maxLength={500}
              placeholder={tx('What was done')}
              onChange={(e) => setText(e.target.value)}
              className="h-8 min-w-[200px]"
            />
            <Button
              size="sm"
              disabled={!text.trim() || resolve.isPending}
              onClick={() =>
                resolve.mutate(
                  { id: conflict.id, resolution: text.trim() },
                  {
                    onSuccess: () => toast.success(tx('Conflict resolved')),
                    onError: (e) => toast.error(apiErrorMessage(e, tx('Could not resolve the conflict'))),
                  },
                )
              }
            >
              {tx('Resolve')}
            </Button>
          </div>
        </TableCell>
      )}
    </TableRow>
  );
}
