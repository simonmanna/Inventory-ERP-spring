/** What "Offer at the till" means for a price list as it stands on the screen (ADR-S113). */
import { tx } from '@/lib/i18n/tx';

export interface TillOffer {
  /** False: the tills cannot use this list, so there is nothing to tick. */
  possible: boolean;
  /** The tills can use it as it is now. A list that is switched off, or not valid today, may be ticked for later. */
  now: boolean;
  hint: string;
}

interface OfferedList {
  customerSiteId?: string | null;
  branchId?: string | null;
  currencyCode?: string | null;
  isDefault: boolean;
  isActive: boolean;
  validFrom?: string | null;
  validTo?: string | null;
}

/** `today`: the business day (`YYYY-MM-DD`). */
export function tillOffer(list: OfferedList, ownCurrency: string, today: string): TillOffer {
  if (list.customerSiteId) return { possible: false, now: false, hint: tx('It is for one site of a customer, so the tills cannot use it.') };
  const currency = (list.currencyCode ?? '').trim().toUpperCase();
  if (currency && ownCurrency && currency !== ownCurrency.toUpperCase()) {
    return { possible: false, now: false, hint: tx('The tills only use price lists in {{currency}}, the currency of the company.', { currency: ownCurrency }) };
  }
  if (!list.isActive) return { possible: true, now: false, hint: tx('The list is not active, so no till shows it.') };
  if ((list.validFrom && list.validFrom.slice(0, 10) > today) || (list.validTo && list.validTo.slice(0, 10) < today)) {
    return { possible: true, now: false, hint: tx('The list is not valid today, so no till shows it now.') };
  }
  if (list.isDefault && !list.branchId) return { possible: true, now: true, hint: tx('The default list is always there at the tills. Tick the others a cashier may choose.') };
  return { possible: true, now: true, hint: tx('A cashier can choose it for a sale at the retail till. For a customer who does not have this list, a manager\'s PIN is asked before payment.') };
}
