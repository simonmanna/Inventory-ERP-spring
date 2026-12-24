import type { QbCheckedRow, QbDecision } from './api';
import { topName, type QbKind } from './iif';

/** What is proposed for a row; null: the user has to decide. */
export function proposal(row: QbCheckedRow): QbDecision | null {
  if (row.status === 'blocked' || row.status === 'linked') return { action: 'skip' };
  if (row.status === 'job') return { action: 'create' };
  if (row.suggestion) return { action: 'match', targetId: row.suggestion.id };
  if (row.mustMatch) return null;
  return { action: 'create', code: row.code ?? undefined, categoryKey: row.categoryKey };
}

/** Why the import cannot start yet, by row name. Rows that are done or not imported never stand in the way. */
export function openQuestions(kind: QbKind, rows: QbCheckedRow[], decisions: Record<string, QbDecision | null>): Map<string, string> {
  const out = new Map<string, string>();
  const codes = new Map<string, string>();
  for (const row of rows) {
    if (row.status !== 'new') continue;
    const d = decisions[row.name];
    if (!d) out.set(row.name, 'Choose the account it stands for, or leave it out');
    else if (d.action === 'match' && !d.targetId) out.set(row.name, 'Choose the record it stands for');
    else if (kind === 'account' && d.action === 'create' && d.code?.trim()) {
      const code = d.code.trim();
      const other = codes.get(code);
      if (other) out.set(row.name, 'Another account of the list has the same number');
      codes.set(code, row.name);
    }
  }
  return out;
}

export interface QbTally { create: number; match: number; skip: number; done: number }

/** What the import will do. A job goes where its customer goes. */
export function tally(rows: QbCheckedRow[], decisions: Record<string, QbDecision | null>): QbTally {
  const t: QbTally = { create: 0, match: 0, skip: 0, done: 0 };
  const leftOut = new Set(rows.filter((r) => r.status === 'new' && decisions[r.name]?.action === 'skip').map((r) => topName(r.name)));
  for (const row of rows) {
    if (row.status === 'linked') t.done += 1;
    else if (row.status === 'blocked') t.skip += 1;
    else if (row.status === 'job') t[leftOut.has(topName(row.name)) ? 'skip' : 'match'] += 1;
    else t[decisions[row.name]?.action ?? 'skip'] += 1;
  }
  return t;
}
