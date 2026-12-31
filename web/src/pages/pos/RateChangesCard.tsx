/** ADR-S106: every rate change of the tills as a table with pages, on Exchange Rates (owner, 2026-12-31). */
import { useMemo, useState } from 'react';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { DataTable, type Column } from '@/components/data-table';
import { DataTablePagination } from '@/components/list';
import { Button } from '@/components/ui/button';
import { perBaseUnit, quotedRate, rateChangeText, rateText, shownRate } from '@/features/pos/till-currency';
import { useTillRateHistory, type TillCurrencySetup } from '@/features/pos/till-currency-api';
import { apiErrorMessage } from '@/lib/api-error';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { RateDecision, RateStatus, farApart, rateEntries, type RateEntry } from './TillRateDialogs';

/** The most the server gives in one answer. */
const MOST = 500;

export function RateChangesCard({ setup }: { setup: TillCurrencySetup }) {
  const base = setup.baseCurrency.currencyCode;
  const [code, setCode] = useState('');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(10);
  const { data: rows, isLoading, error, refetch } = useTillRateHistory(code || undefined, true, MOST);

  const full = (rows?.length ?? 0) >= MOST;
  const entries = useMemo(() => {
    const list = rateEntries(rows ?? []);
    // The oldest entry may have lost its second rate to the limit.
    return full && list.length > 1 ? list.slice(0, -1) : list;
  }, [rows, full]);
  const inUse = useMemo(() => new Set(setup.currencies.map((c) => c.buy?.rateId)), [setup]);
  const totalPages = Math.max(1, Math.ceil(entries.length / pageSize));
  const at = Math.min(page, totalPages);

  /** Both rates of an entry one way round, also the ones they replaced. */
  const both = (e: RateEntry, value: (r: NonNullable<RateEntry['buy']>) => number | string | null) => {
    const perBase = perBaseUnit((e.buy ?? e.sell)!.rate);
    return [e.buy, e.sell].flatMap((r) => (r && value(r) != null ? [rateText(shownRate(value(r), perBase))] : [])).join(' / ');
  };
  const change = (e: RateEntry) => {
    const perBase = perBaseUnit((e.buy ?? e.sell)!.rate);
    return [...new Set([e.buy, e.sell].flatMap((r) => {
      const text = r && rateChangeText(shownRate(r.previousRate, perBase), shownRate(r.rate, perBase));
      return text ? [text] : [];
    }))].join(' / ');
  };

  const columns: Column<RateEntry>[] = [
    { key: 'from', header: tx('In force from'), className: 'whitespace-nowrap', render: (e) => { const r = (e.buy ?? e.sell)!; return dateTime(r.inForceSince ?? r.effectiveAt); } },
    {
      key: 'rate', header: tx('Exchange rate'), className: 'whitespace-nowrap',
      render: (e) => {
        const r = (e.buy ?? e.sell)!;
        const q = quotedRate(r.rate, r.currencyCode, base);
        return <span className="font-mono font-bold" dir="ltr">1 {q.one} = {both(e, (x) => x.rate)} {q.other}</span>;
      },
    },
    { key: 'before', header: tx('Rate before'), className: 'whitespace-nowrap', render: (e) => <span className="font-mono" dir="ltr">{both(e, (x) => x.previousRate) || '—'}</span> },
    {
      key: 'change', header: tx('Change %'), className: 'whitespace-nowrap',
      render: (e) => {
        const far = [e.buy, e.sell].some((r) => r && farApart(r.previousRate, r.rate, Number(setup.largeChangePct ?? 10)));
        return <span className={far ? 'font-semibold text-amber-700' : undefined} dir="ltr">{change(e) || '—'}</span>;
      },
    },
    { key: 'reason', header: tx('Reason'), className: 'min-w-[10rem]', render: (e) => (e.buy ?? e.sell)!.reason ?? '—' },
    { key: 'by', header: tx('Entered by'), render: (e) => (e.buy ?? e.sell)!.enteredByName ?? '—' },
    {
      key: 'status', header: tx('Status'),
      render: (e) => {
        const r = (e.buy ?? e.sell)!;
        return (
          <div className="space-y-1">
            <RateStatus status={r.status} inUse={!!e.buy && inUse.has(e.buy.id)} />
            {r.approvedByName ? <div className="text-xs text-muted-foreground">{r.status === 'rejected' ? tx('Rejected by') : tx('Approved by')} {r.approvedByName}</div> : null}
            <RateDecision entry={e} />
          </div>
        );
      },
    },
  ];

  return (
    <Card data-testid="rate-changes">
      <CardHeader>
        <div className="flex flex-wrap items-end justify-between gap-2">
          <div>
            <CardTitle className="text-base">{tx('Exchange rate changes')}</CardTitle>
            <CardDescription>{tx('Every rate ever entered, newest first. A rate is never changed or removed.')}</CardDescription>
          </div>
          {setup.currencies.length > 1 ? (
            <select className="h-9 rounded-md border border-slate-200 bg-white px-2 text-sm" aria-label={tx('Currency')} value={code}
              onChange={(e) => { setCode(e.target.value); setPage(1); }}>
              <option value="">{tx('All currencies')}</option>
              {setup.currencies.map((c) => <option key={c.currencyCode} value={c.currencyCode}>{c.currencyCode}</option>)}
            </select>
          ) : null}
        </div>
      </CardHeader>
      <CardContent className="p-0">
        {error && !rows ? (
          <div className="space-y-2 p-4 text-sm" role="alert">
            <p>{apiErrorMessage(error, tx('Could not load the exchange rates.'))}</p>
            <Button size="sm" variant="outline" onClick={() => void refetch()}>{tx('Try again')}</Button>
          </div>
        ) : (
          <>
            <DataTable className="rounded-none border-x-0 border-b-0" columns={columns} data={entries.slice((at - 1) * pageSize, at * pageSize)}
              loading={isLoading} getRowId={(e) => e.key} emptyMessage={tx('No rate has been entered yet.')} />
            {full ? <p className="px-4 py-2 text-xs text-muted-foreground">{tx('Only the newest {{n}} changes are listed.', { n: entries.length })}</p> : null}
            <DataTablePagination page={at} pageSize={pageSize} total={entries.length} totalPages={totalPages} noun="change"
              onPageChange={setPage} onPageSizeChange={(n) => { setPageSize(n); setPage(1); }} />
          </>
        )}
      </CardContent>
    </Card>
  );
}
