import { useEffect, useMemo, useState } from 'react';
import { Link, useSearchParams } from 'react-router';
import { ExternalLink, Info, Landmark, Loader2 } from 'lucide-react';
import { toast } from 'sonner';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { useSettleTender, useSettlementHistory, useSettlementSources, type SettlementSource } from '@/features/money/api';
import { apiErrorMessage } from '@/lib/api-error';
import { AccountTypeIcon, EmptyState, LoadError, MoneyAmount, MoneyPage, Pager, formatAmount, useOrgTimezone, useOrgToday } from '@/components/money/money-ui';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { tx } from '@/lib/i18n/tx';
import { companyInstant } from '@/lib/dates';

function SettleDialog({
  source, open, onClose, destinations, feeAccounts, currency,
}: {
  source: SettlementSource | null;
  open: boolean;
  onClose: () => void;
  destinations: { id: string; code: string; name: string }[];
  feeAccounts: { id: string; code: string; name: string }[];
  currency: string | null;
}) {
  const settle = useSettleTender();
  const today = useOrgToday();
  const [step, setStep] = useState<'form' | 'review'>('form');
  const [destinationId, setDestinationId] = useState('');
  const [amount, setAmount] = useState('');
  const [fee, setFee] = useState('0');
  const [feeAccountId, setFeeAccountId] = useState('');
  const [reference, setReference] = useState('');
  const [date, setDate] = useState(today);

  useEffect(() => {
    if (!open || !source) return;
    setStep('form');
    setDestinationId(destinations.length === 1 ? destinations[0].id : '');
    setAmount(Number(source.suggestedAmount) > 0 ? String(Number(source.suggestedAmount)) : '');
    setFee('0'); setFeeAccountId(''); setReference(''); setDate(today);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, source, destinations]);

  if (!source) return null;
  const gross = Number(amount);
  const feeN = Number(fee) || 0;
  const net = gross - feeN;
  const overBalance = gross > Number(source.balance);
  const valid = gross > 0 && !overBalance && feeN >= 0 && feeN < gross && !!destinationId && !!reference.trim() && !!date && (feeN === 0 || !!feeAccountId);
  const dest = destinations.find((d) => d.id === destinationId);
  const fmt = (v: number | string) => formatAmount(v, currency);

  const submit = async () => {
    try {
      await settle.mutateAsync({
        sourceAccountId: source.accountId,
        destinationAccountId: destinationId,
        grossAmount: gross,
        feeAmount: feeN || undefined,
        feeAccountId: feeN ? feeAccountId : undefined,
        reference: reference.trim(),
        // Today's settlement is stamped now; an earlier statement date at midday so it stays on that day.
        settledAt: date === today ? new Date().toISOString() : companyInstant(`${date}T12:00:00`),
      });
      toast.success(tx('Settlement recorded'));
      onClose();
    } catch (err) {
      toast.error(apiErrorMessage(err, 'The settlement was not recorded. Keep the provider reference and check history before retrying.'));
    }
  };

  return (
    <Dialog open={open} onOpenChange={(v) => { if (!v && !settle.isPending) onClose(); }}>
      <DialogContent className="max-h-[92vh] overflow-y-auto sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>{tx('Settle')} {source.accountName} {tx('to the bank')}</DialogTitle>
          <DialogDescription>{tx('Record money the provider paid into your bank. Use the date and reference on the provider statement.')}</DialogDescription>
        </DialogHeader>

        {step === 'form' ? (
          <form className="space-y-4" onSubmit={(e) => { e.preventDefault(); if (valid) setStep('review'); }}>
            <div className="space-y-1.5">
              <Label htmlFor="settle-dest">{tx('Bank that received the money')}</Label>
              <select id="settle-dest" required className="min-h-[44px] w-full rounded-md border bg-background px-3 text-sm" value={destinationId} onChange={(e) => setDestinationId(e.target.value)}>
                <option value="">{destinations.length ? tx('Choose bank account') : tx('No bank account — add one under Accounts')}</option>
                {destinations.map((d) => <option key={d.id} value={d.id}>{d.name} · {d.code}</option>)}
              </select>
            </div>
            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="settle-amount">{tx('Amount settled')}{currency ? ` (${currency})` : ''}</Label>
                <Input id="settle-amount" type="number" inputMode="decimal" min="0.01" step="0.01" required value={amount} onChange={(e) => setAmount(e.target.value)} />
                <p className={overBalance ? 'text-xs font-medium text-destructive' : 'text-xs text-muted-foreground'}>
                  {overBalance ? tx('More than the provider account holds: ') : tx('Balance on provider account: ')}{fmt(source.balance)}
                </p>
              </div>
              <div className="space-y-1.5">
                <Label htmlFor="settle-fee">{tx('Provider fee')}</Label>
                <Input id="settle-fee" type="number" inputMode="decimal" min="0" step="0.01" value={fee} onChange={(e) => setFee(e.target.value)} />
              </div>
            </div>
            {Number(source.suggestedAmount) > 0 ? (
              <p className="flex items-start gap-2 rounded-lg bg-muted/50 p-2 text-xs text-muted-foreground">
                <Info className="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden />
                {tx('Suggested amount')} {fmt(source.suggestedAmount)} {tx('comes from recorded POS receipts since the last settlement. Verify against the provider statement before posting.')}
              </p>
            ) : null}
            {feeN > 0 ? (
              <div className="space-y-1.5">
                <Label htmlFor="settle-fee-acct">{tx('Record the fee as')}</Label>
                <select id="settle-fee-acct" required className="min-h-[44px] w-full rounded-md border bg-background px-3 text-sm" value={feeAccountId} onChange={(e) => setFeeAccountId(e.target.value)}>
                  <option value="">{tx('Choose expense account')}</option>
                  {feeAccounts.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}
                </select>
              </div>
            ) : null}
            <div className="rounded-lg border p-3 text-sm">
              <div className="flex justify-between"><span className="text-muted-foreground">{tx('Bank receives')}</span><strong>{gross > 0 ? fmt(net) : '—'}</strong></div>
              {feeN >= gross && gross > 0 ? <p className="mt-1 text-xs text-destructive">{tx('The fee must be less than the amount settled.')}</p> : null}
            </div>
            <div className="grid gap-4 sm:grid-cols-2">
              <div className="space-y-1.5">
                <Label htmlFor="settle-ref">{tx('Provider reference')}</Label>
                <Input id="settle-ref" required value={reference} onChange={(e) => setReference(e.target.value)} placeholder={tx('Statement / batch ID')} />
              </div>
              <div className="space-y-1.5">
                <Label htmlFor="settle-date">{tx('Settlement date')}</Label>
                <Input id="settle-date" type="date" required max={today} value={date} onChange={(e) => setDate(e.target.value)} />
              </div>
            </div>
            <DialogFooter className="gap-2">
              <Button type="button" variant="ghost" className="min-h-[44px]" onClick={onClose}>{tx('Cancel')}</Button>
              <Button type="submit" className="min-h-[44px]" disabled={!valid}>{tx('Review')}</Button>
            </DialogFooter>
          </form>
        ) : (
          <div className="space-y-4">
            <div className="flex gap-3 rounded-lg border bg-muted/40 p-4 text-sm">
              <Info className="mt-0.5 h-4 w-4 shrink-0 text-primary" aria-hidden />
              <p>
                {fmt(gross)} {tx('leaves')} {source.accountName}. {dest?.name} {tx('receives')} {fmt(net)}
                {feeN > 0 ? <> {tx('and the')} {fmt(feeN)} {tx('fee is recorded as an expense (money that leaves the business)')}</> : null}{tx('. Reference')} {reference}{tx(', dated')} {date}.
              </p>
            </div>
            <DialogFooter className="gap-2">
              <Button type="button" variant="ghost" onClick={() => setStep('form')} disabled={settle.isPending}>{tx('Back')}</Button>
              <Button type="button" onClick={submit} disabled={settle.isPending}>
                {settle.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : null} {tx('Confirm settlement')}
              </Button>
            </DialogFooter>
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}

export function MoneySettlementsPage() {
  const [params, setParams] = useSearchParams();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const allowed = hasPermission(PERMISSIONS.cashSession.reconcile);
  const { data, isLoading, isError, refetch } = useSettlementSources(allowed);
  const sourceFilter = params.get('source') ?? '';
  const [page, setPage] = useState(1);
  const timeZone = useOrgTimezone();
  const history = useSettlementHistory({ sourceAccountId: sourceFilter || undefined, page });
  const [settling, setSettling] = useState<SettlementSource | null>(null);
  const currency = data?.currencyCode ?? null;
  const filterName = useMemo(() => data?.sources.find((s) => s.accountId === sourceFilter)?.accountName, [data, sourceFilter]);

  return (
    <MoneyPage
      title={tx('Settlements')}
      description={tx('Card and mobile-money payments wait on the provider account until the provider pays them into your bank.')}
    >
      {isLoading ? (
        <div className="flex h-40 items-center justify-center"><Loader2 className="h-6 w-6 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>
      ) : isError || !data ? (
        <LoadError message={tx('Settlement accounts could not be loaded.')} onRetry={() => refetch()} />
      ) : data.sources.length === 0 ? (
        <EmptyState icon={Landmark} title={tx('No card or mobile-money account to settle')}>
          {tx('Connect card or mobile-money payment methods to their receiving accounts in')} <Link to="/settings/payment-methods" className="font-medium text-primary hover:underline">{tx('Settings → Payment methods')}</Link>.
        </EmptyState>
      ) : (
        <section aria-label={tx('Accounts to settle')} className="grid gap-3 md:grid-cols-2 xl:grid-cols-3">
          {data.sources.map((s) => (
            <article key={s.accountId} className="flex flex-col gap-3 rounded-xl border bg-card p-4 shadow-sm">
              <div className="flex items-start gap-3">
                <AccountTypeIcon type={s.accountType} />
                <div className="min-w-0">
                  <h2 className="font-semibold text-foreground">{s.accountName}</h2>
                  <div className="mt-1 flex flex-wrap gap-1">
                    {s.methods.map((m) => <span key={m.id} className="rounded-full border px-2 py-0.5 text-[11px]">{m.label}</span>)}
                  </div>
                </div>
              </div>
              {s.directToBank ? (
                <p className="rounded-md border border-rose-200 bg-rose-50 px-2 py-1.5 text-xs text-rose-900" data-testid="direct-to-bank">
                  {tx('This method posts straight to a bank account. The bank pays in net of fees and later, so the bank statement will not match. Point the method at a clearing account instead.')}
                </p>
              ) : null}
              <dl className="grid grid-cols-[1fr_auto] gap-y-1 text-sm">
                <dt className="text-muted-foreground">{tx('Balance on provider account')}</dt>
                <dd className="text-right font-semibold"><MoneyAmount value={s.balance} currency={currency} /></dd>
                <dt className="text-muted-foreground">{tx('POS receipts since last settlement')}</dt>
                <dd className="text-right"><MoneyAmount value={s.posReceiptsSinceLastSettlement} currency={currency} /></dd>
                <dt className="text-muted-foreground">{tx('Last settlement')}</dt>
                <dd className="text-right">{s.lastSettledAt ? new Date(s.lastSettledAt).toLocaleDateString(undefined, { timeZone, dateStyle: 'medium' }) : tx('None recorded')}</dd>
              </dl>
              <div className="mt-auto flex flex-wrap gap-2">
                <Button className="min-h-[44px] flex-1" disabled={Number(s.balance) <= 0} onClick={() => setSettling(s)}>{tx('Settle to bank')}</Button>
                <Button variant="outline" className="min-h-[44px]" onClick={() => { const n = new URLSearchParams(params); if (sourceFilter === s.accountId) n.delete('source'); else n.set('source', s.accountId); setParams(n, { replace: true }); setPage(1); }}>
                  {sourceFilter === s.accountId ? tx('All history') : tx('History')}
                </Button>
              </div>
            </article>
          ))}
        </section>
      )}

      <section aria-labelledby="settlement-history" className="space-y-2">
        <h2 id="settlement-history" className="text-base font-semibold text-foreground">
          {tx('Settlement history')}{filterName ? ` — ${filterName}` : ''}
        </h2>
        {history.isLoading ? (
          <div className="flex h-24 items-center justify-center"><Loader2 className="h-5 w-5 animate-spin text-muted-foreground" aria-label={tx('Loading')} /></div>
        ) : history.isError ? (
          <LoadError message={tx('Settlement history could not be loaded.')} onRetry={() => history.refetch()} retrying={history.isFetching} />
        ) : !history.data?.data.length ? (
          <p className="rounded-xl border bg-card p-6 text-center text-sm text-muted-foreground">{tx('No settlements recorded yet.')}</p>
        ) : (
          <>
          {/* Phones: one card per settlement. */}
          <ul className="divide-y rounded-xl border bg-card md:hidden" aria-label={tx('Settlement history')}>
            {history.data.data.map((r) => (
              <li key={r.id} className="space-y-2 px-3 py-3 text-sm">
                <div className="flex items-start justify-between gap-3">
                  <div className="min-w-0">
                    <p className="truncate font-medium text-foreground">{r.source.name} → {r.destination.name}</p>
                    <p className="text-xs tabular-nums text-muted-foreground">{new Date(r.settledAt).toLocaleDateString(undefined, { timeZone, dateStyle: 'medium' })} · <span className="font-mono">{r.reference}</span></p>
                  </div>
                  <div className="shrink-0 text-right">
                    <MoneyAmount value={r.netAmount} currency={currency} className="font-semibold" />
                    <p className="text-xs text-muted-foreground">{tx('Bank received')}</p>
                  </div>
                </div>
                <dl className="grid grid-cols-2 gap-x-3 text-xs">
                  <dt className="text-muted-foreground">{tx('Settled')}</dt><dd className="text-right"><MoneyAmount value={r.grossAmount} currency={currency} /></dd>
                  <dt className="text-muted-foreground">{tx('Fee')}</dt><dd className="text-right">{Number(r.feeAmount) > 0 ? <MoneyAmount value={r.feeAmount} currency={currency} /> : '—'}</dd>
                </dl>
                <div className="flex flex-wrap items-center gap-x-3 text-xs">
                  {r.session ? <span className="text-muted-foreground">{r.session.registerName} {tx('shift')}</span> : null}
                  {r.journalEntryId ? <Link to={`/journal-entries/${r.journalEntryId}`} className="inline-flex min-h-[44px] items-center gap-1 font-medium text-primary hover:underline">{tx('Journal entry')} <ExternalLink className="h-3 w-3" aria-hidden /></Link> : null}
                </div>
              </li>
            ))}
          </ul>
          <div className="hidden overflow-x-auto rounded-xl border bg-card md:block">
            <table className="w-full text-sm">
              <thead>
                <tr className="border-b text-left text-xs text-muted-foreground">
                  <th className="px-3 py-2 font-medium">{tx('Date')}</th>
                  <th className="px-3 py-2 font-medium">{tx('From → To')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Settled')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Fee')}</th>
                  <th className="px-3 py-2 text-right font-medium">{tx('Bank received')}</th>
                  <th className="px-3 py-2 font-medium">{tx('Reference')}</th>
                  <th className="px-3 py-2 font-medium">{tx('Links')}</th>
                </tr>
              </thead>
              <tbody>
                {history.data.data.map((r) => (
                  <tr key={r.id} className="border-b last:border-0">
                    <td className="whitespace-nowrap px-3 py-2 tabular-nums">{new Date(r.settledAt).toLocaleDateString(undefined, { timeZone })}</td>
                    <td className="px-3 py-2">{r.source.name} → {r.destination.name}</td>
                    <td className="px-3 py-2 text-right"><MoneyAmount value={r.grossAmount} currency={currency} /></td>
                    <td className="px-3 py-2 text-right">{Number(r.feeAmount) > 0 ? <MoneyAmount value={r.feeAmount} currency={currency} /> : '—'}</td>
                    <td className="px-3 py-2 text-right font-medium"><MoneyAmount value={r.netAmount} currency={currency} /></td>
                    <td className="px-3 py-2 font-mono text-xs">{r.reference}</td>
                    <td className="px-3 py-2 text-xs">
                      {r.session ? <span className="mr-2 text-muted-foreground">{r.session.registerName} {tx('shift')}</span> : null}
                      {r.journalEntryId ? <Link to={`/journal-entries/${r.journalEntryId}`} className="inline-flex items-center gap-1 text-primary hover:underline">{tx('Entry')} <ExternalLink className="h-3 w-3" aria-hidden /></Link> : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          </>
        )}
        {history.data && history.data.totalPages > 1 && !history.isError ? (
          <Pager page={page} totalPages={history.data.totalPages} onChange={setPage} />
        ) : null}
      </section>

      <SettleDialog
        source={settling}
        open={!!settling}
        onClose={() => setSettling(null)}
        destinations={data?.destinations ?? []}
        feeAccounts={data?.feeAccounts ?? []}
        currency={currency}
      />
    </MoneyPage>
  );
}
