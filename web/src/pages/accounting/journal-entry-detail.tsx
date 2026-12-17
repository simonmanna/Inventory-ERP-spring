import { useState } from 'react';
import { useNavigate, useParams } from 'react-router';
import { ChevronRight, ArrowLeft, ScrollText, FileText, RotateCcw, ExternalLink, CheckCircle2, Trash2, ShieldAlert } from 'lucide-react';
import { isGenericReversalSource, PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Separator } from '@/components/ui/separator';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';
import { Skeleton } from '@/components/ui/skeleton';
import { date } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import {
  useDiscardJournalEntry, useJournalEntry, usePostJournalEntry, useReverseJournalEntry,
  useAccountingMoney,
} from '@/features/accounting/api';
import { tx } from '@/lib/i18n/tx';

const statusVariant: Record<string, 'default' | 'secondary' | 'destructive' | 'outline'> = {
  posted: 'default',
  draft: 'secondary',
  reversed: 'destructive',
};

function InfoRow({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="flex items-start py-2 gap-4">
      <dt className="w-32 flex-shrink-0 text-[11px] text-muted-foreground font-semibold pt-0.5 uppercase tracking-wide">{label}</dt>
      <dd className="text-sm flex-1">{value ?? <span className="text-muted-foreground">—</span>}</dd>
    </div>
  );
}

function getSourceLink(sourceType: string, sourceId: string): { path: string; label: string } | null {
  switch (sourceType) {
    case 'invoice': return { path: `/invoices/${sourceId}`, label: tx('Invoice') };
    case 'payment': return { path: `/payments/${sourceId}`, label: tx('Payment') };
    case 'credit_note': return { path: `/credit-notes/${sourceId}`, label: tx('Credit Note') };
    case 'vendor_bill': return { path: `/vendor-bills/${sourceId}`, label: tx('Vendor Bill') };
    case 'debit_note': return { path: `/procurement/debit-notes`, label: tx('Debit Note') };
    case 'receipt': return { path: `/pos/receipts/${sourceId}`, label: tx('POS Receipt') };
    case 'stock_transfer': return { path: `/inventory/transfers`, label: tx('Stock Transfer') };
    case 'stock_adjustment': return { path: `/inventory/adjustments`, label: tx('Stock Adjustment') };
    case 'waste': return { path: `/inventory/waste?code=${encodeURIComponent(sourceId)}`, label: tx('Damages & Waste') };
    case 'journal_entry_draft': return { path: `/journal-entries/${sourceId}`, label: tx('Draft Journal Entry') };
    default: return null;
  }
}

export function JournalEntryDetailPage() {
  const money = useAccountingMoney();
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const { data: entry, isLoading } = useJournalEntry(id);
  const reverse = useReverseJournalEntry();
  const postEntry = usePostJournalEntry();
  const discard = useDiscardJournalEntry();
  const has = useAuthStore((s) => s.hasPermission);
  const [reverseConfirm, setReverseConfirm] = useState(false);
  const [discardConfirm, setDiscardConfirm] = useState(false);

  if (isLoading) {
    return (
      <div className="p-6 space-y-4 min-h-screen">
        <Skeleton className="h-8 w-64" />
        <Skeleton className="h-12 w-full" />
        <Skeleton className="h-96 w-full" />
      </div>
    );
  }

  if (!entry) {
    return (
      <div className="flex items-center justify-center h-64 text-muted-foreground">
        <div className="text-center">
          <ScrollText className="h-12 w-12 opacity-30 mx-auto mb-2" />
          <p className="font-semibold">{tx('Journal entry not found')}</p>
        </div>
      </div>
    );
  }

  const totalDebit = entry.lines.reduce((s, l) => s + Number(l.debit || 0), 0);
  const totalCredit = entry.lines.reduce((s, l) => s + Number(l.credit || 0), 0);
  const balanced = Math.abs(totalDebit - totalCredit) < 0.01;

  // Errors are toasted by the mutation hooks (onError); the catch only stops navigation.
  const onReverse = async () => {
    setReverseConfirm(false);
    try {
      const reversal = await reverse.mutateAsync(entry.id);
      navigate(`/journal-entries/${reversal.id}`);
    } catch { /* toasted by useReverseJournalEntry */ }
  };

  const onPost = () => {
    postEntry.mutate(entry.id);
  };

  const onDiscard = async () => {
    try {
      await discard.mutateAsync(entry.id);
      setDiscardConfirm(false);
      navigate('/journal-entries');
    } catch { /* toasted by useDiscardJournalEntry */ }
  };

  // Document reversals (owner decision 2026-11-17, widened by finance audit A2): only manual entries and recurring-journal
  // runs are reversed here. Anything else is reversed by the document or process that posted it; the server refuses the
  // generic reverse and names that action (sourceDocument), so the button gives way to a link or a hint.
  const sourceDocument = entry.sourceDocument ?? null;
  const genericReversal = !sourceDocument && isGenericReversalSource(entry.sourceType);
  const sourceLink = sourceDocument?.path
    ? { path: sourceDocument.path, label: sourceDocument.label }
    : entry.sourceType && entry.sourceId
      ? getSourceLink(entry.sourceType, entry.sourceId)
      : null;
  // A control-account adjustment is posted by a second user holding both journal_entry:post and
  // journal_entry:control_adjust (the server enforces it; the button is hidden otherwise).
  const isAdjustment = entry.controlAdjustment === true;
  const canPost = has(PERMISSIONS.journalEntry.post)
    && (!isAdjustment || has(PERMISSIONS.journalEntry.controlAdjust));

  return (
    <div className="flex flex-col h-full">
      {/* Breadcrumb + Header */}
      <div className="px-6 py-4 border-b bg-white shadow-sm">
        <div className="flex items-center gap-1.5 text-xs text-muted-foreground mb-3">
          <button onClick={() => navigate('/journal-entries')} className="hover:text-primary transition-colors font-medium">{tx('Journal Entries')}</button>
          <ChevronRight className="h-3 w-3" />
          <span className="font-semibold">{entry.entryNumber}</span>
        </div>

        <div className="flex items-start justify-between gap-4">
          <div className="flex items-center gap-3">
            <Button variant="ghost" size="icon" onClick={() => navigate('/journal-entries')} className="h-8 w-8 flex-shrink-0 hover:bg-muted">
              <ArrowLeft className="h-4 w-4" />
            </Button>
            <div className="p-2 bg-primary/10 rounded-lg flex-shrink-0"><ScrollText className="h-5 w-5 text-primary" /></div>
            <div>
              <div className="flex items-center gap-2 flex-wrap">
                <h1 className="text-lg font-bold">{entry.entryNumber}</h1>
                <Badge variant={statusVariant[entry.status] ?? 'secondary'} className="text-xs font-semibold">{entry.status.toUpperCase()}</Badge>
                {!balanced && <Badge variant="destructive" className="text-[10px]">{tx('UNBALANCED')}</Badge>}
                {isAdjustment && (
                  <Badge variant="outline" className="text-[10px] border-amber-300 text-amber-700 gap-1">
                    <ShieldAlert className="h-3 w-3" /> {tx('CONTROL-ACCOUNT ADJUSTMENT')}
                  </Badge>
                )}
              </div>
              <p className="text-sm text-muted-foreground mt-0.5">
                {entry.journal?.name} ({entry.journal?.code}) · {date(entry.postingDate)}
                {entry.description ? ` · ${entry.description}` : ''}
              </p>
            </div>
          </div>

          <div className="flex items-center gap-2 flex-shrink-0">
            <Button variant="outline" size="sm" onClick={() => navigate('/journal-entries')}>
              {tx('Back to List')}
            </Button>
            {entry.status === 'draft' && has(PERMISSIONS.journalEntry.create) && (
              <Button variant="outline" size="sm" className="text-destructive border-destructive/30 hover:bg-destructive/10 gap-1.5" onClick={() => setDiscardConfirm(true)} disabled={discard.isPending || postEntry.isPending}>
                <Trash2 className="h-4 w-4" />
                {tx('Discard draft')}
              </Button>
            )}
            {entry.status === 'draft' && canPost && (
              <Button size="sm" className="gap-1.5" onClick={onPost} disabled={postEntry.isPending || discard.isPending || !balanced}>
                <CheckCircle2 className="h-4 w-4" />
                {postEntry.isPending ? tx('Posting…') : tx('Post')}
              </Button>
            )}
            {entry.status === 'posted' && sourceDocument && sourceDocument.path && (
              <Button
                variant="outline"
                size="sm"
                className="gap-1.5"
                onClick={() => navigate(sourceDocument.path!)}
                title={sourceDocument.action
                  ? `${tx('Reversed from the document')}: ${sourceDocument.action}`
                  : tx('Reversed from the document')}
              >
                <ExternalLink className="h-4 w-4" />
                {tx('Open')} {sourceDocument.label} {sourceDocument.number ?? ''}
              </Button>
            )}
            {entry.status === 'posted' && genericReversal && has(PERMISSIONS.journalEntry.reverse) && (
              <Button variant="outline" size="sm" className="border-amber-300 text-amber-700 hover:bg-amber-50 gap-1.5" onClick={() => setReverseConfirm(true)} disabled={reverse.isPending}>
                <RotateCcw className="h-4 w-4" />
                {reverse.isPending ? tx('Reversing…') : tx('Reverse')}
              </Button>
            )}
          </div>
        </div>
      </div>

      {/* Content */}
      <div className="flex-1 overflow-auto p-6 space-y-6">
        {entry.status === 'posted' && sourceDocument && (
          <div className="rounded-md border border-amber-200 bg-amber-50 px-4 py-3 text-sm text-amber-800">
            {sourceDocument.viaReversal
              ? tx('This entry reverses an entry posted by a document or process and cannot be reversed itself.')
              : tx('This entry was posted by a document or process and cannot be reversed here.')}{' '}
            <span className="font-medium">{sourceDocument.label} {sourceDocument.number ?? ''}</span>
            {sourceDocument.action && !sourceDocument.viaReversal ? ` · ${tx('Use')}: ${sourceDocument.action}` : ''}
          </div>
        )}
        {/* Entry Info cards */}
        <div className="grid grid-cols-1 lg:grid-cols-3 gap-4">
          <Card>
            <CardHeader className="pb-2 pt-3 px-4 bg-muted/30 border-b rounded-t-lg">
              <CardTitle className="text-[10px] font-bold text-muted-foreground uppercase tracking-wider">{tx('Journal')}</CardTitle>
            </CardHeader>
            <CardContent className="px-4 py-3">
              <div className="flex items-center gap-2">
                <Badge variant="outline" className="text-[11px] font-mono">{entry.journal?.code}</Badge>
                <span className="text-sm font-semibold">{entry.journal?.name}</span>
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader className="pb-2 pt-3 px-4 bg-muted/30 border-b rounded-t-lg">
              <CardTitle className="text-[10px] font-bold text-muted-foreground uppercase tracking-wider">{tx('Posting Date')}</CardTitle>
            </CardHeader>
            <CardContent className="px-4 py-3">
              <p className="text-sm font-semibold">{date(entry.postingDate)}</p>
              {entry.postedAt && (
                <p className="text-[10px] text-muted-foreground mt-0.5">{tx('Posted')} {date(entry.postedAt)}</p>
              )}
            </CardContent>
          </Card>

          <Card>
            <CardHeader className="pb-2 pt-3 px-4 bg-muted/30 border-b rounded-t-lg">
              <CardTitle className="text-[10px] font-bold text-muted-foreground uppercase tracking-wider">{tx('Lines / Balance')}</CardTitle>
            </CardHeader>
            <CardContent className="px-4 py-3">
              <div className="flex items-center gap-3">
                <span className="text-sm font-semibold">{entry.lines.length} {tx('lines')}</span>
                <Separator orientation="vertical" className="h-4" />
                <span className={`text-sm font-semibold ${balanced ? 'text-emerald-600' : 'text-destructive'}`}>
                  {balanced ? tx('Balanced ✓') : tx('Unbalanced')}
                </span>
              </div>
            </CardContent>
          </Card>
        </div>

        {/* Details Card */}
        <Card>
          <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
            <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Entry Details')}</CardTitle>
          </CardHeader>
          <CardContent className="px-5 pb-4">
            <dl className="divide-y">
              <InfoRow label={tx('Description')} value={entry.description ?? <span className="italic text-muted-foreground">{tx('No description')}</span>} />
              <InfoRow label={tx('Status')} value={<Badge variant={statusVariant[entry.status] ?? 'secondary'} className="text-xs">{entry.status}</Badge>} />
              {isAdjustment && (
                <InfoRow label={tx('Control adjustment')} value={
                  <div className="space-y-1">
                    <p className="whitespace-pre-wrap">{entry.controlAdjustmentReason}</p>
                    <p className="text-xs text-muted-foreground">
                      {tx('Posts to a receivable / payable control account. Audited; posted by a second user holding the control-adjustment permission.')}
                    </p>
                  </div>
                } />
              )}
              {entry.postedBy && <InfoRow label={tx('Posted By')} value={entry.postedBy} />}
              {entry.createdBy && <InfoRow label={tx('Created By')} value={entry.createdBy} />}
              {sourceLink && (
                <InfoRow label={tx('Source')} value={
                  <a href={sourceLink.path} className="text-primary hover:underline font-medium text-sm flex items-center gap-1">
                    <FileText className="h-3.5 w-3.5" />
                    {sourceLink.label} <ExternalLink className="h-3 w-3" />
                  </a>
                } />
              )}
              {entry.reversalOfId && (
                <InfoRow label={tx('Reversal of')} value={
                  <button onClick={() => navigate(`/journal-entries/${entry.reversalOfId}`)} className="text-primary hover:underline font-medium text-sm flex items-center gap-1">
                    {tx('Original entry')} <ExternalLink className="h-3 w-3" />
                  </button>
                } />
              )}
              {entry.reversedEntryId && (
                <InfoRow label={tx('Reversed by')} value={
                  <button onClick={() => navigate(`/journal-entries/${entry.reversedEntryId}`)} className="text-primary hover:underline font-medium text-sm flex items-center gap-1">
                    {tx('Reversal entry')} <ExternalLink className="h-3 w-3" />
                  </button>
                } />
              )}
            </dl>
          </CardContent>
        </Card>

        {/* Lines Table */}
        <Card>
          <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg flex-row items-center justify-between">
            <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Account Lines')}</CardTitle>
            <p className="text-[10px] font-medium text-muted-foreground">
              {tx('Dr')} {money(totalDebit)} {tx('/ Cr')} {money(totalCredit)} {balanced ? '✓' : '✗'}
            </p>
          </CardHeader>
          <CardContent className="p-0">
            <Table>
              <TableHeader>
                <TableRow className="bg-muted/30">
                  <TableHead className="text-xs font-bold text-muted-foreground uppercase w-12">#</TableHead>
                  <TableHead className="text-xs font-bold text-muted-foreground uppercase">{tx('Account')}</TableHead>
                  <TableHead className="text-xs font-bold text-muted-foreground uppercase">{tx('Description')}</TableHead>
                  <TableHead className="text-xs font-bold text-muted-foreground uppercase">{tx('Partner')}</TableHead>
                  <TableHead className="text-xs font-bold text-muted-foreground uppercase text-right">{tx('Debit')}</TableHead>
                  <TableHead className="text-xs font-bold text-muted-foreground uppercase text-right">{tx('Credit')}</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {entry.lines.map((l, idx) => (
                  <TableRow key={l.id} className="hover:bg-muted/20">
                    <TableCell className="text-xs text-muted-foreground font-mono">{idx + 1}</TableCell>
                    <TableCell>
                      <div className="flex items-center gap-1.5">
                        <code className="text-[11px] bg-primary/5 px-1.5 py-0.5 rounded font-mono text-primary font-semibold">{l.account.code}</code>
                        <span className="text-sm font-medium">{l.account.name}</span>
                      </div>
                    </TableCell>
                    <TableCell className="text-sm text-muted-foreground">{l.description ?? '-'}</TableCell>
                    <TableCell className="text-sm text-muted-foreground">
                      {l.partner ? `${l.partner.code ? `${l.partner.code} — ` : ''}${l.partner.name}` : (l.partnerId ?? '-')}
                    </TableCell>
                    <TableCell className="text-right font-semibold text-sm text-emerald-600">{Number(l.debit) ? money(l.debit) : ''}</TableCell>
                    <TableCell className="text-right font-semibold text-sm">{Number(l.credit) ? money(l.credit) : ''}</TableCell>
                  </TableRow>
                ))}
                <TableRow className="font-bold bg-muted/10 border-t-2">
                  <TableCell colSpan={4} className="text-sm">{tx('Total')}</TableCell>
                  <TableCell className="text-right text-sm text-emerald-600">{money(totalDebit)}</TableCell>
                  <TableCell className="text-right text-sm">{money(totalCredit)}</TableCell>
                </TableRow>
              </TableBody>
            </Table>
          </CardContent>
        </Card>
      </div>

      {/* Discard-draft confirmation */}
      <Dialog open={discardConfirm} onOpenChange={(o) => !o && setDiscardConfirm(false)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{tx('Discard draft?')}</DialogTitle>
            <DialogDescription>
              {tx('Draft {{number}} will be deleted. It was never posted, so the books are not affected.', { number: entry.entryNumber })}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setDiscardConfirm(false)}>{tx('Cancel')}</Button>
            <Button variant="destructive" onClick={onDiscard} disabled={discard.isPending}>
              {discard.isPending ? tx('Discarding…') : tx('Discard draft')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Reverse confirmation */}
      <Dialog open={reverseConfirm} onOpenChange={(o) => !o && setReverseConfirm(false)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{tx('Reverse Journal Entry?')}</DialogTitle>
            <DialogDescription>
              {tx('This will create a new journal entry with debits and credits swapped, fully reversing')} {entry.entryNumber}{tx('. The original remains unchanged for audit.')}
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setReverseConfirm(false)}>{tx('Cancel')}</Button>
            <Button variant="destructive" onClick={onReverse} disabled={reverse.isPending}>
              {reverse.isPending ? tx('Reversing…') : tx('Confirm Reversal')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
