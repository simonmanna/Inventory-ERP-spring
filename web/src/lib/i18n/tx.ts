/**
 * Phrase translation — natural-language keys.
 *
 * `tx('Open Shift')` looks the English source string up in the active
 * locale's phrase map and falls back to the English string itself when no
 * translation exists. A missing phrase therefore degrades to today's UI
 * instead of showing a key, which is what makes a partially translated build
 * safe to ship.
 *
 * It is a plain function, not a hook, so it also works in toasts, helpers and
 * non-component modules. Re-render on language change is handled by remounting
 * the app tree (see `useAppLanguage` + the `key` on <App/>'s root).
 */
import i18n from './i18n';

type PhraseMap = Record<string, string>;

/**
 * The phrase maps weigh about 5 MB together, so a language is fetched only when it is used: English needs none of
 * them. `main.tsx` waits for the active language before it loads the app, because labels declared at module level
 * call `tx()` while the module is evaluated.
 */
const LOADERS: Record<string, () => Promise<{ default: unknown }>> = {
  ti: () => import('./phrases/ti.json'),
  lg: () => import('./phrases/lg.json'),
  sw: () => import('./phrases/sw.json'),
  am: () => import('./phrases/am.json'),
  ar: () => import('./phrases/ar.json'),
};
const MAPS: Record<string, PhraseMap> = {};

/** Load the phrases of a language (once). Never rejects: without them the screens stay in English. */
export async function loadPhrases(lang: string): Promise<void> {
  const load = LOADERS[lang];
  if (!load || MAPS[lang]) return;
  try {
    MAPS[lang] = (await load()).default as PhraseMap;
  } catch (e) {
    console.warn(`[i18n] could not load the ${lang} phrases`, e);
  }
}

export const currentLang = (): string =>
  (i18n.resolvedLanguage ?? i18n.language ?? 'en').slice(0, 2);

/** Interpolate `{{name}}` placeholders. */
const interpolate = (s: string, vars?: Record<string, unknown>): string =>
  vars ? s.replace(/\{\{(\w+)\}\}/g, (_, k) => String(vars[k] ?? `{{${k}}}`)) : s;

export function tx(phrase: string, vars?: Record<string, unknown>): string {
  const map = MAPS[currentLang()];
  const hit = map?.[phrase];
  // An empty value means "not translated yet" — fall back to the source text.
  return interpolate(hit && hit.trim() ? hit : phrase, vars);
}

/** Phrases present in the English source but missing from a locale map. */
export function missingPhrases(lang: string, phrases: string[]): string[] {
  const map = MAPS[lang];
  if (!map) return [];
  return phrases.filter((p) => !(p in map));
}
