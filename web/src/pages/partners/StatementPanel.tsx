import { useMemo, useState } from 'react';
import { CalendarRange, FileDown, Mail, Printer } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Textarea } from '@/components/ui/textarea';
import { Skeleton } from '@/components/ui/skeleton';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { formatAmount } from '@/components/money/money-ui';
import { oldBalanceText, OldDocumentNote } from '@/components/accounting/old-balances';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { notify } from '@/lib/notify';
import { companyClock, localDay } from '@/lib/dates';
import { date } from '@/lib/format';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { statementPath, useEmailStatement, useStatement } from '@/features/finance/api';

type Preset = 'this_month' | 'last_month' | 'quarter' | 'ytd' | 'last_12' | 'all' | 'custom';

const PRESETS: Array<{ value: Preset; label: string }> = [
  { value: 'this_month', label: tx('This month') },
  { value: 'last_month', label: tx('Last month') },
  { value: 'quarter', label: tx('This quarter') },
  { value: 'ytd', label: tx('Year to date') },
  { value: 'last_12', label: tx('Last 12 months') },
  { value: 'all', label: tx('All time') },
  { value: 'custom', label: tx('Custom') },
];

/** The from / to days (inclusive) a preset stands for; `undefined` means open-ended. */
export function presetRange(p: Preset, now = companyClock()): { from?: string; to?: string } {
  const y = now.getFullYear();
  const m = now.getMonth();
  switch (p) {
    case 'this_month': return { from: localDay(new Date(y, m, 1)), to: localDay(now) };
    case 'last_month': return { from: localDay(new Date(y, m - 1, 1)), to: localDay(new Date(y, m, 0)) };
    case 'quarter': return { from: localDay(new Date(y, Math.floor(m / 3) * 3, 1)), to: localDay(now) };
    case 'ytd': return { from: localDay(new Date(y, 0, 1)), to: localDay(now) };
    case 'last_12': return { from: localDay(new Date(y, m - 11, 1)), to: localDay(now) };
    default: return {};
  }
}

const num = (v: string | number | null | undefined) => Number(v ?? 0) || 0;
const amt = (v: string | number | null | undefined) => formatAmount(num(v));

/**
 * Statement of account for one customer (`ar`) or supplier (`ap`): period presets, PDF download / print, e-mail with a
 * message, summary, transactions with balance brought forward and running balance, deposits (customers), open items
 * and aging. Built on `/reports/{ar/customers|ap/suppliers}/:id/statement` (GL-based).
 */
export function StatementPanel({ side, partnerId, partnerName, partnerEmail }: {
  side: 'ar' | 'ap'; partnerId: string; partnerName: string; partnerEmail?: string | null;
}) {
  const [preset, setPreset] = useState<Preset>('ytd');
  const [custom, setCustom] = useState<{ from?: string; to?: string }>(() => presetRange('ytd'));
  const range = useMemo(() => (preset === 'custom' ? custom : presetRange(preset)), [preset, custom]);
  const params = { from: range.from || undefined, to: range.to || undefined };
  const { data, isLoading, isError, refetch } = useStatement(side, partnerId, params);
  const email = useEmailStatement();
  const [emailOpen, setEmailOpen] = useState(false);
  const [recipient, setRecipient] = useState('');
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState<'download' | 'print' | null>(null);
  const isAr = side === 'ar';

  const fetchPdf = async (mode: 'download' | 'print') => {
    setBusy(mode);
    try {
      const res = await api.get(`${statementPath(side, partnerId)}.pdf`, { params, responseType: 'blob' });
      const url = URL.createObjectURL(new Blob([res.data], { type: 'application/pdf' }));
      if (mode === 'download') {
        const a = document.createElement('a');
        a.href = url;
        a.download = `statement-${partnerName.replace(/[^A-Za-z0-9._-]+/g, '-')}-${params.to ?? localDay()}.pdf`;
        document.body.appendChild(a);
        a.click();
        a.remove();
      } else {
        const w = window.open(url, '_blank');
        if (!w) notify.error(tx('Allow pop-ups to print the statement'));
      }
      setTimeout(() => URL.revokeObjectURL(url), 60_000);
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not create the statement PDF')));
    } finally {
      setBusy(null);
    }
  };

  const sendEmail = async () => {
    try {
      await email.mutateAsync({ side, partnerId, ...params, recipient: recipient.trim() || undefined, message: message.trim() || undefined });
      setEmailOpen(false);
    } catch {
      // the hook reports the error
    }
  };

  const deposits = data?.deposits;
  const hasDeposits = !!deposits && (deposits.lines.length > 0 || num(deposits.openingBalance) !== 0 || num(deposits.closingBalance) !== 0);
  const due = hasDeposits && data?.netBalance != null ? data.netBalance : data?.closingBalance;
  const charges = isAr ? data?.totalDebit : data?.totalCredit;
  const settled = isAr ? data?.totalCredit : data?.totalDebit;
  const unapplied = num(data?.aging.unapplied);

  return (
    <div className="space-y-4">
      <div className="flex flex-col gap-3 rounded-xl border bg-card p-3 shadow-sm lg:flex-row lg:items-end lg:justify-between">
        <div className="flex flex-wrap items-end gap-3">
          <div className="space-y-1">
            <Label htmlFor={`st-period-${side}`} className="flex items-center gap-1.5 text-xs text-muted-foreground">
              <CalendarRange className="h-3.5 w-3.5" aria-hidden />{tx('Period')}
            </Label>
            <select
              id={`st-period-${side}`}
              className="h-9 rounded-md border bg-background px-2 text-sm"
              value={preset}
              onChange={(e) => {
                const p = e.target.value as Preset;
                if (p === 'custom') setCustom(range);
                setPreset(p);
              }}
            >
              {PRESETS.map((p) => <option key={p.value} value={p.value}>{p.label}</option>)}
            </select>
          </div>
          {preset === 'custom' && (
            <>
              <div className="space-y-1">
                <Label htmlFor={`st-from-${side}`} className="text-xs text-muted-foreground">{tx('From')}</Label>
                <Input id={`st-from-${side}`} type="date" className="h-9" value={custom.from ?? ''} onChange={(e) => setCustom((c) => ({ ...c, from: e.target.value || undefined }))} />
              </div>
              <div className="space-y-1">
                <Label htmlFor={`st-to-${side}`} className="text-xs text-muted-foreground">{tx('To')}</Label>
                <Input id={`st-to-${side}`} type="date" className="h-9" value={custom.to ?? ''} onChange={(e) => setCustom((c) => ({ ...c, to: e.target.value || undefined }))} />
              </div>
            </>
          )}
          {preset !== 'custom' && (
            <p className="pb-2 text-xs text-muted-foreground">
              {range.from ? date(range.from) : tx('Beginning')} – {range.to ? date(range.to) : tx('Today')}
            </p>
          )}
        </div>
        <div className="flex flex-wrap gap-2">
          <Button size="sm" variant="outline" onClick={() => fetchPdf('print')} disabled={!!busy}>
            <Printer className="mr-1.5 h-4 w-4" />{busy === 'print' ? tx('Preparing…') : tx('Print')}
          </Button>
          <Button size="sm" variant="outline" onClick={() => fetchPdf('download')} disabled={!!busy}>
            <FileDown className="mr-1.5 h-4 w-4" />{busy === 'download' ? tx('Preparing…') : tx('Download PDF')}
          </Button>
          <Button size="sm" onClick={() => { setRecipient(partnerEmail ?? ''); setMessage(''); setEmailOpen(true); }}>
            <Mail className="mr-1.5 h-4 w-4" />{tx('Email statement')}
          </Button>
        </div>
      </div>

      {isLoading ? (
        <Skeleton className="h-64 w-full rounded-xl" />
      ) : isError || !data ? (
        <div className="flex flex-col items-center gap-2 rounded-xl border py-10 text-center text-sm text-muted-foreground">
          {tx('Could not load the statement.')}
          <Button size="sm" variant="outline" onClick={() => refetch()}>{tx('Try again')}</Button>
        </div>
      ) : (
        <>
          <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
            <SummaryTile label={tx('Balance brought forward')} value={amt(data.openingBalance)} />
            <SummaryTile label={isAr ? tx('Invoiced and charged') : tx('Billed by supplier')} value={amt(charges)} />
            <SummaryTile label={isAr ? tx('Payments and credits') : tx('Paid and debited')} value={amt(settled)} />
            <SummaryTile
              label={hasDeposits ? tx('Net amount due') : isAr ? tx('Amount due') : tx('Balance we owe')}
              value={`${data.currency ? `${data.currency} ` : ''}${amt(due)}`}
              strong
              hint={hasDeposits ? `${amt(data.closingBalance)} ${tx('less')} ${amt(deposits!.closingBalance)} ${tx('deposits held')}` : undefined}
            />
          </div>

          <div className="overflow-x-auto rounded-xl border bg-card">
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead>{tx('Date')}</TableHead>
                  <TableHead>{tx('Type')}</TableHead>
                  <TableHead>{tx('Reference')}</TableHead>
                  <TableHead className="hidden md:table-cell">{tx('Description')}</TableHead>
                  <TableHead className="hidden lg:table-cell">{tx('Due')}</TableHead>
                  <TableHead className="text-right">{tx('Debit')}</TableHead>
                  <TableHead className="text-right">{tx('Credit')}</TableHead>
                  <TableHead className="text-right">{tx('Balance')}</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                <TableRow className="bg-muted/40">
                  <TableCell colSpan={7} className="text-sm font-medium">{tx('Balance brought forward')}</TableCell>
                  <TableCell className="text-right font-medium tabular-nums">{amt(data.openingBalance)}</TableCell>
                </TableRow>
                {data.oldBalances?.lines.map((l, i) => (
                  <TableRow key={`old-${l.reference}-${i}`} className="text-muted-foreground">
                    <TableCell colSpan={7} className="ps-8 text-xs">{oldBalanceText(l, !isAr)}</TableCell>
                    <TableCell className="text-right text-xs tabular-nums">{amt(l.amount)}</TableCell>
                  </TableRow>
                ))}
                {data.lines.length === 0 ? (
                  <TableRow>
                    <TableCell colSpan={8} className="py-8 text-center text-sm text-muted-foreground">{tx('No transactions in this period.')}</TableCell>
                  </TableRow>
                ) : data.lines.map((l, i) => (
                  <TableRow key={`${l.entryId}-${i}`}>
                    <TableCell className="whitespace-nowrap text-sm">{date(l.date)}</TableCell>
                    <TableCell className="text-xs capitalize">{l.type.replace(/_/g, ' ')}</TableCell>
                    <TableCell className="font-mono text-xs">{l.reference}</TableCell>
                    <TableCell className="hidden max-w-[22rem] truncate text-sm text-muted-foreground md:table-cell" title={l.description ?? ''}>{l.description}</TableCell>
                    <TableCell className="hidden whitespace-nowrap text-sm lg:table-cell">{l.dueDate ? date(l.dueDate) : ''}</TableCell>
                    <TableCell className="text-right tabular-nums">{num(l.debit) ? amt(l.debit) : ''}</TableCell>
                    <TableCell className="text-right tabular-nums">{num(l.credit) ? amt(l.credit) : ''}</TableCell>
                    <TableCell className="text-right font-medium tabular-nums">{amt(l.balance)}</TableCell>
                  </TableRow>
                ))}
                <TableRow className="bg-muted/40 font-medium">
                  <TableCell colSpan={5} className="text-sm">{tx('Totals for the period')}</TableCell>
                  <TableCell className="text-right tabular-nums">{amt(data.totalDebit)}</TableCell>
                  <TableCell className="text-right tabular-nums">{amt(data.totalCredit)}</TableCell>
                  <TableCell className="text-right tabular-nums">{amt(data.closingBalance)}</TableCell>
                </TableRow>
              </TableBody>
            </Table>
          </div>

          {hasDeposits && deposits && (
            <div className="rounded-xl border bg-card">
              <div className="border-b px-4 py-2.5 text-sm font-semibold">{tx('Advances / deposits held on account')}</div>
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('Date')}</TableHead>
                    <TableHead>{tx('Deposit')}</TableHead>
                    <TableHead className="hidden md:table-cell">{tx('Description')}</TableHead>
                    <TableHead className="text-right">{tx('Received')}</TableHead>
                    <TableHead className="text-right">{tx('Used')}</TableHead>
                    <TableHead className="text-right">{tx('Held')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  <TableRow className="bg-muted/40">
                    <TableCell colSpan={5} className="text-sm font-medium">{tx('Held at start of period')}</TableCell>
                    <TableCell className="text-right font-medium tabular-nums">{amt(deposits.openingBalance)}</TableCell>
                  </TableRow>
                  {deposits.oldBalances?.map((l) => (
                    <TableRow key={`old-${l.reference}`} className="text-muted-foreground">
                      <TableCell colSpan={5} className="ps-8 text-xs">{tx('of which')}: {l.reference} · {l.description}</TableCell>
                      <TableCell className="text-right text-xs tabular-nums">{amt(l.amount)}</TableCell>
                    </TableRow>
                  ))}
                  {deposits.lines.map((l, i) => (
                    <TableRow key={`${l.reference}-${i}`}>
                      <TableCell className="text-sm">{date(l.date)}</TableCell>
                      <TableCell className="font-mono text-xs">{l.reference}</TableCell>
                      <TableCell className="hidden text-sm text-muted-foreground md:table-cell">{l.description}</TableCell>
                      <TableCell className="text-right tabular-nums">{num(l.received) ? amt(l.received) : ''}</TableCell>
                      <TableCell className="text-right tabular-nums">{num(l.used) ? amt(l.used) : ''}</TableCell>
                      <TableCell className="text-right font-medium tabular-nums">{amt(l.balance)}</TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
          )}

          <div className="grid gap-4 lg:grid-cols-5">
            <div className="rounded-xl border bg-card lg:col-span-3">
              <div className="border-b px-4 py-2.5 text-sm font-semibold">{isAr ? tx('Open invoices') : tx('Open bills and unbilled receipts')}</div>
              {data.aging.documents.length === 0 ? (
                <p className="px-4 py-6 text-center text-sm text-muted-foreground">{tx('Nothing open.')}</p>
              ) : (
                <Table>
                  <TableHeader>
                    <TableRow>
                      <TableHead>{tx('Document')}</TableHead>
                      <TableHead>{tx('Due')}</TableHead>
                      <TableHead className="text-right">{tx('Days overdue')}</TableHead>
                      <TableHead className="text-right">{tx('Open')}</TableHead>
                    </TableRow>
                  </TableHeader>
                  <TableBody>
                    {data.aging.documents.map((d, i) => (
                      <TableRow key={`${d.documentNumber}-${i}`}>
                        <TableCell className="font-mono text-xs">{d.documentNumber}<OldDocumentNote doc={d} bill={!isAr} /></TableCell>
                        <TableCell className="text-sm">{d.dueDate ? date(d.dueDate) : '—'}</TableCell>
                        <TableCell className={cn('text-right tabular-nums', d.daysOverdue > 0 && 'font-medium text-rose-600 dark:text-rose-400')}>{d.daysOverdue > 0 ? d.daysOverdue : '—'}</TableCell>
                        <TableCell className="text-right font-medium tabular-nums">{amt(d.residual)}</TableCell>
                      </TableRow>
                    ))}
                  </TableBody>
                </Table>
              )}
            </div>
            <div className="rounded-xl border bg-card p-4 lg:col-span-2">
              <div className="mb-3 text-sm font-semibold">{tx('Aging of open items')}</div>
              <AgingBars buckets={data.aging.buckets} />
              {unapplied !== 0 && (
                <div className="mt-3 flex justify-between text-sm text-muted-foreground">
                  <span>{tx('Unapplied payments')}</span><span className="tabular-nums">-{amt(unapplied)}</span>
                </div>
              )}
              <div className="mt-3 flex justify-between border-t pt-3 text-sm font-semibold">
                <span>{tx('Total open')}</span><span className="tabular-nums">{amt(data.aging.totalOpen)}</span>
              </div>
            </div>
          </div>
        </>
      )}

      <Dialog open={emailOpen} onOpenChange={setEmailOpen}>
        <DialogContent className="sm:max-w-[480px]">
          <DialogHeader>
            <DialogTitle>{tx('Email statement')}</DialogTitle>
            <DialogDescription>
              {tx('The statement for {{name}} is attached as a PDF.', { name: partnerName })}{' '}
              {range.from ? date(range.from) : tx('Beginning')} – {range.to ? date(range.to) : tx('Today')}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-3">
            <div className="space-y-1.5">
              <Label htmlFor={`st-to-addr-${side}`}>{tx('Send to')}</Label>
              <Input id={`st-to-addr-${side}`} type="email" value={recipient} onChange={(e) => setRecipient(e.target.value)} placeholder={partnerEmail ?? tx('name@example.com')} />
              {!partnerEmail && <p className="text-xs text-muted-foreground">{tx('No e-mail on file for this partner: enter one.')}</p>}
            </div>
            <div className="space-y-1.5">
              <Label htmlFor={`st-msg-${side}`}>{tx('Message (optional)')}</Label>
              <Textarea id={`st-msg-${side}`} rows={3} value={message} onChange={(e) => setMessage(e.target.value)} />
            </div>
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setEmailOpen(false)}>{tx('Cancel')}</Button>
            <Button onClick={sendEmail} disabled={email.isPending || (!recipient.trim() && !partnerEmail)}>
              <Mail className="mr-1.5 h-4 w-4" />{email.isPending ? tx('Sending…') : tx('Send')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}

function SummaryTile({ label, value, strong, hint }: { label: string; value: string; strong?: boolean; hint?: string }) {
  return (
    <div className={cn('rounded-xl border px-4 py-3 shadow-sm', strong ? 'border-primary/30 bg-primary/5' : 'bg-card')}>
      <div className="text-xs font-medium text-muted-foreground">{label}</div>
      <div className={cn('mt-0.5 tabular-nums', strong ? 'text-xl font-bold text-foreground' : 'text-lg font-semibold')}>{value}</div>
      {hint && <div className="mt-0.5 text-xs text-muted-foreground">{hint}</div>}
    </div>
  );
}

const BUCKETS: Array<{ key: 'current' | 'd1_30' | 'd31_60' | 'd61_90' | 'd90_plus'; label: string; cls: string }> = [
  { key: 'current', label: tx('Current'), cls: 'bg-emerald-500' },
  { key: 'd1_30', label: tx('1–30 days'), cls: 'bg-amber-400' },
  { key: 'd31_60', label: tx('31–60 days'), cls: 'bg-orange-500' },
  { key: 'd61_90', label: tx('61–90 days'), cls: 'bg-rose-500' },
  { key: 'd90_plus', label: tx('90+ days'), cls: 'bg-rose-700' },
];

function AgingBars({ buckets }: { buckets: Record<'current' | 'd1_30' | 'd31_60' | 'd61_90' | 'd90_plus', string> }) {
  const max = Math.max(1, ...BUCKETS.map((b) => num(buckets[b.key])));
  return (
    <div className="space-y-2">
      {BUCKETS.map((b) => {
        const v = num(buckets[b.key]);
        return (
          <div key={b.key} className="grid grid-cols-[6rem_1fr_auto] items-center gap-2 text-sm">
            <span className="text-muted-foreground">{b.label}</span>
            <div className="h-2 overflow-hidden rounded-full bg-muted">
              <div className={cn('h-full rounded-full', b.cls)} style={{ width: `${v > 0 ? Math.max(3, (v / max) * 100) : 0}%` }} />
            </div>
            <span className={cn('tabular-nums', v === 0 && 'text-muted-foreground')}>{amt(v)}</span>
          </div>
        );
      })}
    </div>
  );
}
