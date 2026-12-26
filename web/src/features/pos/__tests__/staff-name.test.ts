import { describe, expect, it } from 'vitest';
import { tillName } from '../staff-name';

const sarah = { id: '1', firstName: 'Sarah', lastName: 'Nakato', email: 'sarah@shop.test' };
const peter = { id: '2', firstName: 'Peter', lastName: 'Okello', email: 'peter@shop.test' };

describe('names on the sign-in list of the till', () => {
  it('shows the first name while it is the only one', () => {
    expect(tillName(sarah, [sarah, peter])).toBe('Sarah');
  });
  it('adds the last name for two people with the same first name, whatever its capitals', () => {
    const other = { id: '3', firstName: 'sarah ', lastName: 'Auma', email: 'sarah2@shop.test' };
    expect([sarah, other].map((p) => tillName(p, [sarah, other, peter]))).toEqual(['Sarah Nakato', 'sarah Auma']);
  });
  it('adds the beginning of the email when the last name does not tell them apart', () => {
    const none = { id: '4', firstName: 'Peter', lastName: null, email: 'peter2@shop.test' };
    const alike = { ...peter, id: '5', email: 'peter3@shop.test' };
    expect(tillName(none, [peter, none])).toBe('Peter (peter2)');
    expect(tillName(peter, [peter, none])).toBe('Peter Okello');
    expect(tillName(alike, [peter, alike])).toBe('Peter Okello (peter3)');
  });
});
