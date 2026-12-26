/**
 * ADR-S106: the rates of the tills: what is in force, a new one, and the history with its approvals. POS Settings and
 * the Currency page show the same windows.
 *
 * A rate is never edited: a new one is entered with a reason, and (by default) waits for a second person.
 */
import { useEffect, useMemo, useState } from 'react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { largeRateChanges, rateChangePct, rateChangeText, rateText, type LargeRateChange } from '@/features/pos/till-currency';
import {
  useDecideTillRate, useEnterTillRate, useTillRateHistory, type TillCurrencySetupRow, type TillRateHistoryRow,
} from '@/features/pos/till-currency-api';
import { apiErrorMessage } from '@/lib/api-error';
import { companyInstant } from '@/lib/dates';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';

/** One entry of the rate history: its buy row and, when the currency has two rates, its sell row. */
interface RateEntry { key: string; buy?: TillRateHistoryRow; sell?: TillRateHistoryRow }

function rateEntries(rows: TillRateHistoryRow[]): RateEntry[] {
  const out = new Map<string, RateEntry>();
  for (const r of rows) {
    const key = `${r.currencyCode}|${r.effectiveAt}`;
    const entry = out.get(key) ?? { key };
    entry[r.side] = r;
    out.set(key, entry);
  }
  return [...out.values()];
}

/** Whether `now` is further from `before` than a rate may be without being confirmed. */
const farApart = (before: number | string | null | undefined, now: number | string | null | undefined, limitPct: number) =>
  Math.abs(rateChangePct(before, now) ?? 0) > limitPct;

/** The rate a currency is taken at and the one for change, or why the tills do not offer it yet. */
export function RateInForce({ currency, base }: { currency: TillCurrencySetupRow; base: string }) {
  if (!currency.buy) {
    return (
      <p className="text-sm font-semibold text-amber-700">
        {currency.pendingRates > 0 ? tx('Its rate waits for approval. Tills do not offer it yet.') : tx('No rate yet. Enter one before the tills can take it.')}
      </p>
    );
  }
  return (
    <p className="text-sm">
      <span dir="ltr">
        <span className="font-mono font-bold">1 {currency.currencyCode} = {rateText(currency.buy.rate)} {base}</span>
        {currency.rateMode === 'buy_sell' && currency.sell ? (
          <span className="text-muted-foreground"> · {tx('change and refunds at')} <span className="font-mono font-bold text-foreground">{rateText(currency.sell.rate)}</span></span>
        ) : null}
      </span>
    </p>
  );
}

/* ------------------------------------------------------------------ a new rate */

/** What is in force now, and how far the typed rate is from it. */
function RateNow({ now, typed, limitPct }: { now?: number | string; typed: string; limitPct: number }) {
  if (now == null) return null;
  const change = rateChangeText(now, typed);
  return (
    <p className={`mt-1 text-xs ${farApart(now, typed, limitPct) ? 'font-semibold text-amber-700' : 'text-muted-foreground'}`}>
      {tx('Now {{rate}}', { rate: rateText(now) })}{change ? <span dir="ltr"> · {change}</span> : null}
    </p>
  );
}

export function NewRateDialog({ currency, base, needsApproval, limitPct, onClose }: {
  currency: TillCurrencySetupRow; base: string; needsApproval: boolean; limitPct: number; onClose: () => void;
}) {
  const enter = useEnterTillRate();
  const two = currency.rateMode === 'buy_sell';
  const [buy, setBuy] = useState(currency.buy ? String(currency.buy.rate) : '');
  const [sell, setSell] = useState(currency.sell ? String(currency.sell.rate) : '');
  const [reason, setReason] = useState('');
  const [startsAt, setStartsAt] = useState('');
  const [err, setErr] = useState<string | null>(null);
  // The server refused the rate as far from the one in force: the next press says it is right. Another rate asks again.
  const [large, setLarge] = useState<LargeRateChange[]>([]);
  useEffect(() => setLarge([]), [buy, sell]);

  const submit = async () => {
    setErr(null);
    const b = Number(buy);
    const s = Number(sell);
    if (!(b > 0)) { setErr(tx('Enter the rate for taking payment.')); return; }
    if (two && !(s > 0)) { setErr(tx('Enter the rate for giving change.')); return; }
    if (two && s < b) { setErr(tx('The rate for giving change cannot be lower than the rate for taking payment.')); return; }
    if (reason.trim().length < 3) { setErr(tx('Say why the rate changes.')); return; }
    const at = startsAt ? new Date(startsAt) : null;
    if (at && Number.isNaN(at.getTime())) { setErr(tx('Check the start time.')); return; }
    try {
      const res: any = await enter.mutateAsync({
        currencyCode: currency.currencyCode, buyRate: b, sellRate: two ? s : undefined, reason: reason.trim(),
        // ADR-S105: the start time is typed on the company's clock, wherever this device is
        effectiveAt: at ? companyInstant(startsAt) : undefined,
        ...(large.length > 0 ? { confirmLargeChange: true } : {}),
      });
      notify.success(res?.status === 'pending'
        ? tx('Rate entered. It takes effect once another person approves it.')
        : tx('Rate entered. The tills use it from its start time.'));
      onClose();
    } catch (e) {
      const changes = largeRateChanges(e);
      if (changes.length > 0) setLarge(changes);
      else setErr(apiErrorMessage(e, tx('Could not enter the rate')));
    }
  };

  return (
    <Dialog open onOpenChange={(o) => { if (!o && !enter.isPending) onClose(); }}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('New {{ccy}} rate', { ccy: currency.currencyCode })}</DialogTitle>
          <DialogDescription>
            {tx('How many {{base}} one {{ccy}} is worth. Earlier rates stay on record; sales already made keep the rate they used.', { base, ccy: currency.currencyCode })}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <div>
            <Label htmlFor="till-rate-buy">{two ? tx('Taking payment: 1 {{ccy}} =', { ccy: currency.currencyCode }) : tx('1 {{ccy}} =', { ccy: currency.currencyCode })}</Label>
            <div className="flex items-center gap-2" dir="ltr">
              <Input id="till-rate-buy" type="number" min={0} step="any" inputMode="decimal" className="text-right font-mono" value={buy} onChange={(e) => setBuy(e.target.value)} autoFocus />
              <span className="text-sm font-bold">{base}</span>
            </div>
            <RateNow now={currency.buy?.rate} typed={buy} limitPct={limitPct} />
          </div>
          {two ? (
            <div>
              <Label htmlFor="till-rate-sell">{tx('Giving change and refunds: 1 {{ccy}} =', { ccy: currency.currencyCode })}</Label>
              <div className="flex items-center gap-2" dir="ltr">
                <Input id="till-rate-sell" type="number" min={0} step="any" inputMode="decimal" className="text-right font-mono" value={sell} onChange={(e) => setSell(e.target.value)} />
                <span className="text-sm font-bold">{base}</span>
              </div>
              <RateNow now={currency.sell?.rate} typed={sell} limitPct={limitPct} />
              <p className="mt-1 text-xs text-muted-foreground">{tx('Not lower than the rate for taking payment.')}</p>
            </div>
          ) : null}
          <div>
            <Label htmlFor="till-rate-reason">{tx('Reason')}</Label>
            <Input id="till-rate-reason" value={reason} onChange={(e) => setReason(e.target.value)} placeholder={tx('e.g. Market rate this morning')} />
          </div>
          <div>
            <Label htmlFor="till-rate-start">{tx('Starts at')} <span className="font-normal text-muted-foreground">{tx('(empty = now)')}</span></Label>
            <Input id="till-rate-start" type="datetime-local" value={startsAt} onChange={(e) => setStartsAt(e.target.value)} />
          </div>
          {needsApproval ? (
            <p className="rounded-md border border-slate-200 bg-slate-50 px-3 py-2 text-xs text-slate-600">
              {tx('This rate waits for another person\'s approval. The tills keep the present rate until then.')}
            </p>
          ) : null}
          {large.length > 0 ? (
            <div className="rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-900" role="alert" data-testid="rate-far-off">
              <p className="font-semibold">
                {large.every((c) => c.comparedWith === 'buyRate') ? tx('The two rates are far apart. Is this right?') : tx('This is far from the rate in force. Is it right?')}
              </p>
              <ul className="mt-1 space-y-0.5">
                {large.map((c) => (
                  <li key={c.side}>
                    {c.comparedWith === 'buyRate'
                      ? tx('Giving change {{rate}}, taking payment {{other}}', { rate: rateText(c.rate), other: rateText(c.other) })
                      : c.side === 'buy' ? tx('Taking payment: {{rate}} instead of {{other}}', { rate: rateText(c.rate), other: rateText(c.other) })
                        : tx('Giving change: {{rate}} instead of {{other}}', { rate: rateText(c.rate), other: rateText(c.other) })}
                    <span dir="ltr"> ({rateChangeText(c.other, c.rate)})</span>
                  </li>
                ))}
              </ul>
            </div>
          ) : null}
          {err ? <p className="text-sm text-rose-600" role="alert">{err}</p> : null}
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={onClose} disabled={enter.isPending}>{tx('Cancel')}</Button>
          <Button onClick={submit} disabled={enter.isPending} variant={large.length > 0 ? 'destructive' : 'default'}>
            {enter.isPending ? tx('Saving...') : large.length > 0 ? tx('It is right: enter it') : tx('Enter rate')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/* ------------------------------------------------------------------ rate history */

export function RateHistoryDialog({ code, base, limitPct, onClose }: { code: string; base: string; limitPct: number; onClose: () => void }) {
  const { data: rows = [], isLoading } = useTillRateHistory(code);
  const decide = useDecideTillRate();
  const canApprove = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.approve));
  const me = useAuthStore((s) => s.user?.id);
  const entries = useMemo(() => rateEntries(rows), [rows]);

  const act = async (entry: RateEntry, approve: boolean) => {
    const row = entry.buy ?? entry.sell;
    if (!row) return;
    try {
      await decide.mutateAsync({ id: row.id, approve });
      notify.success(approve ? tx('Rate approved') : tx('Rate rejected'));
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not save')));
    }
  };

  return (
    <Dialog open onOpenChange={(o) => { if (!o) onClose(); }}>
      <DialogContent className="max-h-[85vh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{tx('{{ccy}} rate history', { ccy: code })}</DialogTitle>
          <DialogDescription>{tx('Every rate ever entered, newest first. A rate is never changed or removed.')}</DialogDescription>
        </DialogHeader>
        {isLoading ? <p className="text-sm text-muted-foreground">{tx('Loading…')}</p> : entries.length === 0 ? (
          <p className="text-sm text-muted-foreground">{tx('No rate has been entered yet.')}</p>
        ) : (
          <ul className="divide-y divide-slate-100" data-testid="till-rate-history">
            {entries.map((e) => {
              const row = (e.buy ?? e.sell)!;
              const mine = !!me && row.enteredBy === me;
              const changes = [...new Set([rateChangeText(e.buy?.previousRate, e.buy?.rate), rateChangeText(e.sell?.previousRate, e.sell?.rate)])]
                .filter(Boolean).join(' / ');
              const far = farApart(e.buy?.previousRate, e.buy?.rate, limitPct) || farApart(e.sell?.previousRate, e.sell?.rate, limitPct);
              return (
                <li key={e.key} className="space-y-1 py-2.5 text-sm">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="font-mono font-bold" dir="ltr">
                      1 {code} = {e.buy ? rateText(e.buy.rate) : '—'} {base}
                      {e.sell ? <span className="font-normal text-muted-foreground"> · {tx('change at')} </span> : null}
                      {e.sell ? rateText(e.sell.rate) : null}
                    </span>
                    <span className={`rounded-full px-2 py-0.5 text-[11px] font-bold ${row.status === 'approved' ? 'bg-emerald-100 text-emerald-800'
                      : row.status === 'pending' ? 'bg-amber-100 text-amber-800' : 'bg-slate-100 text-slate-600'}`}>
                      {row.status === 'approved' ? tx('Approved') : row.status === 'pending' ? tx('Waits for approval') : tx('Rejected')}
                    </span>
                  </div>
                  <div className="text-xs text-muted-foreground">
                    {e.buy?.previousRate != null ? (
                      <span dir="ltr">
                        {tx('Before:')} {rateText(e.buy.previousRate)}{e.sell?.previousRate != null ? ` / ${rateText(e.sell.previousRate)}` : ''}
                        {changes ? <span className={far ? 'font-semibold text-amber-700' : undefined}> ({changes})</span> : null} ·{' '}
                      </span>
                    ) : null}
                    {tx('From')} {dateTime(row.inForceSince ?? row.effectiveAt)}
                    {' · '}{tx('Entered by')} {row.enteredByName ?? '—'}
                    {row.approvedByName ? <> · {row.status === 'rejected' ? tx('Rejected by') : tx('Approved by')} {row.approvedByName}</> : null}
                  </div>
                  {row.reason ? <div className="text-xs text-slate-700">{row.reason}</div> : null}
                  {row.status === 'pending' && canApprove ? (
                    mine ? (
                      <p className="text-xs text-amber-700">{tx('You entered this rate. Another person must approve it.')}</p>
                    ) : (
                      <div className="flex gap-2 pt-1">
                        <Button size="sm" onClick={() => act(e, true)} disabled={decide.isPending}>{tx('Approve')}</Button>
                        <Button size="sm" variant="outline" onClick={() => act(e, false)} disabled={decide.isPending}>{tx('Reject')}</Button>
                      </div>
                    )
                  ) : null}
                </li>
              );
            })}
          </ul>
        )}
        <DialogFooter><Button variant="ghost" onClick={onClose}>{tx('Close')}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
