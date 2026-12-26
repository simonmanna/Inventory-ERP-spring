import { describe, expect, it } from 'vitest';
import { customerBalanceKey, customerBalancesKey, supplierBalanceKey, supplierBalancesKey } from './balance-keys';

describe('balance keys', () => {
  it('a list with one row and the page of that row never share an entry', () => {
    expect(customerBalancesKey('c1')).not.toEqual(customerBalanceKey('c1'));
    expect(supplierBalancesKey('s1')).not.toEqual(supplierBalanceKey('s1'));
  });
  it('keep the first parts that the refreshes after a payment or an opening balance use', () => {
    for (const k of [customerBalancesKey('c1'), customerBalanceKey('c1')]) expect(k.slice(0, 2)).toEqual(['sales', 'customer-balances']);
    for (const k of [supplierBalancesKey('s1'), supplierBalanceKey('s1')]) expect(k[0]).toBe('supplier-balances');
  });
});
