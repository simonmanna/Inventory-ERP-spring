import { describe, expect, it } from 'vitest';
import { decodeIif, mergeLists, parseIif } from './iif';

const file = [
  '!HDR\tPROD\tVER', 'HDR\tQuickBooks Pro\tVersion 33',
  '!ACCNT\tNAME\tREFNUM\tACCNTTYPE\tOBAMOUNT\tDESC\tACCNUM\tHIDDEN',
  'ACCNT\tUtilities:Water\t12\tEXP\t0.00\t"Water, ""city"""\t6410\tN',
  'ACCNT\tOld Bank\t13\tBANK\t0.00\t\t\tY',
  '!CUST\tNAME\tBADDR1\tBADDR2\tPHONE1\tEMAIL\tCONT1',
  'CUST\tKato:Roof\t\t\t\t\t', 'CUST\tKato\tKato\tPlot 1\t0700\tk@x.test\tMary',
  '!INVITEM\tNAME\tINVITEMTYPE\tDESC\tQNTY\tQNTY\tPRICE\tCOST',
  'INVITEM\tBeer\tINVENTORY\tBottle\t1\t2\t5,000.00\t3000',
  '!CLASS\tNAME', 'CLASS\tNorth',
  '!TRNS\tTRNSID', '!SPL\tSPLID', '!ENDTRNS', 'TRNS\t1', 'SPL\t2', 'ENDTRNS',
].join('\r\n');

describe('IIF files', () => {
  const parsed = parseIif(file);

  it('reads the four lists by the names of their columns', () => {
    expect(parsed.recognised).toBe(true);
    expect(parsed.lists.account).toEqual([
      { name: 'Utilities:Water', type: 'EXP', number: '6410', description: 'Water, "city"' },
      { name: 'Old Bank', type: 'BANK', inactive: true },
    ]);
    expect(parsed.lists.customer[1]).toEqual({ name: 'Kato', address: ['Kato', 'Plot 1'], phone: '0700', email: 'k@x.test', contact: 'Mary' });
    expect(parsed.lists.item).toEqual([{ name: 'Beer', type: 'INVENTORY', description: 'Bottle', price: '5,000.00', cost: '3000' }]);
  });

  it('counts what it does not import', () => {
    expect(parsed.other).toEqual({ CLASS: 1 });
    expect(parsed.transactions).toBe(1);
    expect(parseIif('name,price\nBeer,5').recognised).toBe(false);
  });

  it('puts customers before their jobs, and a name counts once', () => {
    const newer = parseIif('!CUST\tNAME\tPHONE1\nCUST\tKATO\t0711').lists;
    const merged = mergeLists([parsed.lists, newer]);
    expect(merged.customer.map((c) => c.name)).toEqual(['KATO', 'Kato:Roof']);
    expect(merged.customer[0].phone).toBe('0711');
  });

  it('reads the character set of Windows and UTF-8', () => {
    expect(decodeIif(new Uint8Array([0x43, 0x61, 0x66, 0xe9]).buffer)).toBe('Café');
    expect(decodeIif(new TextEncoder().encode('Café').buffer as ArrayBuffer)).toBe('Café');
  });
});
