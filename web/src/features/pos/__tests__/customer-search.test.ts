import { describe, expect, it } from 'vitest';
import { matchingCustomers } from '../customer-search';
import { waitingAmount } from '../waiting-sale';

describe('customers found on the till itself', () => {
  const list = [
    { name: 'Pearl Events & Catering', code: 'C-EVENTS', phone: '+256 772 123456', email: 'office@pearl.test' },
    { name: 'José Okello', code: 'CUST-7', phone: '0701 555 000', email: null },
    { name: 'Walk-in Customer', code: 'WALKIN' },
  ];
  const found = (typed: string) => matchingCustomers(list, typed).map((c) => c.code);

  it('by any part of the name, code or e-mail, in capitals or not, with or without accents', () => {
    expect(found('pearl')).toEqual(['C-EVENTS']);
    expect(found('JOSE')).toEqual(['CUST-7']);
    expect(found('cust-7')).toEqual(['CUST-7']);
    expect(found('pearl.test')).toEqual(['C-EVENTS']);
    expect(found('nobody')).toEqual([]);
  });

  it('by the phone number, however it is written', () => {
    for (const typed of ['0772 123 456', '0772123456', '+256772123456', '772-123']) expect(found(typed)).toEqual(['C-EVENTS']);
    expect(found('0701')).toEqual(['CUST-7']);
    expect(found('07')).toEqual(['CUST-7']); // too short for a number, still part of what is written
  });

  it('all of them while nothing is typed', () => {
    expect(found('  ')).toHaveLength(3);
  });
});

describe('what a waiting sale is worth', () => {
  it('counts its payments, and the total of a sale on account', () => {
    expect(waitingAmount({ payload: { tenders: [{ amount: 5000 }, { amount: '2000' }], expectedTotal: 6500 } })).toBe(7000);
    expect(waitingAmount({ payload: { settleMode: 'credit', expectedTotal: 560000 } })).toBe(560000);
    expect(waitingAmount({ payload: {} })).toBeNull();
  });
});
