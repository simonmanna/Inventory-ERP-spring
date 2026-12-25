import { useMemo, useState, type ReactNode } from 'react';
import { Link, useParams } from 'react-router';
import { ArrowLeft, Ban, CheckCircle2, Pencil, RotateCcw, Undo2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { OpeningJournal } from '@/components/accounting/opening-balance-form';
import { useAsk } from '@/components/ask-dialog';
import { ConfirmDialog } from '@/components/confirm-dialog';
import { StatusPill } from '@/components/list';
import { PageLoading } from '@/components/page-loading';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import {
  approveOpeningEntry, cancelOpeningEntry, decideOpeningVat, returnOpeningEntry, reverseOpeningEntry, useOpeningAction, useOpeningEntry,
  useOpeningMigration, useOpeningPreview, type OpeningEntry, type OpeningEntryLine, type OpeningEntryWithHistory, type VatStatus,
} from '@/features/opening-balances/api';
import {
  VAT_ANSWERS, approvalStop, areaText, entryParts, fitsForm, inputOf, mayEnterAll, savedText, statusText, stepText, vatText, whoseOf,
} from '@/features/opening-balances/form';
import { describeApiError } from '@/lib/api-error';
import { localDay } from '@/lib/dates';
import { date, dateTime, money, useOrgCurrency } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { OpeningBalanceDialog } from './opening-balance-dialog';
import { ENTRY_TONE } from './opening-balance-entries';

/** One opening balance entry (ADR-S108): what it brings over, who did what, and what this user can do with it now. */
export function OpeningBalanceEntryPage() {
  const { id } = useParams<{ id: string }>();
  const { data: entry, isLoading, error } = useOpeningEntry(id);
  if (isLoading) return <PageLoading />;
  return (
    <div className="space-y-5">
      <Link to="/opening-balances" className="inline-flex items-center gap-1.5 text-sm text-muted-foreground hover:text-foreground">
        <ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /> {tx('Opening Balances')}
      </Link>
      {entry ? <Entry key={entry.id} entry={entry} /> : (
        <p role="alert" className="rounded-lg border p-6 text-center text-sm text-muted-foreground">{describeApiError(error, tx('This entry could not be opened.'))}</p>
      )}
    </div>
  );
}

function Entry({ entry }: { entry: OpeningEntryWithHistory }) {
  const base = useOrgCurrency();
  const open = entry.status === 'waiting_approval' || entry.status === 'returned';
  return (
    <>
      <div className="flex flex-wrap items-start justify-between gap-4 rounded-xl border bg-card p-5 shadow-sm">
        <div className="min-w-0 space-y-1">
          <h1 className="flex flex-wrap items-center gap-2 text-xl font-semibold">
            {entry.number} <StatusPill tone={ENTRY_TONE[entry.status]}>{statusText(entry.status)}</StatusPill>
          </h1>
          <p className="text-sm text-muted-foreground">{tx('Open in the old books at the start of {{v1}}', { v1: date(entry.cutOffDate) })}</p>
          {entryParts(entry).map((p) => <p key={p.label} className="text-sm">{p.label} <strong className="tabular-nums">{money(p.amount, base)}</strong></p>)}
          {(entry.reference || entry.notes) && <p className="text-sm text-muted-foreground">{[entry.reference, entry.notes].filter(Boolean).join(' · ')}</p>}
        </div>
        <Actions entry={entry} />
      </div>
      <Lines entry={entry} />
      <div className="grid gap-5 lg:grid-cols-2">
        <Trail entry={entry} />
        {open && <Preview entry={entry} />}
      </div>
    </>
  );
}

function Actions({ entry }: { entry: OpeningEntry }) {
  const permissions = useAuthStore((s) => s.permissions);
  const me = useAuthStore((s) => s.user?.id);
  const { data: migration } = useOpeningMigration();
  const may = (p: string) => permissions.includes(p);
  const { ask, dialog } = useAsk();
  // With the entry as it was at that moment. The page reads it again and again; what somebody confirms is what they saw,
  // and when it changed in the meantime, the server says so.
  const [asked, setAsked] = useState<{ what: 'approve' | 'correct' | 'reverse'; entry: OpeningEntry }>();
  const start = (what: 'approve' | 'correct' | 'reverse') => setAsked({ what, entry });
  const close = () => setAsked(undefined);
  const approve = useOpeningAction(approveOpeningEntry);
  const sendBack = useOpeningAction(returnOpeningEntry);
  const cancel = useOpeningAction(cancelOpeningEntry);
  const waiting = entry.status === 'waiting_approval';
  const editable = waiting || entry.status === 'returned';
  // The server decides; this only says beforehand why the button would lead nowhere.
  const stop = waiting && migration ? approvalStop(entry, migration, me, localDay()) : undefined;

  const run = async (work: () => Promise<OpeningEntry>, done: (e: OpeningEntry) => string) => {
    try {
      notify.success(done(await work()));
      close();
    } catch (e) {
      close();
      notify.error(tx('That did not work'), describeApiError(e, tx('Try again.')));
    }
  };
  const withReason = async (title: string, confirmLabel: string, work: (reason: string) => Promise<OpeningEntry>, done: string) => {
    const reason = await ask({ title, label: tx('Reason'), confirmLabel });
    if (reason) await run(() => work(reason), () => done);
  };

  return (
    <div className="space-y-2">
      <div className="flex flex-wrap justify-end gap-2">
        {editable && mayEnterAll(entry.lines, permissions) && (
          <>
            <Button size="sm" variant="outline" disabled={cancel.isPending}
              onClick={() => void withReason(tx('Cancel {{v1}}?', { v1: entry.number }), tx('Cancel the entry'), (reason) => cancel.mutateAsync({ id: entry.id, reason }), tx('{{v1}} is cancelled', { v1: entry.number }))}>
              <Ban className="me-1.5 h-4 w-4" /> {tx('Cancel the entry')}
            </Button>
            {fitsForm(entry) && migration?.status === 'open' && migration.enabled && (
              <Button size="sm" variant="outline" onClick={() => start('correct')}><Pencil className="me-1.5 h-4 w-4" /> {tx('Correct')}</Button>
            )}
          </>
        )}
        {waiting && may(PERMISSIONS.openingBalance.approve) && (
          <>
            <Button size="sm" variant="outline" disabled={sendBack.isPending}
              onClick={() => void withReason(tx('Send {{v1}} back?', { v1: entry.number }), tx('Send back'), (reason) => sendBack.mutateAsync({ id: entry.id, reason }), tx('{{v1}} is sent back', { v1: entry.number }))}>
              <Undo2 className="me-1.5 h-4 w-4" /> {tx('Send back')}
            </Button>
            <Button size="sm" disabled={!!stop || approve.isPending} onClick={() => start('approve')}><CheckCircle2 className="me-1.5 h-4 w-4" /> {tx('Approve and post')}</Button>
          </>
        )}
        {entry.status === 'posted' && may(PERMISSIONS.openingBalance.approve) && may(PERMISSIONS.journalEntry.reverse) && (
          <Button size="sm" variant="outline" onClick={() => start('reverse')}><RotateCcw className="me-1.5 h-4 w-4" /> {tx('Reverse')}</Button>
        )}
      </div>
      {stop && may(PERMISSIONS.openingBalance.approve) && <p className="max-w-sm text-end text-xs text-muted-foreground">{stop}</p>}
      {waiting && entry.approvalStatus === 'pending' && <p className="max-w-sm text-end text-xs text-muted-foreground">{tx('An approval workflow decides about this entry. Your approval counts there.')}</p>}

      <ConfirmDialog
        open={asked?.what === 'approve'}
        title={tx('Approve and post {{v1}}?', { v1: entry.number })}
        description={
          <>
            <p>{tx('The balances are in the books at once. A posted entry cannot be edited, only reversed.')}</p>
            {migration && migration.postedEntries === 0 && <p>{tx('This is the first opening balance: it locks the books before {{v1}}.', { v1: date(entry.cutOffDate) })}</p>}
          </>
        }
        confirmLabel={tx('Approve and post')}
        pendingLabel={tx('Posting…')}
        pending={approve.isPending}
        onConfirm={() => void run(() => approve.mutateAsync(asked?.entry ?? entry), (e) => (e.status === 'posted' ? savedText(e) : tx('Your approval of {{v1}} is recorded. Somebody else has to approve it too.', { v1: e.number })))}
        onOpenChange={(o) => { if (!o) close(); }}
      />
      {asked?.what === 'correct' && migration && (
        <OpeningBalanceDialog migration={migration} correcting={asked.entry} partner={partnerOf(asked.entry.lines[0])} onClose={close} />
      )}
      {asked?.what === 'reverse' && <ReverseDialog entry={asked.entry} onClose={close} />}
      {dialog}
    </div>
  );
}

/** The customer or supplier of a line; none for an account. */
function partnerOf(l: OpeningEntryLine) {
  const whose = whoseOf(l.area);
  return whose === 'account' || !l.partnerId ? undefined : { whose, id: l.partnerId, name: l.partnerName ?? '' };
}

const holderName = (l: OpeningEntryLine) => l.partnerName ?? `${l.accountCode ?? ''} ${l.accountName ?? ''}`.trim();

/** Take a posted entry back, or some of its balances. The ledger keeps both, and the old numbers can be entered again. */
function ReverseDialog({ entry, onClose }: { entry: OpeningEntry; onClose: () => void }) {
  const base = useOrgCurrency();
  const standing = entry.lines.filter((l) => l.status === 'posted');
  const [picked, setPicked] = useState(() => new Set(standing.map((l) => l.id)));
  const [reason, setReason] = useState('');
  const [error, setError] = useState<string>();
  const reverse = useOpeningAction(reverseOpeningEntry);
  const total = standing.filter((l) => picked.has(l.id)).reduce((sum, l) => sum + Number(l.baseAmount), 0);

  const run = async () => {
    setError(undefined);
    try {
      const all = picked.size === standing.length;
      await reverse.mutateAsync({ id: entry.id, reason: reason.trim(), lineIds: all ? undefined : [...picked] });
      notify.success(all ? tx('{{v1}} is reversed', { v1: entry.number }) : tx('The chosen balances of {{v1}} are reversed', { v1: entry.number }));
      onClose();
    } catch (e) {
      setError(describeApiError(e, tx('It could not be reversed.')));
    }
  };

  return (
    <Dialog open onOpenChange={(o) => { if (!o && !reverse.isPending) onClose(); }}>
      <DialogContent className="max-h-[90vh] w-[calc(100vw-1.5rem)] max-w-lg overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{tx('Reverse {{v1}}', { v1: entry.number })}</DialogTitle>
          <DialogDescription>{tx('The balances are taken out again, and both entries stay in the ledger. A balance that was paid or used already cannot be reversed.')}</DialogDescription>
        </DialogHeader>
        {standing.length > 1 && (
          <ul className="max-h-60 divide-y overflow-y-auto rounded-lg border">
            {standing.map((l) => (
              <li key={l.id}>
                <label className="flex items-center gap-3 px-3 py-2 text-sm">
                  <input type="checkbox" className="h-4 w-4 accent-primary" checked={picked.has(l.id)} onChange={(e) => {
                    const next = new Set(picked);
                    if (e.target.checked) next.add(l.id); else next.delete(l.id);
                    setPicked(next);
                  }} />
                  <span className="min-w-0 flex-1 truncate">{holderName(l)}{l.reference ? ` · ${l.reference}` : ''}</span>
                  <span className="tabular-nums">{money(l.amount, l.currencyCode)}</span>
                </label>
              </li>
            ))}
          </ul>
        )}
        <div className="space-y-1">
          <Label htmlFor="reverse-reason">{tx('Reason')}</Label>
          <Textarea id="reverse-reason" rows={3} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} />
        </div>
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        <DialogFooter className="gap-2">
          <Button variant="outline" disabled={reverse.isPending} onClick={onClose}>{tx('Back')}</Button>
          <Button variant="destructive" disabled={!reason.trim() || picked.size === 0 || reverse.isPending} onClick={() => void run()}>
            {reverse.isPending ? tx('Reversing…') : tx('Reverse {{v1}}', { v1: money(total, base) })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function Lines({ entry }: { entry: OpeningEntry }) {
  const permissions = useAuthStore((s) => s.permissions);
  // the page of a customer or supplier shows old balances to those who may see their invoices or bills
  const mayTab = { customer: permissions.includes(PERMISSIONS.invoice.read), supplier: permissions.includes(PERMISSIONS.expense.read) };
  const mayDecide = permissions.includes(PERMISSIONS.openingBalance.approve);
  const mayLedger = permissions.includes(PERMISSIONS.journalEntry.read);
  const { ask, dialog } = useAsk();
  const decide = useOpeningAction(decideOpeningVat);
  const head = 'px-3 py-2 text-start text-xs font-medium text-muted-foreground';
  const kinds = new Set(entry.lines.map((l) => whoseOf(l.area)));
  const about = kinds.size > 1 ? tx('For') : kinds.has('customer') ? tx('Customer') : kinds.has('supplier') ? tx('Supplier') : tx('Account');

  const decideVat = async (l: OpeningEntryLine) => {
    const status = await ask({
      title: tx('VAT on the advance of {{v1}}', { v1: holderName(l) }),
      description: tx('Was the VAT on this advance already declared to the tax authority?'),
      input: 'select',
      options: VAT_ANSWERS().filter((a) => a.value === 'not_declared' || a.value === 'not_applicable').map((a) => [a.value, a.label]),
      confirmLabel: tx('Save'),
    });
    if (!status) return;
    try {
      await decide.mutateAsync({ id: entry.id, lineId: l.id, status: status as VatStatus });
      notify.success(tx('The advance can be used now'));
    } catch (e) {
      notify.error(tx('That did not work'), describeApiError(e, tx('Try again.')));
    }
  };

  return (
    <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
      <table className="w-full text-sm">
        <thead className="bg-muted/40">
          <tr>
            <th className={head}>{about}</th><th className={head}>{tx('Old number')}</th><th className={head}>{tx('Date')}</th><th className={head}>{tx('Due date')}</th>
            <th className={`${head} text-end`}>{tx('Amount')}</th><th className={`${head} text-end`}>{tx('Still open')}</th><th className={head}>{tx('Posted as')}</th>
          </tr>
        </thead>
        <tbody>
          {entry.lines.map((l) => {
            const left = l.document?.amountResidual ?? l.deposit?.available ?? l.payment?.available;
            const gone = l.status === 'reversed';
            const whose = whoseOf(l.area);
            return (
              <tr key={l.id} className="border-t align-top">
                <td className="px-3 py-2">
                  {whose === 'account' ? <span className="font-medium">{holderName(l)}</span>
                    : <Link className="font-medium text-primary hover:underline" to={`/${whose}s/${l.partnerId}${mayTab[whose] ? '?tab=opening-balance' : ''}`}>{holderName(l)}</Link>}
                  <span className="block text-xs text-muted-foreground">{areaText(l)}{l.description ? ` · ${l.description}` : ''}</span>
                </td>
                <td className="px-3 py-2">{l.reference ?? <span className="text-muted-foreground">{whose === 'account' ? '-' : tx('Old total')}</span>}</td>
                <td className="whitespace-nowrap px-3 py-2">{date(l.oldDate)}</td>
                <td className="whitespace-nowrap px-3 py-2">{date(l.dueDate)}</td>
                <td className={`whitespace-nowrap px-3 py-2 text-end tabular-nums ${gone ? 'line-through' : ''}`}>{money(l.amount, l.currencyCode)}</td>
                <td className="whitespace-nowrap px-3 py-2 text-end tabular-nums">{gone || left == null ? '-' : money(left, l.currencyCode)}</td>
                <td className="px-3 py-2">
                  {gone ? <span className="text-muted-foreground">{tx('Reversed')}{l.reversal?.reason ? `: ${l.reversal.reason}` : ''}</span>
                    : l.document ? <Link className="text-primary hover:underline" to={`/${whose === 'supplier' ? 'vendor-bills' : 'invoices'}/${l.document.id}`}>{l.document.number}</Link>
                      : l.deposit ? <Link className="text-primary hover:underline" to="/sales/deposits">{l.deposit.number}</Link>
                        : l.payment ? <Link className="text-primary hover:underline" to={`/payments/${l.payment.id}`}>{l.payment.number}</Link>
                          : l.journalEntry ? null : '-'}
                  {l.journalEntry && !gone && (
                    <span className="block text-xs text-muted-foreground">
                      {mayLedger ? <Link className="hover:underline" to={`/journal-entries/${l.journalEntry.id}`}>{l.journalEntry.entryNumber}</Link> : l.journalEntry.entryNumber}
                      {' · '}{date(l.journalEntry.postingDate)}
                    </span>
                  )}
                  {l.vat && !gone && (
                    <span className="block text-xs text-muted-foreground">
                      {vatText(l.vat.status)}
                      {l.vat.status === 'unknown' && l.status === 'posted' && mayDecide && (
                        <button type="button" className="ms-2 font-medium text-primary hover:underline" disabled={decide.isPending} onClick={() => void decideVat(l)}>{tx('Decide')}</button>
                      )}
                    </span>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      {dialog}
    </div>
  );
}

function Card({ title, children }: { title: string; children: ReactNode }) {
  return <section className="rounded-xl border bg-card p-5 shadow-sm"><h2 className="mb-3 text-sm font-semibold">{title}</h2>{children}</section>;
}

/** Who did what with the entry, oldest first. */
function Trail({ entry: e }: { entry: OpeningEntryWithHistory }) {
  return (
    <Card title={tx('Who did what')}>
      <ol className="space-y-3">
        {e.history.map((s, i) => {
          const some = s.lines.length > 0 && s.lines.length < e.lines.length;
          const why = s.vatStatus ? vatText(s.vatStatus) : s.reason;
          return (
            <li key={i} className="text-sm">
              <span className="font-medium">{stepText(s.what)}{some ? ` · ${tx('Line {{v1}}', { v1: s.lines.join(', ') })}` : ''}</span>{s.byName ? ` · ${s.byName}` : ''}
              <span className="block text-xs text-muted-foreground">{dateTime(s.at)}{why ? ` · ${why}` : ''}</span>
            </li>
          );
        })}
      </ol>
    </Card>
  );
}

/** What approving would post, and what the server would object to. */
function Preview({ entry }: { entry: OpeningEntry }) {
  const permissions = useAuthStore((s) => s.permissions);
  const may = permissions.includes(PERMISSIONS.openingBalance.approve) || mayEnterAll(entry.lines, permissions);
  const body = useMemo(() => ({ lines: entry.lines.map(inputOf), entryId: entry.id }), [entry]);
  const { data, error } = useOpeningPreview(may ? body : null);
  if (error) {
    return <Card title={tx('What is posted')}><p className="text-sm text-muted-foreground">{describeApiError(error, tx('It could not be checked what this would post.'))}</p></Card>;
  }
  if (!data) return null;
  const notes = [...data.problems, ...data.warnings.filter((w) => w.field !== 'dueDate')];
  return (
    <Card title={tx('What is posted')}>
      {notes.length > 0 && (
        <ul className="mb-2 space-y-1 text-sm text-amber-700 dark:text-amber-300">
          {notes.map((n) => <li key={`${n.line} ${n.field} ${n.message}`}>{entry.lines.length > 1 ? `${tx('Line {{v1}}', { v1: n.line })}: ` : ''}{n.message}</li>)}
        </ul>
      )}
      {data.valid && <OpeningJournal preview={data} />}
    </Card>
  );
}
