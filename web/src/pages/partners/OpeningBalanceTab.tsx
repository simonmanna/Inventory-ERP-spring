import { useState } from 'react';
import { Link } from 'react-router';
import { History, Plus } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { StatusPill, type Tone } from '@/components/list';
import { Button } from '@/components/ui/button';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import {
  OPENING_ENTRY_PERMISSIONS, useOpeningMigration, type OldBalanceLine, type OldBalanceTotals, type PartnerOldBalances,
} from '@/features/opening-balances/api';
import { debtState, eventText, inTile, statusText, vatText, whoseOf, withBalance } from '@/features/opening-balances/form';
import { OpeningBalanceDialog } from '@/pages/accounting/opening-balance-dialog';

type Whose = 'customer' | 'supplier';

/**
 * What a customer or supplier brought along from the old books and what became of it (ADR-S108): totals, the old invoices
 * or bills one by one, and the steps in plain words, so nobody has to read a journal to answer a question about it.
 */
export function OpeningBalanceTab({ whose, partner, data }: { whose: Whose; partner: { id: string; name: string }; data: PartnerOldBalances }) {
  const permissions = useAuthStore((s) => s.permissions);
  const mayRead = OPENING_ENTRY_PERMISSIONS.some((p) => permissions.includes(p));
  const mayEnter = permissions.includes(PERMISSIONS.openingBalance.create);
  const { data: migration } = useOpeningMigration(mayEnter);
  const [entering, setEntering] = useState(false);
  const shown = (v: string | number | undefined) => money(v ?? 0, data.currencyCode);
  const open = migration?.enabled && migration.status === 'open';
  const waiting = data.entries.filter((e) => e.status === 'waiting_approval' || e.status === 'returned');

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <p className="max-w-2xl text-sm text-muted-foreground">
          {whose === 'customer'
            ? tx('What {{v1}} brought along from the old books when your company started here on {{v2}}. It was never counted as a sale.', { v1: partner.name, v2: date(data.cutOffDate) })
            : tx('What was open with {{v1}} in the old books when your company started here on {{v2}}. It was never counted as a purchase.', { v1: partner.name, v2: date(data.cutOffDate) })}
        </p>
        {mayEnter && open && (
          <Button size="sm" onClick={() => setEntering(true)}><Plus className="me-1.5 h-4 w-4" /> {tx('Enter an old balance')}</Button>
        )}
      </div>

      {waiting.length > 0 && (
        <ul className="space-y-1 rounded-lg border border-amber-300 bg-amber-50 px-4 py-2.5 text-sm dark:border-amber-800 dark:bg-amber-950/40">
          {waiting.map((e) => (
            <li key={e.id}>
              {mayRead ? <Link className="font-medium underline-offset-2 hover:underline" to={`/opening-balances/${e.id}`}>{e.number}</Link> : <span className="font-medium">{e.number}</span>}
              {' · '}{statusText(e.status)}
            </li>
          ))}
        </ul>
      )}

      {data.debt && <DebtTiles whose={whose} totals={data.debt} shown={shown} />}
      {data.advance && <AdvanceTiles whose={whose} totals={data.advance} shown={shown} />}

      {data.lines.length === 0 ? (
        <div className="rounded-xl border border-dashed p-8 text-center text-sm text-muted-foreground">
          {whose === 'customer'
            ? tx('Nothing was entered for this customer. They had no open invoices and no advance in the old books, or it is still to be entered.')
            : tx('Nothing was entered for this supplier. There were no open bills and no advance in the old books, or it is still to be entered.')}
        </div>
      ) : (
        <div className="grid grid-cols-1 gap-6 2xl:grid-cols-[minmax(0,1fr)_24rem]">
          <OldBalances whose={whose} lines={data.lines} mayRead={mayRead} />
          <OldHistory data={data} shown={shown} />
        </div>
      )}

      {entering && migration && <OpeningBalanceDialog migration={migration} partner={{ whose, id: partner.id, name: partner.name }} onClose={() => setEntering(false)} />}
    </div>
  );
}

function Tile({ label, value, note, tone }: { label: string; value: string; note?: string; tone?: 'danger' }) {
  return (
    <div className="rounded-xl border bg-card px-4 py-3 shadow-sm">
      <div className="text-xs font-medium text-muted-foreground">{label}</div>
      <div className={cn('mt-0.5 font-semibold tabular-nums sm:text-lg', tone === 'danger' && 'text-rose-600 dark:text-rose-400')}>{inTile(value)}</div>
      {note && <div className="text-xs text-muted-foreground">{note}</div>}
    </div>
  );
}

type Shown = (v: string | number | undefined) => string;

const notes = (...parts: Array<string | false | undefined>) => parts.filter(Boolean).join(' · ') || undefined;

/** Entries that wait for approval, and those that were sent back. */
const waitingNote = (t: OldBalanceTotals, shown: Shown) => Number(t.waiting) > 0 && tx('{{v1}} more is not posted yet', { v1: shown(t.waiting) });

function DebtTiles({ whose, totals: t, shown }: { whose: Whose; totals: OldBalanceTotals; shown: Shown }) {
  return (
    <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
      <Tile label={whose === 'customer' ? tx('Old debt') : tx('We owed')} value={shown(t.total)}
        note={notes(Number(t.added) > 0 && tx('and {{v1}} added by debit notes', { v1: shown(t.added) }), waitingNote(t, shown))} />
      <Tile label={tx('Paid')} value={shown(t.paid)} note={notes(Number(t.credited) > 0 && tx('and {{v1}} credited', { v1: shown(t.credited) }),
        !!Number(t.other) && tx('and {{v1}} changed in another way', { v1: shown(t.other) }))} />
      <Tile label={tx('Outstanding')} value={shown(t.left)} />
      <Tile label={tx('Overdue')} value={shown(t.overdue?.amount)} tone={debtState(t) === 'overdue' ? 'danger' : undefined}
        note={t.overdue ? tx('longest: {{v1}} days', { v1: t.overdue.days }) : undefined} />
    </div>
  );
}

function AdvanceTiles({ whose, totals: t, shown }: { whose: Whose; totals: OldBalanceTotals; shown: Shown }) {
  return (
    <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
      <Tile label={whose === 'customer' ? tx('Paid in advance') : tx('We paid in advance')} value={shown(t.total)} note={notes(waitingNote(t, shown))} />
      <Tile label={tx('Used')} value={shown(t.used)} />
      {whose === 'customer' && <Tile label={tx('Paid back')} value={shown(t.refunded)} />}
      <Tile label={tx('Available')} value={shown(t.left)} />
    </div>
  );
}

const isAdvance = (l: Pick<OldBalanceLine, 'area'>) => l.area === 'customer_advance' || l.area === 'supplier_advance';

function lineState(l: OldBalanceLine): { tone: Tone; text: string } {
  if (l.status !== 'posted') return { tone: l.status === 'waiting' ? 'warning' : 'neutral', text: statusText(l.status) };
  if (isAdvance(l)) {
    if (l.vatStatus === 'unknown') return { tone: 'warning', text: vatText('unknown') };
    return Number(l.left) > 0 ? { tone: 'info', text: tx('Available') } : { tone: 'success', text: tx('Used up') };
  }
  // paid, or cleared by a credit note: the history beside it says which
  if (!(Number(l.left) > 0)) return { tone: 'success', text: tx('Settled') };
  return l.daysOverdue ? { tone: 'danger', text: tx('{{v1}} days overdue', { v1: l.daysOverdue }) } : { tone: 'info', text: tx('Open') };
}

/** Where the document behind an old balance is opened. */
function documentPath(l: OldBalanceLine): string | undefined {
  if (l.paymentId) return `/payments/${l.paymentId}`;
  if (!l.documentId) return undefined;
  return `/${whoseOf(l.area) === 'supplier' ? 'vendor-bills' : 'invoices'}/${l.documentId}`;
}

function OldBalances({ whose, lines, mayRead }: { whose: Whose; lines: OldBalanceLine[]; mayRead: boolean }) {
  const head = 'px-3 py-2 text-start text-xs font-medium text-muted-foreground';
  return (
    <section className="space-y-2">
      <h3 className="text-sm font-semibold">{whose === 'customer' ? tx('Old invoices and advances') : tx('Old bills and advances')}</h3>
      <div className="overflow-x-auto rounded-lg border">
        <table className="w-full text-sm">
          <thead className="bg-muted/40">
            <tr>
              <th className={head}>{tx('Old number')}</th><th className={head}>{tx('Date')}</th><th className={head}>{tx('Due date')}</th>
              <th className={cn(head, 'text-end')}>{tx('Amount')}</th><th className={cn(head, 'text-end')}>{tx('Still open')}</th><th className={head}>{tx('Status')}</th>
            </tr>
          </thead>
          <tbody>
            {lines.map((l) => {
              const state = lineState(l);
              const gone = l.status === 'reversed';
              const path = documentPath(l);
              return (
                <tr key={l.id} className="border-t align-top">
                  <td className="px-3 py-2">
                    <span className={cn('whitespace-nowrap font-medium', gone && 'line-through')}>
                      {l.reference ?? (isAdvance(l) ? tx('Advance') : tx('Total of the old debt'))}
                    </span>
                    <span className="block text-xs text-muted-foreground">
                      <span className="whitespace-nowrap">
                        {path && !gone ? <Link className="hover:underline" to={path}>{l.number}</Link>
                          : l.entryId && mayRead ? <Link className="hover:underline" to={`/opening-balances/${l.entryId}`}>{l.number}</Link> : l.number}
                      </span>
                      {l.description ? ` · ${l.description}` : ''}
                    </span>
                  </td>
                  <td className="whitespace-nowrap px-3 py-2">{date(l.oldDate)}</td>
                  <td className="whitespace-nowrap px-3 py-2">{date(l.dueDate)}</td>
                  <td className="whitespace-nowrap px-3 py-2 text-end tabular-nums">{money(l.amount, l.currencyCode)}</td>
                  <td className="whitespace-nowrap px-3 py-2 text-end tabular-nums">{l.left == null ? '-' : money(l.left, l.currencyCode)}</td>
                  <td className="px-3 py-2"><StatusPill tone={state.tone}>{state.text}</StatusPill></td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </section>
  );
}

function OldHistory({ data, shown }: { data: PartnerOldBalances; shown: Shown }) {
  const steps = withBalance(data.history);
  if (steps.length === 0) return null;
  const both = !!data.debt && !!data.advance;
  return (
    <section className="space-y-2">
      <h3 className="flex items-center gap-1.5 text-sm font-semibold"><History className="h-4 w-4 text-muted-foreground" aria-hidden /> {tx('What happened')}</h3>
      <ol className="divide-y rounded-lg border">
        {steps.map((e, i) => {
          const text = eventText(e);
          return (
            <li key={i} className="flex items-start justify-between gap-4 px-3 py-2.5 text-sm">
              <div className="min-w-0">
                <span className="font-medium">{text.title}</span>
                <span className="block text-xs text-muted-foreground">{[date(e.at), text.detail, e.reason].filter(Boolean).join(' · ')}</span>
              </div>
              <div className="shrink-0 text-end tabular-nums">
                <span dir="ltr" className="font-medium">{Number(e.amount) > 0 ? '+' : ''}{shown(e.amount)}</span>
                <span className="block text-xs text-muted-foreground">
                  {both ? (isAdvance(e) ? tx('advance') : tx('debt')) + ' ' : ''}{shown(e.left)}
                </span>
              </div>
            </li>
          );
        })}
        {data.debt && data.debt.count > 0 && <Closing label={tx('Outstanding')} value={shown(data.debt.left)} />}
        {data.advance && data.advance.count > 0 && <Closing label={tx('Advance still available')} value={shown(data.advance.left)} />}
      </ol>
    </section>
  );
}

function Closing({ label, value }: { label: string; value: string }) {
  return <li className="flex justify-between gap-4 bg-muted/30 px-3 py-2.5 text-sm font-semibold"><span>{label}</span><span className="tabular-nums">{value}</span></li>;
}
