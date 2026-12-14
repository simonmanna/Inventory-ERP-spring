/**
 * How one customer receipt is spread over open invoices. Amounts are whole hundredths inside, so a sum of allocations
 * never drifts from the amount received. The server stays the authority (PaymentService.record): it refuses an
 * allocation over an invoice's balance and a total over the receipt.
 */
export interface OpenInvoiceBalance {
  id: string;
  residual: number;
}

/** Amount typed per invoice id (the input's text). */
export type AllocationInputs = Record<string, string>;

const toCents = (v: number | string | null | undefined): number => {
  const n = Number(v);
  return Number.isFinite(n) ? Math.round(n * 100) : 0;
};

/** A balance rounds down: rounding a fraction of a cent up would offer more than the invoice owes. */
const balanceCents = (v: number): number => (Number.isFinite(v) ? Math.max(0, Math.floor(v * 100 + 1e-6)) : 0);

/** Spread `amount` over the invoices in the order given (oldest due first); what is left over stays on account. */
export function fillInOrder(amount: number | string, invoices: OpenInvoiceBalance[]): AllocationInputs {
  let left = Math.max(0, toCents(amount));
  const out: AllocationInputs = {};
  for (const inv of invoices) {
    if (left <= 0) break;
    const part = Math.min(left, balanceCents(inv.residual));
    if (part <= 0) continue;
    out[inv.id] = String(part / 100);
    left -= part;
  }
  return out;
}

export interface ReceiptSummary {
  /** Sum put on invoices. */
  allocated: number;
  /** Received but not put on an invoice; negative when more is allocated than received. */
  onAccount: number;
  /** Invoices given more than they owe. */
  overpaidIds: string[];
  /** The `allocations` of `POST /payments`. */
  allocations: Array<{ documentId: string; amount: number }>;
}

export function summariseReceipt(amount: number | string, invoices: OpenInvoiceBalance[], inputs: AllocationInputs): ReceiptSummary {
  let allocated = 0;
  const overpaidIds: string[] = [];
  const allocations: ReceiptSummary['allocations'] = [];
  for (const inv of invoices) {
    const part = toCents(inputs[inv.id]);
    if (part <= 0) continue;
    if (part > balanceCents(inv.residual)) overpaidIds.push(inv.id);
    allocated += part;
    allocations.push({ documentId: inv.id, amount: part / 100 });
  }
  return { allocated: allocated / 100, onAccount: (toCents(amount) - allocated) / 100, overpaidIds, allocations };
}

/** What ticking an invoice puts on it: its balance, or what is left of the receipt when an amount was typed. */
export function tickAmount(invoice: OpenInvoiceBalance, amountTyped: boolean, summary: ReceiptSummary): string {
  const residual = balanceCents(invoice.residual);
  if (!amountTyped) return String(residual / 100);
  const part = Math.min(residual, Math.max(0, toCents(summary.onAccount)));
  return part > 0 ? String(part / 100) : '';
}
