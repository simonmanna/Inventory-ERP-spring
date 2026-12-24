import { useId, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { CheckCircle2, CircleSlash2, HandCoins, Landmark, Plus, Trash2, Truck, TriangleAlert, Users, Wallet, type LucideIcon } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { api } from '@/lib/api';
import { describeApiError } from '@/lib/api-error';
import { localDay } from '@/lib/dates';
import { date, money, useOrgCurrency } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import type { Currency } from '@/features/accounting/api';
import {
  useOpeningAccounts, useOpeningPreview, type OpeningEntry, type OpeningFinding, type OpeningMigration, type OpeningPreview, type OpeningPreviewBody,
  type OpeningSide,
} from '@/features/opening-balances/api';
import {
  accountKind, canPreview, emptyAccountRow, emptyInvoiceRow, emptyOpeningForm, findingFor, formOf, formWords, invoiceTotal, missingIn, openingLines,
  otherFindings, postingNote, resultText, sentAccounts, sentInvoices, sortAccounts, VAT_ANSWERS, withAccount, type AccountRow, type OldBalanceKind,
  type OldInvoiceRow, type OpeningForm, type OpeningWhose,
} from '@/features/opening-balances/form';

/** Whose balance it is: a customer or supplier who exists, or the one on a form that is not saved yet. An account needs neither. */
export interface OpeningOwner {
  whose?: OpeningWhose;
  partnerId?: string;
  newPartner?: OpeningPreviewBody['newPartner'];
}

export interface OpeningDraft {
  form: OpeningForm;
  set: (patch: Partial<OpeningForm>) => void;
  reset: () => void;
  /** What the server says about the form; the answer before while a new one is on its way. */
  preview: OpeningPreview | undefined;
  /** The first answer is on its way. */
  checking: boolean;
  /** Why the server did not answer, and asking it again. */
  error: string | undefined;
  retry: () => void;
  /** The server would accept what is on the form now. */
  ready: boolean;
  /** Approve and post it with the same click. */
  postNow: boolean;
  setPostNow: (v: boolean) => void;
}

/** The old balance somebody is filling in, and the server's answer to it. */
export function useOpeningDraft(owner: OpeningOwner, correcting?: OpeningEntry): OpeningDraft {
  const base = useOrgCurrency();
  const [form, setForm] = useState(() => (correcting ? formOf(correcting, base) : emptyOpeningForm('none', owner.whose)));
  const [postNow, setPostNow] = useState(true);
  const known = form.whose === 'account' || !!owner.partnerId || !!owner.newPartner;
  const body = known && canPreview(form)
    ? { lines: openingLines(form, owner.partnerId), entryId: correcting?.id, newPartner: owner.partnerId ? undefined : owner.newPartner }
    : null;
  const now = JSON.stringify(body);
  const asked = useDebouncedValue(now, 400);
  const { data, isPlaceholderData, isError, error, refetch } = useOpeningPreview(JSON.parse(asked) as OpeningPreviewBody | null);
  return {
    form,
    set: (patch) => setForm((f) => ({ ...f, ...patch })),
    reset: () => setForm((f) => emptyOpeningForm('none', f.whose)),
    preview: body ? data : undefined,
    checking: !!body && !data && !isError,
    error: body && asked === now && isError ? describeApiError(error, tx('It could not be checked what this would post.')) : undefined,
    retry: () => void refetch(),
    ready: !!body && asked === now && !isPlaceholderData && !isError && data?.valid === true,
    postNow,
    setPostNow,
  };
}

/** Whether this user may post an entry at the moment of saving it: nobody else has to look at it. */
export function useMayPostNow(migration: OpeningMigration | undefined): boolean {
  const may = useAuthStore((s) => s.permissions.includes(PERMISSIONS.openingBalance.approve));
  return may && !!migration && !migration.twoPersonRule;
}

function Choice({ checked, onPick, icon: Icon, label, hint, disabled }: {
  checked: boolean; onPick: () => void; icon?: LucideIcon; label: string; hint: string; disabled?: boolean;
}) {
  return (
    <button type="button" role="radio" aria-checked={checked} disabled={disabled} onClick={onPick}
      className={cn('flex items-start gap-3 rounded-lg border p-3 text-start transition disabled:cursor-not-allowed disabled:opacity-60',
        checked ? 'border-primary bg-primary/5 ring-2 ring-primary/30' : 'enabled:hover:bg-muted')}>
      {Icon && <Icon className={cn('mt-0.5 h-5 w-5 shrink-0', checked ? 'text-primary' : 'text-muted-foreground')} aria-hidden />}
      <span className="min-w-0">
        <span className="block text-sm font-medium">{label}</span>
        <span className="block text-xs text-muted-foreground">{hint}</span>
      </span>
    </button>
  );
}

function FormField({ label, hint, error, children, className }: {
  label: string; hint?: string; error?: string; children: (id: string, invalid: boolean) => ReactNode; className?: string;
}) {
  const id = useId();
  return (
    <div className={cn('space-y-1', className)}>
      <Label htmlFor={id} className="text-sm font-medium">{label}</Label>
      {children(id, !!error)}
      {error ? <p role="alert" className="text-xs text-destructive">{error}</p>
        : hint ? <p className="text-xs text-muted-foreground">{hint}</p> : null}
    </div>
  );
}

/** Whose old balance is entered: asked first where it is not clear from the page. {@code kinds}: what this user may enter. */
export function WhoseChoice({ kinds, value, onPick }: { kinds: OpeningWhose[]; value: OpeningWhose | undefined; onPick: (whose: OpeningWhose) => void }) {
  const cards: Array<{ whose: OpeningWhose; icon: LucideIcon; label: string; hint: string }> = [
    { whose: 'customer', icon: Users, label: tx('A customer'), hint: tx('They owe us, or paid in advance') },
    { whose: 'supplier', icon: Truck, label: tx('A supplier'), hint: tx('We owe them, or paid in advance') },
    { whose: 'account', icon: Landmark, label: tx('Money and other accounts'), hint: tx('Bank, cash, loans, taxes') },
  ];
  return (
    <div role="radiogroup" aria-label={tx('What is it about?')} className={cn('grid gap-2', kinds.length === 2 ? 'sm:grid-cols-2' : 'sm:grid-cols-3')}>
      {cards.filter((c) => kinds.includes(c.whose)).map((c) => <Choice key={c.whose} icon={c.icon} label={c.label} hint={c.hint} checked={value === c.whose} onPick={() => onPick(c.whose)} />)}
    </div>
  );
}

/** Fields of one old balance that a finding of the server can be shown beside. */
const SHOWN = ['amount', 'currencyCode', 'exchangeRate', 'reference', 'oldDate', 'dueDate', 'addToExisting', 'vat', 'vat.status'];
/** The same in a row of an account. */
const SHOWN_IN_ROW = [...SHOWN, 'accountId', 'side'];

/**
 * What a customer or supplier brings along from the old books: a debt, money paid in advance, or nothing; or what the
 * company had on its own accounts. Only business words; what is posted is shown below, as the server worked it out.
 */
export function OpeningBalanceFields({ draft, migration, choices = ['none', 'debt', 'advance'] }: {
  draft: OpeningDraft;
  migration: OpeningMigration;
  choices?: OldBalanceKind[];
}) {
  const { form, set, preview } = draft;
  const mayPostNow = useMayPostNow(migration);
  const cutOff = migration.cutOffDate ?? undefined;
  // until the server has answered, the date alone tells whether it can be posted today
  const mayPostToday = preview ? preview.canPostNow : !!cutOff && localDay() >= cutOff;
  const problem = (...fields: string[]) => findingFor(preview?.problems, 1, ...fields);
  const accounts = form.whose === 'account';
  const w = formWords(form.whose === 'supplier' ? 'supplier' : 'customer');
  const cards: Record<OldBalanceKind, { icon: LucideIcon; label: string; hint: string }> = {
    none: { icon: CircleSlash2, label: tx('No opening balance'), hint: tx('Nothing is open from the old books') },
    debt: { icon: HandCoins, ...w.debt },
    advance: { icon: Wallet, ...w.advance },
  };
  const single = !accounts && (form.kind === 'advance' || !form.byInvoice);
  // One by one, a finding stands in the row it is about.
  const loose = otherFindings(preview?.problems, accounts ? SHOWN_IN_ROW : SHOWN);

  return (
    <div className="space-y-5">
      {!accounts && (
        <div role="radiogroup" aria-label={tx('Opening balance')} className={cn('grid gap-2', choices.length === 3 ? 'sm:grid-cols-3' : 'sm:grid-cols-2')}>
          {choices.map((k) => (
            <Choice key={k} {...cards[k]} checked={form.kind === k} onPick={() => set({ kind: k })} />
          ))}
        </div>
      )}

      {(accounts || form.kind !== 'none') && (
        <>
          <div className="grid gap-4 sm:grid-cols-2">
            {single && <AmountField draft={draft} problem={problem} />}
            <FormField label={tx('Balance as of')} hint={tx('What was open at the start of this day. It is the cut-off date of your company.')}>
              {(id) => <Input id={id} readOnly value={date(cutOff)} className="bg-muted/40" />}
            </FormField>
            {form.kind === 'debt' && single && (
              <FormField label={tx('Due date (optional)')} error={problem('dueDate')} hint={w.withoutDueDate}>
                {(id, invalid) => <Input id={id} type="date" aria-invalid={invalid} value={form.dueDate} onChange={(e) => set({ dueDate: e.target.value })} />}
              </FormField>
            )}
            {single && (
              <>
                <FormField label={form.kind === 'debt' ? w.number : w.numberOfAdvance} error={problem('reference')}
                  hint={form.kind === 'debt' ? w.emptyNumber : undefined}>
                  {(id, invalid) => <Input id={id} maxLength={120} aria-invalid={invalid} value={form.reference} onChange={(e) => set({ reference: e.target.value })} />}
                </FormField>
                <FormField label={form.kind === 'debt' ? w.day : tx('Paid on (optional)')} error={problem('oldDate')}>
                  {(id, invalid) => <Input id={id} type="date" aria-invalid={invalid} value={form.oldDate} onChange={(e) => set({ oldDate: e.target.value })} />}
                </FormField>
              </>
            )}
            {!single && !accounts && <CurrencyFields draft={draft} problem={problem} />}
            {!accounts && (
              <FormField label={tx('Note (optional)')}>
                {(id) => <Input id={id} maxLength={500} value={form.description} onChange={(e) => set({ description: e.target.value })} />}
              </FormField>
            )}
          </div>

          {accounts && <AccountTable draft={draft} />}
          {!accounts && form.kind === 'debt' && (
            <label className="flex items-start gap-2 text-sm">
              <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={form.byInvoice}
                onChange={(e) => set(e.target.checked ? {
                  byInvoice: true,
                  // what was typed so far becomes the first old invoice
                  invoices: form.invoices.length === 1 && sentInvoices(form).length === 0
                    ? [{ ...emptyInvoiceRow(), reference: form.reference, oldDate: form.oldDate, dueDate: form.dueDate, amount: form.amount }] : form.invoices,
                } : { byInvoice: false })} />
              <span>
                <span className="font-medium">{w.oneByOne}</span>
                <span className="block text-xs text-muted-foreground">{w.whyOneByOne}</span>
              </span>
            </label>
          )}
          {!single && !accounts && <InvoiceTable draft={draft} words={w} />}

          {!accounts && form.kind === 'advance' && (form.whose === 'customer' ? <VatQuestion draft={draft} error={problem('vat', 'vat.status')} /> : (
            <p className="text-sm text-muted-foreground">{tx('If the VAT on this advance was claimed already, claim only the rest of it on the final bill.')}</p>
          ))}

          {(form.addToExisting || findingFor(preview?.problems, 1, 'addToExisting') || preview?.problems.some((p) => p.field === 'addToExisting')) && (
            <div className="rounded-lg border border-amber-300 bg-amber-50 px-3 py-2.5 text-sm dark:border-amber-800 dark:bg-amber-950/40">
              {preview?.problems.filter((p) => p.field === 'addToExisting').slice(0, 1).map((p) => <p key="why" role="alert" className="mb-1.5">{p.message}</p>)}
              <label className="flex items-center gap-2 font-medium">
                <input type="checkbox" className="h-4 w-4 accent-primary" checked={form.addToExisting} onChange={(e) => set({ addToExisting: e.target.checked })} />
                {tx('Add to the existing balance')}
              </label>
            </div>
          )}

          {loose.length > 0 && <Findings items={loose} tone="problem" several={!single} />}
          <PreviewPanel draft={draft} />

          {mayPostNow && (mayPostToday ? (
            <label className="flex items-start gap-2 text-sm">
              <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={draft.postNow} onChange={(e) => draft.setPostNow(e.target.checked)} />
              <span>
                <span className="font-medium">{tx('Post it right away')}</span>
                <span className="block text-xs text-muted-foreground">
                  {migration.postedEntries === 0 && draft.postNow ? tx('This is the first opening balance: it locks the books before {{v1}}.', { v1: date(cutOff) })
                    : tx('Otherwise it waits on the Opening Balances page until somebody approves it.')}
                </span>
              </span>
            </label>
          ) : (
            <p className="text-sm text-muted-foreground">{tx('It is saved now and can be posted from {{v1}} on.', { v1: date(cutOff) })}</p>
          ))}
          {!mayPostNow && <p className="text-sm text-muted-foreground">{tx('It is saved and waits until somebody else approves it.')}</p>}
        </>
      )}
    </div>
  );
}

type ProblemOf = (...fields: string[]) => string | undefined;

/** The other currencies of the company. Without the right to read them, a balance is in the company's own. */
function useOtherCurrencies(): string[] {
  const base = useOrgCurrency();
  const may = useAuthStore((s) => s.permissions.includes(PERMISSIONS.currency.read));
  const { data } = useQuery({ queryKey: ['currencies'], enabled: may, queryFn: async () => (await api.get<Currency[]>('/currencies')).data });
  return (data ?? []).map((c) => c.code).filter((c) => c !== base);
}

function CurrencySelect({ draft, id }: { draft: OpeningDraft; id?: string }) {
  const base = useOrgCurrency();
  const { currencyCode } = draft.form;
  const known = useOtherCurrencies();
  // Somebody who may not read the currencies can still correct a balance that was entered in one of them.
  if (known.length === 0) return <span className="flex h-9 items-center rounded-md border bg-muted/40 px-3 text-sm text-muted-foreground">{currencyCode || base}</span>;
  const others = currencyCode && !known.includes(currencyCode) ? [currencyCode, ...known] : known;
  return (
    <select id={id} aria-label={tx('Currency')} className="h-9 rounded-md border border-input bg-background px-2 text-sm" value={currencyCode}
      onChange={(e) => draft.set({ currencyCode: e.target.value, exchangeRate: '' })}>
      <option value="">{base}</option>
      {others.map((c) => <option key={c} value={c}>{c}</option>)}
    </select>
  );
}

function RateField({ draft, problem }: { draft: OpeningDraft; problem: ProblemOf }) {
  const base = useOrgCurrency();
  const { form, set } = draft;
  if (!form.currencyCode) return null;
  return (
    <FormField label={tx('Exchange rate on that day')} error={problem('exchangeRate', 'currencyCode')}
      hint={tx('1 {{v1}} in {{v2}}. Leave it empty to use the rate table.', { v1: form.currencyCode, v2: base })}>
      {(id, invalid) => <Input id={id} type="number" min={0} step="any" aria-invalid={invalid} value={form.exchangeRate} onChange={(e) => set({ exchangeRate: e.target.value })} />}
    </FormField>
  );
}

function AmountField({ draft, problem }: { draft: OpeningDraft; problem: ProblemOf }) {
  const { form, set } = draft;
  const w = formWords(form.whose === 'supplier' ? 'supplier' : 'customer');
  return (
    <>
      <FormField label={form.kind === 'debt' ? w.amountOfDebt : w.amountOfAdvance} error={problem('amount')}>
        {(id, invalid) => (
          <div className="flex gap-2">
            <Input id={id} type="number" min={0} step="any" inputMode="decimal" aria-invalid={invalid} value={form.amount} onChange={(e) => set({ amount: e.target.value })}
              className="min-w-0 flex-1 text-end font-semibold tabular-nums" placeholder="0" />
            <CurrencySelect draft={draft} />
          </div>
        )}
      </FormField>
      <RateField draft={draft} problem={problem} />
    </>
  );
}

/** One currency for all the old invoices or bills of the table. */
function CurrencyFields({ draft, problem }: { draft: OpeningDraft; problem: ProblemOf }) {
  const others = useOtherCurrencies();
  if (others.length === 0 && !draft.form.currencyCode) return null;
  return (
    <>
      <FormField label={tx('Currency')}>{(id) => <div><CurrencySelect draft={draft} id={id} /></div>}</FormField>
      <RateField draft={draft} problem={problem} />
    </>
  );
}

function InvoiceTable({ draft, words }: { draft: OpeningDraft; words: ReturnType<typeof formWords> }) {
  const { form, set, preview } = draft;
  const base = useOrgCurrency();
  const update = (key: string, patch: Partial<OldInvoiceRow>) => set({ invoices: form.invoices.map((r) => (r.key === key ? { ...r, ...patch } : r)) });
  const sent = sentInvoices(form);
  const columns = 'sm:grid-cols-[1.4fr_1fr_1fr_1.1fr_2.25rem]';
  const heads = words.columns;
  return (
    <div className="rounded-lg border">
      <div className={cn('hidden gap-2 border-b bg-muted/40 px-3 py-2 text-xs font-medium text-muted-foreground sm:grid', columns)} aria-hidden>
        {heads.map((h, i) => <span key={h} className={i === 3 ? 'text-end' : undefined}>{h}</span>)}
        <span />
      </div>
      <ul className="divide-y">
        {form.invoices.map((r) => {
          const line = sent.indexOf(r) + 1;
          const problems = (preview?.problems ?? []).filter((p) => p.line === line && SHOWN.includes(p.field) && p.field !== 'addToExisting');
          const bad = (field: string) => problems.some((p) => p.field === field);
          return (
            <li key={r.key} className="px-3 py-2.5">
              <div className={cn('grid grid-cols-2 gap-2', columns)}>
                {([['reference', 'text'], ['oldDate', 'date'], ['dueDate', 'date'], ['amount', 'number']] as const).map(([field, type], i) => (
                  <label key={field} className="space-y-1">
                    <span className="text-xs text-muted-foreground sm:sr-only">{heads[i]}</span>
                    <Input type={type} aria-invalid={bad(field)} value={r[field]} maxLength={field === 'reference' ? 120 : undefined}
                      {...(field === 'amount' ? { min: 0, step: 'any', inputMode: 'decimal' as const, placeholder: '0' } : {})}
                      onChange={(e) => update(r.key, { [field]: e.target.value })}
                      className={cn(field === 'amount' && 'text-end tabular-nums', bad(field) && 'border-destructive')} />
                  </label>
                ))}
                <Button type="button" size="icon" variant="ghost" aria-label={tx('Remove')} disabled={form.invoices.length === 1}
                  className="col-span-2 h-9 w-9 justify-self-end text-muted-foreground hover:text-destructive sm:col-span-1"
                  onClick={() => set({ invoices: form.invoices.filter((x) => x.key !== r.key) })}>
                  <Trash2 className="h-4 w-4" />
                </Button>
              </div>
              {problems.map((p) => <p key={p.field + p.message} role="alert" className="mt-1 text-xs text-destructive">{p.message}</p>)}
            </li>
          );
        })}
      </ul>
      <div className="flex items-center justify-between gap-3 border-t px-3 py-2">
        <Button type="button" size="sm" variant="outline" onClick={() => set({ invoices: [...form.invoices, emptyInvoiceRow()] })}>
          <Plus className="me-1.5 h-4 w-4" /> {words.add}
        </Button>
        <span className="text-sm">
          {tx('Total')} <strong className="tabular-nums">{money(invoiceTotal(form), form.currencyCode || base)}</strong>
        </span>
      </div>
    </div>
  );
}

/** What the company had or owed on its own accounts, one row each: the bank, the till, a loan, old taxes. */
function AccountTable({ draft }: { draft: OpeningDraft }) {
  const { form, set, preview } = draft;
  const base = useOrgCurrency();
  const others = useOtherCurrencies();
  const { data, isLoading } = useOpeningAccounts(true);
  const accounts = sortAccounts(data ?? []);
  const update = (key: string, change: (r: AccountRow) => AccountRow) => set({ accounts: form.accounts.map((r) => (r.key === key ? change(r) : r)) });
  const sent = sentAccounts(form);
  const columns = 'sm:grid-cols-[1.9fr_1fr_1.5fr_1.2fr_2.25rem]';
  const heads = [tx('Account'), tx('Which way'), tx('Amount'), tx('Reference (optional)')];
  const caption = (i: number) => <span className="text-xs text-muted-foreground sm:sr-only">{heads[i]}</span>;
  const select = 'h-9 w-full rounded-md border border-input bg-background px-2 text-sm';
  return (
    <div className="space-y-2">
      <div className="rounded-lg border">
        <div className={cn('hidden gap-2 border-b bg-muted/40 px-3 py-2 text-xs font-medium text-muted-foreground sm:grid', columns)} aria-hidden>
          {heads.map((h) => <span key={h}>{h}</span>)}
          <span />
        </div>
        <ul className="divide-y">
          {form.accounts.map((r) => {
            const line = sent.indexOf(r) + 1;
            const problems = (preview?.problems ?? []).filter((p) => p.line === line && SHOWN_IN_ROW.includes(p.field) && p.field !== 'addToExisting');
            const bad = (field: string) => problems.some((p) => p.field === field) && 'border-destructive';
            // an account of money is kept in one currency; the row keeps the saved one until the list is there
            const listed = accounts.find((a) => a.id === r.account?.id) ?? r.account;
            const fixed = listed?.currencyCode;
            return (
              <li key={r.key} className="px-3 py-2.5">
                <div className={cn('grid grid-cols-2 gap-2', columns)}>
                  <div className="col-span-2 space-y-1 sm:col-span-1">
                    {caption(0)}
                    <SearchableSelect
                      value={r.account?.id ?? ''} loading={isLoading} className={cn(bad('accountId'))} contentClassName="w-[min(26rem,calc(100vw-2rem))]"
                      selectedLabel={r.account ? `${r.account.code} ${r.account.name}` : null}
                      onValueChange={(id) => update(r.key, (x) => withAccount(x, accounts.find((a) => a.id === id), base))}
                      options={accounts.map((a) => ({ value: a.id, code: a.code, label: a.name, hint: `${accountKind(a.area)}${a.currencyCode && a.currencyCode !== base ? ` · ${a.currencyCode}` : ''}` }))}
                      placeholder={tx('Choose an account')} searchPlaceholder={tx('Search by code or name')}
                    />
                  </div>
                  <label className="space-y-1">
                    {caption(1)}
                    <select aria-label={heads[1]} className={cn(select, bad('side'))} value={r.side} onChange={(e) => update(r.key, (x) => ({ ...x, side: e.target.value as OpeningSide }))}>
                      <option value="debit">{tx('We have it')}</option>
                      <option value="credit">{tx('We owe it')}</option>
                    </select>
                  </label>
                  <div className="space-y-1">
                    {caption(2)}
                    <div className="flex gap-1.5">
                      <Input type="number" min={0} step="any" inputMode="decimal" placeholder="0" aria-label={heads[2]} value={r.amount}
                        onChange={(e) => update(r.key, (x) => ({ ...x, amount: e.target.value }))} className={cn('min-w-0 flex-1 text-end tabular-nums', bad('amount'))} />
                      {fixed || others.length === 0
                        ? <span className="flex h-9 items-center text-xs text-muted-foreground">{fixed ?? (r.currencyCode || base)}</span>
                        : (
                          <select aria-label={tx('Currency')} className="h-9 rounded-md border border-input bg-background px-1 text-sm" value={r.currencyCode}
                            onChange={(e) => update(r.key, (x) => ({ ...x, currencyCode: e.target.value, exchangeRate: '' }))}>
                            <option value="">{base}</option>
                            {others.map((c) => <option key={c} value={c}>{c}</option>)}
                          </select>
                        )}
                    </div>
                    {r.currencyCode && (
                      <Input type="number" min={0} step="any" aria-label={tx('Exchange rate on that day')} placeholder={tx('Rate, empty = rate table')} value={r.exchangeRate}
                        onChange={(e) => update(r.key, (x) => ({ ...x, exchangeRate: e.target.value }))} className={cn('text-end tabular-nums', bad('exchangeRate'))} />
                    )}
                  </div>
                  <label className="col-span-2 space-y-1 sm:col-span-1">
                    {caption(3)}
                    <Input maxLength={120} aria-label={heads[3]} value={r.reference} onChange={(e) => update(r.key, (x) => ({ ...x, reference: e.target.value }))} className={cn(bad('reference'))} />
                  </label>
                  <Button type="button" size="icon" variant="ghost" aria-label={tx('Remove')} disabled={form.accounts.length === 1}
                    className="col-span-2 h-9 w-9 justify-self-end text-muted-foreground hover:text-destructive sm:col-span-1"
                    onClick={() => set({ accounts: form.accounts.filter((x) => x.key !== r.key) })}>
                    <Trash2 className="h-4 w-4" />
                  </Button>
                </div>
                {problems.map((p) => <p key={p.field + p.message} role="alert" className="mt-1 text-xs text-destructive">{p.message}</p>)}
              </li>
            );
          })}
        </ul>
        <div className="border-t px-3 py-2">
          <Button type="button" size="sm" variant="outline" onClick={() => set({ accounts: [...form.accounts, emptyAccountRow()] })}>
            <Plus className="me-1.5 h-4 w-4" /> {tx('Add account')}
          </Button>
        </div>
      </div>
      <p className="text-xs text-muted-foreground">
        {tx('Customers, suppliers, stock and fixed assets have lists of their own, so their accounts are not offered here. The owner’s capital is not entered either: it is what remains.')}
      </p>
    </div>
  );
}

function VatQuestion({ draft, error }: { draft: OpeningDraft; error?: string }) {
  const { form, set } = draft;
  return (
    <div className="space-y-2">
      <p className="text-sm font-medium" id="opening-vat">{tx('Was the VAT on this advance already declared to the tax authority?')}</p>
      <div role="radiogroup" aria-labelledby="opening-vat" className="grid gap-2 sm:grid-cols-2">
        {VAT_ANSWERS().map((a) => (
          <Choice key={a.value} label={a.label} hint={a.hint} disabled={a.value === 'declared'} checked={form.vat === a.value}
            onPick={() => { if (a.value !== 'declared') set({ vat: a.value }); }} />
        ))}
      </div>
      {error && <p role="alert" className="text-xs text-destructive">{error}</p>}
    </div>
  );
}

function Findings({ items, tone, several }: { items: OpeningFinding[]; tone: 'problem' | 'warning'; several: boolean }) {
  return (
    <ul role={tone === 'problem' ? 'alert' : undefined} className={cn('space-y-1 text-sm', tone === 'problem' ? 'text-destructive' : 'text-amber-700 dark:text-amber-300')}>
      {items.map((f) => (
        <li key={`${f.line} ${f.field} ${f.message}`} className="flex items-start gap-2">
          <TriangleAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />
          <span>{several ? `${tx('Line {{v1}}', { v1: f.line })}: ` : ''}{f.message}</span>
        </li>
      ))}
    </ul>
  );
}

/** What saving would post, in one sentence and as a journal; before that, what is still missing. */
function PreviewPanel({ draft }: { draft: OpeningDraft }) {
  const { preview, form } = draft;
  if (draft.error) {
    return (
      <div role="alert" className="flex flex-wrap items-center gap-x-3 gap-y-2 text-sm text-destructive">
        <span className="flex items-start gap-2"><TriangleAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />{draft.error}</span>
        <Button type="button" size="sm" variant="outline" onClick={draft.retry}>{tx('Check again')}</Button>
      </div>
    );
  }
  if (!preview) {
    // on a slow line the answer takes a moment, and until then nothing can be saved
    const note = missingIn(form) ?? (draft.checking ? tx('Checking what this would post…') : undefined);
    return note ? <p className="text-sm text-muted-foreground">{note}</p> : null;
  }
  const several = form.whose === 'account' ? sentAccounts(form).length > 1 : form.kind === 'debt' && form.byInvoice;
  // "never counts as overdue" stands beside the field already
  const warnings = preview.warnings.filter((w) => several || w.field !== 'dueDate');
  if (!preview.valid) return warnings.length ? <Findings items={warnings} tone="warning" several={several} /> : null;
  const note = postingNote(preview);
  return (
    <div className="space-y-3 rounded-lg border bg-muted/20 p-4">
      <p className="flex items-start gap-2 text-sm">
        <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-emerald-600" aria-hidden />
        <span>
          {resultText(form, preview)}
          {note ? ` ${note}` : ''}
        </span>
      </p>
      {warnings.length > 0 && <Findings items={warnings} tone="warning" several={several} />}
      <details open className="text-sm">
        <summary className="cursor-pointer text-xs font-medium text-muted-foreground">{tx('What is posted')}</summary>
        <OpeningJournal preview={preview} />
      </details>
    </div>
  );
}

export function OpeningJournal({ preview }: { preview: OpeningPreview }) {
  return (
    <div className="mt-2 overflow-x-auto">
      <table className="w-full text-sm">
        <thead className="text-xs text-muted-foreground">
          <tr><th className="pb-1 text-start font-medium">{tx('Account')}</th><th className="pb-1 text-end font-medium">{tx('Debit')}</th><th className="pb-1 text-end font-medium">{tx('Credit')}</th></tr>
        </thead>
        <tbody>
          {preview.journal.map((j, i) => (
            <tr key={i} className="border-t">
              <td className="py-1 pe-3"><span className="font-mono text-xs text-muted-foreground">{j.code}</span> {j.name}</td>
              <td className="py-1 text-end tabular-nums">{j.debit == null ? '' : money(j.debit)}</td>
              <td className="py-1 text-end tabular-nums">{j.credit == null ? '' : money(j.credit)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
