import { useId, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { CheckCircle2, CircleSlash2, HandCoins, Plus, Trash2, TriangleAlert, Wallet, type LucideIcon } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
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
  useOpeningPreview, type OpeningEntry, type OpeningFinding, type OpeningMigration, type OpeningPreview, type OpeningPreviewBody,
} from '@/features/opening-balances/api';
import {
  canPreview, emptyInvoiceRow, emptyOpeningForm, findingFor, formOf, invoiceTotal, missingIn, openingLines, otherFindings, postingNote, sentInvoices,
  VAT_ANSWERS, type OldBalanceKind, type OldInvoiceRow, type OpeningForm,
} from '@/features/opening-balances/form';

/** Whose balance it is: a customer who exists, or the one on a form that is not saved yet. */
export interface OpeningOwner {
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
  const [form, setForm] = useState(() => (correcting ? formOf(correcting, base) : emptyOpeningForm()));
  const [postNow, setPostNow] = useState(true);
  const known = !!owner.partnerId || !!owner.newPartner;
  const body = known && canPreview(form)
    ? { lines: openingLines(form, owner.partnerId), entryId: correcting?.id, newPartner: owner.partnerId ? undefined : owner.newPartner }
    : null;
  const now = JSON.stringify(body);
  const asked = useDebouncedValue(now, 400);
  const { data, isPlaceholderData, isError, error, refetch } = useOpeningPreview(JSON.parse(asked) as OpeningPreviewBody | null);
  return {
    form,
    set: (patch) => setForm((f) => ({ ...f, ...patch })),
    reset: () => setForm(emptyOpeningForm()),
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

/** Fields of one old balance that a finding of the server can be shown beside. */
const SHOWN = ['amount', 'currencyCode', 'exchangeRate', 'reference', 'oldDate', 'dueDate', 'addToExisting', 'vat', 'vat.status'];

/**
 * What a customer brings along from the old books: they owe us, they paid in advance, or nothing. Only business words;
 * what is posted is shown below, as the server worked it out.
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
  const cards: Record<OldBalanceKind, { icon: LucideIcon; label: string; hint: string }> = {
    none: { icon: CircleSlash2, label: tx('No opening balance'), hint: tx('Nothing is open from the old books') },
    debt: { icon: HandCoins, label: tx('Owes my business'), hint: tx('Invoices from the old books that are not paid yet') },
    advance: { icon: Wallet, label: tx('Paid in advance'), hint: tx('Money we hold for future invoices') },
  };
  const single = form.kind === 'advance' || !form.byInvoice;
  // One by one, a finding stands in the row it is about.
  const loose = otherFindings(preview?.problems, SHOWN);

  return (
    <div className="space-y-5">
      <div role="radiogroup" aria-label={tx('Opening balance')} className={cn('grid gap-2', choices.length === 3 ? 'sm:grid-cols-3' : 'sm:grid-cols-2')}>
        {choices.map((k) => (
          <Choice key={k} {...cards[k]} checked={form.kind === k} onPick={() => set({ kind: k })} />
        ))}
      </div>

      {form.kind !== 'none' && (
        <>
          <div className="grid gap-4 sm:grid-cols-2">
            {single && <AmountField draft={draft} problem={problem} />}
            <FormField label={tx('Balance as of')} hint={tx('What was open at the start of this day. It is the cut-off date of your company.')}>
              {(id) => <Input id={id} readOnly value={date(cutOff)} className="bg-muted/40" />}
            </FormField>
            {form.kind === 'debt' && single && (
              <FormField label={tx('Due date (optional)')} error={problem('dueDate')} hint={tx('Without a due date this debt never counts as overdue.')}>
                {(id, invalid) => <Input id={id} type="date" aria-invalid={invalid} value={form.dueDate} onChange={(e) => set({ dueDate: e.target.value })} />}
              </FormField>
            )}
            {single && (
              <>
                <FormField label={form.kind === 'debt' ? tx('Old invoice number (optional)') : tx('Old receipt number (optional)')} error={problem('reference')}
                  hint={form.kind === 'debt' ? tx('Leave it empty when the amount is the total of several invoices.') : undefined}>
                  {(id, invalid) => <Input id={id} maxLength={120} aria-invalid={invalid} value={form.reference} onChange={(e) => set({ reference: e.target.value })} />}
                </FormField>
                <FormField label={form.kind === 'debt' ? tx('Date of the old invoice (optional)') : tx('Paid on (optional)')} error={problem('oldDate')}>
                  {(id, invalid) => <Input id={id} type="date" aria-invalid={invalid} value={form.oldDate} onChange={(e) => set({ oldDate: e.target.value })} />}
                </FormField>
              </>
            )}
            {!single && <CurrencyFields draft={draft} problem={problem} />}
            <FormField label={tx('Note (optional)')}>
              {(id) => <Input id={id} maxLength={500} value={form.description} onChange={(e) => set({ description: e.target.value })} />}
            </FormField>
          </div>

          {form.kind === 'debt' && (
            <label className="flex items-start gap-2 text-sm">
              <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={form.byInvoice}
                onChange={(e) => set(e.target.checked ? {
                  byInvoice: true,
                  // what was typed so far becomes the first old invoice
                  invoices: form.invoices.length === 1 && sentInvoices(form).length === 0
                    ? [{ ...emptyInvoiceRow(), reference: form.reference, oldDate: form.oldDate, dueDate: form.dueDate, amount: form.amount }] : form.invoices,
                } : { byInvoice: false })} />
              <span>
                <span className="font-medium">{tx('Enter the old invoices one by one')}</span>
                <span className="block text-xs text-muted-foreground">{tx('So a payment can be matched to the invoice it is for.')}</span>
              </span>
            </label>
          )}
          {!single && <InvoiceTable draft={draft} />}

          {form.kind === 'advance' && <VatQuestion draft={draft} error={problem('vat', 'vat.status')} />}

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
  return (
    <>
      <FormField label={form.kind === 'debt' ? tx('Amount the customer owes') : tx('Amount the customer has paid')} error={problem('amount')}>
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

/** One currency for all the old invoices of the table. */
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

function InvoiceTable({ draft }: { draft: OpeningDraft }) {
  const { form, set, preview } = draft;
  const base = useOrgCurrency();
  const update = (key: string, patch: Partial<OldInvoiceRow>) => set({ invoices: form.invoices.map((r) => (r.key === key ? { ...r, ...patch } : r)) });
  const sent = sentInvoices(form);
  const columns = 'sm:grid-cols-[1.4fr_1fr_1fr_1.1fr_2.25rem]';
  const heads = [tx('Old invoice number'), tx('Invoice date'), tx('Due date'), tx('Amount')];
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
          <Plus className="me-1.5 h-4 w-4" /> {tx('Add invoice')}
        </Button>
        <span className="text-sm">
          {tx('Total')} <strong className="tabular-nums">{money(invoiceTotal(form), form.currencyCode || base)}</strong>
        </span>
      </div>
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
  const several = form.kind === 'debt' && form.byInvoice;
  // "never counts as overdue" stands beside the field already
  const warnings = preview.warnings.filter((w) => several || w.field !== 'dueDate');
  if (!preview.valid) return warnings.length ? <Findings items={warnings} tone="warning" several={several} /> : null;
  const amount = money(form.kind === 'debt' ? preview.totals.customerDebt : preview.totals.customerAdvance, preview.currencyCode);
  const note = postingNote(preview);
  return (
    <div className="space-y-3 rounded-lg border bg-muted/20 p-4">
      <p className="flex items-start gap-2 text-sm">
        <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-emerald-600" aria-hidden />
        <span>
          {form.kind === 'debt'
            ? tx('The customer will owe you {{v1}}. It is not a new sale and does not change this month’s income.', { v1: amount })
            : tx('You will hold {{v1}} for the customer. To use it for an invoice, open Customer Deposits and choose Apply.', { v1: amount })}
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
