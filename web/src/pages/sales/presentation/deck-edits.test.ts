import { describe, expect, it } from 'vitest';
import { changed, cleanDeck, copied, deckKey, dropped, EARLIER, editsFor, fromEarlier, isEdited, NO_EDITS, restored, split, type DeckOf } from './deck-edits';
import type { ReportSlide } from './report';

const slide = (id: string, meta?: Record<string, string>) => ({ id, meta }) as ReportSlide;
const deck = (from: string): DeckOf => ({ key: deckKey({ from, to: from }), label: from, params: { from, to: from } });
const [week1, week2] = [deck('2026-12-07'), deck('2026-12-14')];

describe('changes to the slides', () => {
  it('on a slide with figures belong to the period they were made for', () => {
    const all = changed(NO_EDITS, week1, slide('exec'), { text: 'Revenue rose 20%' });
    expect(editsFor(all, week1.key).exec.text).toBe('Revenue rose 20%');
    expect(editsFor(all, week2.key)).toEqual({});
  });

  it('on a commentary slide stay whatever the period', () => {
    const all = changed(NO_EDITS, week1, slide('plan'), { title: 'Our plan', text: 'Call every customer' });
    expect(editsFor(all, week2.key).plan).toEqual({ title: 'Our plan', text: 'Call every customer' });
  });

  it('keep a slide out of the deck in every period', () => {
    const all = changed(changed(NO_EDITS, week1, slide('risks'), { on: false }), week2, slide('exec'), { text: 'x' });
    expect(editsFor(all, 'any').risks).toEqual({ on: false });
    expect(isEdited(editsFor(all, 'any').risks)).toBe(false);
    expect(isEdited(editsFor(all, week2.key).exec)).toBe(true);
  });

  it('keep the logo and names, but not the date of the report', () => {
    const s = slide('summary', { submittedBy: 'Asha', role: 'Sales', reportDate: '22-DEC-2026' });
    expect(split(s, { meta: { submittedBy: 'Daniel', role: 'Sales', reportDate: '21-DEC-2026' } })).toEqual({ always: { meta: { submittedBy: 'Daniel' } }, here: { meta: { reportDate: '21-DEC-2026' } } });
    expect(split(slide('cover'), { images: ['a', 'b'] })).toEqual({ always: { images: ['a', 'b'] }, here: {} });
    expect(split(slide('visits'), { images: ['a', 'b'] })).toEqual({ always: {}, here: { images: ['a', 'b'] } });
  });

  it('are put on top of each other, field by field', () => {
    let all = changed(NO_EDITS, week1, slide('summary', { role: 'Sales' }), { meta: { role: 'Head of sales' } });
    all = changed(all, week1, slide('summary', { reportDate: 'today' }), { meta: { reportDate: 'yesterday' } });
    expect(editsFor(all, week1.key).summary.meta).toEqual({ role: 'Head of sales', reportDate: 'yesterday' });
    expect(editsFor(all, week2.key).summary.meta).toEqual({ role: 'Head of sales' });
  });

  it('can be undone for one slide, which stays in or out as it was', () => {
    let all = changed(NO_EDITS, week1, slide('exec'), { text: 'a', on: false });
    all = changed(all, week2, slide('exec'), { text: 'b' });
    all = restored(all, week1, 'exec');
    expect(editsFor(all, week1.key).exec).toEqual({ on: false });
    expect(editsFor(all, week2.key).exec.text).toBe('b');
  });

  it('can be undone for this deck without losing the others', () => {
    let all = changed(NO_EDITS, week1, slide('exec'), { text: 'a' });
    all = cleanDeck(changed(all, week2, slide('exec'), { text: 'b' }), week2.key);
    expect(editsFor(all, week2.key)).toEqual({});
    expect(editsFor(all, week1.key).exec.text).toBe('a');
  });

  it('are copied to another deck only when asked, and do not replace what is there', () => {
    let all = changed(NO_EDITS, week1, slide('exec'), { text: 'a' });
    all = changed(all, week1, slide('trend'), { text: 'c' });
    all = copied(changed(all, week2, slide('exec'), { text: 'b' }), week1.key, week2);
    expect(editsFor(all, week2.key)).toEqual({ exec: { text: 'b' }, trend: { text: 'c' } });
    expect(editsFor(all, week1.key)).toEqual({ exec: { text: 'a' }, trend: { text: 'c' } });
    expect(copied(all, 'unknown', week2)).toBe(all);
    expect(dropped(dropped(all, week2.key), week1.key).decks).toEqual([]);
  });

  it('are kept for the twenty decks last worked on', () => {
    let all = NO_EDITS;
    for (let i = 1; i <= 25; i++) all = changed(all, deck(`2026-01-${String(i).padStart(2, '0')}`), slide('exec'), { text: String(i) });
    expect(all.decks).toHaveLength(20);
    expect(all.decks[0].label).toBe('2026-01-25');
  });

  it('made before decks were told apart wait for the user, except those that always stay', () => {
    const all = fromEarlier({ exec: { text: 'old figures', on: false }, plan: { text: 'plan' }, cover: { meta: { logoText: 'MENA' } } });
    expect(all.always).toEqual({ exec: { on: false }, plan: { text: 'plan' }, cover: { meta: { logoText: 'MENA' } } });
    expect(all.decks).toEqual([{ key: EARLIER, label: '', params: {}, edits: { exec: { text: 'old figures' } } }]);
  });

  it('belong to the period and the filters, in whatever order they were chosen', () => {
    expect(deckKey({ to: 'b', from: 'a', branchId: 'x' })).toBe(deckKey({ branchId: 'x', from: 'a', to: 'b' }));
    expect(deckKey({ branchId: 'x,y' })).toBe(deckKey({ branchId: 'y,x' }));
    expect(deckKey({ from: 'a', to: 'b' })).not.toBe(deckKey({ from: 'a', to: 'b', branchId: 'x' }));
  });
});
