import type { ReactNode } from 'react';
import type { OldBalanceLine, OldDocument } from '@/features/finance/api';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';

/**
 * Balances taken over from other books (ADR-S108) in lists and reports. They are part of an opening figure and never business
 * of the period, and they keep the number and date of the old invoice, because that is what the customer or supplier knows.
 */

/** "Old invoice OLD-001 · 12/10/2026"; nothing for an ordinary document. */
export function oldDocumentText(doc: OldDocument, bill = false): string | undefined {
  if (!doc.oldNumber && !doc.oldDate) return undefined;
  const name = bill ? tx('Old bill') : tx('Old invoice');
  return [doc.oldNumber ? `${name} ${doc.oldNumber}` : name, doc.oldDate && date(doc.oldDate)].filter(Boolean).join(' · ');
}

/** The old number and date in small print below a document's own number. */
export function OldDocumentNote({ doc, bill }: { doc: OldDocument; bill?: boolean }) {
  const text = oldDocumentText(doc, bill);
  return text ? <span className="block font-sans text-xs font-normal text-muted-foreground">{text}</span> : null;
}

/** What one old balance is, for a row below "Balance brought forward". */
export function oldBalanceText(l: OldBalanceLine, bill = false): string {
  const what = oldDocumentText(l, bill) ?? `${tx('Old balance')} ${l.reference}`;
  return `${tx('of which')}: ${what}${l.dueDate ? ` · ${tx('due {{v1}}', { v1: date(l.dueDate) })}` : ''}`;
}

/** The line below an opening figure that says how much of it was entered in this period; undefined when nothing was. */
export function ofWhichOld(amount: string | number | null | undefined, format: (v: string | number) => string): string | undefined {
  return Number(amount ?? 0) === 0 ? undefined : tx('of which old balances entered in this period: {{v1}}', { v1: format(amount!) });
}

/** Old debts count against no credit limit until the move from the old books is finished; undefined when there are none. */
export function oldDebtsText(amount: number | null | undefined, format: (v: number) => string): string | undefined {
  if (!(Number(amount) > 0)) return undefined;
  return tx('Old debts of {{v1}} do not count yet: the move from the old books is not finished.', { v1: format(Number(amount)) });
}

/** How many customers got no statement because of such debts; undefined when nobody was left out. */
export function leftOutText(customers: number | undefined): string | undefined {
  return customers ? tx('{{v1}} left out until the move from the old books is finished', { v1: customers }) : undefined;
}

/** That line beside a credit figure. `format` prints an amount where the page has its own way of doing so. */
export function OldDebtsNote({ amount, format = money, className }: { amount?: number | null; format?: (v: number) => string; className?: string }) {
  const text = oldDebtsText(amount, format);
  return text ? <p className={cn('text-xs text-muted-foreground', className)}>{text}</p> : null;
}

/** Block below a report of movements only: the old balances entered in the period, which its figures leave out. */
export function OldBalancesBlock({ children }: { children: ReactNode }) {
  return (
    <section className="space-y-2">
      <h2 className="text-sm font-semibold">{tx('Old balances entered in this period')}</h2>
      <p className="text-xs text-muted-foreground">
        {tx('They come from the books used before and were there already when the period began, so the figures above leave them out.')}
      </p>
      <div className="overflow-x-auto rounded-md border">{children}</div>
    </section>
  );
}
