/** What "Offer at the till" means for a price list as it stands on the screen (ADR-S113). */
import { tx } from '@/lib/i18n/tx';

export interface TillOffer {
  /** False: the tills cannot use this list, so there is nothing to tick. */
  possible: boolean;
  hint: string;
}

export function tillOffer(list: { customerSiteId?: string | null; branchId?: string | null; currencyCode?: string | null; isDefault: boolean }, ownCurrency: string): TillOffer {
  if (list.customerSiteId) return { possible: false, hint: tx('It is for one site of a customer, so the tills cannot use it.') };
  const currency = (list.currencyCode ?? '').trim().toUpperCase();
  if (currency && ownCurrency && currency !== ownCurrency.toUpperCase()) {
    return { possible: false, hint: tx('The tills only use price lists in {{currency}}, the currency of the company.', { currency: ownCurrency }) };
  }
  if (list.isDefault && !list.branchId) return { possible: true, hint: tx('The default list is always there at the tills. Tick the others a cashier may choose.') };
  return { possible: true, hint: tx('A cashier can choose it for a sale at the retail till. For a customer who does not have this list, a manager\'s PIN is asked before payment.') };
}
