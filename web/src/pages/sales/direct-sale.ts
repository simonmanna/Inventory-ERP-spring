import { tx } from '@/lib/i18n/tx';
import type { SalePaymentMode, SalesOrder } from '@/features/sales/api';

/** One payment line of a direct sale (docs/spec/sales-direct.md): a payment mode, an amount, a reference. */
export interface DraftTender { key: string; paymentModeId: string; amount: number | ''; reference: string }

export const newTender = (paymentModeId = ''): DraftTender => ({ key: crypto.randomUUID(), paymentModeId, amount: '', reference: '' });
/** A cash sale starts with one line on the first cash payment mode. */
export const firstTender = (modes: SalePaymentMode[] | undefined): DraftTender => newTender(modes?.find((m) => m.kind === 'cash')?.id ?? '');

/**
 * The tenders the confirm form starts from: a cash sale offers its exact total on one line (`auto` = the amount offered
 * before, so a changed total replaces it), a credit sale none. Anything the user typed stays.
 */
export function startTenders(tenders: DraftTender[], mode: 'cash' | 'credit', total: number | null, modes: SalePaymentMode[] | undefined, auto: number | null): DraftTender[] {
  const [only] = tenders;
  const untouched = tenders.length === 0 || (tenders.length === 1 && !only.reference && (only.amount === '' || only.amount === auto));
  if (!untouched) return tenders;
  if (mode === 'credit') return [];
  return [{ ...(only ?? firstTender(modes)), amount: total ?? '' }];
}

/** The payment kept with a sale that waited for an approval, as form lines. */
export const keptTenders = (planned: SalesOrder['plannedTenders']): DraftTender[] => (planned?.tenders ?? [])
  .map((t) => ({ ...newTender(t.paymentModeId), amount: Number(t.amount), reference: t.reference ?? '' }));

/** What confirming would do now (`directSale` of POST /sales/direct-sales/preview). */
export interface DirectOutcome { outcome: 'complete' | 'approval' | 'credit_approval' | 'refused'; reasons: string[] }

export interface TenderCheck {
  /** Sum of the tenders. */
  paid: number;
  /** Given back (cash sale paid over its total), taken off the cash tenders. */
  change: number;
  /** Still owed after the tenders (a credit sale; a cash sale must reach 0). */
  due: number;
  /** Why the server would refuse these tenders, or null. */
  problem: string | null;
}

const r2 = (v: number) => Math.round((v + Number.EPSILON) * 100) / 100;
const fmt = (v: number) => r2(v).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });

/**
 * The tender rules of `DirectSaleService.checkTenders`, so the form says what the server will say: a cash sale is
 * paid in full (several tenders; change only out of the cash tenders), a credit sale is never paid over its total.
 * `isCash` tells whether a payment mode is cash.
 */
export function checkTenders(mode: 'cash' | 'credit', total: number, tenders: DraftTender[], isCash: (modeId: string) => boolean,
  needsReference: (modeId: string) => string | null = () => null): TenderCheck {
  // a line without an amount is not a tender yet (a new cash sale starts with an empty cash line)
  const used = tenders.filter((t) => t.amount !== '');
  const paid = r2(used.reduce((s, t) => s + (Number(t.amount) || 0), 0));
  const cash = r2(used.filter((t) => isCash(t.paymentModeId)).reduce((s, t) => s + (Number(t.amount) || 0), 0));
  const t = r2(total);
  let problem: string | null = null;
  for (const x of used) {
    if (!x.paymentModeId) { problem = tx('Choose a payment mode for every tender'); break; }
    if (!(Number(x.amount) > 0)) { problem = tx('Every tender needs an amount greater than 0'); break; }
    const label = needsReference(x.paymentModeId);
    if (label && !x.reference.trim()) { problem = tx('{{mode}} needs a reference', { mode: label }); break; }
  }
  let change = 0;
  if (mode === 'cash') {
    change = Math.max(0, r2(paid - t));
    if (!problem && paid < t) problem = tx('A cash sale is paid in full: {{paid}} of {{total}} tendered', { paid: fmt(paid), total: fmt(t) });
    else if (!problem && change > cash) problem = tx('Only cash can be given back as change: {{change}} change, {{cash}} in cash', { change: fmt(change), cash: fmt(cash) });
  } else if (!problem && paid > t) {
    problem = tx('A credit sale cannot be paid more than its total ({{total}})', { total: fmt(t) });
  }
  return { paid, change, due: Math.max(0, r2(t - paid)), problem };
}

/** The request body of the tenders (empty lines left out). */
export const tenderBody = (tenders: DraftTender[]) => tenders
  .filter((t) => t.paymentModeId && Number(t.amount) > 0)
  .map((t) => ({ paymentModeId: t.paymentModeId, amount: Number(t.amount), ...(t.reference.trim() ? { reference: t.reference.trim() } : {}) }));

export type DirectStage = 'awaiting_approval' | 'approval_rejected' | 'awaiting_credit_approval' | 'ready_to_complete' | 'to_deliver' | 'done' | 'cancelled' | 'draft';

/** The `directSale` block of a register / complete reply. */
export interface DirectSaleResult {
  stage: DirectStage; invoiceId: string | null; invoiceNumber: string | null; change: number;
  receipts: Array<{ id: string; number?: string; amount: number }>;
}
