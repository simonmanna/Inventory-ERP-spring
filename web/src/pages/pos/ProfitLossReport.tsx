/**
 * Profit & loss of the tills: what was sold, what the goods cost, and what the company spent in the same days.
 * Someone who may not read the accounts sees it down to the gross profit.
 */
import React, { useMemo, useState } from 'react';
import { ArrowDownRight, ArrowUpRight, Banknote, Info, PackageOpen, PiggyBank, Receipt, TrendingDown, TrendingUp, TriangleAlert } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { reportCur } from './report-currency';
import { dateAs } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useTillProfit } from './api';
import { ReportTable, type ReportColumn } from './ReportTable';
import { fmt, num, ReportCard, ReportChartCard, ReportSkeleton } from './report-ui';
import type { TillProfitGroup, TillProfitList, TillProfitReport } from './types';

type GroupBy = TillProfitReport['groupBy'];
interface Range { fromDate: string; toDate: string }

/** A line of the statement. `amount` null: a heading. */
interface Line { label: string; amount: number | null; kind: 'plain' | 'detail' | 'sum' | 'result'; code?: string }

const daysOf = (r: Range) => Math.round((Date.parse(r.toDate) - Date.parse(r.fromDate)) / 86_400_000) + 1;
const usualGroup = (r: Range): GroupBy => (daysOf(r) <= 31 ? 'day' : daysOf(r) <= 120 ? 'week' : 'month');
const pct = (v: number | null | undefined) => (v == null ? '—' : `${v.toLocaleString(undefined, { maximumFractionDigits: 1 })}%`);
const dayText = (iso: string) => dateAs(iso, { day: 'numeric', month: 'short' });
const daysText = (from: string, to: string) => (from === to ? dayText(from) : `${dayText(from)} – ${dayText(to)}`);

function periodText(key: string, by: GroupBy) {
  if (by === 'month') return dateAs(`${key}-01`, { month: 'long', year: 'numeric' });
  return by === 'week' ? tx('Week of {{day}}', { day: dayText(key) }) : dateAs(key, { weekday: 'short', day: 'numeric', month: 'short' });
}

/** How a figure moved since the period before. `cost`: less is better. */
const Change: React.FC<{ now: string | null; before: string | null; since: string; cost?: boolean }> = ({ now, before, since, cost }) => {
  if (now == null || before == null) return null;
  const a = Number(now);
  const b = Number(before);
  if (b === 0) return <span>{tx('{{days}}: nothing to compare', { days: since })}</span>;
  const change = ((a - b) / Math.abs(b)) * 100;
  if (Math.abs(change) < 0.05) return <span>{tx('same as {{days}}', { days: since })}</span>;
  const up = change > 0;
  const Icon = up ? ArrowUpRight : ArrowDownRight;
  return (
    <span className="inline-flex flex-wrap items-center gap-x-1">
      <span className={cn('inline-flex items-center font-semibold', up !== !!cost ? 'text-emerald-700 dark:text-emerald-400' : 'text-rose-700 dark:text-rose-400')}>
        <Icon className="h-3.5 w-3.5" aria-hidden="true" />
        <span className="sr-only">{up ? tx('up') : tx('down')}</span>
        {Math.abs(change) >= 1000 ? '>999%' : pct(Math.abs(change))}
      </span>
      {tx('against {{days}}', { days: since })}
    </span>
  );
};

function statement(r: TillProfitReport): Line[] {
  const t = r.totals;
  const lines: Line[] = [
    { label: tx('Gross sales before tax'), amount: Number(t.grossSales), kind: 'plain' },
    { label: tx('Less discounts'), amount: -Number(t.discounts), kind: 'detail' },
    { label: tx('Less goods returned'), amount: -Number(t.returns), kind: 'detail' },
    { label: tx('Net sales'), amount: Number(t.netSales), kind: 'sum' },
    { label: tx('Less cost of goods sold'), amount: -Number(t.costOfSales), kind: 'detail' },
    { label: Number(t.grossProfit) < 0 ? tx('Gross loss') : tx('Gross profit'), amount: Number(t.grossProfit), kind: 'sum' },
  ];
  if (!r.expenses) return lines;
  if (r.expenses.otherIncome.length > 0) {
    lines.push({ label: tx('Other income'), amount: null, kind: 'plain' },
      ...r.expenses.otherIncome.map((a): Line => ({ label: a.name, code: a.code, amount: Number(a.amount), kind: 'detail' })));
  }
  lines.push({ label: tx('Business expenses'), amount: r.expenses.accounts.length ? null : 0, kind: 'plain' },
    ...r.expenses.accounts.map((a): Line => ({ label: a.name, code: a.code, amount: -Number(a.amount), kind: 'detail' })),
    { label: Number(t.netProfit) < 0 ? tx('Net loss') : tx('Net profit'), amount: Number(t.netProfit), kind: 'result' });
  return lines;
}

const share = (part: number, whole: string) => (Number(whole) > 0 ? pct((part / Number(whole)) * 100) : '—');
const amount = (v: string | number | null | undefined, bold = false) => (
  <span className={cn('whitespace-nowrap font-mono', bold && 'font-bold', Number(v) < 0 && 'text-rose-600 dark:text-rose-400')}>{v == null ? '—' : fmt(v)}</span>
);

/** The money columns every table of this report has. */
function moneyColumns<T extends TillProfitGroup>(total: TillProfitReport['totals'], whole: boolean): Array<ReportColumn<T>> {
  const column = (key: 'netSales' | 'costOfSales' | 'grossProfit', header: string): ReportColumn<T> => ({
    key, header, align: 'right', sort: (r) => Number(r[key]), cell: (r) => amount(r[key], key === 'grossProfit'),
    text: (r) => num(r[key]), pdf: (r) => fmt(r[key]), footer: whole ? () => amount(total[key]) : undefined,
  });
  return [
    column('netSales', tx('Net sales')), column('costOfSales', tx('Cost of goods')), column('grossProfit', tx('Gross profit')),
    {
      key: 'margin', header: tx('Margin'), align: 'right', sort: (r) => r.marginPercent, cell: (r) => <span className="font-mono">{pct(r.marginPercent)}</span>,
      text: (r) => (r.marginPercent == null ? '' : `${r.marginPercent}%`), footer: whole ? () => <span className="font-mono">{pct(total.marginPercent)}</span> : undefined,
    },
  ];
}

const Note: React.FC<{ warn?: boolean; children: React.ReactNode }> = ({ warn, children }) => (
  <p className={cn('flex items-start gap-2 rounded-xl border px-3 py-2 text-sm',
    warn ? 'border-amber-300 bg-amber-50 text-amber-900 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-200' : 'bg-card text-muted-foreground')}>
    {warn ? <TriangleAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" /> : <Info className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />}
    <span>{children}</span>
  </p>
);

/** The report and its own choice of day, week or month. */
export function useProfitLoss(range: Range, enabled: boolean) {
  const [chosen, setGroupBy] = useState<GroupBy>();
  const groupBy = chosen ?? usualGroup(range);
  return { ...useTillProfit(range.fromDate, range.toDate, groupBy, enabled), groupBy, setGroupBy };
}

const ProfitLossReport: React.FC<{ report?: TillProfitReport; range: Range; groupBy: GroupBy; onGroupBy: (g: GroupBy) => void }> = ({
  report, range, groupBy, onGroupBy,
}) => {
  const [find, setFind] = useState('');
  const items = useMemo(() => {
    const words = find.trim().toLowerCase().split(/\s+/).filter(Boolean);
    return (report?.items ?? []).filter((i) => {
      const text = `${i.name ?? ''} ${i.categoryName ?? ''}`.toLowerCase();
      return words.every((w) => text.includes(w));
    });
  }, [report, find]);
  if (!report) return <ReportSkeleton label={tx('Loading the report…')} />;

  const t = report.totals;
  const before = report.previous.totals;
  const since = daysText(report.previous.fromDate, report.previous.toDate);
  const books = report.expenses;
  const loss = Number(t.netProfit) < 0;
  const file = `${range.fromDate}-${range.toDate}`;
  const title = (label: string) => `${label} — ${range.fromDate} → ${range.toDate}`;
  const by = { day: tx('Day'), week: tx('Week'), month: tx('Month') };
  const lists = report.priceLists ?? [];
  // What belongs to no list is in a row of its own, so that they add up to the total.
  const listName = (l: TillProfitList) => (l.pricelistId ? l.name ?? '—' : tx('Not recorded'));

  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard title={tx('Net sales')} value={fmt(t.netSales)} icon={Banknote} tone="info" sub={<Change now={t.netSales} before={before.netSales} since={since} />} />
        <ReportCard title={tx('Cost of goods')} value={fmt(t.costOfSales)} icon={PackageOpen} tone="warning" sub={<Change now={t.costOfSales} before={before.costOfSales} since={since} cost />} />
        <ReportCard title={Number(t.grossProfit) < 0 ? tx('Gross loss') : tx('Gross profit')} value={fmt(t.grossProfit)} icon={TrendingUp} tone="success" accent={!books}
          negative={Number(t.grossProfit) < 0}
          sub={<>{tx('{{percent}} of net sales', { percent: pct(t.marginPercent) })} · <Change now={t.grossProfit} before={before.grossProfit} since={since} /></>} />
        {books ? (
          <>
            <ReportCard title={Number(books.otherIncomeTotal) ? tx('Expenses less other income') : tx('Business expenses')} value={fmt(t.expenses)} icon={Receipt} tone="accent" sub={<Change now={t.expenses} before={before.expenses} since={since} cost />} />
            <ReportCard title={loss ? tx('Net loss') : tx('Net profit')} value={fmt(t.netProfit)} icon={loss ? TrendingDown : PiggyBank} tone={loss ? 'danger' : 'success'} accent negative={loss}
              sub={<>{tx('{{percent}} of net sales', { percent: pct(t.netMarginPercent) })} · <Change now={t.netProfit} before={before.netProfit} since={since} /></>} />
          </>
        ) : null}
      </div>

      {t.estimatedLines > 0 ? (
        <Note warn>{tx('{{n}} of {{of}} sold lines have no stock movement, so their cost is the cost price of the product. A product without a cost price counts as pure profit.', { n: t.estimatedLines, of: t.lines })}</Note>
      ) : null}
      {!books ? (
        <Note>{tx('Business expenses and the net profit are shown only to someone who may read the accounting reports of the whole company.')}</Note>
      ) : null}

      <div className="grid items-start gap-4 xl:grid-cols-2 [&>*]:min-w-0">
        <ReportTable<Line>
          title={title(tx('Profit & Loss'))}
          rows={statement(report)}
          exportName={`pos-profit-loss-${file}`}
          rowKey={(l, i) => `${i}-${l.label}`}
          rowClass={(l) => (l.kind === 'sum' ? 'bg-muted/60 font-bold' : l.kind === 'result' ? 'border-t-2 border-foreground/30 bg-primary/10 text-base font-bold' : '')}
          columns={[
            {
              key: 'line', header: tx('In {{currency}}', { currency: reportCur() }), text: (l) => l.label,
              cell: (l) => <span className={cn(l.kind === 'detail' && 'ps-4 text-muted-foreground', l.amount === null && 'font-semibold')}>{l.label}</span>,
            },
            { key: 'amount', header: tx('Amount'), align: 'right', cell: (l) => (l.amount === null ? null : amount(l.amount)), text: (l) => (l.amount === null ? '' : num(l.amount)), pdf: (l) => (l.amount === null ? '' : fmt(l.amount)) },
            { key: 'share', header: tx('% of net sales'), align: 'right', cell: (l) => (l.amount === null ? null : <span className="font-mono text-muted-foreground">{share(l.amount, t.netSales)}</span>), text: (l) => (l.amount === null ? '' : share(l.amount, t.netSales)) },
          ]}
        />
        <ReportChartCard
          title={tx('Sales, cost and gross profit')}
          rows={report.periods.map((p) => ({ label: periodText(p.periodKey, groupBy), netSales: Number(p.netSales), costOfSales: Number(p.costOfSales), grossProfit: Number(p.grossProfit) }))}
          series={[{ key: 'netSales', label: 'Net sales', kind: 'bar' }, { key: 'costOfSales', label: 'Cost of goods', kind: 'bar' }, { key: 'grossProfit', label: 'Gross profit', kind: 'line' }]}
          kind="combo" height={340}
        />
      </div>

      {books ? (
        <Note>
          {tx('Expenses are those of the whole company in these days, not of one till. Cash rounding is among them.')}
          {Number(books.stockGains) ? ` ${tx('Stock added without a purchase ({{amount}}) is booked as income in the accounts; it is not counted as profit here.', { amount: fmt(books.stockGains) })}` : ''}
        </Note>
      ) : null}

      <ReportTable<TillProfitReport['periods'][number]>
        title={title(tx('Profit by period'))}
        rows={report.periods}
        exportName={`pos-profit-by-${groupBy}-${file}`}
        initialSortKey="period" initialSortDir="asc"
        rowKey={(p) => p.periodKey}
        actions={(
          <div className="pos-report-pills no-print" role="group" aria-label={tx('Group by')}>
            {(Object.keys(by) as GroupBy[]).map((g) => (
              <button key={g} type="button" aria-pressed={groupBy === g} className={cn('pos-report-pill', groupBy === g && 'active')} onClick={() => onGroupBy(g)}>{by[g]}</button>
            ))}
          </div>
        )}
        columns={[
          { key: 'period', header: by[groupBy], sort: (p) => p.periodKey, cell: (p) => <span className="whitespace-nowrap font-semibold">{periodText(p.periodKey, groupBy)}</span>, text: (p) => p.periodKey, footer: () => tx('Total') },
          { key: 'sales', header: tx('Sales'), align: 'right', sort: (p) => p.sales, cell: (p) => <span className="font-mono">{p.sales}</span>, text: (p) => String(p.sales), footer: () => <span className="font-mono">{t.sales}</span> },
          ...moneyColumns<TillProfitReport['periods'][number]>(t, true),
          ...(books ? [
            { key: 'expenses', header: tx('Expenses'), align: 'right', sort: (p) => Number(p.expenses), cell: (p) => amount(p.expenses), text: (p) => num(p.expenses), pdf: (p) => fmt(p.expenses), footer: () => amount(t.expenses) },
            { key: 'net', header: tx('Net profit'), align: 'right', sort: (p) => Number(p.netProfit), cell: (p) => amount(p.netProfit, true), text: (p) => num(p.netProfit), pdf: (p) => fmt(p.netProfit), footer: () => amount(t.netProfit) },
          ] as Array<ReportColumn<TillProfitReport['periods'][number]>> : []),
        ]}
      />

      {lists.some((l) => l.pricelistId) ? (
        <ReportTable<TillProfitList>
          title={title(tx('Profit by price list'))}
          note={lists.some((l) => !l.pricelistId)
            ? tx('"Not recorded" holds sales without a price list, sales from before the list was kept with the sale, and goods brought back without a receipt.')
            : undefined}
          rows={lists}
          exportName={`pos-profit-by-price-list-${file}`}
          initialSortKey="grossProfit"
          rowKey={(l) => l.pricelistId ?? 'none'}
          columns={[
            { key: 'name', header: tx('Price list'), sort: listName, cell: (l) => <span className="font-semibold">{listName(l)}</span>, text: listName, footer: () => tx('Total') },
            { key: 'sales', header: tx('Sales'), align: 'right', sort: (l) => l.sales, cell: (l) => <span className="font-mono">{l.sales}</span>, text: (l) => String(l.sales), footer: () => <span className="font-mono">{t.sales}</span> },
            ...moneyColumns<TillProfitList>(t, true),
            { key: 'share', header: tx('% of gross profit'), align: 'right', sort: (l) => Number(l.grossProfit), cell: (l) => <span className="font-mono">{share(Number(l.grossProfit), t.grossProfit)}</span>, text: (l) => share(Number(l.grossProfit), t.grossProfit) },
          ]}
        />
      ) : null}

      <ReportTable<TillProfitReport['categories'][number]>
        title={title(tx('Profit by category'))}
        rows={report.categories}
        exportName={`pos-profit-by-category-${file}`}
        emptyMessage={tx('No sales in this date range.')}
        initialSortKey="grossProfit"
        rowKey={(c) => c.categoryId ?? 'none'}
        columns={[
          { key: 'name', header: tx('Category'), sort: (c) => c.name ?? '', cell: (c) => <span className="font-semibold">{c.name ?? tx('Without a category')}</span>, text: (c) => c.name ?? tx('Without a category'), footer: () => tx('Total') },
          ...moneyColumns<TillProfitReport['categories'][number]>(t, true),
          { key: 'share', header: tx('% of gross profit'), align: 'right', sort: (c) => Number(c.grossProfit), cell: (c) => <span className="font-mono">{share(Number(c.grossProfit), t.grossProfit)}</span>, text: (c) => share(Number(c.grossProfit), t.grossProfit) },
        ]}
      />

      <ReportTable<TillProfitReport['items'][number]>
        title={title(tx('Profit by item'))}
        note={report.itemCount > report.items.length
          ? tx('The {{shown}} most profitable of {{of}} items. The total covers all of them.', { shown: report.items.length, of: report.itemCount })
          : tx('Quantities are in the smallest unit of each item.')}
        rows={items}
        exportName={`pos-profit-by-item-${file}`}
        emptyMessage={find ? tx('No item matches this search.') : tx('No sales in this date range.')}
        initialSortKey="grossProfit"
        rowKey={(i) => i.itemId}
        actions={<Input type="search" className="no-print h-9 w-48" value={find} onChange={(e) => setFind(e.target.value)} placeholder={tx('Find an item')} aria-label={tx('Find an item')} />}
        columns={[
          { key: 'name', header: tx('Item'), sort: (i) => i.name ?? '', cell: (i) => <span className="font-semibold">{i.name ?? '—'}</span>, text: (i) => i.name ?? '—', footer: find ? undefined : () => tx('Total') },
          { key: 'category', header: tx('Category'), sort: (i) => i.categoryName ?? '', cell: (i) => <span className="text-muted-foreground">{i.categoryName ?? '—'}</span>, text: (i) => i.categoryName ?? '—' },
          { key: 'quantity', header: tx('Qty'), align: 'right', sort: (i) => i.quantity, cell: (i) => <span className="font-mono">{i.quantity.toLocaleString(undefined, { maximumFractionDigits: 3 })}</span>, text: (i) => String(i.quantity) },
          ...moneyColumns<TillProfitReport['items'][number]>(t, !find),
        ]}
      />
    </div>
  );
};

export default ProfitLossReport;
