import { useState } from 'react';
import { useNavigate, useParams } from 'react-router';
import { ArrowLeft, ChevronRight } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import {
  Table, TableBody, TableCell, TableHead, TableHeader, TableRow,
} from '@/components/ui/table';
import { Skeleton } from '@/components/ui/skeleton';
import { ofWhichOld } from '@/components/accounting/old-balances';
import { useAccountLedger, useAccountingMoney } from '@/features/accounting/api';
import { apiMessage } from '@/lib/notify';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

export function AccountLedgerPage() {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();

  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [page, setPage] = useState(1);
  const pageSize = 200;

  const { data, isLoading, isError, error } = useAccountLedger(id, {
    from: from || undefined,
    to: to || undefined,
    page,
    pageSize,
  });
  const total = data?.total ?? 0;
  const pages = Math.max(1, Math.ceil(total / pageSize));
  const money = useAccountingMoney();

  const account = data?.account;
  const title = account ? `${account.code} — ${account.name}` : tx('Account Ledger');
  const isActiveFilter = from || to;

  const rows = data?.lines ?? [];
  const creditNormal = data?.normalBalance === 'credit';
  const hasOpening = data?.openingBalance !== undefined && data?.openingBalance !== null && (!!from || !!data?.oldBalances) && page === 1;
  const broughtForward = page > 1 ? data?.pageOpeningBalance : undefined;

  /**
   * Balances arrive as debit-minus-credit. Show the amount with its side (Dr / Cr),
   * the way the trial balance splits debit and credit; only a balance on the side
   * opposite the account's normal balance is highlighted.
   */
  const balanceCell = (raw: string | null | undefined) => {
    const n = Number(raw ?? 0);
    const side = n > 0 ? 'Dr' : n < 0 ? 'Cr' : '';
    const abnormal = creditNormal ? n > 0 : n < 0;
    return (
      <span className={abnormal ? 'text-red-500' : ''}>
        {money(Math.abs(n))}{side ? ` ${tx(side)}` : ''}
      </span>
    );
  };

  return (
    <div className="space-y-4">
      {/* Breadcrumb */}
      <nav className="flex items-center gap-1.5 text-[11px] text-muted-foreground py-1">
        <button onClick={() => navigate('/accounts')} className="hover:text-foreground transition-colors">{tx('Chart of Accounts')}</button>
        <ChevronRight className="h-3 w-3" />
        <span className="text-foreground font-medium truncate max-w-[300px]">{title}</span>
      </nav>

      <div className="flex items-center justify-between">
        <div className="border-l-4 border-[#3b82f6] pl-4 space-y-1">
          <h1 className="text-3xl font-bold tracking-tight text-gray-900">{title}</h1>
          <p className="text-sm text-gray-500">
            {tx('Every journal line affecting this account, with running balance.')}{' '}
            {data && <span className="font-medium">{tx('Closing Balance:')} {balanceCell(data.closingBalance)}</span>}
          </p>
        </div>
        <Button variant="outline" size="sm" onClick={() => navigate('/accounts')} className="gap-1.5">
          <ArrowLeft className="h-3.5 w-3.5" /> {tx('Back to Accounts')}
        </Button>
      </div>

      <div className="flex flex-wrap items-end gap-3 p-3 bg-white border rounded-lg shadow-sm">
        <div className="space-y-1 min-w-[150px]">
          <Label className="text-[10px] font-bold text-muted-foreground uppercase tracking-wider">{tx('From')}</Label>
          <Input type="date" value={from} onChange={(e) => {
              setFrom(e.target.value);
              setPage(1);
            }} className="h-9 text-xs" />
        </div>
        <div className="space-y-1 min-w-[150px]">
          <Label className="text-[10px] font-bold text-muted-foreground uppercase tracking-wider">{tx('To')}</Label>
          <Input type="date" value={to} onChange={(e) => {
              setTo(e.target.value);
              setPage(1);
            }} className="h-9 text-xs" />
        </div>
        {isActiveFilter && (
          <Button variant="ghost" size="sm" onClick={() => { setFrom(''); setTo(''); setPage(1); }}
            className="h-9 text-xs">{tx('Clear')}</Button>
        )}
      </div>

      <Card>
        <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg flex-row items-center justify-between">
          <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">
            {tx('Account Transactions')}
          </CardTitle>
          <span className="text-[10px] text-muted-foreground">{rows.length} {tx('line')}{rows.length !== 1 ? 's' : ''}</span>
        </CardHeader>
        <CardContent className="p-0">
          <Table>
            <TableHeader>
              <TableRow className="bg-muted/30">
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">{tx('Date')}</TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">{tx('Entry #')}</TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">{tx('Description')}</TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase text-right">{tx('Debit')}</TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase text-right">{tx('Credit')}</TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase text-right pr-5">{tx('Balance')}</TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {isLoading ? (
                Array.from({ length: 5 }).map((_, i) => (
                  <TableRow key={`s-${i}`}>
                    {Array.from({ length: 6 }).map((_, j) => (
                      <TableCell key={j}><Skeleton className="h-4 w-full" /></TableCell>
                    ))}
                  </TableRow>
                ))
              ) : isError ? (
                <TableRow>
                  <TableCell colSpan={6} className="text-center py-12 text-destructive">
                    {tx('Could not load the ledger: {{v1}}', { v1: apiMessage(error, (error as Error)?.message ?? '') })}
                  </TableCell>
                </TableRow>
              ) : rows.length === 0 && !hasOpening ? (
                <TableRow>
                  <TableCell colSpan={6} className="text-center py-12 text-muted-foreground">
                    {tx('No transactions found for this account.')}
                  </TableCell>
                </TableRow>
              ) : (
                <>
                {hasOpening && (
                  <TableRow className="bg-muted/10">
                    <TableCell className="text-xs text-muted-foreground whitespace-nowrap">{from}</TableCell>
                    <TableCell colSpan={4} className="text-xs font-semibold">
                      {tx('Opening balance')}
                      <span className="block font-normal text-muted-foreground">{ofWhichOld(data?.oldBalances, (v) => {
                        const n = Number(v);
                        return `${money(Math.abs(n))} ${tx(n > 0 ? 'Dr' : 'Cr')}`;
                      })}</span>
                    </TableCell>
                    <TableCell className="text-right text-xs font-bold pr-5">{balanceCell(data?.openingBalance)}</TableCell>
                  </TableRow>
                )}
                {broughtForward !== undefined && (
                  <TableRow className="bg-muted/10">
                    <TableCell className="text-xs text-muted-foreground whitespace-nowrap" />
                    <TableCell colSpan={4} className="text-xs font-semibold">{tx('Brought forward')}</TableCell>
                    <TableCell className="text-right text-xs font-bold pr-5">{balanceCell(broughtForward)}</TableCell>
                  </TableRow>
                )}
                {rows.map((r) => (
                  <TableRow key={r.id} className="hover:bg-muted/20 cursor-pointer"
                    onClick={() => navigate(`/journal-entries/${r.journalEntryId}`)}>
                    <TableCell className="text-xs text-muted-foreground whitespace-nowrap">{date(r.date)}</TableCell>
                    <TableCell>
                      <span className="font-medium text-primary hover:underline text-xs">{r.entryNumber}</span>
                    </TableCell>
                    <TableCell className="text-xs text-muted-foreground max-w-[300px] truncate">{r.description ?? '—'}</TableCell>
                    <TableCell className="text-right text-xs font-semibold text-emerald-600">
                      {Number(r.debit) ? money(r.debit) : ''}
                    </TableCell>
                    <TableCell className="text-right text-xs font-semibold">
                      {Number(r.credit) ? money(r.credit) : ''}
                    </TableCell>
                    <TableCell className="text-right text-xs font-bold pr-5">
                      {balanceCell(r.balance)}
                    </TableCell>
                  </TableRow>
                ))}
                </>
              )}
            </TableBody>
          </Table>
          {pages > 1 && (
            <div className="flex items-center justify-between border-t px-4 py-2 text-xs text-muted-foreground">
              <span>
                {tx('Lines {{a}}–{{b}} of {{n}}', {
                  a: (page - 1) * pageSize + 1,
                  b: Math.min(page * pageSize, total),
                  n: total,
                })}
              </span>
              <div className="flex gap-2">
                <Button variant="outline" size="sm" disabled={page <= 1} onClick={() => setPage(page - 1)}>
                  {tx('Previous')}
                </Button>
                <Button variant="outline" size="sm" disabled={page >= pages} onClick={() => setPage(page + 1)}>
                  {tx('Next')}
                </Button>
              </div>
            </div>
          )}
        </CardContent>
      </Card>
    </div>
  );
}
