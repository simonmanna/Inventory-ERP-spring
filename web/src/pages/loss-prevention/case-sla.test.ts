import { describe, expect, it } from 'vitest';
import { caseLink, duration, slaState } from './case-sla';

const now = Date.parse('2026-12-01T10:00:00Z');

describe('case SLA', () => {
  it('is overdue past the due time and unacknowledged', () => {
    expect(slaState({ state: 'open', acknowledgedAt: null, dueAt: '2026-12-01T09:59:00Z' }, now)).toBe('overdue');
  });
  it('is due soon inside the last hour, due before that', () => {
    expect(slaState({ state: 'open', acknowledgedAt: null, dueAt: '2026-12-01T10:30:00Z' }, now)).toBe('due_soon');
    expect(slaState({ state: 'open', acknowledgedAt: null, dueAt: '2026-12-01T14:00:00Z' }, now)).toBe('due');
  });
  it('stops once acknowledged or closed; no due time means no SLA', () => {
    expect(slaState({ state: 'open', acknowledgedAt: '2026-12-01T09:00:00Z', dueAt: '2026-12-01T09:30:00Z' }, now)).toBe('acknowledged');
    expect(slaState({ state: 'closed', acknowledgedAt: null, dueAt: '2026-12-01T09:30:00Z' }, now)).toBe('closed');
    expect(slaState({ state: 'open', acknowledgedAt: null, dueAt: null }, now)).toBe('none');
  });
  it('formats durations and links', () => {
    expect(duration(3 * 3_600_000 + 5 * 60_000)).toBe('3 h 05 min');
    expect(duration(30_000)).toBe('<1 min');
    expect(caseLink('a b')).toBe('/ai-operations?tab=cases&case=a%20b');
  });
});
