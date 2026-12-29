/**
 * The sales made with a price list (ADR-S113): who sold to whom, with which list, and who approved it. An approval that
 * only a till without a connection reports is told apart from one the server checked.
 */
import React, { useState } from 'react';
import { BadgeCheck, Banknote, Eye } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { approvalLine, approvalWords, salesShown, TO_CHECK } from './report-approval';
import { ReportTable, type ReportColumn } from './ReportTable';
import { fmt, num, ReportCard } from './report-ui';
import { fmtDateTime, sumMoney } from './report-utils';
import type { PriceListSaleRow, PriceListSalesReport, PriceListTotal } from './types';

type Amounts = Pick<PriceListTotal, 'amount' | 'refunded' | 'net'>;

const amount = (v: string | number, bold = false) => <span className={cn('whitespace-nowrap font-mono', bold && 'font-bold')}>{fmt(v)}</span>;

/** With tax, as in the Sales Report. */
function moneyColumns<T extends Amounts>(): Array<ReportColumn<T>> {
  const column = (key: keyof Amounts, header: string): ReportColumn<T> => ({
    key, header, align: 'right', sort: (r) => Number(r[key]), cell: (r) => amount(r[key], key === 'net'),
    text: (r) => num(r[key]), pdf: (r) => fmt(r[key]), footer: (rows) => amount(sumMoney(rows, (r) => r[key])),
  });
  return [column('amount', tx('Amount')), column('refunded', tx('Refunded')), column('net', tx('After refunds'))];
}

const words = (key: string, header: string, pick: (r: PriceListSaleRow) => string | null): ReportColumn<PriceListSaleRow> => ({
  key, header, sort: (r) => pick(r) ?? '', cell: (r) => <span className="text-sm">{pick(r) ?? '—'}</span>, text: (r) => pick(r) ?? '—',
});

const Approval: React.FC<{ sale: PriceListSaleRow }> = ({ sale }) => {
  const { text, note, check } = approvalWords(sale.approval);
  return (
    <span className={cn('text-sm', check && 'font-semibold text-rose-600 dark:text-rose-400', !sale.approval && 'text-muted-foreground')}>
      {text}{note ? <span className="block text-xs text-muted-foreground">{note}</span> : null}
    </span>
  );
};

const PriceListSales: React.FC<{ report?: PriceListSalesReport; loading: boolean; range: { fromDate: string; toDate: string } }> = ({
  report, loading, range,
}) => {
  const [choice, setChoice] = useState('');
  const rows = report?.rows ?? [];
  const lists = report?.lists ?? [];
  const shown = salesShown(rows, choice);
  const toCheck = rows.filter((r) => approvalWords(r.approval).check).length;
  const approved = rows.filter((r) => r.approval?.approved);
  const byTill = approved.filter((r) => r.approval?.source === 'till_reported').length;
  const net = sumMoney(lists, (l) => l.net);
  const share = (l: PriceListTotal) => (net > 0 ? `${((Number(l.net) / net) * 100).toLocaleString(undefined, { maximumFractionDigits: 1 })}%` : '—');
  const file = `${range.fromDate}-${range.toDate}`;
  const title = (label: string) => `${label} — ${range.fromDate} → ${range.toDate}`;
  const listOf = (r: PriceListSaleRow) => r.pricelistName ?? '—';
  const pills = [
    { id: '', label: tx('All') },
    ...(lists.length > 1 ? lists.map((l) => ({ id: l.pricelistId, label: l.pricelistName ?? '—' })) : []),
    ...(toCheck ? [{ id: TO_CHECK, label: `${tx('Without approval')} (${toCheck})` }] : []),
  ];
  const pressed = shown === rows ? '' : choice;

  return (
    <div className="space-y-4">
      <div className="pos-report-grid">
        <ReportCard icon={Banknote} tone="info" title={tx('Sales after refunds')} value={fmt(net)}
          sub={`${tx('incl. tax')} · ${rows.length === 1 ? tx('1 sale') : tx('{{n}} sales', { n: rows.length })}`} />
        <ReportCard icon={BadgeCheck} tone="success" title={tx('Approved by a manager')} value={String(approved.length)}
          sub={byTill ? tx('{{n}} of them only reported by a till', { n: byTill }) : undefined} />
        <ReportCard icon={Eye} tone={toCheck ? 'danger' : 'neutral'} title={tx('Without approval')} value={String(toCheck)}
          sub={toCheck ? tx('Sold while the till was offline: check these') : tx('Nothing to check')} />
      </div>

      {lists.length > 0 ? (
        <ReportTable<PriceListTotal>
          title={title(tx('Price lists'))}
          rows={lists}
          exportName={`price-lists-${file}`}
          initialSortKey="net"
          rowKey={(l) => l.pricelistId}
          columns={[
            { key: 'name', header: tx('Price list'), sort: (l) => l.pricelistName ?? '', cell: (l) => <span className="font-semibold">{l.pricelistName ?? '—'}</span>, text: (l) => l.pricelistName ?? '—', footer: () => tx('Total') },
            { key: 'sales', header: tx('Sales'), align: 'right', sort: (l) => l.sales, cell: (l) => <span className="font-mono">{l.sales}</span>, text: (l) => String(l.sales), footer: () => <span className="font-mono">{rows.length}</span> },
            ...moneyColumns<PriceListTotal>(),
            { key: 'share', header: tx('% of sales'), align: 'right', sort: (l) => Number(l.net), cell: (l) => <span className="font-mono">{share(l)}</span>, text: share },
            {
              key: 'unapproved', header: tx('Without approval'), align: 'right', sort: (l) => l.unapproved,
              cell: (l) => <span className={cn('font-mono', l.unapproved > 0 && 'font-bold text-rose-600 dark:text-rose-400')}>{l.unapproved}</span>,
              text: (l) => String(l.unapproved), footer: () => <span className="font-mono">{toCheck}</span>,
            },
          ]}
        />
      ) : null}

      <ReportTable<PriceListSaleRow>
        title={title(tx('Sales by Price List'))}
        note={tx('One row for each sale made with a price list. A sale refunded later stays in the list.')}
        rows={shown} loading={loading}
        exportName={`sales-by-price-list-${file}`}
        emptyMessage={tx('Nothing was sold with a price list in these days.')}
        initialSortKey="date"
        rowKey={(r) => r.invoiceId}
        actions={pills.length > 1 ? (
          <div className="pos-report-pills" role="group" aria-label={tx('Show')}>
            {pills.map((p) => (
              <button key={p.id} type="button" aria-pressed={pressed === p.id} className={cn('pos-report-pill', pressed === p.id && 'active')} onClick={() => setChoice(p.id)}>{p.label}</button>
            ))}
          </div>
        ) : undefined}
        columns={[
          { key: 'date', header: tx('Date'), sort: (r) => r.saleDate ?? '', cell: (r) => <span className="whitespace-nowrap text-sm">{fmtDateTime(r.saleDate)}</span>, text: (r) => fmtDateTime(r.saleDate), footer: () => `${tx('Total')} (${shown.length})` },
          { key: 'sale', header: tx('Sale'), sort: (r) => r.invoiceNumber, cell: (r) => <span className="font-mono text-sm">{r.invoiceNumber}</span>, text: (r) => r.invoiceNumber },
          words('till', tx('Till'), (r) => r.registerName),
          words('cashier', tx('Cashier'), (r) => r.cashierName),
          words('customer', tx('Customer'), (r) => r.customerName),
          {
            key: 'list', header: tx('Price list'), sort: listOf, text: (r) => (r.chosen ? `${listOf(r)} (${tx('chosen by hand')})` : listOf(r)),
            cell: (r) => <span className="text-sm font-semibold">{listOf(r)}{r.chosen ? <span className="block text-xs font-normal text-muted-foreground">{tx('chosen by hand')}</span> : null}</span>,
          },
          ...moneyColumns<PriceListSaleRow>(),
          { key: 'approval', header: tx('Approved by'), sort: (r) => approvalLine(r.approval), cell: (r) => <Approval sale={r} />, text: (r) => approvalLine(r.approval) },
        ]}
      />
    </div>
  );
};

export default PriceListSales;
