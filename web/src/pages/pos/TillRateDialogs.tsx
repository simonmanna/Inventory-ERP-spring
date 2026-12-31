/**
 * ADR-S106: the rates of the tills: what is in force, a new one, and the history with its approvals. The page Exchange
 * Rates of the POS and the Currency page show the same windows.
 *
 * Rates are typed and shown per 1 unit of the stronger currency (`perBaseUnit`); what is sent and stored is always the
 * value of 1 unit of the other currency.
 *
 * A rate is never edited: a new one is entered with a reason, and (by default) waits for a second person.
 */
import { useEffect, useMemo, useState } from 'react';
import { ArrowLeftRight } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import {
  largeRateChanges, perBaseUnit, quotedRate, rateChangePct, rateChangeText, rateText, shownRate, storedFromPerBase, type LargeRateChange,
} from '@/features/pos/till-currency';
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
export interface RateEntry { key: string; buy?: TillRateHistoryRow; sell?: TillRateHistoryRow }

export function rateEntries(rows: TillRateHistoryRow[]): RateEntry[] {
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
export const farApart = (before: number | string | null | undefined, now: number | string | null | undefined, limitPct: number) =>
  Math.abs(rateChangePct(before, now) ?? 0) > limitPct;

/** The rate a currency is taken at and the one for change, or why the tills do not offer it yet. `heading`: as the title of its currency. */
export function RateInForce({ currency, base, heading }: { currency: TillCurrencySetupRow; base: string; heading?: boolean }) {
  if (!currency.buy) {
    return (
      <p className="text-sm font-semibold text-amber-700">
        {currency.pendingRates > 0 ? tx('Its rate waits for approval. Tills do not offer it yet.') : tx('No rate yet. Enter one before the tills can take it.')}
      </p>
    );
  }
  const perBase = perBaseUnit(currency.buy.rate);
  const buy = quotedRate(currency.buy.rate, currency.currencyCode, base, perBase);
  return (
    <p className={heading ? 'text-base' : 'text-sm'}>
      {heading ? <span className="font-bold">{tx('Exchange Rate:')} </span> : null}
      <span dir="ltr">
        <span className="font-mono font-bold">1 {buy.one} = {buy.rate} {buy.other}</span>
        {currency.rateMode === 'buy_sell' && currency.sell ? (
          <span className="text-muted-foreground"> · {tx('change and refunds at')} <span className="font-mono font-bold text-foreground">{rateText(shownRate(currency.sell.rate, perBase))}</span></span>
        ) : null}
      </span>
    </p>
  );
}

/* ------------------------------------------------------------------ a new rate */

/** Companies that keep their books in one of these expect "1 USD = …" also before a first rate says which way round. */
const STRONG = ['USD', 'EUR', 'GBP'];

/** A rate as text to type over: no thousands separators. */
const typedRate = (rate: number | string | null | undefined, perBase: boolean): string => String(shownRate(rate, perBase) ?? '');

/** What a typed rate is stored as; 0 when it is none. */
const storedRate = (typed: string, perBase: boolean): number => (perBase ? storedFromPerBase(typed) : Number(typed) || 0);

/** What is in force now, and how far the typed rate is from it. The limit is measured as the server does, on what is stored. */
function RateNow({ now, typed, perBase, limitPct }: { now?: number | string; typed: string; perBase: boolean; limitPct: number }) {
  if (now == null) return null;
  const shown = shownRate(now, perBase);
  const change = rateChangeText(shown, typed);
  return (
    <p className={`mt-1 text-xs ${farApart(now, storedRate(typed, perBase), limitPct) ? 'font-semibold text-amber-700' : 'text-muted-foreground'}`}>
      {tx('Now {{rate}}', { rate: rateText(shown) })}{change ? <span dir="ltr"> · {change}</span> : null}
    </p>
  );
}

export function NewRateDialog({ currency, base, needsApproval, limitPct, onClose }: {
  currency: TillCurrencySetupRow; base: string; needsApproval: boolean; limitPct: number; onClose: () => void;
}) {
  const enter = useEnterTillRate();
  const two = currency.rateMode === 'buy_sell';
  const code = currency.currencyCode;
  const [perBase, setPerBase] = useState(currency.buy ? perBaseUnit(currency.buy.rate) : STRONG.includes(base) && !STRONG.includes(code));
  const [buy, setBuy] = useState(typedRate(currency.buy?.rate, perBase));
  const [sell, setSell] = useState(typedRate(currency.sell?.rate, perBase));
  /** The rate is typed as "1 `one` = … `other`". */
  const [one, other] = perBase ? [base, code] : [code, base];
  const [reason, setReason] = useState('');
  const [startsAt, setStartsAt] = useState('');
  const [err, setErr] = useState<string | null>(null);
  // The server refused the rate as far from the one in force: the next press says it is right. Another rate asks again.
  const [large, setLarge] = useState<LargeRateChange[]>([]);
  useEffect(() => setLarge([]), [buy, sell]);

  /** Write the rate the other way round, with what is typed so far. */
  const turnRound = () => {
    const next = !perBase;
    const turned = (typed: string) => {
      const stored = storedRate(typed, perBase);
      return stored > 0 ? typedRate(stored, next) : '';
    };
    setBuy(turned(buy));
    setSell(turned(sell));
    setPerBase(next);
    setErr(null);
  };

  const submit = async () => {
    setErr(null);
    const b = Number(buy);
    const s = Number(sell);
    if (!(b > 0)) { setErr(tx('Enter the rate for taking payment.')); return; }
    if (two && !(s > 0)) { setErr(tx('Enter the rate for giving change.')); return; }
    // Change is never worth less than the same money was when it came in: per 1 of our own currency that is fewer units.
    if (two && !perBase && s < b) { setErr(tx('The rate for giving change cannot be lower than the rate for taking payment.')); return; }
    if (two && perBase && s > b) { setErr(tx('The rate for giving change cannot be higher than the rate for taking payment.')); return; }
    const buyRate = storedRate(buy, perBase);
    const sellRate = two ? storedRate(sell, perBase) : undefined;
    if (!(buyRate > 0) || (two && !(sellRate! > 0))) { setErr(tx('This rate is too large. Check it.')); return; }
    if (reason.trim().length < 3) { setErr(tx('Say why the rate changes.')); return; }
    const at = startsAt ? new Date(startsAt) : null;
    if (at && Number.isNaN(at.getTime())) { setErr(tx('Check the start time.')); return; }
    try {
      const res: any = await enter.mutateAsync({
        currencyCode: code, buyRate, sellRate, reason: reason.trim(),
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
          <DialogTitle>{tx('New {{ccy}} rate', { ccy: code })}</DialogTitle>
          <DialogDescription>
            {tx('How many {{base}} one {{ccy}} is worth. Earlier rates stay on record; sales already made keep the rate they used.', { base: other, ccy: one })}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <div>
            <Label htmlFor="till-rate-buy">{two ? tx('Taking payment: 1 {{ccy}} =', { ccy: one }) : tx('1 {{ccy}} =', { ccy: one })}</Label>
            <div className="flex items-center gap-2" dir="ltr">
              <Input id="till-rate-buy" type="number" min={0} step="any" inputMode="decimal" className="text-right font-mono" value={buy} onChange={(e) => setBuy(e.target.value)} autoFocus />
              <span className="text-sm font-bold">{other}</span>
            </div>
            <RateNow now={currency.buy?.rate} typed={buy} perBase={perBase} limitPct={limitPct} />
          </div>
          {two ? (
            <div>
              <Label htmlFor="till-rate-sell">{tx('Giving change and refunds: 1 {{ccy}} =', { ccy: one })}</Label>
              <div className="flex items-center gap-2" dir="ltr">
                <Input id="till-rate-sell" type="number" min={0} step="any" inputMode="decimal" className="text-right font-mono" value={sell} onChange={(e) => setSell(e.target.value)} />
                <span className="text-sm font-bold">{other}</span>
              </div>
              <RateNow now={currency.sell?.rate} typed={sell} perBase={perBase} limitPct={limitPct} />
              <p className="mt-1 text-xs text-muted-foreground">{perBase ? tx('Not higher than the rate for taking payment.') : tx('Not lower than the rate for taking payment.')}</p>
            </div>
          ) : null}
          <Button type="button" size="sm" variant="ghost" className="-mt-1 h-7 px-2 text-xs" onClick={turnRound} data-testid="turn-rate-round">
            <ArrowLeftRight className="me-1 h-3.5 w-3.5" />{tx('Enter it as 1 {{ccy}} = … {{other}}', { ccy: other, other: one })}
          </Button>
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
                      ? tx('Giving change {{rate}}, taking payment {{other}}', { rate: rateText(shownRate(c.rate, perBase)), other: rateText(shownRate(c.other, perBase)) })
                      : c.side === 'buy' ? tx('Taking payment: {{rate}} instead of {{other}}', { rate: rateText(shownRate(c.rate, perBase)), other: rateText(shownRate(c.other, perBase)) })
                        : tx('Giving change: {{rate}} instead of {{other}}', { rate: rateText(shownRate(c.rate, perBase)), other: rateText(shownRate(c.other, perBase)) })}
                    <span dir="ltr"> ({rateChangeText(shownRate(c.other, perBase), shownRate(c.rate, perBase))})</span>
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

export function RateStatus({ status, inUse }: { status: string; inUse?: boolean }) {
  return (
    <span className={`whitespace-nowrap rounded-full px-2 py-0.5 text-[11px] font-bold ${status === 'approved' ? 'bg-emerald-100 text-emerald-800'
      : status === 'pending' ? 'bg-amber-100 text-amber-800' : 'bg-slate-100 text-slate-600'}`}>
      {inUse ? tx('In use now') : status === 'approved' ? tx('Approved') : status === 'pending' ? tx('Waits for approval') : tx('Rejected')}
    </span>
  );
}

/** Approve or reject a rate that waits, for a second person with the right to. */
export function RateDecision({ entry }: { entry: RateEntry }) {
  const decide = useDecideTillRate();
  const canApprove = useAuthStore((s) => s.hasPermission(PERMISSIONS.currency.approve));
  const me = useAuthStore((s) => s.user?.id);
  const row = (entry.buy ?? entry.sell)!;
  if (row.status !== 'pending' || !canApprove) return null;
  if (me && row.enteredBy === me) {
    return <p className="text-xs text-amber-700">{tx('You entered this rate. Another person must approve it.')}</p>;
  }
  const act = async (approve: boolean) => {
    try {
      await decide.mutateAsync({ id: row.id, approve });
      notify.success(approve ? tx('Rate approved') : tx('Rate rejected'));
    } catch (e) {
      notify.error(apiErrorMessage(e, tx('Could not save')));
    }
  };
  return (
    <div className="flex gap-2 pt-1">
      <Button size="sm" onClick={() => act(true)} disabled={decide.isPending}>{tx('Approve')}</Button>
      <Button size="sm" variant="outline" onClick={() => act(false)} disabled={decide.isPending}>{tx('Reject')}</Button>
    </div>
  );
}

export function RateHistoryDialog({ code, base, limitPct, onClose }: { code: string; base: string; limitPct: number; onClose: () => void }) {
  const { data: rows = [], isLoading } = useTillRateHistory(code);
  const entries = useMemo(() => rateEntries(rows), [rows]);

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
              // One way round for the whole entry, also for the rate it replaced.
              const perBase = perBaseUnit(row.rate);
              const quote = quotedRate(row.rate, code, base, perBase);
              const show = (rate?: number | string | null) => shownRate(rate, perBase);
              const changes = [...new Set([
                rateChangeText(show(e.buy?.previousRate), show(e.buy?.rate)), rateChangeText(show(e.sell?.previousRate), show(e.sell?.rate)),
              ])]
                .filter(Boolean).join(' / ');
              const far = farApart(e.buy?.previousRate, e.buy?.rate, limitPct) || farApart(e.sell?.previousRate, e.sell?.rate, limitPct);
              return (
                <li key={e.key} className="space-y-1 py-2.5 text-sm">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="font-mono font-bold" dir="ltr">
                      1 {quote.one} = {e.buy ? quote.rate : '—'} {quote.other}
                      {e.sell ? <span className="font-normal text-muted-foreground"> · {tx('change at')} </span> : null}
                      {e.sell ? rateText(show(e.sell.rate)) : null}
                    </span>
                    <RateStatus status={row.status} />
                  </div>
                  <div className="text-xs text-muted-foreground">
                    {e.buy?.previousRate != null ? (
                      <span dir="ltr">
                        {tx('Before:')} {rateText(show(e.buy.previousRate))}{e.sell?.previousRate != null ? ` / ${rateText(show(e.sell.previousRate))}` : ''}
                        {changes ? <span className={far ? 'font-semibold text-amber-700' : undefined}> ({changes})</span> : null} ·{' '}
                      </span>
                    ) : null}
                    {tx('From')} {dateTime(row.inForceSince ?? row.effectiveAt)}
                    {' · '}{tx('Entered by')} {row.enteredByName ?? '—'}
                    {row.approvedByName ? <> · {row.status === 'rejected' ? tx('Rejected by') : tx('Approved by')} {row.approvedByName}</> : null}
                  </div>
                  {row.reason ? <div className="text-xs text-slate-700">{row.reason}</div> : null}
                  <RateDecision entry={e} />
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
