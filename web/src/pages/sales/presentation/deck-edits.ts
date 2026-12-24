import type { ReportParams } from '@/features/sales/report-center-api';
import type { ReportSlide, SlideEdit } from './report';

/**
 * What the presenter changed on the generated slides. A change on a slide that shows figures belongs to the figures it was made on:
 * under another period or filter the slide shows the new figures again and the change waits until its deck is opened again, so
 * last week's text never stands next to this week's numbers. Commentary slides, logos and what is left out stay whatever the period.
 */
type Edits = Record<string, SlideEdit>;
/** The deck a change was made on: its period and filters, and the name the page gives it. */
export interface DeckOf { key: string; label: string; params: ReportParams }
export interface DeckEdits { always: Edits; decks: Array<DeckOf & { edits: Edits }> }

export const NO_EDITS: DeckEdits = { always: {}, decks: [] };
/** Changes stored before decks were told apart; nobody knows what period they were made for. */
export const EARLIER = 'earlier';
const KEPT = 20;

/** Slides without a figure on them. */
const COMMENTARY = ['digital', 'results', 'objectives', 'plan'];
const ALWAYS: Array<keyof SlideEdit> = ['on', 'label'];
/** Dated by the day or the period of the deck. */
const DATED = ['reportDate'];

export const deckKey = (params: ReportParams) => Object.keys(params).sort().map((k) => `${k}=${params[k].split(',').sort().join(',')}`).join('&');

const isEmpty = (e: SlideEdit | undefined) => !e || Object.keys(e).length === 0;

function merged(a: SlideEdit | undefined, b: SlideEdit | undefined): SlideEdit {
  const out: SlideEdit = { ...a, ...b };
  if (a?.meta || b?.meta) out.meta = { ...a?.meta, ...b?.meta };
  return out;
}

/** A change split into what stays and what belongs to the figures shown now. */
export function split(slide: Pick<ReportSlide, 'id' | 'meta'>, patch: SlideEdit): { always: SlideEdit; here: SlideEdit } {
  const always: SlideEdit = {};
  const here: SlideEdit = {};
  const free = COMMENTARY.includes(slide.id);
  for (const [k, v] of Object.entries(patch) as Array<[keyof SlideEdit, never]>) {
    if (k === 'meta') {
      for (const [m, value] of Object.entries(patch.meta ?? {})) {
        if (value === slide.meta?.[m]) continue;
        const to = DATED.includes(m) ? here : always;
        to.meta = { ...to.meta, [m]: value };
      }
    } else {
      (free || ALWAYS.includes(k) || (k === 'images' && slide.id !== 'visits') ? always : here)[k] = v;
    }
  }
  return { always, here };
}

/** The changes a deck is drawn with: its own on top of the ones that stay. */
export function editsFor(all: DeckEdits, key: string): Edits {
  const own = all.decks.find((d) => d.key === key)?.edits ?? {};
  return Object.fromEntries([...new Set([...Object.keys(all.always), ...Object.keys(own)])].map((id) => [id, merged(all.always[id], own[id])]));
}

const put = (edits: Edits, id: string, e: SlideEdit): Edits => (isEmpty(e) ? edits : { ...edits, [id]: merged(edits[id], e) });

function withDeck(all: DeckEdits, deck: DeckOf, change: (e: Edits) => Edits): DeckEdits {
  const own = all.decks.find((d) => d.key === deck.key);
  const edits = change(own?.edits ?? {});
  const rest = all.decks.filter((d) => d.key !== deck.key);
  return { ...all, decks: Object.keys(edits).length === 0 ? rest : [{ ...deck, edits }, ...rest].slice(0, KEPT) };
}

export function changed(all: DeckEdits, deck: DeckOf, slide: ReportSlide, patch: SlideEdit): DeckEdits {
  const { always, here } = split(slide, patch);
  return withDeck({ ...all, always: put(all.always, slide.id, always) }, deck, (e) => put(e, slide.id, here));
}

const without = (edits: Edits, id: string): Edits => Object.fromEntries(Object.entries(edits).filter(([k]) => k !== id));

/** One slide as it was generated; whether it is in the deck stays. */
export function restored(all: DeckEdits, deck: DeckOf, id: string): DeckEdits {
  const on = all.always[id]?.on;
  return withDeck({ ...all, always: { ...without(all.always, id), ...(on === undefined ? {} : { [id]: { on } }) } }, deck, (e) => without(e, id));
}

/** Every slide of this deck as it was generated; the changes of other periods stay with them. */
export const cleanDeck = (all: DeckEdits, key: string): DeckEdits => ({ always: {}, decks: all.decks.filter((d) => d.key !== key) });

/** The figures' changes of another period, brought to this deck on request; the deck they were made on keeps them. */
export function copied(all: DeckEdits, from: string, deck: DeckOf): DeckEdits {
  const source = all.decks.find((d) => d.key === from);
  return source ? withDeck(all, deck, (e) => ({ ...source.edits, ...e })) : all;
}
export const dropped = (all: DeckEdits, key: string): DeckEdits => ({ ...all, decks: all.decks.filter((d) => d.key !== key) });

/** Whether a slide's text or figures were changed, as opposed to only leaving it in or out. */
export const isEdited = (e: SlideEdit | undefined) => !!e && Object.keys(e).some((k) => k !== 'on');

/** Changes stored by the earlier page, which had one set for every period. */
export function fromEarlier(old: Edits): DeckEdits {
  let all = NO_EDITS;
  for (const [id, e] of Object.entries(old)) all = changed(all, { key: EARLIER, label: '', params: {} }, { id, meta: {} } as ReportSlide, e);
  return all;
}
