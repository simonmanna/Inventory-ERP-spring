import { describe, expect, it } from 'vitest';
import { periodWord, reportHead, reportWord } from './report-words';

describe('words of a performance report', () => {
  it('reads the four kinds of period the server writes', () => {
    expect(periodWord('November 2026', 'en')).toBe('November 2026');
    expect(periodWord('May 2026', 'fr')).toBe('mai 2026');
    expect(periodWord('Nov 2026', 'fr')).toBe('nov. 2026');
    expect(periodWord('Jan – Mar 2026', 'fr')).toBe('janv. – mars 2026');
    expect(periodWord('Week of 2 Nov 2026', 'de')).toContain('2. Nov. 2026');
    expect(periodWord('2026/27', 'fr')).toBeNull();
    expect(periodWord('Kampala 2026', 'fr')).toBeNull();
  });

  it('leaves names and typed texts alone', () => {
    expect(reportWord('owner', 'November 2026')).toBe('November 2026');
    expect(reportWord('explanation', 'Closed')).toBe('Closed');
    expect(reportWord('kpi', 'Net sales (Kampala, whole company)')).toBe('Net sales (Kampala, whole company)');
    expect(reportWord('period', '2026')).toBe('2026');
    expect(reportHead('Owner')).toBe('Owner');
  });
});
