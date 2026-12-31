/**
 * ADR-S106 section 20: the money that changed hands for a receipt of a till with several currencies, each amount in the
 * currency it was in, and what the receipt did to each drawer.
 */
import { centsShown } from '@/features/pos/till-cash-book';
import { ccyAmount, quotedRate } from '@/features/pos/till-currency';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { Ltr } from './Ltr';
import type { ReceiptCashLine, ReceiptCashTotal } from './types';

const kindLabel = (kind: string): string => ({
  received: tx('Received'),
  change: tx('Change given'),
  refund: tx('Refund'),
  cash_in: tx('Cash In'),
  cash_out: tx('Cash Out'),
}[kind] ?? kind);

const comesIn = (kind: string) => kind === 'received' || kind === 'cash_in';

export function ReceiptCash({ lines, totals, currency }: { lines: ReceiptCashLine[]; totals: ReceiptCashTotal[]; currency: string }) {
  if (lines.length === 0) return null;
  /** A bill paid in parts, or refunded later: each line says when. */
  const severalTimes = new Set(lines.map((l) => l.at.slice(0, 16))).size > 1;
  return (
    <div className="rounded-md border p-4" data-testid="receipt-cash">
      <div className="mb-2 text-sm font-medium">{tx('Money received and given back')}</div>
      <ul className="divide-y">
        {lines.map((l, i) => {
          const taken = comesIn(l.kind);
          const quote = l.rate == null ? null : quotedRate(l.rate, l.currency, currency);
          return (
            <li key={i} className="flex items-start justify-between gap-4 py-2">
              <div className="min-w-0">
                <div className="font-medium">{kindLabel(l.kind)}{l.drawer ? '' : ` · ${l.label ?? ''}`}</div>
                {severalTimes ? <div className="text-xs text-muted-foreground">{dateTime(l.at)}</div> : null}
              </div>
              <div className="text-end">
                <div className={`font-mono font-semibold tabular-nums ${taken ? 'text-emerald-700' : 'text-rose-600'}`}>
                  <Ltr>{taken ? '+' : '−'} {ccyAmount(l.amount, l.currency, 6)}</Ltr>
                </div>
                {quote && l.value != null ? (
                  <div className="text-xs text-muted-foreground">
                    <Ltr>1 {quote.one} = {quote.other} {quote.rate} · {ccyAmount(l.value, currency, 6)}</Ltr>
                  </div>
                ) : null}
              </div>
            </li>
          );
        })}
      </ul>
      {totals.length > 0 ? (
        <table className="mt-3 w-full border-t text-sm">
          <thead className="text-xs text-muted-foreground">
            <tr>
              <th scope="col" className="py-1.5 text-start font-medium">{tx('Cash drawer')}</th>
              <th scope="col" className="py-1.5 text-end font-medium">{tx('Money in')}</th>
              <th scope="col" className="py-1.5 text-end font-medium">{tx('Money out')}</th>
              <th scope="col" className="py-1.5 text-end font-medium">{tx('Effect on the drawer')}</th>
            </tr>
          </thead>
          <tbody className="font-mono tabular-nums">
            {totals.map((t) => {
              const cents = centsShown([t.in, t.out], t.decimals);
              return (
                <tr key={t.currency} data-testid={`receipt-drawer-${t.currency}`}>
                  <th scope="row" className="py-1 text-start font-sans font-semibold">{t.currency}</th>
                  <td className="py-1 text-end"><Ltr>{ccyAmount(t.in, '', t.decimals, cents)}</Ltr></td>
                  <td className="py-1 text-end"><Ltr>{ccyAmount(t.out, '', t.decimals, cents)}</Ltr></td>
                  <td className={`py-1 text-end font-semibold ${Number(t.net) < 0 ? 'text-rose-600' : 'text-emerald-700'}`}>
                    <Ltr>{Number(t.net) < 0 ? '− ' : Number(t.net) > 0 ? '+ ' : ''}{ccyAmount(Math.abs(Number(t.net)), t.currency, t.decimals, cents)}</Ltr>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      ) : null}
    </div>
  );
}
