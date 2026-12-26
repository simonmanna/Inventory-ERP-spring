import { describe, expect, it } from 'vitest';
import type { QbCheckedRow } from './api';
import { openQuestions, proposal, tally } from './decide';

const row = (name: string, extra: Partial<QbCheckedRow> = {}): QbCheckedRow => ({ name, status: 'new', suggestion: null, notes: [], ...extra });
const target = { id: 't1', code: '1300', name: 'Receivables', categoryKey: 'receivable', classification: 'asset' };

describe('QuickBooks decisions', () => {
  it('proposes the known record, else a new one; receivables without a match wait for the user', () => {
    expect(proposal(row('A', { suggestion: target }))).toEqual({ action: 'match', targetId: 't1' });
    expect(proposal(row('B', { code: '6400', categoryKey: 'operating_expense' }))).toEqual({ action: 'create', code: '6400', categoryKey: 'operating_expense' });
    expect(proposal(row('C', { mustMatch: true }))).toBeNull();
    expect(proposal(row('D', { status: 'blocked' }))).toEqual({ action: 'skip' });
  });

  it('finds what is still open', () => {
    const rows = [row('A'), row('B'), row('C'), row('D'), row('E', { status: 'linked' })];
    const open = openQuestions('account', rows, {
      A: null, B: { action: 'match' }, C: { action: 'create', code: '1' }, D: { action: 'create', code: ' 1 ' },
    });
    expect([...open.keys()]).toEqual(['A', 'B', 'D']);
  });

  it('counts a job with its customer', () => {
    const rows = [row('Kato'), row('Kato:Roof', { status: 'job' }), row('Ben'), row('Ben:Wall', { status: 'job' }), row('Old', { status: 'linked' })];
    expect(tally(rows, { Kato: { action: 'create' }, Ben: { action: 'skip' } })).toEqual({ create: 1, match: 1, skip: 2, done: 1 });
  });
});
