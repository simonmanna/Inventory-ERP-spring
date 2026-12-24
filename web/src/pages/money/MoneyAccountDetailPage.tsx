import { useState } from 'react';
import { Link, useParams } from 'react-router';
import { ArrowDownLeft, ArrowLeft, ArrowLeftRight, ArrowUpRight, Loader2, Lock } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { useCashAccounts, useCashAccountTransactions, type CashAccount } from '@/features/accounting/api';
import { useMoneyActivity } from '@/features/money/api';
import { MoneyActivityList } from '@/components/money/MoneyActivityList';
import { MoneyOperationDialog, type MoneyOperationMode } from '@/components/money/MoneyOperationDialog';
import { AccountTypeIcon, CategoryBadge, LoadError, MoneyAmount, MoneySectionNav, Pager, StatCard, accountTypeLabel, useOrgTimezone } from '@/components/money/money-ui';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';

const unsigned = (v?: string | null) => (v == null ? v : v.replace(/^-/, ''));

/** A foreign account's figure in its own currency, with the book value in the company's currency under it. */
function LedgerAmount({ own, ownCurrency, book, currency, sign, className }: {
  own?: string | null; ownCurrency?: string | null; book: string; currency: string | null; sign?: 'in' | 'out'; className?: string;
}) {
  if (own == null) return <MoneyAmount value={book} currency={currency} sign={sign} className={className} />;
  return (
    <span className="inline-flex flex-col items-end">
      <MoneyAmount value={sign ? unsigned(own) : own} currency={ownCurrency} sign={sign} className={className} />
      <MoneyAmount value={book} currency={currency} muted className="text-xs font-normal" />
    </span>
  );
}

export function MoneyAccountDetailPage() {
  const { id } = useParams<{ id: string }>();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const [view, setView] = useState<'activity' | 'ledger'>('activity');
  const [page, setPage] = useState(1);
  const [ledgerPage, setLedgerPage] = useState(1);
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [op, setOp] = useState<MoneyOperationMode | null>(null);

  const timeZone = useOrgTimezone();
  const { data: accounts = [], isLoading: loadingAccounts, isError: accountsError, refetch: refetchAccounts, isFetching: fetchingAccounts } = useCashAccounts();
  const account = (accounts as CashAccount[]).find((a) => a.id === id);
  const activity = useMoneyActivity({ accountId: id, page, pageSize: 20 });
  const ledger = useCashAccountTransactions(view === 'ledger' ? id : undefined, { page: ledgerPage, pageSize: 25, from: from || undefined, to: to || undefined });

  if (loadingAccounts) {
    return <div className="flex h-48 items-center justify-center"><Loader2 className="h-6 w-6 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>;
  }
  if (accountsError) {
    return (
      <div className="mx-auto max-w-3xl space-y-3 p-4 md:p-6">
        <Link to="/accounts/cash-accounts/accounts" className="inline-flex min-h-[44px] items-center gap-1 text-sm text-primary hover:underline"><ArrowLeft className="h-4 w-4" aria-hidden /> {tx('All accounts')}</Link>
        <LoadError message={tx('This account could not be loaded. Check your connection and try again.')} onRetry={() => refetchAccounts()} retrying={fetchingAccounts} />
      </div>
    );
  }
  if (!account) {
    return (
      <div className="mx-auto max-w-3xl space-y-3 p-6">
        <Link to="/accounts/cash-accounts/accounts" className="inline-flex min-h-[44px] items-center gap-1 text-sm text-primary hover:underline"><ArrowLeft className="h-4 w-4" aria-hidden /> {tx('All accounts')}</Link>
        <p className="rounded-xl border bg-card p-6 text-sm text-muted-foreground">{tx('This account was not found, is inactive, or is not a money account.')}</p>
      </div>
    );
  }

  const drawer = (account.restrictions ?? []).includes('drawer') || !!account.cashRegister;
  const canMove = hasPermission(PERMISSIONS.treasury.transfer) && !drawer;
  const currency = account.baseCurrency ?? null;

  return (
    <div className="mx-auto w-full max-w-7xl space-y-5 p-4 md:p-6">
      <MoneySectionNav />
      <Link to="/accounts/cash-accounts/accounts" className="inline-flex min-h-[44px] items-center gap-1 text-sm text-primary hover:underline">
        <ArrowLeft className="h-4 w-4" aria-hidden /> {tx('All accounts')}
      </Link>

      <div className="flex flex-col gap-4 md:flex-row md:items-start md:justify-between">
        <div className="flex items-start gap-3">
          <AccountTypeIcon type={drawer ? 'drawers' : account.accountType} className="h-11 w-11" />
          <div>
            <h1 className="text-2xl font-semibold tracking-tight text-foreground">{account.name}</h1>
            <p className="text-sm text-muted-foreground">
              {accountTypeLabel(drawer ? 'drawers' : account.accountType)} · {account.code}
              {account.bankName ? ` · ${account.bankName}` : ''}{account.accountNumber ? ` · ${account.accountNumber}` : ''}
              {account.currencyCode ? ` · ${account.currencyCode}` : ''}
            </p>
          </div>
        </div>
        {canMove ? (
          <div className="grid grid-cols-2 gap-2 sm:flex sm:flex-wrap">
            <Button variant="outline" className="min-h-[44px]" onClick={() => setOp('in')}><ArrowDownLeft className="mr-2 h-4 w-4" /> {tx('Other money in')}</Button>
            <Button variant="outline" className="min-h-[44px]" onClick={() => setOp('out')}><ArrowUpRight className="mr-2 h-4 w-4" /> {tx('Other money out')}</Button>
            <Button className="col-span-2 min-h-[44px]" onClick={() => setOp('transfer')}><ArrowLeftRight className="mr-2 h-4 w-4" /> {tx('Transfer')}</Button>
          </div>
        ) : drawer ? (
          <p className="flex max-w-sm items-start gap-2 rounded-lg border bg-muted/40 p-3 text-xs text-muted-foreground">
            <Lock className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />
            {tx('Drawer cash moves only through register shifts: sales, cash in/out, banking and close.')} <Link to="/pos/cash-registers" className="font-medium text-primary hover:underline">{tx('Open registers')}</Link>
          </p>
        ) : null}
      </div>

      <div className="grid grid-cols-2 gap-3 sm:grid-cols-3">
        <div className="col-span-2 sm:col-span-1">
        <StatCard tone="primary" label={tx('Book balance{{v1}}', { v1: currency ? ` (${currency})` : '' })} value={<MoneyAmount value={account.balance} currency={currency} className={cn(Number(account.balance) < 0 && 'text-destructive')} />} hint={account.foreignBalance != null ? <>{tx('Balance in {{currency}}', { currency: account.currencyCode ?? '' })}: <MoneyAmount value={account.foreignBalance} currency={account.currencyCode} className="font-semibold text-foreground" /></> : account.lastActivityAt ? tx('Last activity {{v1}}', { v1: new Date(account.lastActivityAt).toLocaleString(undefined, { timeZone, dateStyle: 'medium', timeStyle: 'short' }) }) : tx('No activity yet')} />
        </div>
        <StatCard label={tx('In today')} value={<MoneyAmount value={account.todayIn ?? 0} currency={currency} className="text-emerald-700 dark:text-emerald-400" />} />
        <StatCard label={tx('Out today')} value={<MoneyAmount value={account.todayOut ?? 0} currency={currency} className="text-rose-700 dark:text-rose-400" />} />
      </div>

      <section aria-labelledby="acct-inflows" className="rounded-xl border bg-card p-4">
        <h2 id="acct-inflows" className="text-sm font-semibold text-foreground">{tx('What goes into this account')}</h2>
        <ul className="mt-2 space-y-1 text-sm">
          {(account.registers ?? []).map((r) => <li key={r.id}>{tx('Cash sales and cash-in/out of the')} <strong>{r.name}</strong> {tx('register shifts')}</li>)}
          {(account.posMethods ?? []).map((m) => (
            <li key={m.id}>{tx('POS payments by')} <strong>{m.label}</strong>{!m.isActive ? <span className="text-muted-foreground"> {tx('(hidden at the till)')}</span> : null}</li>
          ))}
          {!(account.registers ?? []).length && !(account.posMethods ?? []).length ? (
            <li className="text-muted-foreground">{tx('No POS payment method or register uses this account. Money arrives through receipts, transfers, settlements or manual entries.')}</li>
          ) : null}
        </ul>
        <Link to="/settings/payment-methods" className="mt-1 inline-flex min-h-[44px] items-center text-xs font-medium text-primary hover:underline">{tx('Change payment method links')}</Link>
      </section>

      <div className="flex gap-1 overflow-x-auto border-b" role="tablist" aria-label={tx('Account history view')}>
        {(['activity', 'ledger'] as const).map((v) => (
          <button
            key={v}
            type="button"
            role="tab"
            aria-selected={view === v}
            onClick={() => setView(v)}
            className={cn('min-h-[44px] shrink-0 border-b-2 px-3 text-sm font-medium focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring',
              view === v ? 'border-primary text-foreground' : 'border-transparent text-muted-foreground hover:text-foreground')}
          >
            {v === 'activity' ? tx('Activity') : tx('Ledger & running balance')}
          </button>
        ))}
      </div>

      {view === 'ledger' ? (
        <div className="flex flex-wrap items-end gap-3">
          <div className="space-y-1">
            <Label htmlFor="ledger-from">{tx('From')}</Label>
            <Input id="ledger-from" type="date" max={to || undefined} value={from} onChange={(e) => { setFrom(e.target.value); setLedgerPage(1); }} />
          </div>
          <div className="space-y-1">
            <Label htmlFor="ledger-to">{tx('To')}</Label>
            <Input id="ledger-to" type="date" min={from || undefined} value={to} onChange={(e) => { setTo(e.target.value); setLedgerPage(1); }} />
          </div>
        </div>
      ) : null}

      {view === 'activity' ? (
        activity.isLoading ? (
          <div className="flex h-32 items-center justify-center"><Loader2 className="h-5 w-5 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>
        ) : activity.isError ? (
          <LoadError message={tx('Activity for this account could not be loaded.')} onRetry={() => activity.refetch()} retrying={activity.isFetching} />
        ) : (
          <>
            <MoneyActivityList rows={activity.data?.data ?? []} emptyText={tx('No activity on this account yet.')} />
            {activity.data && activity.data.totalPages > 1 ? (
              <Pager page={page} totalPages={activity.data.totalPages} onChange={setPage} />
            ) : null}
          </>
        )
      ) : ledger.isError ? (
        <LoadError message={tx('The ledger for this account could not be loaded.')} onRetry={() => ledger.refetch()} retrying={ledger.isFetching} />
      ) : ledger.isLoading || !ledger.data ? (
        <div className="flex h-32 items-center justify-center"><Loader2 className="h-5 w-5 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>
      ) : ledger.data.data.length === 0 ? (
        <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground">{from || to ? tx('No ledger lines in these dates.') : tx('No ledger lines yet.')}</p>
      ) : (
        <>
          {/* Phones: one card per ledger line, balance kept visible. */}
          <ul className="divide-y rounded-xl border bg-card md:hidden" aria-label={tx('Ledger lines')}>
            {ledger.data.data.map((t) => {
              const isIn = Number(t.baseDebit) > 0;
              return (
                <li key={t.id}>
                  <Link to={`/journal-entries/${t.journalEntryId}`} className="flex min-h-[64px] items-start gap-3 px-3 py-3 active:bg-muted/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring">
                    <span className="min-w-0 flex-1 space-y-1">
                      {t.category ? <CategoryBadge category={t.category} label={t.categoryLabel ?? t.category} /> : null}
                      <span className="block truncate text-sm text-foreground">{t.description || t.entryNumber}</span>
                      <span className="block text-xs tabular-nums text-muted-foreground">{new Date(t.postingDate).toLocaleDateString(undefined, { timeZone, dateStyle: 'medium' })}</span>
                    </span>
                    <span className="shrink-0 text-right">
                      <LedgerAmount own={t.foreignAmount} ownCurrency={account.currencyCode} book={isIn ? t.baseDebit : t.baseCredit} currency={currency} sign={isIn ? 'in' : 'out'} className={cn('font-semibold', isIn ? 'text-emerald-700 dark:text-emerald-400' : 'text-rose-700 dark:text-rose-400')} />
                      <span className="mt-1 block text-xs text-muted-foreground">{tx('Balance')} <LedgerAmount own={t.foreignRunningBalance} ownCurrency={account.currencyCode} book={t.runningBalance} currency={currency} /></span>
                    </span>
                  </Link>
                </li>
              );
            })}
          </ul>
          <div className="hidden overflow-x-auto rounded-xl border bg-card md:block">
            <table className="w-full text-sm">
              <thead>
                <tr className="border-b text-left text-xs text-muted-foreground">
                  <th className="px-3 py-2 font-medium">{tx('Date')}</th>
                  <th className="px-3 py-2 font-medium">{tx('Type')}</th>
                  <th className="px-3 py-2 font-medium">{tx('Description')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('In')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Out')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Balance')}</th>
                </tr>
              </thead>
              <tbody>
                {ledger.data.data.map((t) => (
                  <tr key={t.id} className="border-b last:border-0 hover:bg-muted/40">
                    <td className="whitespace-nowrap px-3 py-2.5 tabular-nums">{new Date(t.postingDate).toLocaleDateString(undefined, { timeZone })}</td>
                    <td className="px-3 py-2.5">{t.category ? <CategoryBadge category={t.category} label={t.categoryLabel ?? t.category} /> : null}</td>
                    <td className="max-w-[280px] truncate px-3 py-2.5" title={t.description ?? undefined}>
                      <Link to={`/journal-entries/${t.journalEntryId}`} className="hover:underline">{t.description || t.entryNumber}</Link>
                    </td>
                    <td className="px-3 py-2.5 text-right">{Number(t.baseDebit) > 0 ? <LedgerAmount own={unsigned(t.foreignAmount)} ownCurrency={account.currencyCode} book={t.baseDebit} currency={currency} className="text-emerald-700 dark:text-emerald-400" /> : ''}</td>
                    <td className="px-3 py-2.5 text-right">{Number(t.baseCredit) > 0 ? <LedgerAmount own={unsigned(t.foreignAmount)} ownCurrency={account.currencyCode} book={t.baseCredit} currency={currency} className="text-rose-700 dark:text-rose-400" /> : ''}</td>
                    <td className="px-3 py-2.5 text-right font-medium"><LedgerAmount own={t.foreignRunningBalance} ownCurrency={account.currencyCode} book={t.runningBalance} currency={currency} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {ledger.data.totalPages > 1 ? <Pager page={ledgerPage} totalPages={ledger.data.totalPages} onChange={setLedgerPage} /> : null}
        </>
      )}

      {op ? <MoneyOperationDialog mode={op} open={!!op} onClose={() => setOp(null)} defaultAccountId={account.id} /> : null}
    </div>
  );
}

