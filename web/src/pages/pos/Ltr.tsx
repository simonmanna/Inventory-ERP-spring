import type { ReactNode } from 'react';

/** A figure on a page that reads from right to left. On a table cell itself `dir` would turn its border and its side too. */
export const Ltr = ({ children }: { children: ReactNode }) => <span dir="ltr">{children}</span>;
