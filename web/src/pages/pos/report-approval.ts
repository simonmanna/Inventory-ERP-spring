/**
 * What the reports say about a manager's approval: who gave it, who checked it, and what is wrong with one that does not
 * count. Only a sale made without a connection can lack one, because the customer has paid by the time it is known.
 */
import { tx } from '@/lib/i18n/tx';
import type { PriceListSaleRow } from './types';

/** Why a sale counts as not approved; the server's own words for anything newer. */
export const approvalProblem = (problem?: string | null) => ({
  'no manager approval': tx('Sold offline without approval'),
  'approval reported by the till': tx('Approved at the till, not checked by the server'),
  'manager approval not verified': tx('Sold offline, approval could not be checked'),
  'no reason': tx('Sold offline without a reason'),
}[problem ?? ''] ?? problem ?? tx('Not approved'));

export interface ApprovalWords {
  text: string;
  /** Who checked it. */
  note?: string;
  /** Somebody has to look at this sale. */
  check: boolean;
}

/** The approval of the price list of a sale; null: the customer has that list, so nobody had to approve it. */
export function approvalWords(approval: PriceListSaleRow['approval']): ApprovalWords {
  if (!approval) return { text: tx('Not needed'), check: false };
  const { approved, approvedByName: name, source, problem } = approval;
  if (approved) {
    return { text: name ?? '—', note: source === 'till_reported' ? tx('reported by the till') : tx('checked by the server'), check: false };
  }
  if (problem !== 'approved by somebody who may not') return { text: approvalProblem(problem), check: true };
  return {
    text: name ? tx('Approved at the till by {{name}}, who may not do that', { name })
      : tx('Approved at the till by somebody this company does not know'),
    check: true,
  };
}

/** The same in one line, for the files. */
export function approvalLine(approval: PriceListSaleRow['approval']): string {
  const { text, note } = approvalWords(approval);
  return note ? `${text} (${note})` : text;
}

/** The choice of the sales somebody has to look at, beside the lists. */
export const TO_CHECK = 'check';

/** The sales of one price list, or those to check. A choice that has no sales in these days shows all of them. */
export function salesShown(rows: PriceListSaleRow[], choice: string): PriceListSaleRow[] {
  const shown = rows.filter((r) => (choice === TO_CHECK ? approvalWords(r.approval).check : r.pricelistId === choice));
  return shown.length ? shown : rows;
}
