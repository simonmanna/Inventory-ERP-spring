import type { Evaluation, Goal, GoalResult, Progress, Scorecard } from '@/features/performance/api';

/** What the manager writes about one goal, as typed. */
export interface Judgement {
  reasonId: string;
  explanation: string;
  noActionNote: string;
}

export type Gap = 'reason' | 'explanation' | 'action';

export const judgementOf = (r: Pick<GoalResult, 'reasonId' | 'explanation' | 'noActionNote'> | undefined): Judgement => ({
  reasonId: r?.reasonId ?? '', explanation: r?.explanation ?? '', noActionNote: r?.noActionNote ?? '',
});

/** What one goal still needs before the evaluation can be submitted (EVA-2, EVA-4). The server checks the same. */
export function gapsOf(achievement: number | null, j: Judgement, hasAction: boolean, actionBelow: number): Gap[] {
  const explained = !!j.explanation.trim();
  if (achievement === null) return explained ? [] : ['explanation'];
  const gaps: Gap[] = [];
  if (achievement < 100 && !j.reasonId) gaps.push('reason');
  if (achievement < 100 && !explained) gaps.push('explanation');
  if (achievement < actionBelow && !hasAction && !j.noActionNote.trim()) gaps.push('action');
  return gaps;
}

/** A cancelled action does not count. */
export const hasAction = (card: Pick<Scorecard, 'correctiveActions'>, goalId: string) =>
  card.correctiveActions.some((a) => a.goal?.id === goalId && a.status !== 'cancelled');

/** The colour of a final result: there is no "expected by now" any more. */
export function resultTone(achievement: number | null, actionBelow: number): Progress {
  if (achievement === null) return 'no_data';
  return achievement >= 100 ? 'on_track' : achievement >= actionBelow ? 'at_risk' : 'behind';
}

/** The evaluation that counts now, and the ones before a reopening, newest first. */
export function evaluationsOf(card: Pick<Scorecard, 'evaluations'>): { current?: Evaluation; earlier: Evaluation[] } {
  return {
    current: card.evaluations.find((e) => e.state !== 'reopened'),
    earlier: card.evaluations.filter((e) => e.state === 'reopened'),
  };
}

/** Amounts below that add up: an average or a ratio has no total. */
export const addsUp = (method: Goal['method']) => method !== 'average' && method !== 'ratio';
