/** The customers a till can put on a sale: how many it keeps on the device, and the search in them while no server answers. */
export const CUSTOMERS_KEPT = 500;
/** How many the window shows at once; more are found by typing. */
export const CUSTOMERS_SHOWN = 50;

const plain = (v: unknown) => String(v ?? '').toLowerCase().normalize('NFD').replace(/\p{M}/gu, '');
const digits = (v: unknown) => String(v ?? '').replace(/\D/g, '');

/**
 * Those with what was typed in the name, code, e-mail or phone number, like the server's search. A phone number is found
 * however it is written: 0772 123 456 is +256 772 123456.
 */
export function matchingCustomers<T extends { name: string; code?: string | null; email?: string | null; phone?: string | null }>(
  list: readonly T[], typed: string): T[] {
  const words = plain(typed).trim();
  if (!words) return [...list];
  const number = /^[\d\s()+.-]+$/.test(words) ? digits(words).replace(/^0+/, '') : '';
  return list.filter((c) => [c.name, c.code, c.email, c.phone].some((v) => plain(v).includes(words))
    || (number.length >= 3 && digits(c.phone).includes(number)));
}
