/**
 * ADR-S106 section 20: the cash of a till that keeps a drawer in more than one currency, on the Cash Registers page.
 * One card per drawer (what it opened with, what came in, what went out, what it should hold) and every transaction
 * with what changed hands in each currency. Nothing is ever converted or added up across currencies here.
 */
import React from 'react';
import { Link } from 'react-router';
import { ArrowRight, Calculator, CircleDollarSign, Coins, Minus, Plus } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { useAuthStore } from '@/stores/auth.store';
import { orgCur } from '@/features/pos/currency';
import { ccyAmount } from '@/features/pos/till-currency';
import {
  amountIn, centsShown, isZero, paidOtherwise, type BookDrawer, type BookTransaction, type CurrencyFigure, type RegisterDrawer,
} from '@/features/pos/till-cash-book';
import { currencyDecimals, dateAs, dateTime } from '@/lib/format';
import { localDayOf } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import { useDrawerBalance } from '../api';
import { Ltr } from '../Ltr';
import type { MovementsResponse } from '../types';

export const movementIcon = (type: string) => {
  switch (type) {
    case 'sale': return <CircleDollarSign className="h-3.5 w-3.5 shrink-0 text-emerald-600" />;
    case 'refund': return <ArrowRight className="h-3.5 w-3.5 shrink-0 text-rose-500" />;
    case 'change': return <ArrowRight className="h-3.5 w-3.5 shrink-0 text-amber-600" />;
    case 'supplier_payment': return <Minus className="h-3.5 w-3.5 shrink-0 text-rose-500" />;
    case 'pay_in': return <Plus className="h-3.5 w-3.5 shrink-0 text-emerald-600" />;
    case 'pay_out': return <Minus className="h-3.5 w-3.5 shrink-0 text-amber-600" />;
    case 'adjustment': return <Coins className="h-3.5 w-3.5 shrink-0 text-blue-600" />;
    default: return <Coins className="h-3.5 w-3.5 shrink-0" />;
  }
};

export const typeLabel = (type: string) => {
  switch (type) {
    case 'sale': return tx('Sale');
    case 'refund': return tx('Refund');
    case 'change': return tx('Change given');
    case 'supplier_payment': return tx('Supplier payment');
    case 'pay_in': return tx('Cash In');
    case 'pay_out': return tx('Cash Out');
    case 'adjustment': return tx('Adjustment');
    default: return type;
  }
};

/** One figure per currency, one under the other, each with its currency; a hidden or missing one is a dash. */
export const PerCurrency: React.FC<{ figures: CurrencyFigure[]; className?: string; signed?: boolean }> = ({ figures, className = '', signed = false }) => (
  <>
    {figures.map((f) => (
      <div key={f.currency} dir="ltr" className={`whitespace-nowrap ${className} ${!signed || f.value == null ? ''
        : Number(f.value) < 0 ? 'text-rose-600' : 'text-emerald-600'}`}>
        {f.value == null ? '—' : ccyAmount(f.value, f.currency, f.decimals)}
      </div>
    ))}
  </>
);

/** "USD 0 · SSP 100,000": what each drawer opened with. */
export const openingText = (drawers: readonly BookDrawer[]): string =>
  drawers.map((d) => ccyAmount(d.opening ?? 0, d.currency, d.decimals)).join(' · ');

/* ------------------------------------------------------------------ the drawers */

const Row: React.FC<{ label: string; value: string; tone?: string; strong?: boolean; part?: boolean }> = ({ label, value, tone = '', strong, part }) => (
  <div className={`flex items-baseline justify-between gap-3 ${part ? 'ps-3 text-xs text-slate-500' : strong ? 'text-base font-extrabold text-slate-900' : 'text-sm text-slate-700'}`}>
    <span className="min-w-0">{label}</span>
    <span dir="ltr" className={`whitespace-nowrap font-mono tabular-nums ${part ? '' : 'font-bold'} ${tone}`}>{value}</span>
  </div>
);

const DrawerHead: React.FC<{ currency: string; name: string }> = ({ currency, name }) => (
  <div className="flex items-center gap-2 border-b border-slate-100 pb-2">
    <span className="rounded-md bg-slate-900 px-2 py-0.5 text-sm font-extrabold text-white" dir="ltr">{currency}</span>
    <span className="min-w-0 break-words text-sm font-semibold text-slate-800">{name}</span>
  </div>
);

const DrawerCard: React.FC<{ drawer: BookDrawer; closed: boolean }> = ({ drawer: d, closed }) => {
  const cents = centsShown([d.opening, d.in, d.received, d.cashIn, d.out, d.changeGiven, d.refunded, d.cashOut, d.expected, d.counted], d.decimals);
  const amount = (v: string | null) => (v == null ? tx('Hidden until the count') : ccyAmount(v, d.currency, d.decimals, cents));
  /** The parts of a total that are something; what the caller may not see is said once, on the total. */
  const parts = (rows: Array<[string, string | null]>) => rows.filter(([, v]) => v != null && !isZero(v))
    .map(([label, v]) => <Row key={label} part label={label} value={ccyAmount(v as string, '', d.decimals, cents)} />);
  const short = Number(d.difference ?? 0) < 0;
  return (
    <section className="space-y-1.5 rounded-xl border border-slate-200 bg-white p-4" data-testid={`drawer-${d.currency}`}
      aria-label={d.accountName ?? d.currency}>
      <DrawerHead currency={d.currency} name={d.accountName ?? tx('Cash drawer')} />
      <Row label={tx('Opening balance')} value={amount(d.opening)} />
      <Row label={tx('Money in')} value={d.in == null ? amount(null) : `+ ${amount(d.in)}`} tone="text-emerald-700" />
      {parts([[tx('From customers'), d.received], [tx('Cash In'), d.cashIn]])}
      <Row label={tx('Money out')} value={d.out == null ? amount(null) : `− ${amount(d.out)}`} tone="text-rose-600" />
      {parts([[tx('Change given'), d.changeGiven], [tx('Refunds'), d.refunded], [tx('Cash Out'), d.cashOut]])}
      <div className="border-t border-slate-100 pt-1.5">
        <Row strong label={closed ? tx('Expected at the close') : tx('In the drawer now')} value={amount(d.expected)} />
      </div>
      {d.counted != null ? (
        <>
          <Row label={tx('Counted')} value={amount(d.counted)} />
          <Row label={tx('Difference')} value={amount(d.difference)} tone={isZero(d.difference) ? '' : short ? 'text-rose-600' : 'text-amber-600'} />
        </>
      ) : null}
    </section>
  );
};

/** The drawers of a shift, side by side. */
export const DrawerCards: React.FC<{ drawers: BookDrawer[]; closed?: boolean }> = ({ drawers, closed = false }) => (
  <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3" data-testid="till-drawers">
    {drawers.map((d) => <DrawerCard key={d.currency} drawer={d} closed={closed} />)}
  </div>
);

/**
 * What the drawers of a register without an open shift hold. `always`: also for a register with one drawer (a shop that
 * keeps no bank sees its drawers here, not the list of every account).
 */
export const RegisterDrawers: React.FC<{ registerId: string; registerName?: string; always: boolean }> = ({ registerId, registerName, always }) => {
  const may = useAuthStore((s) => s.hasPermission('cash_session:open'));
  const { data } = useDrawerBalance(registerId, may);
  if (!data) return null;
  const own = orgCur();
  const drawers: RegisterDrawer[] = data.drawers
    ?? (always ? [{ currency: own, decimals: currencyDecimals(own), own: true, accountName: registerName, ledger: data.ledger }] : []);
  if (drawers.length === 0) return null;
  return (
    <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3" data-testid="register-drawers">
      {drawers.map((d) => (
        <section key={d.currency} className="space-y-1.5 rounded-xl border border-slate-200 bg-white p-4" aria-label={d.accountName ?? d.currency}>
          <DrawerHead currency={d.currency} name={d.accountName ?? tx('Cash drawer')} />
          <Row strong label={tx('In the drawer now')} value={d.ledger == null ? tx('Hidden until the count') : ccyAmount(d.ledger, d.currency, d.decimals)} />
        </section>
      ))}
    </div>
  );
};

/* ------------------------------------------------------------------ the transactions */

/** An amount of a column: nothing for a drawer that was not touched, a dash for one that is hidden. */
const cell = (v: string | null | undefined, decimals: number, cents: number) =>
  (v === undefined || isZero(v) ? '' : v === null ? '—' : ccyAmount(v, '', decimals, cents));

/** A balance or a total: a zero is written, a hidden one is a dash. */
const figure = (v: string | null, decimals: number, cents: number) => (v == null ? '—' : ccyAmount(v, '', decimals, cents));

const When: React.FC<{ at: string; since: string | null }> = ({ at, since }) => (
  <>
    {since && localDayOf(at) !== localDayOf(since) ? (
      <span className="block text-[11px] text-slate-400">{dateAs(at, { day: 'numeric', month: 'short' })}</span>
    ) : null}
    {dateAs(at, { timeStyle: 'medium' })}
  </>
);

/** What it was, the receipt it belongs to, why, and what was paid without the drawer. */
const What: React.FC<{ t: BookTransaction }> = ({ t }) => (
  <div className="min-w-0">
    <div className="flex flex-wrap items-center gap-x-1.5">
      {movementIcon(t.kind)}
      <span className="font-medium">{typeLabel(t.kind)}</span>
      {t.invoiceId ? (
        <Link to={`/pos/receipts/${t.invoiceId}`} className="font-mono text-xs font-semibold text-blue-700 hover:underline" dir="ltr">
          {t.number ?? tx('Receipt')}
        </Link>
      ) : null}
    </div>
    {!t.invoiceId && t.reason ? <div className="break-words text-xs text-slate-500">{t.reason}</div> : null}
    {t.other.map((o, i) => (
      <div key={i} className="text-xs text-slate-500">
        <span className="font-semibold">{o.label}</span>{' '}
        <span dir="ltr" className="font-mono">{o.out ? '− ' : ''}{ccyAmount(o.amount, o.currency, 6)}</span>{' '}
        ({tx('not in the drawer')})
      </div>
    ))}
  </div>
);

interface BookProps { drawers: BookDrawer[]; transactions: BookTransaction[]; openedAt: string | null; closed?: boolean; scroll?: string }

const inOut = 'py-1.5 pe-3 text-end font-mono tabular-nums whitespace-nowrap';

/** Every transaction of the shift, with in, out and balance in each currency. A list of cards on a phone. */
export const CashBook: React.FC<BookProps> = ({ drawers, transactions, openedAt, closed = false, scroll = 'max-h-[70vh]' }) => {
  const otherwise = paidOtherwise(transactions);
  /** The figures of a drawer stand under one another, so all of them have cents as soon as one has. */
  const cents = new Map(drawers.map((d) => [d.currency, centsShown([d.opening, d.in, d.out, ...transactions.flatMap((t) => {
    const a = amountIn(t, d.currency);
    return [a?.in, a?.out];
  })], d.decimals)]));
  const centsOf = (d: BookDrawer) => cents.get(d.currency) ?? 0;
  const last = closed ? tx('Expected at the close') : tx('In the drawer now');
  return (
    <div data-testid="cash-book">
      <div className={`hidden overflow-auto md:block ${scroll}`}>
        <table className="w-full text-sm">
          <thead className="sticky top-0 z-10 bg-white text-slate-500 shadow-[0_1px_0_#e2e8f0]">
            <tr>
              <th rowSpan={2} scope="col" className="py-1.5 pe-3 text-start align-bottom">{tx('Time')}</th>
              <th rowSpan={2} scope="col" className="py-1.5 pe-3 text-start align-bottom">{tx('Transaction')}</th>
              {drawers.map((d) => (
                <th key={d.currency} colSpan={3} scope="colgroup" className="border-s border-slate-200 px-3 pt-1.5 text-center text-sm font-extrabold text-slate-800">
                  <Ltr>{d.currency}</Ltr>
                </th>
              ))}
            </tr>
            <tr>
              {drawers.map((d) => (
                <React.Fragment key={d.currency}>
                  <th scope="col" className="border-s border-slate-200 py-1 pe-3 ps-3 text-end font-semibold">{tx('Money in')}</th>
                  <th scope="col" className="py-1 pe-3 text-end font-semibold">{tx('Money out')}</th>
                  <th scope="col" className="py-1 pe-3 text-end font-semibold">{tx('Balance')}</th>
                </React.Fragment>
              ))}
            </tr>
          </thead>
          <tbody>
            <tr className="border-b border-slate-100 text-slate-600">
              <td className="py-1.5 pe-3 font-mono">{openedAt ? dateAs(openedAt, { timeStyle: 'medium' }) : ''}</td>
              <td className="py-1.5 pe-3"><span className="flex items-center gap-1.5"><Calculator className="h-3.5 w-3.5" /> {tx('Opening balance')}</span></td>
              {drawers.map((d) => (
                <React.Fragment key={d.currency}>
                  <td className="border-s border-slate-200" /><td />
                  <td className={`${inOut} font-bold`}><Ltr>{figure(d.opening, d.decimals, centsOf(d))}</Ltr></td>
                </React.Fragment>
              ))}
            </tr>
            {transactions.map((t) => (
              <tr key={t.id} className="border-b border-slate-100 align-top">
                <td className="whitespace-nowrap py-1.5 pe-3 font-mono text-slate-500"><When at={t.at} since={openedAt} /></td>
                <td className="py-1.5 pe-3"><What t={t} /></td>
                {drawers.map((d) => {
                  const a = amountIn(t, d.currency);
                  return (
                    <React.Fragment key={d.currency}>
                      <td className={`border-s border-slate-200 ps-3 font-bold text-emerald-700 ${inOut}`}><Ltr>{cell(a?.in, d.decimals, centsOf(d))}</Ltr></td>
                      <td className={`font-bold text-rose-600 ${inOut}`}><Ltr>{cell(a?.out, d.decimals, centsOf(d))}</Ltr></td>
                      <td className={`text-slate-600 ${inOut}`}><Ltr>{a ? figure(a.balance, d.decimals, centsOf(d)) : ''}</Ltr></td>
                    </React.Fragment>
                  );
                })}
              </tr>
            ))}
            {transactions.length === 0 ? (
              <tr><td colSpan={2 + drawers.length * 3} className="py-6 text-center text-slate-400">{tx('No transactions yet')}</td></tr>
            ) : null}
          </tbody>
          <tfoot className="sticky bottom-0 bg-slate-50 font-bold shadow-[0_-1px_0_#e2e8f0]">
            <tr>
              <td className="py-2 ps-1" /><td className="py-2 pe-3">{tx('Total')}</td>
              {drawers.map((d) => (
                <React.Fragment key={d.currency}>
                  <td className={`border-s border-slate-200 ps-3 text-emerald-700 ${inOut}`}><Ltr>{figure(d.in, d.decimals, centsOf(d))}</Ltr></td>
                  <td className={`text-rose-600 ${inOut}`}><Ltr>{figure(d.out, d.decimals, centsOf(d))}</Ltr></td>
                  <td className={inOut} title={last}><Ltr>{figure(d.expected, d.decimals, centsOf(d))}</Ltr></td>
                </React.Fragment>
              ))}
            </tr>
          </tfoot>
        </table>
      </div>

      <ul className="divide-y divide-slate-100 md:hidden">
        <li className="flex justify-between gap-3 py-2 text-sm text-slate-600">
          <span className="flex items-center gap-1.5"><Calculator className="h-3.5 w-3.5" /> {tx('Opening balance')}</span>
          <span className="text-end font-mono font-bold" dir="ltr">{openingText(drawers)}</span>
        </li>
        {transactions.map((t) => (
          <li key={t.id} className="space-y-1 py-2.5 text-sm">
            <div className="flex items-start justify-between gap-3">
              <What t={t} />
              <span className="shrink-0 text-end font-mono text-xs text-slate-500"><When at={t.at} since={openedAt} /></span>
            </div>
            {drawers.map((d) => {
              const a = amountIn(t, d.currency);
              if (!a) return null;
              return (
                <div key={d.currency} dir="ltr" className="grid grid-cols-[3rem_1fr_1fr_1fr] items-baseline gap-1 font-mono tabular-nums">
                  <span className="font-sans text-xs font-extrabold text-slate-700">{d.currency}</span>
                  <span className="text-end font-bold text-emerald-700">{a.in === null || !isZero(a.in) ? `+ ${cell(a.in, d.decimals, centsOf(d))}` : ''}</span>
                  <span className="text-end font-bold text-rose-600">{a.out === null || !isZero(a.out) ? `− ${cell(a.out, d.decimals, centsOf(d))}` : ''}</span>
                  <span className="text-end text-slate-500">{figure(a.balance, d.decimals, centsOf(d))}</span>
                </div>
              );
            })}
          </li>
        ))}
        {transactions.length === 0 ? <li className="py-6 text-center text-sm text-slate-400">{tx('No transactions yet')}</li> : null}
      </ul>

      {otherwise.length > 0 ? (
        <p className="mt-2 text-xs text-slate-500" data-testid="paid-otherwise">
          {tx('Paid in another way, not in the drawer:')}{' '}
          {otherwise.map((o, i) => (
            <React.Fragment key={`${o.label}|${o.currency}`}>
              {i > 0 ? ' · ' : ''}{o.label} <span dir="ltr" className="font-mono font-semibold">{ccyAmount(o.amount, o.currency, 6)}</span>
            </React.Fragment>
          ))}
        </p>
      ) : null}
    </div>
  );
};

/** The drawers and every transaction of one shift, from the session list. */
export const CashBookDialog: React.FC<{ book: MovementsResponse; onClose: () => void }> = ({ book, onClose }) => {
  const { session, drawers = [], transactions = [] } = book;
  const closed = session.status !== 'open';
  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <DialogContent className="flex max-h-[92vh] flex-col gap-0 overflow-hidden p-0 sm:max-w-[min(1000px,96vw)]">
        <DialogHeader className="shrink-0 border-b border-slate-200 px-6 pb-3 pt-5">
          <DialogTitle>{tx('Cash Movements')}</DialogTitle>
          <DialogDescription>
            {session.cashRegister?.name ? `${session.cashRegister.name} · ` : ''}{tx('Session opened')} {session.openedAt ? dateTime(session.openedAt) : '—'}
          </DialogDescription>
        </DialogHeader>
        <div className="flex-1 space-y-4 overflow-y-auto px-4 py-4 sm:px-6">
          <DrawerCards drawers={drawers} closed={closed} />
          <CashBook drawers={drawers} transactions={transactions} openedAt={session.openedAt} closed={closed} scroll="" />
        </div>
        <DialogFooter className="shrink-0 border-t border-slate-200 bg-slate-50 px-6 py-3">
          <Button variant="outline" onClick={onClose}>{tx('Close')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
