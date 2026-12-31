import { useAuthStore } from '@/stores/auth.store';
import { useNavigate, useParams } from 'react-router';
import { Printer, Undo2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent } from '@/components/ui/card';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';
import { currencyDecimals, date, money as plainMoney, useOrgCurrency } from '@/lib/format';

import { useReceipt } from '@/pages/pos/api';
import { ccyAmount, rateText, shownRate } from '@/features/pos/till-currency';
import { ViewFootageButton } from '@/pages/loss-prevention/FootageDialog';
import { tx } from '@/lib/i18n/tx';
import { FiscalStatusPanel } from './FiscalStatusPanel';
import { ReceiptCash } from './ReceiptCash';

function Field({ label, value }: { label: string; value: string }) {
  return (
    <div>
      <div className="text-xs uppercase tracking-wide text-muted-foreground">{label}</div>
      <div className="font-medium">{value}</div>
    </div>
  );
}

export function ReceiptDetailPage() {
  const { invoiceId: id } = useParams<{ invoiceId: string }>();
  const navigate = useNavigate();
  const { data: receipt, isLoading } = useReceipt(id);
    const has = useAuthStore((s) => s.hasPermission);
    const currency = useOrgCurrency();
  const money = (value: string | number | null | undefined, ccy: string) => plainMoney(value, ccy, currencyDecimals(ccy));

  if (isLoading || !receipt) {
    return <div className="text-sm text-muted-foreground">{tx('Loading...')}</div>;
  }

  const lines = receipt.lines ?? [];
  /* What the bill holds besides goods: the server keeps these apart from the lines, or the items would not add up. */
  const { serviceCharge, rounding, totalAmount, amountTendered, cashTendered, changeGiven, changeRounding, tip, tenderLines, changeLines } = receipt as unknown as {
    serviceCharge?: { label: string; amount: number | string } | null; rounding?: number | string | null; totalAmount?: number | string;
    amountTendered?: number | string | null;
    /** The cash of it, for a sale that was also paid in another way. */
    cashTendered?: number | string | null;
    /** ADR-S106: what was handed back, and by how much that was rounded; absent when nothing was. */
    changeGiven?: number | string | null; changeRounding?: number | string | null;
    /** ADR-S100: the tip that came with the payment; no part of the bill. */
    tip?: { amount: number | string; method: string } | null;
    /** What was paid, and given as change, in another currency than the company's; absent for every other sale. */
    tenderLines?: { currency: string; amount: number | string; rate: number | string; value: number | string }[];
    changeLines?: { currency: string; amount: number | string; rate?: number | string }[];
  };
  const atRate = (l: { currency: string; amount: number | string; rate?: number | string }) =>
    `${ccyAmount(l.amount, l.currency, 6)}${l.rate == null ? '' : ` @ ${rateText(shownRate(l.rate))}`}`;
  const extras = [
    ...(Number(serviceCharge?.amount ?? 0) !== 0 ? [{ label: serviceCharge!.label, amount: serviceCharge!.amount }] : []),
    ...(Number(rounding ?? 0) !== 0 ? [{ label: tx('Rounding'), amount: rounding! }] : []),
  ];

  const handed = Number(amountTendered ?? 0);
  const rounded = Number(changeRounding ?? 0);
  /* What was handed over for the whole bill: more than was paid, or less with the rest rounded off. Not the last part of
     an old credit bill that was paid in several. */
  const showHanded = handed > Number(receipt.amountPaid) || (rounded !== 0 && handed + rounded > Number(receipt.amountPaid) - 0.001);
  /* A till with several currencies says what changed hands in each: that takes the place of the values in our own. */
  const cashLines = receipt.cashLines ?? [];

  return (
    <div className="mx-auto max-w-2xl space-y-4">
      <div className="flex items-center justify-between print:hidden">
        <Button variant="outline" onClick={() => navigate('/pos/receipts')}>
          {tx('Back')}
        </Button>
        <div className="flex gap-2">
          <ViewFootageButton size="default" query={{ invoiceId: receipt.id }} label={receipt.documentNumber} />
          {has(PERMISSIONS.pos.refund) && receipt.status !== 'refunded' && receipt.settlementStatus !== 'written_off' && (
            <Button variant="outline" onClick={() => navigate(`/returns/new?invoiceId=${receipt.id}`)}>
              <Undo2 className="mr-2 h-4 w-4" /> {tx('Return items')}
            </Button>
          )}
          {has(PERMISSIONS.pos.reports) && (
            <Button variant="outline" onClick={() => window.print()}>
              <Printer className="mr-2 h-4 w-4" /> {tx('Print')}
            </Button>
          )}
        </div>
      </div>

      <Card>
        <CardContent className="space-y-6 pt-6">
          <div className="flex items-start justify-between border-b pb-4">
            <div>
              <div className="flex items-center gap-3">
                <h1 className="text-2xl font-semibold">{tx('Payment Receipt')}</h1>
                {receipt.settlementStatus === 'written_off' && <Badge variant="destructive">{tx('written off')}</Badge>}
              </div>
              <p className="text-sm text-muted-foreground">{receipt.documentNumber}</p>
            </div>
            <div className="text-right text-sm text-muted-foreground">{date(receipt.issueDate)}</div>
          </div>

          <div className="grid grid-cols-2 gap-4">
            <Field label={tx('Received from')} value={receipt.partner?.name ?? '-'} />
            <Field label={tx('Method')} value={receipt.paymentMode?.replace(/_/g, ' ') ?? '—'} />
            <Field label={tx('Reference')} value={receipt.documentNumber} />
            <Field label={tx('Status')} value={receipt.paymentStatus?.replace(/_/g, ' ') ?? '—'} />
          </div>

          <div className="rounded-md bg-muted/50 p-4 text-center">
            <div className="text-xs uppercase tracking-wide text-muted-foreground">{cashLines.length > 0 ? tx('Paid') : tx('Amount received')}</div>
            <div className="text-3xl font-semibold">{money(receipt.amountPaid, currency)}</div>
          </div>

          <ReceiptCash lines={cashLines} totals={receipt.cashTotals ?? []} currency={currency} />

          {/* ADR-S106: the money that was taken in another currency, with the rate it was taken at. */}
          {cashLines.length === 0 && (tenderLines ?? []).length > 0 ? (
            <div className="grid grid-cols-2 gap-4 rounded-md border p-4 sm:grid-cols-[repeat(auto-fit,minmax(8rem,1fr))]">
              {tenderLines!.map((l, i) => <Field key={i} label={atRate(l)} value={money(l.value, currency)} />)}
            </div>
          ) : null}

          {/* Cash change: shown only when the customer overpaid in cash, left a tip, or the cash was rounded. */}
          {cashLines.length > 0 ? (rounded !== 0 || tip) && (
            <div className="grid grid-cols-2 gap-4 rounded-md border p-4 sm:grid-cols-[repeat(auto-fit,minmax(8rem,1fr))]">
              <Field label={tx('Bill total')} value={money(totalAmount, currency)} />
              {rounded !== 0 ? <Field label={tx('Rounding')} value={money(changeRounding, currency)} /> : null}
              {tip ? <Field label={tx('Tip')} value={money(tip.amount, currency)} /> : null}
            </div>
          ) : (showHanded || rounded !== 0 || tip) && (
            <div className="grid grid-cols-2 gap-4 rounded-md border p-4 sm:grid-cols-[repeat(auto-fit,minmax(8rem,1fr))]">
              <Field label={tx('Bill total')} value={money(totalAmount, currency)} />
              {showHanded ? <Field label={tx('Cash tendered')} value={money(cashTendered ?? amountTendered, currency)} /> : null}
              {rounded !== 0 ? <Field label={tx('Rounding')} value={money(changeRounding, currency)} /> : null}
              {tip ? <Field label={tx('Tip')} value={money(tip.amount, currency)} /> : null}
              {showHanded ? (
                <Field
                  label={tx('Change given')}
                  value={money(changeGiven ?? Math.max(0, handed - Number(totalAmount) - (tip?.method === 'cash' ? Number(tip.amount) : 0)), currency)}
                />
              ) : null}
              {(changeLines ?? []).length > 0 ? <Field label={tx('Given as')} value={changeLines!.map(atRate).join(' + ')} /> : null}
            </div>
          )}

          {lines.length > 0 && (
            <div>
              <div className="mb-2 text-sm font-medium">{tx('Items')}</div>
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>{tx('Description')}</TableHead>
                    <TableHead className="text-right">{tx('Qty')}</TableHead>
                    <TableHead className="text-right">{tx('Total')}</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {lines.map((l: any) => (
                    <TableRow key={l.id}>
                      <TableCell>{l.description}</TableCell>
                      <TableCell className="text-right">{l.quantity}</TableCell>
                      <TableCell className="text-right">{money(l.total, currency)}</TableCell>
                    </TableRow>
                  ))}
                  {extras.map((x) => (
                    <TableRow key={x.label}>
                      <TableCell colSpan={2} className="text-muted-foreground">{x.label}</TableCell>
                      <TableCell className="text-right">{plainMoney(x.amount, currency)}</TableCell>
                    </TableRow>
                  ))}
                  {totalAmount != null ? (
                    <TableRow className="font-semibold">
                      <TableCell colSpan={2}>{tx('Total')}</TableCell>
                      <TableCell className="text-right">{money(totalAmount, currency)}</TableCell>
                    </TableRow>
                  ) : null}
                </TableBody>
              </Table>
            </div>
          )}

          <FiscalStatusPanel invoiceId={receipt.id} canOverride={has(PERMISSIONS.pos.override)}
            className="rounded-md border p-3 text-sm print:hidden" />

          {Number(receipt.amountResidual) > 0 && (
            <p className="text-sm text-muted-foreground">
              {tx('Balance due:')} {money(receipt.amountResidual, currency)}
            </p>
          )}
        </CardContent>
      </Card>
    </div>
  );
}
