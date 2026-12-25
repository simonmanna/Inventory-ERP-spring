/**
 * The direction of the page for Radix, which writes left to right on everything inside its components unless it is told
 * otherwise. It is set before the first render, and changing the language loads the page again.
 */
export const pageDirection = (): 'ltr' | 'rtl' => (document.documentElement.dir === 'rtl' ? 'rtl' : 'ltr');
