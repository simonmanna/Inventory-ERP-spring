import { describe, expect, it } from 'vitest';
import {
  PAPER_COLUMNS, billPaid, billText, lineDiscount, offlineReceiptInfo, onAccount, paperTime, wrapText, type BillInput,
} from '../bill-text';

const shop = { businessName: 'Corner Shop', contact: ['Plot 1, Main Street', 'Tel: 0700 000 000'], taxId: '1000000000', footer: 'Goods sold are not returned.\nThank you!' };
const bill = (over: Partial<BillInput>): string => billText({
  type: 'bill', shop, lines: [{ name: 'Cola 300 ml', quantity: 2, unitPrice: 2500, discountPercent: 0 }], total: 5000,
  currency: 'UGX', decimals: 0, ...over,
});
const flat = (s: string) => s.replace(/\s+/g, ' ');

describe('the receipt a till prints without the server', () => {
  it("carries the shop's own head, tax number and foot", () => {
    const text = bill({});
    expect(text).toContain('CORNER SHOP');
    expect(text).toContain('Plot 1, Main Street');
    expect(text).toContain('TIN: 1000000000');
    expect(text).toContain('Goods sold are not returned.');
  });

  it('prints no name at all rather than another business when the shop is not known', () => {
    const first = bill({ shop: {} }).split('\n').slice(0, 3);
    expect(first[0]).toBe('='.repeat(PAPER_COLUMNS));
    expect(first[1]).toBe('-'.repeat(PAPER_COLUMNS));
    expect(bill({ shop: {} })).toContain('Thank you for your visit!');
  });

  it('keeps every row inside the paper, with long names and amounts over a million', () => {
    const text = bill({
      lines: [
        { name: 'Single malt whisky aged eighteen years 70 cl gift box', quantity: 12, unitPrice: 1250000, discountPercent: 0 },
        { name: 'Water', quantity: 1, unitPrice: 1000, discountPercent: 0 },
      ],
      total: 15001000,
    });
    for (const row of text.split('\n')) expect(row.length).toBeLessThanOrEqual(PAPER_COLUMNS);
    expect(text).toContain('15,000,000');
    expect(flat(text)).toContain('gift box');
  });

  it('repeats the total in the second currency the company chose, and only then', () => {
    const equivalent = { currency: 'USD', rate: 3750, decimals: 2 };
    expect(flat(bill({ total: 75000, shop: { ...shop, equivalent } }))).toContain('TOTAL UGX 75,000 In USD (at 3,750) USD 20.00');
    expect(flat(bill({ subtitle: 'More', previousSubtotal: 1, grandTotal: 5000000, shop: { ...shop, equivalent } }))).toContain('In USD (at 3,750) USD 1,333.33');
    expect(bill({ total: 75000 })).not.toContain('USD');
    expect(bill({ total: 75000, shop: { ...shop, equivalent: null } })).not.toContain('USD');
    expect(bill({ total: 10, shop: { ...shop, equivalent } }), 'less than a cent').not.toContain('USD');
    expect(bill({ type: 'kot', shop: { ...shop, equivalent } })).not.toContain('USD');
  });

  it('prints a discount of 3.3 % as 3.3 %, in a currency without decimals too', () => {
    const line = { name: 'Cream liqueur', quantity: 1, unitPrice: 95000, discountPercent: 3.3 };
    expect(bill({ lines: [line], total: 91865 })).toContain('(discount 3.3%: -3,135)');
    expect(bill({ lines: [{ ...line, discountPercent: 0 }], discountPercent: 3.3, total: 91865 })).toContain('(3.3%)');
  });

  it('shows rows that lead to the total: line discounts, the order discount and cash rounding', () => {
    const text = flat(bill({
      lines: [
        { name: 'Cola', quantity: 2, unitPrice: 2500, discountPercent: 10 },
        { name: 'Beer', quantity: 1, unitPrice: 5000, discountPercent: 0, discountAmount: 500 },
      ],
      discountAmount: 900, discountPercent: 10, total: 8100, rounding: 50,
    }));
    expect(text).toContain('(discount 10%: -500)');
    expect(text).toContain('(discount: -500)');
    expect(text).toContain('Subtotal UGX 10,000');
    expect(text).toContain('Discount -UGX 1,900');
    expect(text).toContain('Rounding UGX 50');
    expect(text).toContain('TOTAL UGX 8,100');
  });

  it('lists the service charge above the tax, a part of which is on it', () => {
    const text = flat(bill({ total: 5590, serviceCharge: { label: 'Service charge 10%', amount: 500 }, tax: 90 }));
    expect(text).toContain('Subtotal UGX 5,000 Service charge 10% UGX 500 Tax UGX 90');
  });

  it('says what was paid by each method, and the change', () => {
    const paid = { tenders: [{ method: 'cash', amount: 3000 }, { method: 'mobile_money', amount: 2000 }], tendered: 10000, change: 5000 };
    const text = flat(bill({ paid, methodLabel: (m) => (m === 'cash' ? 'Cash' : 'Mobile Money'), info: ['Receipt: T1-000012', 'Cashier: Ann'] }));
    expect(text).toContain('Receipt: T1-000012');
    expect(text).toContain('Paid: Cash UGX 3,000');
    expect(text).toContain('Paid: Mobile Money UGX 2,000');
    expect(text).toContain('Cash tendered UGX 8,000'); // the cash alone: 3,000 + 5,000 back
    expect(text).toContain('Change UGX 5,000');
    expect(text).not.toContain('Rounding');
  });

  it('says of a sale on account that it is not paid: the paper is no proof of payment', () => {
    const text = flat(bill({ paid: onAccount(5000), customerName: 'Ann Doe' }));
    expect(text).toContain('Customer: Ann Doe');
    expect(text).toContain('On credit, not paid yet UGX 5,000');
    expect(text).not.toMatch(/Paid:|Cash tendered|Change/);
    expect(flat(bill({}))).not.toContain('On credit');
  });

  it('names money in another currency, the change as it is given and what that was rounded by', () => {
    const usd = { method: 'cash' as const, amount: 120875, tenderCurrency: 'USD', tenderAmount: 35, rateId: 'r' };
    const paid = billPaid({ tenders: [usd], change: [{ currency: 'UGX', amount: 10400 }], changeValue: 10375, changeGiven: 10400 }, 120875);
    expect(paid).toEqual({ tenders: [{ method: 'cash', amount: 120875, handed: 'USD 35' }], tendered: 131250, change: 10400, rounding: 25 });
    const text = flat(bill({ paid, total: 120875, methodLabel: () => 'Cash' }));
    expect(text).toContain('Paid: Cash USD 35 UGX 120,875 Cash tendered UGX 131,250 Rounding UGX 25 Change UGX 10,400');

    const nothing = billPaid({ tenders: [{ ...usd, amount: 119960, tenderAmount: 32 }], changeValue: 40, changeGiven: 0 }, 119960);
    expect(flat(bill({ paid: nothing }))).toContain('Cash tendered UGX 120,000 Rounding UGX -40 Change UGX 0');
  });

  it('lists the change by currency when part of it is in another one', () => {
    const paid = billPaid({
      tenders: [{ method: 'cash', amount: 120900, tenderAmount: 150000 }], changeValue: 29100, changeGiven: 29075,
      change: [{ currency: 'USD', amount: 5, rateId: 's' }, { currency: 'UGX', amount: 10300 }],
    }, 120900);
    expect(paid.changeText).toBe('USD 5 + UGX 10,300');
    expect(bill({ paid })).toContain('  USD 5 + UGX 10,300');
  });

  it('a cash tip is not part of the change; a sale in one currency reads as before', () => {
    expect(billPaid({ tenders: [{ method: 'cash', amount: 5000 }], amountTendered: 10000, changeValue: 4000, changeGiven: 4000 }, 5000))
      .toEqual({ tenders: [{ method: 'cash', amount: 5000 }], tendered: 10000, change: 4000 });
    expect(billPaid({ tenders: [{ method: 'cash', amount: 5000 }], amountTendered: 10000 }, 5000).change).toBe(5000);
  });

  it('names a tip: with it the rows add up to what was handed over', () => {
    const cash = [{ method: 'cash' as const, amount: 5000 }];
    const tipped = billPaid({ tenders: cash, amountTendered: 10000, changeValue: 4000, changeGiven: 4000, tip: { amount: 1000 } }, 5000);
    expect(flat(bill({ paid: tipped, total: 5000 }))).toContain('Paid: cash UGX 5,000 Cash tendered UGX 10,000 Tip UGX 1,000 Change UGX 4,000');
    // nothing to give back: the tip was exactly what was handed over too much
    const even = billPaid({ tenders: cash, amountTendered: 6000, changeValue: 0, changeGiven: 0, tip: { amount: 1000 } }, 5000);
    const text = flat(bill({ paid: even, total: 5000 }));
    expect(text).toContain('Cash tendered UGX 6,000 Tip UGX 1,000');
    expect(text).not.toContain('Change');
  });

  it('prints no prices on a kitchen ticket', () => {
    const text = bill({ type: 'kot' });
    expect(text).toContain('KITCHEN ORDER TICKET');
    expect(text).not.toContain('2,500');
    expect(text).not.toContain('TIN');
  });
});

describe('the time on paper', () => {
  it('names the month, whatever the browser is set to: 05/12 reads as December here and as May elsewhere', () => {
    expect(paperTime('2026-12-05T12:05:00Z')).toMatch(/^05 Dec 2026, \d\d:05$/);
    expect(offlineReceiptInfo('T1-7', 'Ann', new Date('2026-12-05T12:05:00Z'))[1]).toMatch(/: 05 Dec 2026, \d\d:05$/);
  });
});

describe('line discount and wrapping', () => {
  it('takes an amount off the whole line, never more than the line', () => {
    expect(lineDiscount({ name: 'x', quantity: 1, unitPrice: 400, discountPercent: 0, discountAmount: 500 })).toBe(400);
    expect(lineDiscount({ name: 'x', quantity: 4, unitPrice: 1000, discountPercent: 25 })).toBe(1000);
  });

  it('breaks at blanks and cuts a word that is too long', () => {
    expect(wrapText('one two three', 7)).toEqual(['one two', 'three']);
    expect(wrapText('abcdefghij', 4)).toEqual(['abcd', 'efgh', 'ij']);
    expect(wrapText('', 5)).toEqual(['']);
  });
});
