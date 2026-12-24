import { useState } from 'react';
import { Link } from 'react-router';
import { AllocateLineDialog, BankRulesPanel } from './bank-rules-panel';
import { Landmark, Lock, LockOpen, Upload, Wand2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import { DataTable, type Column } from '@/components/data-table';
import {
  DataTablePagination,
  FilterSelect,
  ListCard,
  ListPageHeader,
  ListToolbar,
  SearchInput,
  useListState,
} from '@/components/list';
import { useCashAccounts, useCurrencyDecimalsOf } from '@/features/accounting/api';
import {
  useAutoMatch,
  useBankReconciliationSummary,
  useExcludeLine,
  useLedgerCandidates,
  useLedgerItems,
  useLockStatement,
  useMatchLine,
  usePaymentCandidates,
  useReconciliationRuns,
  useReconciliationStatement,
  useReopenStatement,
  useStatementLocks,
  useStatementLines,
  useUnmatchLine,
  type StatementLineRow,
  type StatementLock,
} from '@/features/accounting/bank-reconciliation';
import { date, dateTime, money } from '@/lib/format';
import { apiMessage, notify } from '@/lib/notify';
import { localDay } from '@/lib/dates';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { useAuthStore } from '@/stores/auth.store';
import { tx } from '@/lib/i18n/tx';

const STATUS_VARIANT: Record<StatementLineRow['status'], 'default' | 'secondary' | 'outline'> = {
  matched: 'default',
  unmatched: 'secondary',
  excluded: 'outline',
  partial: 'secondary',
};

function Tile({ label, value, hint }: { label: string; value: string; hint?: string }) {
  return (
    <Card>
      <CardHeader className="pb-2">
        <CardDescription>{label}</CardDescription>
        <CardTitle className="text-xl">{value}</CardTitle>
      </CardHeader>
      <CardContent className="text-xs text-muted-foreground">{hint ?? ' '}</CardContent>
    </Card>
  );
}

/** The day of a statement: a calendar day sent as its last second, so no clock may move it to the next one. */
const statementDay = (at: string) => date(at.slice(0, 10));

const MIN_OPEN_LINES_NOTE = 10;

/**
 * Statement sign-off: the bank's closing balance on a date, proved against the
 * ledger (outstanding book items, unrecorded statement lines), then locked. Lock
 * is offered only when the server reports a zero difference.
 */
function StatementSignOff({
  bankAccountId,
  canUpdate,
  decimals,
}: {
  bankAccountId: string;
  canUpdate: boolean;
  decimals: number;
}) {
  const [asOf, setAsOf] = useState(localDay());
  const [closing, setClosing] = useState('');
  const [notes, setNotes] = useState('');
  // Ledger lines the person states are on their way; they belong to one statement date only.
  const [inTransit, setInTransit] = useState<string[]>([]);
  const [acceptOpen, setAcceptOpen] = useState(false);
  const debouncedClosing = useDebouncedValue(closing, 400);
  const statement = useReconciliationStatement({ bankAccountId, asOf, closingBalance: debouncedClosing, inTransitLineIds: inTransit });
  // Lock only what is on screen: the proof must be for the closing balance as typed.
  const proofCurrent = debouncedClosing === closing && !statement.isFetching;
  const lock = useLockStatement();
  const s = statement.data;
  const items = useLedgerItems(bankAccountId, asOf, inTransit.length > 0 || (!!s && !s.reconciled));

  const openLines = s?.openStatementLines ?? 0;
  // The figures can prove while a bank charge is still missing from the books: accepting that needs a reason.
  const openAccepted = openLines === 0 || (acceptOpen && notes.trim().length >= MIN_OPEN_LINES_NOTE);
  const canLock = !!s?.reconciled && proofCurrent && openAccepted;

  const submitLock = async () => {
    if (!canLock) return;
    if (!confirm(tx('Lock this reconciliation through {{date}}? Statement lines on or before it are frozen.', { date: asOf }))) return;
    try {
      await lock.mutateAsync({ bankAccountId, asOf, closingBalance: Number(closing), notes: notes || undefined, inTransitLineIds: inTransit, acceptOpenLines: openLines > 0 || undefined });
      notify.success(tx('Reconciliation locked through {{date}}', { date: asOf }));
      setNotes('');
      setAcceptOpen(false);
      setInTransit([]);
    } catch (error) {
      const status = (error as { response?: { status?: number } })?.response?.status;
      // 403 / 5xx are already toasted by the HTTP client.
      if (status !== 403 && !(status && status >= 500)) {
        notify.error(apiMessage(error, tx('Could not lock the reconciliation')));
      }
    }
  };

  return (
    <Card>
      <CardHeader className="pb-2">
        <CardTitle className="text-base">{tx('Statement sign-off')}</CardTitle>
        <CardDescription>
          {tx('Enter the closing balance from the bank statement. It must equal the ledger once outstanding items are accounted for.')}
          {s?.lockedThrough && <> {tx('Locked through {{date}}.', { date: statementDay(s.lockedThrough) })}</>}
        </CardDescription>
      </CardHeader>
      <CardContent className="space-y-3">
        <div className="flex flex-wrap items-end gap-3">
          <div className="space-y-1">
            <Label>{tx('Statement date')}</Label>
            <Input type="date" className="h-9" max={localDay()} value={asOf} onChange={(e) => { setAsOf(e.target.value); setInTransit([]); setAcceptOpen(false); }} />
          </div>
          <div className="space-y-1">
            <Label>{tx('Closing balance')}</Label>
            <Input type="number" step="any" className="h-9 w-40" value={closing} onChange={(e) => setClosing(e.target.value)} />
          </div>
          {canUpdate && (
            <div className="min-w-[220px] flex-1 space-y-1">
              <Label>{tx('Note')}</Label>
              <Input className="h-9" value={notes} onChange={(e) => setNotes(e.target.value)} />
            </div>
          )}
          {canUpdate && (
            <Button onClick={() => void submitLock()} disabled={!canLock || lock.isPending}>
              <Lock className="mr-2 h-4 w-4" />{lock.isPending ? tx('Locking…') : tx('Lock')}
            </Button>
          )}
        </div>
        {statement.isError && (
          <p className="text-sm text-destructive">{apiMessage(statement.error, tx('Could not compute the statement'))}</p>
        )}
        {s && (
          <div className="grid gap-2 text-sm sm:grid-cols-2 lg:grid-cols-3">
            <div className="flex justify-between rounded border px-3 py-2">
              <span className="text-muted-foreground">{tx('Statement closing balance')}</span>
              <span className="font-medium">{money(s.closingBalance, undefined, decimals)}</span>
            </div>
            <div className="flex justify-between rounded border px-3 py-2">
              <span className="text-muted-foreground">{tx('+ Outstanding book items')}</span>
              <span className="font-medium">{money(s.outstandingBook, undefined, decimals)}</span>
            </div>
            <div className="flex justify-between rounded border px-3 py-2">
              <span className="text-muted-foreground">{tx('Ledger balance')}</span>
              <span className="font-medium">{money(s.ledgerBalance, undefined, decimals)}</span>
            </div>
            <div className="flex justify-between rounded border px-3 py-2">
              <span className="text-muted-foreground">{tx('+ Unrecorded statement lines')}</span>
              <span className="font-medium">{money(s.unrecordedStatement, undefined, decimals)}</span>
            </div>
            <div className={`flex justify-between rounded border px-3 py-2 ${s.reconciled ? 'border-emerald-300 bg-emerald-50' : 'border-amber-300 bg-amber-50'}`}>
              <span className="font-medium">{tx('Difference')}</span>
              <span className="font-semibold">{money(s.difference, undefined, decimals)}</span>
            </div>
            <div className="flex items-center rounded border px-3 py-2">
              <Badge variant={s.reconciled && openLines === 0 ? 'default' : 'secondary'}>
                {!s.reconciled ? tx('Not reconciled') : openLines > 0 ? tx('Balanced, with open lines') : tx('Reconciled')}
              </Badge>
            </div>
          </div>
        )}
        {s?.reconciled && openLines > 0 && (
          <div className="space-y-2 rounded border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-950">
            <p>
              {tx('Statement lines not matched to the books: {{n}}. Record missing charges and match every line before you lock: after the lock, nothing can be booked on or before this date.', { n: openLines })}
            </p>
            {canUpdate && (
              <label className="flex cursor-pointer items-start gap-2">
                <input type="checkbox" className="mt-0.5 h-4 w-4 shrink-0" checked={acceptOpen} onChange={(e) => setAcceptOpen(e.target.checked)} />
                <span>{tx('Lock anyway. I explain in the note why these lines stay open (at least 10 characters).')}</span>
              </label>
            )}
          </div>
        )}
        {(items.data?.data.length ?? 0) > 0 && (
          <fieldset className="space-y-1">
            <legend className="text-sm font-medium">{tx('Ledger entries the statement does not show yet')}</legend>
            <p className="text-xs text-muted-foreground">
              {tx('Tick a transfer or expense that was on its way to the bank on this date. Match the others to a statement line.')}
            </p>
            <div className="max-h-64 divide-y overflow-y-auto rounded border">
              {items.data?.data.map((i) => (
                <label key={i.id} className="flex cursor-pointer items-center gap-3 px-3 py-2 text-sm hover:bg-muted/40">
                  <input
                    type="checkbox"
                    className="h-4 w-4 shrink-0"
                    checked={inTransit.includes(i.id)}
                    onChange={(e) => setInTransit((cur) => (e.target.checked ? [...cur, i.id] : cur.filter((x) => x !== i.id)))}
                  />
                  <span className="min-w-0 flex-1 truncate">
                    {date(i.postingDate)} · {i.entryNumber}{i.description ? ` · ${i.description}` : ''}
                  </span>
                  <span className="whitespace-nowrap tabular-nums">{money(i.amount, undefined, decimals)}</span>
                </label>
              ))}
            </div>
            {items.data?.truncated && (
              <p className="text-xs text-muted-foreground">{tx('Only the newest 200 entries are listed.')}</p>
            )}
          </fieldset>
        )}
      </CardContent>
    </Card>
  );
}

const MIN_REOPEN_REASON = 10;

/** Reopening is recorded with its reason; the lock itself stays in the history. */
function ReopenDialog({ lock, onClose }: { lock: StatementLock; onClose: () => void }) {
  const [reason, setReason] = useState('');
  const reopen = useReopenStatement();
  const ready = reason.trim().length >= MIN_REOPEN_REASON;

  const submit = async () => {
    if (!ready || reopen.isPending) return;
    try {
      const r = await reopen.mutateAsync({ id: lock.id, reason: reason.trim() });
      notify.success(
        r.lockedThrough
          ? tx('Reconciliation reopened. The account is now locked through {{date}}.', { date: statementDay(r.lockedThrough) })
          : tx('Reconciliation reopened. No earlier lock is in force.'),
      );
      onClose();
    } catch (error) {
      const status = (error as { response?: { status?: number } })?.response?.status;
      // 403 / 5xx are already toasted by the HTTP client.
      if (status !== 403 && !(status && status >= 500)) {
        notify.error(apiMessage(error, tx('Could not reopen the reconciliation')));
      }
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{tx('Reopen the reconciliation of {{date}}', { date: statementDay(lock.statementDate) })}</DialogTitle>
          <DialogDescription>
            {tx('Entries and statement lines after the previous lock can be corrected again. The original lock, your name and the reason stay on record. Lock the account again when the correction is done.')}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-1">
          <Label htmlFor="reopen-reason">{tx('Reason')}</Label>
          <Textarea id="reopen-reason" rows={3} maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} />
          <p className="text-xs text-muted-foreground">{tx('Say what is wrong and what will be corrected (at least 10 characters).')}</p>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button onClick={() => void submit()} disabled={!ready || reopen.isPending}>
            {reopen.isPending ? tx('Reopening…') : tx('Reopen')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** Every lock of the account, reopened ones included; only the latest can be reopened. */
function LockHistory({ bankAccountId, canReopen, decimals }: { bankAccountId: string; canReopen: boolean; decimals: number }) {
  const locks = useStatementLocks(bankAccountId);
  const [reopening, setReopening] = useState<StatementLock | null>(null);
  if (locks.isError) {
    return <p className="text-sm text-destructive">{tx('Could not load the locked reconciliations.')}</p>;
  }
  if (!locks.data?.length) return null;
  return (
    <Card>
      <CardHeader className="pb-2">
        <CardTitle className="text-base">{tx('Locked reconciliations')}</CardTitle>
        <CardDescription>{tx('Only the latest lock can be reopened. Reopened locks stay listed.')}</CardDescription>
      </CardHeader>
      <CardContent>
        <ul className="max-h-80 divide-y overflow-y-auto rounded border text-sm">
          {locks.data.map((l) => (
            <li key={l.id} className="flex flex-wrap items-start gap-x-4 gap-y-1 px-3 py-2">
              <div className="min-w-0 flex-1 basis-56">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="font-medium">{statementDay(l.statementDate)}</span>
                  <Badge variant={l.reopenedAt ? 'outline' : 'default'}>{l.reopenedAt ? tx('Reopened') : tx('Locked')}</Badge>
                </div>
                <p className="text-xs text-muted-foreground">
                  {tx('Locked by {{name}} on {{date}}', { name: l.lockedByName ?? '—', date: dateTime(l.lockedAt) })}
                </p>
                {l.reopenedAt && (
                  <p className="break-words text-xs text-muted-foreground">
                    {tx('Reopened by {{name}} on {{date}}', { name: l.reopenedByName ?? '—', date: dateTime(l.reopenedAt) })}: {l.reopenReason}
                  </p>
                )}
              </div>
              <span className="whitespace-nowrap tabular-nums">{money(l.closingBalance, undefined, decimals)}</span>
              {canReopen && l.latest && (
                <Button variant="outline" size="sm" onClick={() => setReopening(l)}>
                  <LockOpen className="mr-2 h-4 w-4" />{tx('Reopen')}
                </Button>
              )}
            </li>
          ))}
        </ul>
      </CardContent>
      {reopening && <ReopenDialog lock={reopening} onClose={() => setReopening(null)} />}
    </Card>
  );
}

/** Match imported bank statement lines to posted payments; lines with no payment are excluded with a reason. */
export function BankReconciliationPage() {
  const list = useListState({ account: '', status: '' });
  const accountId = list.filters.account;
  const has = useAuthStore((s) => s.hasPermission);
  const org = useAuthStore((s) => s.organization);
  const canUpdate = has(PERMISSIONS.bankAccount.update);

  const { data: accounts = [] } = useCashAccounts();
  const account = accounts.find((a) => a.id === accountId);
  // Amounts on this page are in the bank account's own currency (review R9), so they take that currency's decimals.
  const decimals = useCurrencyDecimalsOf(account?.currencyCode ?? account?.baseCurrency ?? org?.currencyCode);
  const summary = useBankReconciliationSummary(accountId);
  const runs = useReconciliationRuns(accountId);
  const lines = useStatementLines({
    bankAccountId: accountId,
    status: list.filters.status || undefined,
    search: list.search || undefined,
    page: list.page,
    pageSize: list.pageSize,
  });

  const autoMatch = useAutoMatch();
  const matchLine = useMatchLine();
  const excludeLine = useExcludeLine();
  const unmatchLine = useUnmatchLine();

  const [tolerance, setTolerance] = useState('3');
  const [matching, setMatching] = useState<StatementLineRow | null>(null);
  const [excluding, setExcluding] = useState<StatementLineRow | null>(null);
  const [excludeNote, setExcludeNote] = useState('');
  const [allocating, setAllocating] = useState<StatementLineRow | null>(null);
  const candidates = usePaymentCandidates(matching?.id);
  const ledgerCandidates = useLedgerCandidates(matching?.id);

  const runAutoMatch = async () => {
    try {
      const result = await autoMatch.mutateAsync({
        bankAccountId: accountId,
        dateToleranceDays: Number(tolerance) || 0,
      });
      notify.success(tx('{{matched}} matched, {{unmatched}} left', {
        matched: result.matched,
        unmatched: result.unmatched,
      }));
    } catch (error) {
      notify.error(apiMessage(error, tx('Could not run the match')));
    }
  };

  const pickMatch = async (target: { paymentId?: string; journalLineId?: string }) => {
    if (!matching) return;
    try {
      await matchLine.mutateAsync({ lineId: matching.id, ...target });
      setMatching(null);
    } catch (error) {
      notify.error(apiMessage(error, tx('Could not match this line')));
    }
  };

  const submitExclude = async () => {
    if (!excluding) return;
    try {
      await excludeLine.mutateAsync({ lineId: excluding.id, note: excludeNote });
      setExcluding(null);
      setExcludeNote('');
    } catch (error) {
      notify.error(apiMessage(error, tx('Could not exclude this line')));
    }
  };

  const undo = async (lineId: string) => {
    try {
      await unmatchLine.mutateAsync(lineId);
    } catch (error) {
      notify.error(apiMessage(error, tx('Could not undo this line')));
    }
  };

  const columns: Column<StatementLineRow>[] = [
    { key: 'postedAt', header: tx('Date'), render: (l) => date(l.postedAt) },
    { key: 'externalRef', header: tx('Reference'), render: (l) => l.externalRef ?? '-' },
    { key: 'description', header: tx('Description') },
    { key: 'amount', header: tx('Amount'), className: 'text-right', render: (l) => money(l.amount, undefined, decimals) },
    {
      key: 'status',
      header: tx('Status'),
      render: (l) => (
        <div className="space-y-0.5">
          <Badge variant={STATUS_VARIANT[l.status]}>
            {l.status === 'matched' ? tx('Matched') : l.status === 'excluded' ? tx('Excluded') : l.status === 'partial' ? tx('Partly matched') : tx('Unmatched')}
          </Badge>
          {(l.matchedPaymentNumber || l.matchedEntryNumber || l.note) && (
            <p className="text-xs text-muted-foreground">{l.matchedPaymentNumber ?? l.matchedEntryNumber ?? l.note}</p>
          )}
        </div>
      ),
    },
    {
      key: 'actions',
      header: '',
      render: (l) => {
        if (!canUpdate) return null;
        if (l.status === 'partial') {
          return (
            <div className="flex gap-1">
              <Button variant="ghost" size="sm" onClick={() => setAllocating(l)}>{tx('Allocate rest')}</Button>
              <Button variant="ghost" size="sm" onClick={() => void undo(l.id)} disabled={unmatchLine.isPending}>{tx('Undo')}</Button>
            </div>
          );
        }
        if (l.status !== 'unmatched') {
          return (
            <Button variant="ghost" size="sm" onClick={() => void undo(l.id)} disabled={unmatchLine.isPending}>
              {tx('Undo')}
            </Button>
          );
        }
        return (
          <div className="flex gap-1">
            <Button variant="ghost" size="sm" onClick={() => setMatching(l)}>{tx('Match')}</Button>
            <Button variant="ghost" size="sm" onClick={() => setAllocating(l)}>{tx('Split')}</Button>
            <Button variant="ghost" size="sm" onClick={() => setExcluding(l)}>{tx('Exclude')}</Button>
          </div>
        );
      },
    },
  ];

  return (
    <div className="space-y-4">
      <ListPageHeader
        title={tx('Bank Reconciliation')}
        description={tx('Import a bank statement and match each line to a posted payment or ledger entry.')}
        icon={Landmark}
        actions={
          canUpdate && accountId ? (
            <>
              <Button variant="outline" asChild>
                <Link to={`/accounts/bank-import?account=${accountId}`}>
                  <Upload className="mr-2 h-4 w-4" />{tx('Import statement')}
                </Link>
              </Button>
              <Input
                type="number"
                min="0"
                aria-label={tx('Date tolerance in days')}
                title={tx('Date tolerance in days')}
                className="h-9 w-20"
                value={tolerance}
                onChange={(e) => setTolerance(e.target.value)}
              />
              <Button onClick={() => void runAutoMatch()} disabled={autoMatch.isPending}>
                <Wand2 className="mr-2 h-4 w-4" />{tx('Auto-match')}
              </Button>
            </>
          ) : undefined
        }
      />

      <ListToolbar>
        <FilterSelect
          value={accountId}
          onChange={(v) => list.setFilter('account', v)}
          allLabel={tx('Select account')}
          options={accounts.map((a) => ({ value: a.id, label: `${a.code} ${a.name}` }))}
          className="w-[260px]"
        />
        <FilterSelect
          value={list.filters.status}
          onChange={(v) => list.setFilter('status', v)}
          allLabel={tx('All statuses')}
          options={[
            { value: 'unmatched', label: tx('Unmatched') },
            { value: 'matched', label: tx('Matched') },
            { value: 'partial', label: tx('Partly matched') },
            { value: 'excluded', label: tx('Excluded') },
          ]}
        />
        <SearchInput
          value={list.searchInput}
          onChange={list.setSearchInput}
          placeholder={tx('Search by number or reference...')}
        />
      </ListToolbar>

      {!accountId ? (
        <Card>
          <CardContent className="p-8 text-center text-sm text-muted-foreground">
            {tx('Choose a bank account to start.')}
          </CardContent>
        </Card>
      ) : (
        <>
          <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
            <Tile label={tx('Book balance')} value={money(summary.data?.bookBalance, undefined, decimals)} />
            <Tile label={tx('Statement total')} value={money(summary.data?.statementTotal, undefined, decimals)} />
            <Tile
              label={tx('Unmatched lines')}
              value={money(summary.data?.unmatchedTotal, undefined, decimals)}
              hint={tx('{{count}} line(s)', { count: summary.data?.unmatchedCount ?? 0 })}
            />
            <Tile
              label={tx('Payments not on a statement')}
              value={`${money(summary.data?.outstandingInbound, undefined, decimals)} / ${money(summary.data?.outstandingOutbound, undefined, decimals)}`}
              hint={tx('{{count}} payment(s), in / out', { count: summary.data?.outstandingPayments ?? 0 })}
            />
          </div>

          <StatementSignOff
            bankAccountId={accountId}
            canUpdate={has(PERMISSIONS.bankReconciliation.approve)}
            decimals={decimals}
          />

          <LockHistory
            key={accountId}
            bankAccountId={accountId}
            canReopen={has(PERMISSIONS.bankReconciliation.reopen)}
            decimals={decimals}
          />

          {lines.isError && <p className="text-sm text-destructive">{tx('Could not load the statement lines.')}</p>}

          <ListCard>
            <DataTable
              columns={columns}
              data={lines.data?.data ?? []}
              loading={lines.isLoading}
              getRowId={(l) => l.id}
              emptyMessage={tx('No statement lines. Import a statement to begin.')}
            />
            {lines.data?.meta && (
              <DataTablePagination
                page={lines.data.meta.page}
                pageSize={lines.data.meta.pageSize}
                total={lines.data.meta.total}
                totalPages={lines.data.meta.totalPages}
                onPageChange={list.setPage}
                onPageSizeChange={list.setPageSize}
                noun={tx('line')}
              />
            )}
          </ListCard>

          <BankRulesPanel bankAccountId={accountId} canUpdate={canUpdate} />

          {(runs.data?.length ?? 0) > 0 && (
            <Card>
              <CardHeader>
                <CardTitle className="text-base">{tx('Recent matching runs')}</CardTitle>
              </CardHeader>
              <CardContent className="space-y-1 text-sm">
                {runs.data?.map((r) => (
                  <div key={r.id} className="flex justify-between">
                    <span>{dateTime(r.startedAt)}</span>
                    <span className="text-muted-foreground">
                      {tx('{{matched}} matched, {{unmatched}} left', { matched: r.matched, unmatched: r.unmatched })}
                    </span>
                  </div>
                ))}
              </CardContent>
            </Card>
          )}
        </>
      )}

      <AllocateLineDialog line={allocating} onClose={() => setAllocating(null)} decimals={decimals} />

      <Dialog open={!!matching} onOpenChange={(open) => !open && setMatching(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{tx('Match line')}</DialogTitle>
            <DialogDescription>
              {matching ? `${date(matching.postedAt)} · ${matching.description} · ${money(matching.amount, undefined, decimals)}` : ''}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-2">
            {(candidates.isLoading || ledgerCandidates.isLoading) && <p className="text-sm text-muted-foreground">{tx('Loading...')}</p>}
            {candidates.data?.length === 0 && ledgerCandidates.data?.length === 0 && (
              <p className="text-sm text-muted-foreground">{tx('No unmatched payment or ledger entry of this amount on this account.')}</p>
            )}
            {candidates.data?.map((c) => (
              <div key={c.id} className="flex items-center justify-between gap-3 rounded-md border p-2 text-sm">
                <div>
                  <p className="font-medium">{c.paymentNumber}</p>
                  <p className="text-xs text-muted-foreground">
                    {date(c.paymentDate)} · {c.partnerName ?? '-'}{c.reference ? ` · ${c.reference}` : ''}
                  </p>
                </div>
                <Button size="sm" onClick={() => void pickMatch({ paymentId: c.id })} disabled={matchLine.isPending}>
                  {tx('Match')}
                </Button>
              </div>
            ))}
            {ledgerCandidates.data?.map((c) => (
              <div key={c.id} className="flex items-center justify-between gap-3 rounded-md border p-2 text-sm">
                <div className="min-w-0">
                  <p className="font-medium">{c.entryNumber}</p>
                  <p className="truncate text-xs text-muted-foreground">
                    {date(c.postingDate)} · {tx('Ledger entry')}{c.description ? ` · ${c.description}` : ''}
                  </p>
                </div>
                <Button size="sm" onClick={() => void pickMatch({ journalLineId: c.id })} disabled={matchLine.isPending}>
                  {tx('Match')}
                </Button>
              </div>
            ))}
          </div>
        </DialogContent>
      </Dialog>

      <Dialog open={!!excluding} onOpenChange={(open) => !open && setExcluding(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{tx('Exclude line')}</DialogTitle>
            <DialogDescription>
              {tx('Use this only for a line that must never reach the books, such as a bank error it corrected itself. Match transfers and charges already in the books instead.')}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-2">
            <Label htmlFor="excludeNote">{tx('Reason')}</Label>
            <Input id="excludeNote" value={excludeNote} onChange={(e) => setExcludeNote(e.target.value)} />
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setExcluding(null)}>{tx('Cancel')}</Button>
            <Button onClick={() => void submitExclude()} disabled={!excludeNote.trim() || excludeLine.isPending}>
              {tx('Exclude')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
