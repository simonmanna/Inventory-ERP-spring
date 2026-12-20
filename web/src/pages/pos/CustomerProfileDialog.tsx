import { orgCur } from '@/features/pos/currency';
/**
 * POS P7 — Customer profile dialog (loyalty + store credit + tab).
 *
 * Shows the customer's points balance, store credit, and open tab — and
 * lets the cashier redeem points, issue/redeem store credit, or
 * open/charge/settle a tab. Triggered from the customer's name pill in
 * the OrderPanel.
 *
 * POS readiness W2b: it also lists the customer's unpaid sales on account (credit sales) and takes a payment for
 * each through the same route as the Receivables page, so a customer who comes to pay is served at the till.
 */
import React, { useState } from 'react';
import { Star, BookOpen, Plus, X, Check } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter, DialogDescription } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { idempotencyOf, idempotentPost } from '@/lib/idempotent-request';
import { usePosPaymentMethods } from '@/features/pos/payment-accounts';
import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import { toast } from 'sonner';
import { tx } from '@/lib/i18n/tx';
import { useOpenCreditInvoices } from '@/pages/pos/api';
import { creditOwed } from '@/features/pos/payment-rules';
import { RecordCreditPaymentDialog, type CreditPaymentTarget } from './RecordCreditPaymentDialog';

interface Props {
  open: boolean;
  partnerId: string | null;
  partnerName?: string;
  onClose: () => void;
}

const fmt = (n: number | string) => `${orgCur()} ${Number(n || 0).toLocaleString()}`;

interface BalanceResp { points: number; expiringSoon: number; programId: string | null; }
interface CreditResp { balance: number; expiresAt: string | null; }
interface TabResp { id: string; balance: number; creditLimit: number; isOpen: boolean; openedAt: string; }

export const CustomerProfileDialog: React.FC<Props> = ({ open, partnerId, partnerName, onClose }) => {
  const qc = useQueryClient();
  const [tab, setTab] = useState<'overview' | 'loyalty' | 'credit' | 'tab'>('overview');
  /* W2b: unpaid sales on account, oldest first; a payment goes through POST /pos/invoices/:id/payments. */
  const { data: openCredit } = useOpenCreditInvoices({ partnerId: partnerId ?? undefined, pageSize: 50 }, open && !!partnerId);
  const owed = creditOwed(openCredit?.rows);
  const [creditTarget, setCreditTarget] = useState<CreditPaymentTarget | null>(null);
  const [redeemPoints, setRedeemPoints] = useState('');
  const [creditAmount, setCreditAmount] = useState('');
  const [tabPayAmount, setTabPayAmount] = useState('');
  // The payment modes the till is set up with (the same list as the payment dialog): each is bound to the account
  // its money lands in. '' = plain cash into the shift's drawer.
  const { data: payMethods = [] } = usePosPaymentMethods();
  const tabPayOptions = payMethods.filter((m) => m.isActive && m.kind !== 'cash' && m.kind !== 'store_credit');
  const [tabPayMethodId, setTabPayMethodId] = useState('');
  const tabPayChoice = tabPayOptions.find((m) => m.id === tabPayMethodId);
  const tabPayMethod = tabPayChoice?.kind ?? 'cash';
  const [tabPayReference, setTabPayReference] = useState('');

  const { data: balance, isLoading: balLoading } = useQuery({
    queryKey: ['pos-loyalty-balance', partnerId],
    queryFn: async () => (await api.get<BalanceResp>(`/pos/loyalty/balance/${partnerId}`)).data,
    enabled: !!partnerId,
    refetchInterval: 30_000,
  });
  const { data: credit } = useQuery({
    queryKey: ['pos-credit', partnerId],
    queryFn: async () => (await api.get<CreditResp>(`/pos/loyalty/credit/${partnerId}`)).data,
    enabled: !!partnerId,
  });
  const { data: tabRow } = useQuery({
    queryKey: ['pos-tab', partnerId],
    queryFn: async () => (await api.get<TabResp | null>(`/pos/loyalty/tab/${partnerId}`)).data,
    enabled: !!partnerId,
  });

  const ensureProgram = useMutation({
    mutationFn: async () => (await api.post('/pos/loyalty/program/ensure')).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-loyalty-balance', partnerId] }),
  });
  const redeem = useMutation({
    // Accounting Wave D4: redeeming points issues store credit. idempotentPost keeps one Idempotency-Key until the
    // server answers, so a double click or a retry after a lost answer redeems once.
    mutationFn: (body: { points: number }) => idempotentPost('/pos/loyalty/redeem', { partnerId, ...body }),
    onSuccess: (r: any) => {
      // R-series: redeemed points become store credit; the sale takes them as a Store credit tender.
      if (r?.storeCreditBalance != null) {
        toast.success(tx('Redeemed {{redeemed}} points into store credit. Balance {{v2}}: take it as a Store credit tender at payment.', { redeemed: r.redeemed, v2: fmt(r.storeCreditBalance) }));
      } else {
        toast.success(tx('Redeemed {{redeemed}} points.', { redeemed: r?.redeemed ?? '' }));
      }
      qc.invalidateQueries({ queryKey: ['pos-loyalty-balance', partnerId] });
      qc.invalidateQueries({ queryKey: ['pos-credit', partnerId] });
      qc.invalidateQueries({ queryKey: ['pos-store-credit', partnerId] });
      setRedeemPoints('');
    },
    onError: (e: any) => toast.error(idempotencyOf(e)?.message || e?.response?.data?.message || tx('Redemption failed')),
  });
  const issueCredit = useMutation({
    // A-001: issuance is a manager-only, funded, capped operation. The cashier
    // UI requires pos:override and a named funding account (bank/expense) —
    // credit can never be minted out of thin air from the terminal.
    // Accounting Wave D4: one Idempotency-Key per issue (idempotentPost), so a retry never issues the credit twice.
    mutationFn: (body: { amount: number; source: string; fundingAccountId: string; notes?: string }) =>
      idempotentPost('/pos/loyalty/credit/issue', { partnerId, ...body }),
    onSuccess: (r: any) => {
      toast.success(tx('Issued {{v1}} credit. New balance: {{v2}}', { v1: fmt(body_credit_amount), v2: fmt(r.balance) }));
      qc.invalidateQueries({ queryKey: ['pos-credit', partnerId] });
      setCreditAmount('');
      setCreditFunding('');
    },
    onError: (e: any) => toast.error(idempotencyOf(e)?.message || e?.response?.data?.message || tx('Issuance failed')),
  });
  const canIssueCredit = usePosAuthStore((s) => s.user?.permissions?.includes('pos:override') ?? false);
  const [creditFunding, setCreditFunding] = useState('');
  const openTab = useMutation({
    mutationFn: async () => (await api.post('/pos/loyalty/tab/open', { partnerId })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-tab', partnerId] }),
  });
  const settleTab = useMutation({
    // Readiness 2026-12-08 (finding 5): a tab payment is a real receipt in the cashier's open shift. It names its
    // tender, and idempotentPost keeps one Idempotency-Key until the server answers, so a retry after a lost answer
    // is the same payment and never a second one.
    mutationFn: (body: { amount: number }) => idempotentPost<{ balance: number }>('/pos/loyalty/tab/settle', {
      partnerId,
      ...body,
      method: tabPayMethod,
      accountId: tabPayChoice?.accountId ?? undefined,
      reference: tabPayMethod !== 'cash' && tabPayReference.trim() ? tabPayReference.trim() : undefined,
    }),
    onSuccess: (r: any, vars: any) => {
      toast.success(tx('Tab payment of {{v1}} received. New balance: {{v2}}', { v1: fmt(vars.amount), v2: fmt(r.balance) }));
      qc.invalidateQueries({ queryKey: ['pos-tab', partnerId] });
      qc.invalidateQueries({ queryKey: ['cash-session'] });
      setTabPayAmount('');
      setTabPayReference('');
    },
    onError: (e: any) => toast.error(idempotencyOf(e)?.message || e?.response?.data?.message || tx('Payment failed')),
  });

  if (!partnerId) return null;
  const body_credit_amount = Number(creditAmount);

  return (
    <>
    <Dialog open={open} onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[560px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Star className="h-4 w-4 text-amber-500" />
            {partnerName ?? tx('Customer')}
          </DialogTitle>
          <DialogDescription>{tx('Loyalty, store credit, open tab and sales on account.')}</DialogDescription>
        </DialogHeader>

        <div className="pos-reports-tabs">
          <button className={'pos-reports-tab' + (tab === 'overview' ? ' active' : '')} onClick={() => setTab('overview')}>{tx('Overview')}</button>
          <button className={'pos-reports-tab' + (tab === 'loyalty' ? ' active' : '')} onClick={() => setTab('loyalty')}>{tx('Loyalty')}</button>
          <button className={'pos-reports-tab' + (tab === 'credit' ? ' active' : '')} onClick={() => setTab('credit')}>{tx('Store Credit')}</button>
          <button className={'pos-reports-tab' + (tab === 'tab' ? ' active' : '')} onClick={() => setTab('tab')}>{tx('Tab')}</button>
        </div>

        {tab === 'overview' ? (
          <div className="pos-report-grid">
            <div className="pos-report-card">
              <h3>{tx('Loyalty points')}</h3>
              <div className="big text-amber-600">{balLoading ? '…' : (balance?.points ?? 0)}</div>
              {balance?.expiringSoon ? <p className="text-xs text-slate-500 mt-1">{balance.expiringSoon} {tx('expiring soon')}</p> : null}
            </div>
            <div className="pos-report-card">
              <h3>{tx('Store credit')}</h3>
              <div className="big text-emerald-600">{fmt(credit?.balance ?? 0)}</div>
            </div>
            <div className="pos-report-card">
              <h3>{tx('Open tab')}</h3>
              <div className={'big ' + (Number(tabRow?.balance ?? 0) > 0 ? 'text-rose-600' : 'text-slate-500')}>
                {tabRow ? fmt(tabRow.balance) : '—'}
              </div>
              {tabRow?.creditLimit ? <p className="text-xs text-slate-500 mt-1">{tx('limit')} {fmt(tabRow.creditLimit)}</p> : null}
            </div>
            <div className="pos-report-card">
              <h3>{tx('Owes on account')}</h3>
              <div className={'big ' + (owed.total > 0 ? 'text-rose-600' : 'text-slate-500')} data-testid="owes-on-account">
                {fmt(owed.total)}
              </div>
              {owed.count > 0 ? (
                <button type="button" className="mt-1 text-xs font-semibold text-primary underline" onClick={() => setTab('tab')}>
                  {tx('{{n}} unpaid sale(s) — receive payment', { n: owed.count })}
                </button>
              ) : null}
            </div>
          </div>
        ) : null}

        {tab === 'loyalty' ? (
          <div className="space-y-3">
            <div className="rounded-lg bg-amber-50 border border-amber-200 p-3 flex items-center justify-between">
              <span className="font-bold text-amber-900">{tx('Current balance')}</span>
              <span className="text-2xl font-extrabold text-amber-900">{balance?.points ?? 0} {tx('pts')}</span>
            </div>
            {!balance?.programId ? (
              <Button onClick={() => ensureProgram.mutate()} className="w-full" disabled={ensureProgram.isPending}>
                <Plus className="h-4 w-4 mr-1" /> {tx('Activate loyalty program')}
              </Button>
            ) : null}
            <div>
              <Label>{tx('Redeem points (1 point =')} {orgCur()} {balance?.programId ? '100' : '—'})</Label>
              <div className="flex gap-2">
                <Input
                  type="number"
                  value={redeemPoints}
                  onChange={(e) => setRedeemPoints(e.target.value)}
                  placeholder="e.g. 50"
                />
                <Button
                  onClick={() => redeem.mutate({ points: Number(redeemPoints) })}
                  disabled={redeem.isPending || !redeemPoints}
                  style={{ background: '#f59e0b' }}
                >
                  <Check className="h-4 w-4 mr-1" /> {tx('Redeem')}
                </Button>
              </div>
            </div>
          </div>
        ) : null}

        {tab === 'credit' ? (
          <div className="space-y-3">
            <div className="rounded-lg bg-emerald-50 border border-emerald-200 p-3 flex items-center justify-between">
              <span className="font-bold text-emerald-900">{tx('Available credit')}</span>
              <span className="text-2xl font-extrabold text-emerald-900">{fmt(credit?.balance ?? 0)}</span>
            </div>
            <div>
              <Label>{tx('Issue credit (gift card / promo / refund-to-credit)')}</Label>
              {canIssueCredit ? (
                <div className="space-y-2">
                  <div className="flex gap-2">
                    <Input
                      type="number"
                      value={creditAmount}
                      onChange={(e) => setCreditAmount(e.target.value)}
                      placeholder="e.g. 10000"
                    />
                    <Input
                      value={creditFunding}
                      onChange={(e) => setCreditFunding(e.target.value)}
                      placeholder={tx('Funding account id (bank/expense)')}
                      className="font-mono text-xs"
                    />
                    <Button
                      onClick={() => issueCredit.mutate({ amount: body_credit_amount, source: 'gift_card', fundingAccountId: creditFunding.trim() })}
                      disabled={issueCredit.isPending || !body_credit_amount || !creditFunding.trim()}
                      style={{ background: '#16a34a' }}
                    >
                      <Plus className="h-4 w-4 mr-1" /> {tx('Issue')}
                    </Button>
                  </div>
                  <p className="text-[11px] text-slate-500">
                    {tx('Manager override required. Credit is funded from a named bank/expense account and posts a funding journal — it can never be created without money behind it.')}
                  </p>
                </div>
              ) : (
                <p className="text-xs text-slate-500 py-2">
                  {tx('Issuing store credit requires manager authority (pos:override). Ask a manager, or refund a payment to store credit instead.')}
                </p>
              )}
            </div>
          </div>
        ) : null}

        {tab === 'tab' ? (
          <div className="space-y-3">
            {owed.count > 0 ? (
              <div className="rounded-lg border border-rose-200 bg-rose-50 p-3" data-testid="credit-invoices">
                <div className="mb-2 flex items-center justify-between">
                  <span className="font-bold">{tx('Sales on account, unpaid')}</span>
                  <span className="text-lg font-extrabold text-rose-700">{fmt(owed.total)}</span>
                </div>
                <ul className="max-h-40 space-y-1 overflow-y-auto">
                  {(openCredit?.rows ?? []).filter((r) => Number(r.amountResidual) > 0.005).map((r) => (
                    <li key={r.invoiceId} className="flex items-center gap-2 rounded bg-white px-2 py-1 text-sm">
                      <span className="font-mono text-xs">{r.invoiceNumber}</span>
                      <span className="text-xs text-slate-500">{tx('{{n}} day(s)', { n: r.daysOutstanding })}</span>
                      <span className="ml-auto font-mono font-bold">{fmt(r.amountResidual)}</span>
                      <Button size="sm" variant="outline"
                        onClick={() => setCreditTarget({ invoiceId: r.invoiceId, invoiceNumber: r.invoiceNumber,
                          partnerName: r.partnerName || partnerName || '', amountResidual: Number(r.amountResidual) })}>
                        {tx('Receive payment')}
                      </Button>
                    </li>
                  ))}
                </ul>
                <p className="mt-1 text-[11px] text-slate-500">{tx('Taken in your open shift: it shows on the shift report and in the books.')}</p>
              </div>
            ) : null}
            {tabRow ? (
              <>
                <div className={'rounded-lg p-3 flex items-center justify-between ' + (Number(tabRow.balance) > 0 ? 'bg-rose-50 border border-rose-200' : 'bg-slate-50 border border-slate-200')}>
                  <span className="font-bold">{tx('Tab balance owed')}</span>
                  <span className={'text-2xl font-extrabold ' + (Number(tabRow.balance) > 0 ? 'text-rose-700' : 'text-slate-700')}>
                    {fmt(tabRow.balance)}
                  </span>
                </div>
                <div>
                  <Label>{tx('Record a payment against the tab')}</Label>
                  <p className="text-xs text-slate-500 mb-1">{tx('Taken in your open shift: it shows on the shift report and in the books.')}</p>
                  <div className="flex gap-2 mb-2">
                    <select
                      className="h-9 rounded-md border border-slate-300 bg-white px-2 text-sm"
                      value={tabPayMethodId}
                      onChange={(e) => setTabPayMethodId(e.target.value)}
                      aria-label={tx('Payment method')}
                    >
                      <option value="">{tx('Cash')}</option>
                      {tabPayOptions.map((m) => (
                        <option key={m.id} value={m.id}>{m.provider ? `${m.label} — ${m.provider}` : m.label}</option>
                      ))}
                    </select>
                    {tabPayMethod !== 'cash' ? (
                      <Input
                        value={tabPayReference}
                        onChange={(e) => setTabPayReference(e.target.value)}
                        placeholder={tx('Reference number')}
                      />
                    ) : null}
                  </div>
                  <div className="flex gap-2">
                    <Input
                      type="number"
                      value={tabPayAmount}
                      onChange={(e) => setTabPayAmount(e.target.value)}
                      placeholder="e.g. 50000"
                    />
                    <Button
                      onClick={() => settleTab.mutate({ amount: Number(tabPayAmount) })}
                      disabled={settleTab.isPending || !tabPayAmount || (!!tabPayChoice?.requiresReference && !tabPayReference.trim())}
                      style={{ background: '#0f172a' }}
                    >
                      <Check className="h-4 w-4 mr-1" /> {tx('Settle')}
                    </Button>
                  </div>
                </div>
              </>
            ) : (
              <div className="rounded-lg bg-slate-50 border border-slate-200 p-4 text-center">
                <BookOpen className="h-8 w-8 mx-auto mb-2 text-slate-400" />
                <p className="text-sm text-slate-600 mb-3">{tx('No open tab for this customer.')}</p>
                <Button onClick={() => openTab.mutate()} disabled={openTab.isPending} className="w-full">
                  <Plus className="h-4 w-4 mr-1" /> {tx('Open new tab')}
                </Button>
              </div>
            )}
          </div>
        ) : null}

        <DialogFooter>
          <Button variant="ghost" onClick={onClose}><X className="h-4 w-4 mr-1" /> {tx('Close')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
    <RecordCreditPaymentDialog target={creditTarget} onClose={() => setCreditTarget(null)} />
    </>
  );
};