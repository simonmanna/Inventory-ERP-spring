import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/tx', () => ({ tx: (s: string) => s }));

import { MoreRows, moreRows, type MoreAction } from '../MoreActions';

const icon = () => null;
const card = (key: string, row?: MoreAction['row'], more: Partial<MoreAction> = {}): MoreAction => ({ key, row, icon, label: key, onClick: () => {}, ...more });
const shape = (rows: ReturnType<typeof moreRows>) => rows.map((r) => `${r.title}: ${r.actions.map((a) => a.key).join(' ')}`);

/** What the retail till hands to the window with a sale on the counter. */
const till = [
  card('cash-in', 'cash'), card('cash-out', 'cash'), card('no-sale', 'cash'), card('safe-drop', 'cash'), card('bank-deposit', 'cash'),
  card('gift-card', 'sale'), card('returns', 'returns'), card('no-receipt-return', 'returns'), card('customer-screen', 'till'),
];

describe("the till's More window", () => {
  it('has one row per subject, the own cards of the sale before those of the till', () => {
    expect(shape(moreRows({ cafe: false, itemName: 'Tusker', item: [card('note'), card('void-item')], sale: [card('discount'), card('hold'), card('held')], till: [card('handover')] }, till))).toEqual([
      'Item: note void-item',
      'Sale: discount hold held gift-card',
      'Cash drawer: cash-in cash-out no-sale safe-drop bank-deposit',
      'Returns: returns no-receipt-return',
      'Till: handover customer-screen',
    ]);
  });

  it('leaves out a row without cards and calls the sale an order in a cafe', () => {
    expect(shape(moreRows({ cafe: true, item: [], sale: [card('merge')], till: [] }, [card('cash-in', 'cash')]))).toEqual(['Order: merge', 'Cash drawer: cash-in']);
    expect(moreRows({ cafe: false, item: [], sale: [], till: [] })).toEqual([]);
  });

  it('a card without a row stands with the till, so none is ever lost', () => {
    expect(shape(moreRows({ cafe: false, item: [], sale: [], till: [] }, [card('something-new')]))).toEqual(['Till: something-new']);
  });

  it('draws every card once, names the picked item and greys out what cannot be used now', () => {
    const html = renderToStaticMarkup(createElement(MoreRows, { onPicked: () => {}, rows: moreRows(
      { cafe: false, itemName: 'Tusker Lager 500 ml', item: [card('void-item', undefined, { tone: 'danger' })], sale: [card('discount')], till: [] },
      [card('gift-card', 'sale', { disabled: true, title: 'Gift cards need a connection to the server.' })]) }));
    expect(html.match(/<button/g)).toHaveLength(3);
    expect(html).toContain('Tusker Lager 500 ml');
    expect(html).toMatch(/pos-more-card danger/);
    expect(html).toMatch(/<button[^>]*disabled=""[^>]*title="Gift cards need a connection to the server\."/);
  });

  it('closes the window before the action opens its own', () => {
    const order: string[] = [];
    const rows = moreRows({ cafe: false, item: [], sale: [card('hold', undefined, { onClick: () => order.push('hold') })], till: [] });
    const tree = MoreRows({ rows, onPicked: () => order.push('closed') }) as { props: { children: Array<{ props: { children: [unknown, { props: { children: Array<{ props: { onClick: () => void } }> } }] } }> } };
    tree.props.children[0].props.children[1].props.children[0].props.onClick();
    expect(order).toEqual(['closed', 'hold']);
  });
});
