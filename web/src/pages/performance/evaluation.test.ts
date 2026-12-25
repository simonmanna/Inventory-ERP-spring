import { describe, expect, it } from 'vitest';
import type { CorrectiveAction, Evaluation } from '@/features/performance/api';
import { addsUp, evaluationsOf, gapsOf, hasAction, judgementOf, resultTone } from './evaluation';

const empty = judgementOf(undefined);
const full = { reasonId: 'r1', explanation: 'Two machines were down', noActionNote: '' };

describe('what an evaluation still needs (EVA-2, EVA-4)', () => {
  it('asks nothing about a goal that was reached', () => {
    expect(gapsOf(100, empty, false, 80)).toEqual([]);
    expect(gapsOf(117, empty, false, 80)).toEqual([]);
  });

  it('asks for a reason and an explanation below the target', () => {
    expect(gapsOf(99.9, empty, false, 80)).toEqual(['reason', 'explanation']);
    expect(gapsOf(84, { ...empty, reasonId: 'r1' }, false, 80)).toEqual(['explanation']);
    expect(gapsOf(84, { ...full, explanation: '   ' }, false, 80)).toEqual(['explanation']);
    expect(gapsOf(84, full, false, 80)).toEqual([]);
  });

  it('asks for an action far below the target, or why none is needed', () => {
    expect(gapsOf(76, full, false, 80)).toEqual(['action']);
    expect(gapsOf(76, full, true, 80)).toEqual([]);
    expect(gapsOf(76, { ...full, noActionNote: 'The contract has ended' }, false, 80)).toEqual([]);
    expect(gapsOf(80, full, false, 80)).toEqual([]);
  });

  it('asks only for an explanation without data', () => {
    expect(gapsOf(null, empty, false, 80)).toEqual(['explanation']);
    expect(gapsOf(null, { ...empty, explanation: 'Nothing was recorded' }, false, 80)).toEqual([]);
  });

  it('does not count a cancelled action or one of another goal', () => {
    const action = (goal: string, status: string) => ({ goal: { id: goal, name: goal }, status }) as CorrectiveAction;
    expect(hasAction({ correctiveActions: [action('a', 'cancelled'), action('b', 'open')] }, 'a')).toBe(false);
    expect(hasAction({ correctiveActions: [action('a', 'done')] }, 'a')).toBe(true);
  });
});

describe('evaluations of one scorecard', () => {
  it('keeps the ones before a reopening apart', () => {
    const e = (revision: number, state: Evaluation['state']) => ({ revision, state }) as Evaluation;
    const all = evaluationsOf({ evaluations: [e(3, 'open'), e(2, 'reopened'), e(1, 'reopened')] });
    expect(all.current?.revision).toBe(3);
    expect(all.earlier.map((x) => x.revision)).toEqual([2, 1]);
    expect(evaluationsOf({ evaluations: [e(1, 'reopened')] }).current).toBeUndefined();
  });

  it('colours a final result by the target and the action limit', () => {
    expect([null, 100, 99.9, 80, 79.9].map((v) => resultTone(v, 80))).toEqual(['no_data', 'on_track', 'at_risk', 'at_risk', 'behind']);
  });

  it('adds up everything except averages and ratios', () => {
    expect((['sum', 'count', 'difference', 'closing', 'average', 'ratio'] as const).map(addsUp)).toEqual([true, true, true, true, false, false]);
  });
});
