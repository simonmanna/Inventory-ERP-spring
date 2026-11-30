import { Input } from '@/components/ui/input';
import { tx } from '@/lib/i18n/tx';

/** The most documents `GET /inventory/adjustments` and `/inventory/transfers` return (newest first; server default). */
export const STOCK_DOC_LIST_LIMIT = 500;

/** IIP D2: the list holds only the newest {@link STOCK_DOC_LIST_LIMIT} documents; say so when the cap is reached. */
export function DocListCapNotice({ count }: { count: number | undefined }) {
  if (count == null || count < STOCK_DOC_LIST_LIMIT) return null;
  return (
    <p role="status" className="rounded-md border border-amber-300 bg-amber-50 px-3 py-2 text-sm text-amber-800">
      {tx('Showing the newest {{n}} records only. Narrow the dates or filters to see older ones.', { n: STOCK_DOC_LIST_LIMIT })}
    </p>
  );
}

/** IIP D2: optional business-day window (`dateFrom` / `dateTo`) for the stock document lists. */
export function DocDateRange({
  from, to, onFrom, onTo,
}: { from: string; to: string; onFrom: (v: string) => void; onTo: (v: string) => void }) {
  return (
    <>
      <Input type="date" className="h-9 w-40" value={from} max={to || undefined} onChange={(e) => onFrom(e.target.value)} aria-label={tx('From')} />
      <Input type="date" className="h-9 w-40" value={to} min={from || undefined} onChange={(e) => onTo(e.target.value)} aria-label={tx('To')} />
    </>
  );
}

/** Query-string params for the window (blank dates are left out). */
export function docDateParams(from: string, to: string): Record<string, string> {
  const p: Record<string, string> = {};
  if (from) p.dateFrom = from;
  if (to) p.dateTo = to;
  return p;
}
