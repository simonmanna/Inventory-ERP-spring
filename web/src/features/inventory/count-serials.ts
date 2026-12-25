/** Serial numbers on a stock count: what a serial-tracked difference must name (pure, unit tested). */

export interface CountEdit { countedQty: string; reason: string; missing: string[]; found: string }

export interface SerialCountLine {
  id: string;
  serialTracked?: boolean;
  systemQty: string | number | null;
  countedQty: string | number | null;
  postingDelta?: string | number | null;
  reason?: string | null;
  missingSerials?: string[] | null;
  foundSerials?: string[] | null;
}

/** What the sheet shows for a saved line. */
export function editOf(line: SerialCountLine): CountEdit {
  return {
    countedQty: blank(line.countedQty) ? '' : String(line.countedQty), reason: line.reason ?? '',
    missing: line.missingSerials ?? [], found: (line.foundSerials ?? []).join('\n'),
  };
}

const blank = (v: string | number | null | undefined) => v === null || v === undefined || String(v).trim() === '';

/**
 * Units submit will post for a serial-tracked line: typed count − system, plus what moved after the line was counted
 * (the server reports that as `postingDelta` of the saved count). 0 = nothing to name, also while a blind count hides
 * the system quantity.
 */
export function serialDelta(line: SerialCountLine, edit: CountEdit): number {
  if (!line.serialTracked || blank(edit.countedQty) || line.systemQty === null) return 0;
  const typed = Number(edit.countedQty) - Number(line.systemQty);
  const moved = blank(line.postingDelta) || blank(line.countedQty)
    ? 0 : Number(line.postingDelta) - (Number(line.countedQty) - Number(line.systemQty));
  const delta = typed + moved;
  return Number.isFinite(delta) ? Number(delta.toFixed(6)) : 0;
}

/** Serial numbers typed or scanned one per line (commas and semicolons also separate them), without repeats. */
export function parseSerials(text: string): string[] {
  return [...new Set(text.split(/[\n,;]+/).map((t) => t.trim()).filter(Boolean))];
}

/**
 * Why a line cannot be submitted yet, as the server would refuse it: a loss names exactly its missing units; a gain
 * names none of its units or all of them.
 */
export function serialProblem(line: SerialCountLine, edit: CountEdit): 'whole' | 'missing' | 'found' | null {
  const delta = serialDelta(line, edit);
  if (delta === 0) return null;
  if (!Number.isInteger(delta)) return 'whole';
  if (delta < 0) return edit.missing.length === -delta ? null : 'missing';
  const found = parseSerials(edit.found).length;
  return found === 0 || found === delta ? null : 'found';
}

/** The serial fields of a draft save: only for serial-tracked lines, and emptied when the difference is gone. */
export function serialsToSave(line: SerialCountLine, edit: CountEdit): { missingSerials?: string[]; foundSerials?: string[] } {
  if (!line.serialTracked || line.systemQty === null) return {};
  const delta = serialDelta(line, edit);
  return { missingSerials: delta < 0 ? edit.missing : [], foundSerials: delta > 0 ? parseSerials(edit.found) : [] };
}

/** Whether anything typed on the sheet is not saved yet. */
export function hasUnsavedCounts(lines: SerialCountLine[], edits: Record<string, CountEdit>): boolean {
  const same = (a: string[], b: string[]) => a.length === b.length && a.every((x) => b.includes(x));
  return lines.some((ln) => {
    const ed = edits[ln.id];
    if (!ed) return false;
    const qty = blank(ed.countedQty) ? null : Number(ed.countedQty);
    const saved = blank(ln.countedQty) ? null : Number(ln.countedQty);
    return qty !== saved || ed.reason.trim() !== (ln.reason ?? '').trim()
      || !same(ed.missing, ln.missingSerials ?? []) || !same(parseSerials(ed.found), ln.foundSerials ?? []);
  });
}
