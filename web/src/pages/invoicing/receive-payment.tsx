import { useMemo, useState, type FormEvent } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router';
import { HandCoins } from 'lucide-react';
import { toast } from 'sonner';
import { PERMISSIONS } from '@erp/shared';
import { ListPageHeader } from '@/components/list/list-page';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { useCashAccounts } from '@/features/accounting/api';
import { useUploadRecordAttachments } from '@/features/dms/api';
import { dueDay, useCreatePayment, useOpenCustomerInvoices, type Invoice } from '@/features/invoicing/api';
import { fillInOrder, summariseReceipt, tickAmount, type AllocationInputs } from '@/features/invoicing/receipt-allocation';
import { PICKABLE_TENDER_CATEGORIES, tenderAccountsFor } from '@/features/invoicing/tender-accounts';
import { usePartner } from '@/features/partners/api';
import { useBaseCurrency } from '@/features/sales/deposits';
import { apiErrorMessage } from '@/lib/api-error';
import { OldDocumentNote } from '@/components/accounting/old-balances';
import { date, localDateInput, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { Field } from '@/pages/crm/crm-ui';
import { useAuthStore } from '@/stores/auth.store';
import { localDayOf } from '@/lib/dates';

const selectCls = 'h-9 w-full rounded-md border bg-background px-2 text-sm';

const METHODS: Array<[string, string]> = [
  ['cash', tx('Cash')], ['bank', tx('Bank transfer')], ['mobile_money', tx('Mobile money')], ['card', tx('Card')], ['cheque', tx('Cheque')],
];

/** An invoice's ISO currency; a blank or a legacy row id means the company currency. */
const invoiceCurrency = (d: Invoice, base: string) =>
  /^[A-Za-z]{3}$/.test((d.currencyId ?? '').trim()) ? (d.currencyId as string).trim().toUpperCase() : base;

/**
 * Receive a customer payment: one receipt over several open invoices, a part payment, or money kept on the customer's
 * account (the receipt's unapplied amount, allocated later from the receipt). `?partnerId=` preselects the customer.
 */
export function ReceivePaymentPage() {
  const [params, setParams] = useSearchParams();
  const partnerId = params.get('partnerId') ?? '';
  const { data: partner } = usePartner(partnerId || undefined);
  const pick = (id: string) => setParams(id ? { partnerId: id } : {}, { replace: true });
  return (
    <div className="space-y-4">
      <ListPageHeader icon={HandCoins} title={tx('Receive payment')}
        description={tx('Record money from a customer against one or more invoices. Part payments are fine.')}
        actions={<Button variant="outline" asChild><Link to="/payments">{tx('Customer Receipts')}</Link></Button>} />
      <section className="rounded-xl border bg-card p-4 shadow-sm">
        <Field label={tx('Customer')} className="max-w-md">
          <PartnerPicker type="customer" value={partnerId} label={partner?.name} onPick={pick} />
        </Field>
      </section>
      {/* Keyed by customer: amounts and ticks never carry over to another customer. */}
      {partnerId && <ReceiptForm key={partnerId} partnerId={partnerId} />}
    </div>
  );
}

function ReceiptForm({ partnerId }: { partnerId: string }) {
  const navigate = useNavigate();
  const has = useAuthStore((s) => s.hasPermission);
  const base = useBaseCurrency().toUpperCase();
  const open = useOpenCustomerInvoices(partnerId);
  const create = useCreatePayment();
  const uploadProof = useUploadRecordAttachments();
  const canPickAccount = has(PERMISSIONS.account.read);
  const canAttach = has(PERMISSIONS.dms.documentWrite);
  const { data: accounts = [] } = useCashAccounts(canPickAccount);

  const [currencyChoice, setCurrencyChoice] = useState('');
  const [amount, setAmount] = useState('');
  /** Until an amount is typed it follows the ticked invoices. */
  const [amountTyped, setAmountTyped] = useState(false);
  const [inputs, setInputs] = useState<AllocationInputs>({});
  /** Once a line is edited by hand, typing the amount no longer re-spreads it. */
  const [manual, setManual] = useState(false);
  const [keepOnAccount, setKeepOnAccount] = useState(false);
  const [method, setMethod] = useState('cash');
  const [paymentDate, setPaymentDate] = useState(localDateInput());
  const [accountId, setAccountId] = useState('');
  const [rate, setRate] = useState('');
  const [reference, setReference] = useState('');
  const [files, setFiles] = useState<File[]>([]);
  const [error, setError] = useState<string | null>(null);

  const all = useMemo(() => open.data?.invoices ?? [], [open.data]);
  const currencies = useMemo(() => [...new Set([base, ...all.map((d) => invoiceCurrency(d, base))])], [all, base]);
  // Open on a currency the customer owes in: the company's when it has invoices in it, else the first foreign one.
  const currency = currencyChoice || (all.length && !all.some((d) => invoiceCurrency(d, base) === base) ? currencies[1] : base);
  const foreign = currency !== base;
  const docs = useMemo(() => all.filter((d) => invoiceCurrency(d, base) === currency), [all, base, currency]);
  const balances = useMemo(() => docs.map((d) => ({ id: d.id, residual: Number(d.amountResidual) })), [docs]);

  const ticked = summariseReceipt(amount, balances, inputs);
  const received = amountTyped ? amount : ticked.allocated > 0 ? String(ticked.allocated) : '';
  const summary = summariseReceipt(received, balances, inputs);
  const today = localDateInput();
  const outstanding = balances.reduce((s, b) => s + b.residual, 0);

  const accountChoices = !canPickAccount ? []
    : foreign
      ? accounts.filter((a) => a.currencyState === 'designated' && a.currencyCode === currency
        && (PICKABLE_TENDER_CATEGORIES[method] ?? []).includes(a.accountType))
      : tenderAccountsFor(method, accounts, base);

  const reset = () => { setAmount(''); setAmountTyped(false); setInputs({}); setManual(false); setKeepOnAccount(false); };
  const changeCurrency = (c: string) => { setCurrencyChoice(c); setAccountId(''); setRate(''); reset(); };
  const changeAmount = (v: string) => {
    setAmount(v);
    setAmountTyped(v !== '');
    setKeepOnAccount(false);
    if (!manual) setInputs(fillInOrder(v, balances));
  };
  const setLine = (id: string, v: string) => { setManual(true); setKeepOnAccount(false); setInputs((a) => ({ ...a, [id]: v })); };
  const toggle = (id: string, on: boolean) => {
    const inv = balances.find((b) => b.id === id);
    if (inv) setLine(id, on ? tickAmount(inv, amountTyped, summary) : '');
  };
  const spread = () => {
    setManual(false);
    setKeepOnAccount(false);
    setInputs(fillInOrder(amountTyped ? amount : outstanding, balances));
  };

  const problem = !(Number(received) > 0) ? tx('Enter the amount received, or tick the invoices being paid.')
    : summary.overpaidIds.length ? tx('An invoice cannot be given more than it owes.')
      : summary.onAccount < 0 ? tx('The invoices add up to more than the amount received.')
        : !paymentDate || paymentDate > today ? tx('A receipt cannot be dated in the future.')
          : summary.onAccount > 0 && !keepOnAccount ? tx('Confirm that the rest stays on the customer\'s account.')
            : null;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (problem || create.isPending) return;
    setError(null);
    try {
      const payment = await create.mutateAsync({
        partnerId,
        paymentDate,
        amount: Number(received),
        paymentMethod: method,
        reference: reference.trim() || undefined,
        accountId: accountId || undefined,
        allocations: summary.allocations,
        ...(foreign ? { currencyCode: currency, ...(Number(rate) > 0 ? { exchangeRate: Number(rate) } : {}) } : {}),
      }) as { id?: string; paymentNumber?: string } | undefined;
      toast.success(tx('Receipt {{v1}} recorded', { v1: payment?.paymentNumber ?? '' }));
      if (files.length && payment?.id) {
        // The receipt is booked; a failed upload must not read as a failed payment.
        uploadProof.mutateAsync({ resType: 'payment', resId: payment.id, files })
          .catch(() => toast.warning(tx('Payment saved, but the file did not upload. Attach it on the payment page.')));
      }
      navigate(payment?.id ? `/payments/${payment.id}` : '/payments');
    } catch (err) {
      setError(apiErrorMessage(err, tx('Payment failed')));
    }
  };

  return (
    <form onSubmit={submit} className="grid grid-cols-1 items-start gap-4 lg:grid-cols-[minmax(0,1fr)_22rem]">
      <section className="min-w-0 rounded-xl border bg-card shadow-sm">
        <div className="flex flex-wrap items-center justify-between gap-2 border-b px-4 py-3">
          <div>
            <h2 className="font-semibold">{tx('Open invoices')}</h2>
            <p className="text-sm text-muted-foreground">{tx('Total owed')}: <span className="font-medium tabular-nums text-foreground">{money(outstanding, currency)}</span></p>
          </div>
          <Button type="button" variant="outline" size="sm" disabled={!docs.length} onClick={spread}>
            {amountTyped ? tx('Fill oldest first') : tx('Select all')}
          </Button>
        </div>
        {open.isError ? (
          <div className="p-6 text-center text-sm">
            <p className="text-destructive">{apiErrorMessage(open.error, tx('Could not load this customer\'s invoices.'))}</p>
            <Button type="button" variant="outline" size="sm" className="mt-3" onClick={() => void open.refetch()}>{tx('Try again')}</Button>
          </div>
        ) : (
          <div className="overflow-x-auto">
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead className="w-10" />
                  <TableHead>{tx('Invoice')}</TableHead>
                  <TableHead className="hidden sm:table-cell">{tx('Due')}</TableHead>
                  <TableHead className="hidden text-right sm:table-cell">{tx('Total')}</TableHead>
                  <TableHead className="text-right">{tx('Balance')}</TableHead>
                  <TableHead className="w-28 text-right sm:w-40">{tx('Pay now')}</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {open.isLoading ? (
                  <TableRow><TableCell colSpan={6} className="text-sm text-muted-foreground">{tx('Loading...')}</TableCell></TableRow>
                ) : !docs.length ? (
                  <TableRow><TableCell colSpan={6} className="h-20 text-center text-sm text-muted-foreground">{tx('This customer has no unpaid invoices. Money received now stays on their account.')}</TableCell></TableRow>
                ) : docs.map((d) => {
                  const over = summary.overpaidIds.includes(d.id);
                  const due = dueDay(d);
                  const overdue = !!due && localDayOf(due) < today;
                  return (
                    <TableRow key={d.id}>
                      <TableCell><input type="checkbox" className="h-4 w-4 accent-primary" checked={Number(inputs[d.id]) > 0}
                        aria-label={`${tx('Pay')} ${d.documentNumber}`} onChange={(e) => toggle(d.id, e.target.checked)} /></TableCell>
                      <TableCell><Link to={`/invoices/${d.id}`} className="font-medium text-primary hover:underline">{d.documentNumber}</Link>
                        <span className={cn('block text-xs text-muted-foreground sm:hidden', overdue && 'text-destructive')}>{due ? date(due) : '—'}</span><OldDocumentNote doc={d} /></TableCell>
                      <TableCell className={cn('hidden text-sm sm:table-cell', overdue && 'font-medium text-destructive')}>{due ? date(due) : '—'}</TableCell>
                      <TableCell className="hidden text-right tabular-nums sm:table-cell">{money(d.totalAmount)}</TableCell>
                      <TableCell className="text-right font-medium tabular-nums">{money(d.amountResidual)}</TableCell>
                      <TableCell>
                        <Input type="number" min={0} step="0.01" inputMode="decimal" value={inputs[d.id] ?? ''} placeholder="0" aria-invalid={over}
                          aria-label={`${tx('Pay now')} ${d.documentNumber}`} onChange={(e) => setLine(d.id, e.target.value)}
                          className={cn('h-8 text-right tabular-nums', over && 'border-destructive')} />
                      </TableCell>
                    </TableRow>
                  );
                })}
              </TableBody>
            </Table>
          </div>
        )}
        {!!open.data?.pos.length && (
          <p className="border-t px-4 py-3 text-sm text-muted-foreground">
            {tx('This customer also owes on till sales. Open the sale to take its payment:')}{' '}
            {open.data.pos.slice(0, 5).map((d, i) => (
              <span key={d.id}>{i > 0 && ', '}<Link to={`/invoices/${d.id}`} className="text-primary hover:underline">{d.documentNumber}</Link></span>
            ))}
            {open.data.pos.length > 5 && ` +${open.data.pos.length - 5}`}
          </p>
        )}
      </section>

      <section className="min-w-0 space-y-4 rounded-xl border bg-card p-4 shadow-sm lg:sticky lg:top-4">
        {currencies.length > 1 && (
          <Field label={tx('Currency')}>
            <select className={selectCls} value={currency} onChange={(e) => changeCurrency(e.target.value)}>
              {currencies.map((c) => <option key={c} value={c}>{c}</option>)}
            </select>
          </Field>
        )}
        <Field label={`${tx('Amount received')} (${currency})`}>
          <Input type="number" min={0} step="0.01" inputMode="decimal" value={received} placeholder="0" aria-label={tx('Amount received')}
            onChange={(e) => changeAmount(e.target.value)} className="h-12 text-right text-xl font-semibold tabular-nums" />
        </Field>
        <Field label={tx('Method')}>
          <select className={selectCls} value={method} aria-label={tx('Method')} onChange={(e) => { setMethod(e.target.value); setAccountId(''); }}>
            {METHODS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </Field>
        {accountChoices.length > 0 && (
          <Field label={tx('Received into')}>
            <select className={selectCls} value={accountId} aria-label={tx('Received into')} onChange={(e) => setAccountId(e.target.value)}>
              <option value="">{tx('Default account for this method')}</option>
              {accountChoices.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}
            </select>
          </Field>
        )}
        {foreign && (
          <Field label={`${tx('Exchange rate')} (1 ${currency} = ? ${base})`}>
            <Input type="number" min={0} step="any" value={rate} placeholder={tx('From the rate table')} onChange={(e) => setRate(e.target.value)} />
          </Field>
        )}
        <Field label={tx('Received on')}><Input type="date" max={today} value={paymentDate} onChange={(e) => setPaymentDate(e.target.value)} /></Field>
        <Field label={tx('Reference')}><Input value={reference} maxLength={120} placeholder={tx('Receipt no., MoMo ID or bank slip')} onChange={(e) => setReference(e.target.value)} /></Field>
        {canAttach && <Field label={tx('Attach proof (optional)')}><Input type="file" multiple onChange={(e) => setFiles(Array.from(e.target.files ?? []))} /></Field>}

        <dl className="space-y-1 border-t pt-3 text-sm">
          <div className="flex justify-between"><dt className="text-muted-foreground">{tx('On invoices')}</dt><dd className="tabular-nums">{money(summary.allocated, currency)}</dd></div>
          <div className="flex justify-between"><dt className="text-muted-foreground">{tx('Left over')}</dt>
            <dd className={cn('tabular-nums', summary.onAccount < 0 && 'text-destructive')}>{money(summary.onAccount, currency)}</dd></div>
        </dl>
        {summary.onAccount > 0 && (
          <label className="flex items-start gap-2 rounded-lg border bg-muted/40 p-3 text-sm">
            <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={keepOnAccount} onChange={(e) => setKeepOnAccount(e.target.checked)} />
            <span>{tx('Keep {{v1}} on the customer\'s account. It can be put on later invoices from the receipt.', { v1: money(summary.onAccount, currency) })}</span>
          </label>
        )}
        {error && <p role="alert" className="rounded-md border border-destructive/40 bg-destructive/5 p-3 text-sm text-destructive">{error}</p>}
        <Button type="submit" size="lg" className="w-full" disabled={!!problem || create.isPending || open.isLoading}>
          {create.isPending ? tx('Saving…') : tx('Record receipt')}
        </Button>
        {problem && Number(received) > 0 && <p className="text-xs text-muted-foreground">{problem}</p>}
      </section>
    </form>
  );
}
