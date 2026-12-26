import { describe, expect, it, vi } from 'vitest';
import { isOrdered, isSpent, orderValue, readAll } from './report-rows';

const row = (id: number) => ({ id: String(id) });
const span = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, i) => row(from + i));

describe('readAll', () => {
  it('reads every page, whatever page size the server keeps to', async () => {
    const pages = [span(1, 15), span(16, 30), span(31, 33)];
    const readPage = vi.fn(async (page: number) => ({ data: pages[page - 1] ?? [], total: 33 }));
    expect((await readAll(readPage)).rows).toEqual(span(1, 33));
    expect(readPage).toHaveBeenCalledTimes(3);
  });

  it('asks once when one page holds everything, or nothing', async () => {
    for (const data of [span(1, 3), []]) {
      const readPage = vi.fn(async () => ({ data, total: data.length }));
      expect(await readAll(readPage)).toEqual({ rows: data });
      expect(readPage).toHaveBeenCalledTimes(1);
    }
  });

  it('takes a row once and misses none when something new comes in between two pages', async () => {
    // Row 0 comes in after page 1 was read: row 2 moves to page 2 and row 4 to page 3.
    const pages = [{ data: span(1, 2), total: 4 }, { data: span(2, 3), total: 5 }, { data: [row(4)], total: 5 }];
    const { rows } = await readAll(async (page) => pages[page - 1] ?? { data: [], total: 5 });
    expect(rows).toEqual(span(1, 4));
  });

  it('refuses a list that ends early instead of adding up a part of it', async () => {
    const readPage = vi.fn(async () => ({ data: span(1, 2), total: 9 }));
    await expect(readAll(readPage)).rejects.toThrow('The list changed while it was read');
    expect(readPage).toHaveBeenCalledTimes(2);
  });

  it('refuses a list that lost a row between two pages: another one may have been passed over', async () => {
    // Row 1 goes after page 1 was read: row 3 moves to page 1, and page 2 begins with row 4.
    const pages = [{ data: span(1, 2), total: 5 }, { data: span(4, 5), total: 4 }];
    await expect(readAll(async (page) => pages[page - 1])).rejects.toThrow('The list changed while it was read');
  });

  it('gives no rows, only their number, when there are more than a page can show', async () => {
    const readPage = vi.fn(async () => ({ data: span(1, 2), total: 11 }));
    expect(await readAll(readPage, 10)).toEqual({ rows: [], tooMany: 11 });
    expect(readPage).toHaveBeenCalledTimes(1);
    expect((await readAll(async () => ({ data: span(1, 10), total: 10 }), 10)).rows).toHaveLength(10);
  });
});

it('counts approved and posted expenses only', () => {
  const statuses = ['DRAFT', 'APPROVED', 'POSTED', 'RETURNED', 'REJECTED', 'CANCELLED', 'VOID'];
  expect(statuses.filter((status) => isSpent({ status }))).toEqual(['APPROVED', 'POSTED']);
});

it('counts every order but drafts and cancelled ones', () => {
  const statuses = ['draft', 'submitted', 'active', 'partially_received', 'received', 'closed', 'cancelled'];
  expect(statuses.filter((status) => isOrdered({ status }))).toEqual(['submitted', 'active', 'partially_received', 'received', 'closed']);
});

describe('orderValue', () => {
  const order = { currencyCode: 'UGX', exchangeRate: null, subtotal: '1000.5', taxAmount: '180.09', totalAmount: '1180.59' };

  it('leaves an order in the company currency as it is, whatever rate stands on it', () => {
    expect(orderValue(order, 'UGX', 0)).toEqual({ subtotal: 1000.5, tax: 180.09, total: 1180.59 });
    expect(orderValue({ ...order, exchangeRate: '3700' }, 'UGX', 0).total).toBe(1180.59);
  });

  it('takes another currency at the rate of the order, and subtotal and tax give the total', () => {
    const usd = { ...order, currencyCode: 'USD', exchangeRate: '3712.5', subtotal: '10.11', taxAmount: '1.82', totalAmount: '11.93' };
    // 37,533.375 + 6,756.75: rounded one by one, 44,290 and not the 44,290.125 of the total
    expect(orderValue(usd, 'UGX', 0)).toEqual({ subtotal: 37533, tax: 6757, total: 44290 });
    expect(orderValue({ ...usd, subtotal: '10.05', taxAmount: '1.05', totalAmount: '11.10', exchangeRate: '1.5' }, 'SSP', 0))
      .toEqual({ subtotal: 15, tax: 2, total: 17 });
  });

  it('counts an order without a rate one to one, as the purchase dashboards do', () => {
    for (const exchangeRate of [null, 0, '0']) expect(orderValue({ ...order, currencyCode: 'USD', exchangeRate }, 'UGX', 0).total).toBe(1180.59);
  });
});
