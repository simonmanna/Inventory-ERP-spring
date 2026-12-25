import { describe, expect, it } from 'vitest';
import { editOf, hasUnsavedCounts, parseSerials, serialDelta, serialProblem, serialsToSave, type CountEdit, type SerialCountLine } from './count-serials';

const line = (over: Partial<SerialCountLine> = {}): SerialCountLine =>
  ({ id: 'l1', serialTracked: true, systemQty: '5', countedQty: null, ...over });
const edit = (over: Partial<CountEdit> = {}): CountEdit => ({ countedQty: '', reason: '', missing: [], found: '', ...over });

describe('count serials', () => {
  it('shows a saved line as it was saved, so a reopened sheet has nothing unsaved', () => {
    const saved = line({ countedQty: '6', reason: 'found one', foundSerials: ['S-1'] });
    expect(editOf(saved)).toEqual({ countedQty: '6', reason: 'found one', missing: [], found: 'S-1' });
    expect(hasUnsavedCounts([saved], { l1: editOf(saved) })).toBe(false);
    expect(editOf(line())).toEqual(edit());
  });

  it('asks for serials only for a serial-tracked line that differs', () => {
    expect(serialDelta(line(), edit({ countedQty: '3' }))).toBe(-2);
    expect(serialDelta(line(), edit({ countedQty: '5' }))).toBe(0);
    expect(serialDelta(line(), edit())).toBe(0);
    expect(serialDelta(line({ serialTracked: false }), edit({ countedQty: '3' }))).toBe(0);
    expect(serialDelta(line({ systemQty: null }), edit({ countedQty: '3' }))).toBe(0);
  });

  it('adds what moved after the line was counted, also when the count is typed again', () => {
    // counted 4 of 5 (−1); one unit was sold afterwards, so submit posts 0
    const moved = line({ countedQty: '4', postingDelta: '0' });
    expect(serialDelta(moved, edit({ countedQty: '4' }))).toBe(0);
    expect(serialDelta(moved, edit({ countedQty: '3' }))).toBe(-1);
  });

  it('refuses what the server refuses', () => {
    expect(serialProblem(line(), edit({ countedQty: '3' }))).toBe('missing');
    expect(serialProblem(line(), edit({ countedQty: '3', missing: ['A', 'B'] }))).toBeNull();
    expect(serialProblem(line(), edit({ countedQty: '3', missing: ['A', 'B', 'C'] }))).toBe('missing');
    expect(serialProblem(line(), edit({ countedQty: '7' }))).toBeNull();
    expect(serialProblem(line(), edit({ countedQty: '7', found: 'X' }))).toBe('found');
    expect(serialProblem(line(), edit({ countedQty: '7', found: 'X\nY' }))).toBeNull();
    expect(serialProblem(line(), edit({ countedQty: '4.5' }))).toBe('whole');
  });

  it('reads one serial per line and drops repeats', () => {
    expect(parseSerials(' A1 \nA2, A1;\n\nA3')).toEqual(['A1', 'A2', 'A3']);
  });

  it('saves the side that applies and clears the other', () => {
    expect(serialsToSave(line(), edit({ countedQty: '4', missing: ['A'], found: 'Z' }))).toEqual({ missingSerials: ['A'], foundSerials: [] });
    expect(serialsToSave(line(), edit({ countedQty: '5', missing: ['A'] }))).toEqual({ missingSerials: [], foundSerials: [] });
    expect(serialsToSave(line({ serialTracked: false }), edit({ countedQty: '4' }))).toEqual({});
  });

  it('knows unsaved typing from a saved sheet', () => {
    const saved = line({ countedQty: '4.000000', reason: 'lost', missingSerials: ['A'] });
    expect(hasUnsavedCounts([saved], { l1: edit({ countedQty: '4', reason: 'lost', missing: ['A'] }) })).toBe(false);
    expect(hasUnsavedCounts([saved], { l1: edit({ countedQty: '3', reason: 'lost', missing: ['A'] }) })).toBe(true);
    expect(hasUnsavedCounts([line()], { l1: edit({ countedQty: '0' }) })).toBe(true);
    expect(hasUnsavedCounts([line()], {})).toBe(false);
  });
});
