import { useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { useParams, useNavigate, useSearchParams } from 'react-router';
import { ArrowLeft, Save } from 'lucide-react';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';
import { apiMessage, notify } from '@/lib/notify';
import { formatMoney } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { preselectedAccount, usePoPayable, usePurchasePaymentAccounts, usePurchasePaymentCurrencies } from '@/features/procurement/api';
import { cashFigures, NOTHING_TYPED, type CashTyped } from '@/features/procurement/cash-in-currency';
import { SupplierBankAccountSelect } from '@/features/procurement/supplier-bank-account-select';
import { localDay } from '@/lib/dates';
import { CashInCurrencyFields } from './CashInCurrencyFields';
import { PO_PAYMENT_METHOD_LABELS, PO_PAYMENT_TYPE_LABELS } from './po-ui';

interface PO {
  id: string; orderNumber: string; status: string; partnerId?: string;
  totalAmount: number; totalPaid: number | null;
  currencyCode: string; paymentType: string; paymentStatus: string | null;
}

interface Register { id: string; code?: string; name: string; isActive?: boolean }

const today = () => localDay();

/**
 * Records a payment made to the supplier for received goods, on an order of either payment type: how it was paid
 * (method) and the account the money left. Opened by itself after the receipt of an order that is paid on receipt.
 */
export function PurchaseOrderPayPage() {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [amount, setAmount] = useState('');
  const [reference, setReference] = useState('');
  const [params] = useSearchParams();
  const [chosenMethod, setChosenMethod] = useState('');
  /** The account chosen per kind: switching between methods keeps both choices. */
  const [chosenAccount, setChosenAccount] = useState<Record<string, string>>({});
  const [cashRegisterId, setCashRegisterId] = useState('');
  const [paidAt, setPaidAt] = useState(today());
  const [exchangeRate, setExchangeRate] = useState('');
  const [supplierBankAccountId, setSupplierBankAccountId] = useState('');
  /** The currency of the cash handed over; '' is the company's own. */
  const [chosenCash, setChosenCash] = useState('');
  const [cashTyped, setCashTyped] = useState<CashTyped>(NOTHING_TYPED);
  const baseCurrency = useAuthStore((s) => s.organization?.currencyCode ?? '');

  const po = useQuery<PO>({
    queryKey: ['purchase-order', id],
    queryFn: async () => (await api.get<PO>(`/procurement/purchase-orders/${id}`)).data,
    enabled: !!id,
  });

  const payable = usePoPayable(id);
  const method = chosenMethod || (po.data?.paymentType === 'cash' ? 'cash' : 'bank');

  // Cash leaves the drawer of a register; everything else an account named here (cheques are drawn on a bank account).
  const accounts = usePurchasePaymentAccounts(method !== 'cash');
  const accountKind = method === 'mobile_money' ? 'mobile_money' : 'bank';
  const accountChoices = (accounts.data ?? []).filter((a) => a.accountType === accountKind);
  const accountId = method === 'cash' ? '' : chosenAccount[accountKind] ?? preselectedAccount(accountChoices);
  // Without the list (the request failed) the server falls back to the account mapped for the method.
  const accountMissing = method !== 'cash' && !accountId && !accounts.isError;

  const orderCurrency = (payable.data?.currencyCode ?? po.data?.currencyCode ?? '').toUpperCase();
  const foreignOrder = !!orderCurrency && !!baseCurrency && orderCurrency !== baseCurrency.toUpperCase();

  const registers = useQuery<Register[]>({
    queryKey: ['cash-registers', 'pay-po'],
    queryFn: async () =>
      (await api.get<{ data: Register[] }>('/cash-registers', { params: { pageSize: 100 } })).data?.data ?? [],
    enabled: method === 'cash',
    retry: false,
  });

  // ADR-S106: cash can leave a drawer of another currency of the open shift. An order in another currency is paid in
  // that currency or in the company's, so a payment never spans three.
  const cash = usePurchasePaymentCurrencies(cashRegisterId, method === 'cash').data;
  const cashCurrencies = method !== 'cash' || !cash ? []
    : cash.currencies.filter((c) => !foreignOrder || c.currencyCode === orderCurrency);
  const cashCurrency = cashCurrencies.find((c) => c.currencyCode === chosenCash);
  const inCurrency = !!cashCurrency && !foreignOrder;
  const figures = payable.data;
  const payableNow = Number(figures?.payableNow ?? 0);
  const handed = inCurrency && cash ? cashFigures(cashTyped, payableNow, cashCurrency.rate === null ? null
    : Number(cashCurrency.rate), cashCurrency.decimals, cash.baseCurrency.decimals) : null;
  const amountValue = amount ? Number(amount) : payableNow;

  const payMut = useMutation({
    mutationFn: async () =>
      await idempotentPost(`/procurement/purchase-orders/${id}/pay`, {
        amount: handed ? handed.settles : cashCurrency ? amountValue : amount ? Number(amount) : undefined,
        tenderCurrency: cashCurrency?.currencyCode,
        tenderAmount: handed ? handed.handed : cashCurrency ? amountValue : undefined,
        changeAmount: handed?.change || undefined,
        reference: reference || undefined,
        method,
        cashRegisterId: method === 'cash' && cashRegisterId ? cashRegisterId : undefined,
        accountId: accountId || undefined,
        // purchase readiness H7: a bank transfer names one of the supplier's verified accounts
        supplierBankAccountId: method === 'bank' && supplierBankAccountId ? supplierBankAccountId : undefined,
        paidAt: paidAt || undefined,
        // FX-3: a foreign order is paid at the stated rate (blank = the rate table); realised FX is posted.
        exchangeRate: foreignOrder && !cashCurrency && Number(exchangeRate) > 0 ? Number(exchangeRate) : undefined,
      }),
    onSuccess: () => {
      notify.success(tx('Payment recorded'));
      qc.invalidateQueries({ queryKey: ['purchase-order', id] });
      qc.invalidateQueries({ queryKey: ['purchase-orders'] });
      if (method === 'cash') qc.invalidateQueries({ queryKey: ['cash-session'] });
      navigate(`/procurement/purchase-orders/${id}`);
    },
    onError: (e: any) => notify.error(apiMessage(e, tx('Failed'))),
  });

  if (po.isLoading || payable.isLoading) return <Skeleton className="h-96 w-full" />;
  if (po.error || !po.data) return <Card><CardContent className="p-8 text-center text-destructive">{tx('Not found')}</CardContent></Card>;

  const data = po.data;
  const currency = figures?.currencyCode ?? data.currencyCode;
  const canPay = !!figures?.canPay;
  const complete = inCurrency ? !!handed && handed.settles > 0 && handed.change !== null : amountValue > 0;
  const tiles: { label: string; value: number | string | undefined; tone?: string }[] = [
    { label: tx('Total'), value: data.totalAmount },
    { label: tx('Received (vouchered)'), value: figures?.received },
    { label: tx('Billed or returned'), value: figures?.billed },
    { label: tx('Settled claims'), value: figures?.claimed },
    { label: tx('Already Paid'), value: figures?.paid ?? data.totalPaid ?? 0, tone: 'text-emerald-600' },
    { label: tx('Owed to supplier (ledger)'), value: figures?.supplierOwed },
    { label: tx('Payable now'), value: payableNow, tone: 'text-amber-600' },
  ];

  return (
    <div className="space-y-4">
      <div className="flex items-center gap-3">
        <Button variant="ghost" size="icon" onClick={() => navigate(-1)}>
          <ArrowLeft className="h-5 w-5" />
        </Button>
        <div>
          <h1 className="text-2xl font-semibold">{tx('Register Payment')}</h1>
          <p className="text-sm text-muted-foreground">
            {data.orderNumber} · {PO_PAYMENT_TYPE_LABELS[data.paymentType] ?? data.paymentType}
          </p>
        </div>
      </div>

      {params.get('received') && canPay && (
        <Card><CardContent className="flex flex-wrap items-center justify-between gap-3 p-4 text-sm">
          <p>{tx('The goods are received. Record the payment you made to the supplier, or leave the order unpaid for now.')}</p>
          <Button variant="outline" onClick={() => navigate(`/procurement/purchase-orders/${id}`, { replace: true })}>{tx('Not paid yet')}</Button>
        </CardContent></Card>
      )}

      {payable.error && (
        <Card><CardContent className="p-4 text-sm text-destructive">
          {apiMessage(payable.error, tx('Could not load what is payable on this order'))}
        </CardContent></Card>
      )}

      <div className="grid grid-cols-2 gap-3 md:grid-cols-4">
        {tiles.map((t) => (
          <Card key={t.label}>
            <CardHeader className="p-4 pb-2 sm:p-6 sm:pb-2"><CardTitle className="text-sm text-muted-foreground">{t.label}</CardTitle></CardHeader>
            <CardContent className="p-4 pt-0 sm:p-6 sm:pt-0">
              <p className={`break-words text-base font-bold sm:text-xl ${t.tone ?? ''}`}>
                {t.value === undefined || t.value === null ? '—' : formatMoney(Number(t.value), currency)}
              </p>
            </CardContent>
          </Card>
        ))}
      </div>

      {figures?.message && (
        <Card><CardContent className="p-4 text-sm text-amber-700">{figures.message}</CardContent></Card>
      )}

      <Card>
        <CardHeader><CardTitle>{tx('Payment details')}</CardTitle></CardHeader>
        <CardContent className="grid gap-3 md:grid-cols-2">
          {!inCurrency && <div>
            <label className="text-sm font-medium" htmlFor="po-pay-amount">
              {tx('Amount')} <span className="text-muted-foreground">{tx('(default: full remaining)')}</span>
            </label>
            <Input
              id="po-pay-amount"
              type="number"
              min={0.01}
              max={payableNow > 0 ? payableNow : undefined}
              step="0.01"
              className="mt-1"
              value={amount}
              onChange={(e) => setAmount(e.target.value)}
              placeholder={`${payableNow.toFixed(2)}`}
            />
          </div>}
          <div>
            <label className="text-sm font-medium" htmlFor="po-pay-date">{tx('Payment date')}</label>
            <Input
              id="po-pay-date"
              type="date"
              className="mt-1"
              value={paidAt}
              max={today()}
              onChange={(e) => setPaidAt(e.target.value)}
            />
          </div>
          <div>
            <label className="text-sm font-medium" htmlFor="po-pay-method">{tx('Payment method')}</label>
            <select
              id="po-pay-method"
              className="mt-1 h-9 w-full rounded-md border bg-background px-3 text-sm"
              value={method}
              onChange={(e) => setChosenMethod(e.target.value)}
            >
              {Object.entries(PO_PAYMENT_METHOD_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select>
          </div>
          {method !== 'cash' && (
            <div>
              <label className="text-sm font-medium" htmlFor="po-pay-account">{tx('Paid from account')}</label>
              <select
                id="po-pay-account"
                className="mt-1 h-9 w-full rounded-md border bg-background px-3 text-sm"
                value={accountId}
                onChange={(e) => setChosenAccount((cur) => ({ ...cur, [accountKind]: e.target.value }))}
              >
                <option value="">{tx('Select an account…')}</option>
                {accountChoices.map((a) => <option key={a.id} value={a.id}>{a.code} — {a.name}</option>)}
              </select>
              {accounts.isSuccess && accountChoices.length === 0 && (
                <p className="mt-1 text-xs text-amber-700">
                  {tx('No account of this kind is set up yet. Add one under Cash and Banks → Accounts, or choose another payment method.')}
                </p>
              )}
            </div>
          )}
          {method === 'cash' && (
            <div>
              <label className="text-sm font-medium" htmlFor="po-pay-register">{tx('Register')}</label>
              <select
                id="po-pay-register"
                className="mt-1 h-9 w-full rounded-md border bg-background px-3 text-sm"
                value={cashRegisterId}
                onChange={(e) => setCashRegisterId(e.target.value)}
              >
                <option value="">{tx('My open register')}</option>
                {(registers.data ?? []).filter((r) => r.isActive !== false).map((r) => (
                  <option key={r.id} value={r.id}>{r.code ? `${r.code} — ${r.name}` : r.name}</option>
                ))}
              </select>
              <p className="mt-1 text-xs text-muted-foreground">
                {tx('The register must have an open session; the cash is paid out of its drawer.')}
              </p>
            </div>
          )}
          {cashCurrencies.length > 0 && (
            <div>
              <label className="text-sm font-medium" htmlFor="po-pay-currency">{tx('Paid with')}</label>
              <select
                id="po-pay-currency"
                className="mt-1 h-9 w-full rounded-md border bg-background px-3 text-sm"
                value={cashCurrency?.currencyCode ?? ''}
                onChange={(e) => { setChosenCash(e.target.value); setCashTyped(NOTHING_TYPED); }}
              >
                <option value="">{tx('{{v1}} from the drawer', { v1: baseCurrency })}</option>
                {cashCurrencies.map((c) => (
                  <option key={c.currencyCode} value={c.currencyCode}>{tx('{{v1}} from the drawer', { v1: c.currencyCode })}</option>
                ))}
              </select>
            </div>
          )}
          {inCurrency && cash && (
            <CashInCurrencyFields
              currency={cashCurrency}
              base={cash.baseCurrency}
              payable={payableNow}
              typed={cashTyped}
              figures={handed}
              onChange={setCashTyped}
            />
          )}
          {method === 'bank' && (
            <SupplierBankAccountSelect
              id="po-pay-bank-account"
              partnerId={data.partnerId}
              value={supplierBankAccountId}
              onChange={setSupplierBankAccountId}
            />
          )}
          {foreignOrder && !cashCurrency && (
            <div>
              <label className="text-sm font-medium" htmlFor="po-pay-rate">
                {tx('Exchange rate (optional)')} <span className="text-muted-foreground">1 {orderCurrency} = ? {baseCurrency}</span>
              </label>
              <Input
                id="po-pay-rate"
                type="number"
                min={0}
                step="any"
                className="mt-1"
                value={exchangeRate}
                onChange={(e) => setExchangeRate(e.target.value)}
                placeholder={tx('rate table')}
              />
              <p className="mt-1 text-xs text-muted-foreground">
                {tx('Paid in {{v1}}; the difference to the bill rate is posted as realised FX gain or loss.', { v1: orderCurrency })}
              </p>
            </div>
          )}
          <div>
            <label className="text-sm font-medium" htmlFor="po-pay-reference">{tx('Reference')}</label>
            <Input
              id="po-pay-reference"
              className="mt-1"
              value={reference}
              onChange={(e) => setReference(e.target.value)}
              placeholder={method === 'cheque' ? tx('Cheque number') : method === 'mobile_money' ? tx('Transaction ID') : tx('Optional (e.g. receipt #)')}
            />
          </div>
        </CardContent>
      </Card>

      <div className="flex justify-end gap-2">
        <Button variant="outline" onClick={() => navigate(-1)}>{tx('Cancel')}</Button>
        <Button
          onClick={() => payMut.mutate()}
          disabled={payMut.isPending || !canPay || !complete || accountMissing}
        >
          <Save className="mr-2 h-4 w-4" />
          {payMut.isPending ? tx('Recording…') : tx('Pay {{v1}}', { v1: !inCurrency ? formatMoney(amountValue, currency)
            : handed ? formatMoney(handed.handed, cashCurrency.currencyCode) : cashCurrency.currencyCode })}
        </Button>
      </div>
    </div>
  );
}
