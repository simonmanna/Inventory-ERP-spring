import { describe, expect, it } from 'vitest';
import type { Freshness } from '@/features/loss-prevention/api';
import { age, pillState, sortSources, sourceLabel } from './freshness';

const base: Freshness = {
  state: 'replay_only', message: '', checkedAt: '2026-12-01T10:00:00Z', sources: [],
  agents: { active: 0, online: 0, lastHeartbeatAt: null }, lastRunAt: null,
};

describe('pillState', () => {
  it('never reads a replay as live', () => {
    expect(pillState(base, false)).toBe('replay_only');
  });
  it('reports a failed request as offline, whatever the last data said', () => {
    expect(pillState({ ...base, state: 'live' }, true)).toBe('offline');
  });
  it('is unknown before the first answer', () => {
    expect(pillState(undefined, false)).toBe('unknown');
  });
});

describe('sortSources', () => {
  it('puts live sources first and replays last', () => {
    const sorted = sortSources([
      { status: 'replay' as const, lastOccurredAt: '2026-11-19T10:00:00Z', source: 'demo-pilot' },
      { status: 'stale' as const, lastOccurredAt: '2026-11-08T10:00:00Z', source: 'erp-pos' },
      { status: 'live' as const, lastOccurredAt: '2026-12-01T09:59:00Z', source: 'edge-agent' },
    ]);
    expect(sorted.map((s) => s.source)).toEqual(['edge-agent', 'erp-pos', 'demo-pilot']);
  });
});

describe('labels and ages', () => {
  it('names the ERP POS and edge sources, others by their own name', () => {
    expect(sourceLabel('erp-pos', 'pos')).toBe('POS records');
    expect(sourceLabel('edge-agent', 'edge')).toBe('Edge cameras');
    expect(sourceLabel('demo-pilot', 'external')).toBe('demo-pilot');
  });
  it('formats ages', () => {
    const now = Date.parse('2026-12-01T10:00:00Z');
    expect(age(null, now)).toBeNull();
    expect(age('2026-12-01T09:55:00Z', now)).toBe('5 min ago');
    expect(age('2026-11-20T10:00:00Z', now)).toBe('11 days ago');
  });
});
