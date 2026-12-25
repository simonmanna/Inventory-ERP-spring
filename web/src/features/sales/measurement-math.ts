/**
 * Live totals and checks of a measurement sheet while it is edited (ADR-S111). Mirrors MeasurementMath on the server,
 * which works everything out again on every save; these figures are never sent.
 */
export type SheetUnit = 'm' | 'cm' | 'mm';
export type RunSide = 'a' | 'b';
export type PiecesSource = 'stated' | 'inferred' | 'confirmed';
export type RowWarning = 'unusual_width' | 'very_long' | 'very_narrow' | 'repeated';

/** A row being edited; the numbers are what the user typed. */
export interface EditRow {
  key: string;
  id?: string;
  sideA: string;
  sideB: string;
  pieces: string;
  piecesSource: PiecesSource;
  /** The side billed per metre; null: the second side is longer and nobody has chosen. */
  runSide: RunSide | null;
  label: string;
  originalText: string | null;
  acknowledged: boolean;
  acknowledgedAt: string | null;
  sourceRowId: string | null;
}

export interface EditGroup { key: string; id?: string; name: string; rows: EditRow[] }

const FACTOR: Record<SheetUnit, number> = { m: 1, cm: 0.01, mm: 0.001 };
const round = (v: number) => Math.round(v * 1e6) / 1e6;

/** A typed number (a comma counts as the decimal point), or null. */
export function num(v: string): number | null {
  const s = v.trim().replace(',', '.');
  if (!/^(\d+\.?\d*|\.\d+)$/.test(s)) return null;
  return Number(s);
}

export function piecesOf(r: Pick<EditRow, 'pieces'>): number | null {
  if (!r.pieces.trim()) return 1;
  return /^\d{1,5}$/.test(r.pieces.trim()) && Number(r.pieces) > 0 ? Number(r.pieces) : null;
}

/** Both sides and the pieces are usable. */
export function complete(r: EditRow): boolean {
  return (num(r.sideA) ?? 0) > 0 && (num(r.sideB) ?? 0) > 0 && piecesOf(r) !== null;
}

export function emptyRow(r: EditRow): boolean {
  return !r.sideA.trim() && !r.sideB.trim() && !r.pieces.trim() && !r.label.trim();
}

export function rowArea(unit: SheetUnit, r: EditRow): number {
  return complete(r) ? round(piecesOf(r)! * num(r.sideA)! * FACTOR[unit] * (num(r.sideB)! * FACTOR[unit])) : 0;
}

export function rowRun(unit: SheetUnit, r: EditRow, side: RunSide | null = r.runSide): number {
  return complete(r) ? round(piecesOf(r)! * num(side === 'b' ? r.sideB : r.sideA)! * FACTOR[unit]) : 0;
}

export interface SheetTotals { rows: number; pieces: number; inferred: number; area: number; run: number; unchosen: number; toCheck: number }

export function totals(unit: SheetUnit, groups: EditGroup[]): SheetTotals {
  const t: SheetTotals = { rows: 0, pieces: 0, inferred: 0, area: 0, run: 0, unchosen: 0, toCheck: 0 };
  for (const g of groups) {
    const checks = warnings(unit, g.rows);
    g.rows.forEach((r, i) => {
      if (emptyRow(r)) return;
      t.rows += 1;
      t.pieces += piecesOf(r) ?? 0;
      if (guessed(r)) t.inferred += 1;
      t.area += rowArea(unit, r);
      t.run += rowRun(unit, r);
      if (complete(r) && !r.runSide) t.unchosen += 1;
      if (checks[i].length && !accepted(r)) t.toCheck += 1;
    });
  }
  return { ...t, area: round(t.area), run: round(t.run) };
}

/** Nobody has said how many pieces: 1 is an assumption. */
export function guessed(r: EditRow): boolean {
  return r.piecesSource === 'inferred' || !r.pieces.trim();
}

export function accepted(r: EditRow): boolean {
  return r.acknowledged || !!r.acknowledgedAt;
}

/** The checks each row of a group fails, in row order. */
export function warnings(unit: SheetUnit, rows: EditRow[]): RowWarning[][] {
  const narrow = (r: EditRow) => Math.min(num(r.sideA)!, num(r.sideB)!);
  const widths = rows.filter(complete).map(narrow).sort((a, b) => a - b);
  const half = Math.floor(widths.length / 2);
  const usual = widths.length < 3 ? null : widths.length % 2 ? widths[half] : (widths[half - 1] + widths[half]) / 2;
  const seen = new Set<string>();
  return rows.map((r) => {
    if (!complete(r)) return [];
    const w: RowWarning[] = [];
    const n = narrow(r);
    if (usual !== null && !r.label.trim() && (n > usual * 1.5 || n * 1.5 < usual)) w.push('unusual_width');
    if (Math.max(num(r.sideA)!, num(r.sideB)!) * FACTOR[unit] > 3.5) w.push('very_long');
    if (n * FACTOR[unit] < 0.05) w.push('very_narrow');
    const same = [num(r.sideA), num(r.sideB), piecesOf(r), r.label.trim().toLowerCase()].join('|');
    if (seen.has(same)) w.push('repeated');
    seen.add(same);
    return w;
  });
}

/** A row after an edit: what was accepted or chosen for the old figures does not hold for the new ones. */
export function editRow(r: EditRow, p: Partial<EditRow>): EditRow {
  const next = { ...r, ...p };
  const sizes = 'sideA' in p || 'sideB' in p;
  if (sizes || 'pieces' in p || 'label' in p) { next.acknowledged = false; next.acknowledgedAt = null; }
  if (sizes) next.runSide = (num(next.sideB) ?? 0) > (num(next.sideA) ?? 0) ? null : 'a';
  // A count typed by hand answers the question; on a row from a message it is a confirmation, not what was written.
  if ('pieces' in p) next.piecesSource = !next.pieces.trim() ? 'inferred' : next.originalText ? 'confirmed' : 'stated';
  return next;
}
