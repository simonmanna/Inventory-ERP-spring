/**
 * ADR-S110 — reads the list files of QuickBooks Desktop (IIF: File → Utilities → Export → Lists to IIF Files) in the
 * browser, into the rows that `POST /quickbooks/lists/check` and `/runs/:id/rows` take. The server checks every row.
 *
 * An IIF file is a table of tabs. A line starting with "!" names the columns of the lines with the same first word:
 *   !ACCNT  NAME  ACCNTTYPE  …
 *   ACCNT   Sales INC        …
 */

export type QbKind = 'account' | 'customer' | 'vendor' | 'item';
export const QB_KINDS: QbKind[] = ['account', 'customer', 'vendor', 'item'];

export interface QbRow {
  name: string;
  type?: string;
  number?: string;
  description?: string;
  email?: string;
  phone?: string;
  altPhone?: string;
  contact?: string;
  address?: string[];
  price?: string;
  cost?: string;
  reorderPoint?: string;
  inactive?: boolean;
}

export type QbLists = Record<QbKind, QbRow[]>;

export interface ParsedIif {
  lists: QbLists;
  /** Lists of the file that are not imported, by their QuickBooks word (CLASS, EMP, TERMS …). */
  other: Record<string, number>;
  /** The file holds transactions; those are not read here. */
  transactions: number;
  /** False: nothing in it looks like an IIF file. */
  recognised: boolean;
}

export const emptyLists = (): QbLists => ({ account: [], customer: [], vendor: [], item: [] });

const KIND: Record<string, QbKind> = { ACCNT: 'account', CUST: 'customer', VEND: 'vendor', INVITEM: 'item' };
const TRANSACTION = new Set(['TRNS', 'SPL', 'ENDTRNS', 'TIMEACT']);
/** Lines that belong to the file or to the line above them, not lists of their own. */
const INTERNAL = new Set(['HDR', 'ENDGRP', 'TIMERHDR']);

/** QuickBooks writes the character set of Windows; a file saved again by another program may be UTF-8. */
export function decodeIif(bytes: ArrayBuffer): string {
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    return new TextDecoder('windows-1252').decode(bytes);
  }
}

/** One line; a cell with a tab or a quote in it stands in quotes. */
function cells(line: string): string[] {
  return line.split('\t').map((c) => {
    const t = c.trim();
    return t.length > 1 && t.startsWith('"') && t.endsWith('"') ? t.slice(1, -1).replace(/""/g, '"').trim() : t;
  });
}

function toRow(kind: QbKind, get: (column: string) => string): QbRow {
  const row: QbRow = { name: get('NAME') };
  const put = (key: Exclude<keyof QbRow, 'name' | 'address' | 'inactive'>, value: string) => { if (value) row[key] = value; };
  if (get('HIDDEN').toUpperCase() === 'Y') row.inactive = true;
  if (kind === 'account') {
    put('type', get('ACCNTTYPE'));
    put('number', get('ACCNUM'));
    put('description', get('DESC'));
  } else if (kind === 'item') {
    put('type', get('INVITEMTYPE'));
    put('description', get('DESC') || get('PURCHASEDESC'));
    put('price', get('PRICE'));
    put('cost', get('COST'));
    put('reorderPoint', get('REORDERPOINT'));
  } else {
    put('email', get('EMAIL'));
    put('phone', get('PHONE1'));
    put('altPhone', get('PHONE2'));
    put('contact', get('CONT1'));
    const lines = [1, 2, 3, 4, 5].map((n) => get(`${kind === 'customer' ? 'BADDR' : 'ADDR'}${n}`)).filter(Boolean);
    if (lines.length) row.address = lines;
  }
  return row;
}

export function parseIif(text: string): ParsedIif {
  const out: ParsedIif = { lists: emptyLists(), other: {}, transactions: 0, recognised: false };
  const headers: Record<string, Record<string, number>> = {};
  for (const line of text.replace(/^\uFEFF/, '').split(/\r\n|\n|\r/)) {
    if (!line.trim()) continue;
    const c = cells(line);
    const word = c[0].toUpperCase();
    if (word.startsWith('!')) {
      out.recognised = true;
      const columns: Record<string, number> = {};
      // some columns appear twice (QNTY): the first one counts
      c.forEach((name, i) => { if (i > 0 && name && !(name.toUpperCase() in columns)) columns[name.toUpperCase()] = i; });
      headers[word.slice(1)] = columns;
      continue;
    }
    const columns = headers[word];
    if (!columns) continue;
    const kind = KIND[word];
    if (kind) {
      const row = toRow(kind, (column) => c[columns[column]] ?? '');
      if (row.name) out.lists[kind].push(row);
    } else if (TRANSACTION.has(word)) {
      if (word === 'TRNS') out.transactions += 1;
    } else if (!INTERNAL.has(word)) {
      out.other[word] = (out.other[word] ?? 0) + 1;
    }
  }
  return out;
}

const key = (name: string) => name.trim().toLowerCase();

/**
 * Several files in one: a name counts once per list (the last file wins, so a newer export can be added), and a parent
 * comes before its children, because a job needs its customer.
 */
export function mergeLists(all: QbLists[]): QbLists {
  const out = emptyLists();
  for (const kind of QB_KINDS) {
    const byName = new Map<string, QbRow>();
    for (const lists of all) for (const row of lists[kind]) byName.set(key(row.name), row);
    out[kind] = [...byName.values()].sort((a, b) => a.name.split(':').length - b.name.split(':').length);
  }
  return out;
}

/** The customer of a job: "Kato:Roof" belongs to "Kato". */
export const topName = (name: string) => key(name.split(':')[0]);
