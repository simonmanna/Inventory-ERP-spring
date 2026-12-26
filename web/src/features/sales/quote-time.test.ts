import { describe, expect, it } from 'vitest';
import { quoteTime, sheetStage, type MeasureSheet } from './measurements-api';

const sheet = (more: Partial<MeasureSheet>) => ({ status: 'submitted', versionNo: 1, technicianId: 't', rowCount: 1, quoted: false, sentBack: false, firstSubmittedAt: '2027-01-05T08:00:00.000Z', firstQuotedAt: null, ...more }) as MeasureSheet;
const at = (t: string) => Date.parse(t);

describe('time from measured to quoted', () => {
  it('counts on while there is no quotation, and stops at the first', () => {
    expect(quoteTime(sheet({}), at('2027-01-05T08:45:30.000Z'))).toEqual({ text: '45 min', waiting: true });
    expect(quoteTime(sheet({ firstQuotedAt: '2027-01-05T13:59:00.000Z' }), at('2027-02-01T00:00:00.000Z'))).toEqual({ text: '5 h', waiting: false });
    expect(quoteTime(sheet({}), at('2027-01-08T09:00:00.000Z'))?.text).toBe('3 days');
  });
  it('says nothing before it was submitted, for a job that was called off, and never a negative time', () => {
    expect(quoteTime(sheet({ firstSubmittedAt: null }))).toBeNull();
    expect(quoteTime(sheet({ status: 'cancelled' }))).toBeNull();
    expect(quoteTime(sheet({}), at('2027-01-05T07:00:00.000Z'))?.text).toBe('0 min');
  });
  it('shows a question of sales apart from an ordinary correction', () => {
    expect(sheetStage(sheet({ status: 'draft', versionNo: 2, sentBack: true })).label).toBe('Sent back');
    expect(sheetStage(sheet({ status: 'draft', versionNo: 2 })).label).toBe('Being corrected');
  });
});
