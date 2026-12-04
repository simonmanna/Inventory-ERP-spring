/**
 * Where a delivery's goods leave from: ranks the organisation's yards / warehouses by the stock they hold of the
 * order's products, so the person planning a delivery sees at a glance which location can serve it.
 *
 * Stock comes from the order's ATP ({@code GET /sales/orders/:id/atp}): per order line, per location, the quantity
 * available (on hand − other documents' reservations) in the line's own unit. Lines that do not track stock (services,
 * non-stock products) have no ATP entry and never make a location "short".
 */

/** A stock location as the picker needs it. */
export interface SourceLocation { id: string; name: string; code?: string | null; type?: string | null; isActive?: boolean }

/** ATP of one order line: available per location, in the line unit. */
export interface LineStock { lineId?: string; locations: Array<{ locationId: string; name: string; available: number | string }> }

export type Coverage = 'all' | 'some' | 'none' | 'untracked';

export interface SourceOption {
  id: string; name: string; code: string | null; type: string | null;
  /** Available in the line unit, per order line; a line missing here does not track stock. */
  stock: Record<string, number>;
  coverage: Coverage;
  /** Tracked lines (with a quantity to deliver) this location cannot fully serve. */
  short: string[];
  /** Tracked lines (with a quantity to deliver). */
  tracked: number;
  preferred: boolean;
}

/** Location types that never hold sellable stock (consistent with the ATP query). */
export const NON_STOCK_TYPES = new Set(['virtual', 'transit', 'production']);

const num = (v: unknown) => {
  const x = Number(v ?? 0);
  return Number.isFinite(x) ? x : 0;
};

/** Stock of every order line at {@code locationId}, in the line unit; lines that do not track stock are left out. */
export function stockAt(atp: LineStock[] | undefined, locationId: string): Record<string, number> {
  const out: Record<string, number> = {};
  for (const l of atp ?? []) {
    if (!l.lineId) continue;
    const hit = l.locations.find((x) => x.locationId === locationId);
    out[l.lineId] = hit ? Math.max(0, num(hit.available)) : 0;
  }
  return out;
}

/** How far a location's stock covers the quantities wanted ({@code need}: per line, in the line unit). */
export function coverage(stock: Record<string, number>, need: Record<string, number>): { coverage: Coverage; short: string[]; tracked: number } {
  const short: string[] = [];
  let tracked = 0;
  let any = false;
  for (const [lineId, q] of Object.entries(need)) {
    if (!(q > 0) || !(lineId in stock)) continue;
    tracked += 1;
    if (stock[lineId] + 1e-9 < q) short.push(lineId);
    if (stock[lineId] > 0) any = true;
  }
  if (!tracked) return { coverage: 'untracked', short, tracked };
  if (!short.length) return { coverage: 'all', short, tracked };
  return { coverage: any ? 'some' : 'none', short, tracked };
}

const RANK: Record<Coverage, number> = { all: 0, untracked: 1, some: 2, none: 3 };

/**
 * The locations a delivery can leave from, best first: those holding everything still to deliver, then partly, then
 * none; the order's own location first within a group, then the one with most stock, then by name. Inactive and
 * non-stock locations are left out unless already chosen ({@code keep}). Locations that only appear in the ATP (the
 * user cannot list locations) are included too.
 */
export function rankSources(
  locations: SourceLocation[], atp: LineStock[] | undefined, need: Record<string, number>,
  preferredId: string | null | undefined, keep: Array<string | null | undefined> = [],
): SourceOption[] {
  const byId = new Map<string, SourceLocation>();
  for (const l of locations) {
    const kept = keep.includes(l.id);
    if (!kept && (l.isActive === false || NON_STOCK_TYPES.has(String(l.type ?? '')))) continue;
    byId.set(l.id, l);
  }
  for (const line of atp ?? []) {
    for (const x of line.locations) if (!byId.has(x.locationId)) byId.set(x.locationId, { id: x.locationId, name: x.name });
  }
  const total = (s: Record<string, number>) => Object.values(s).reduce((a, v) => a + v, 0);
  const options = [...byId.values()].map((l): SourceOption => {
    const stock = stockAt(atp, l.id);
    const c = coverage(stock, need);
    return { id: l.id, name: l.name, code: l.code ?? null, type: l.type ?? null, stock, ...c, preferred: !!preferredId && l.id === preferredId };
  });
  return options.sort((a, b) => RANK[a.coverage] - RANK[b.coverage]
    || Number(b.preferred) - Number(a.preferred)
    || total(b.stock) - total(a.stock)
    || a.name.localeCompare(b.name));
}

/**
 * The location to start a new delivery from when none is chosen yet: the order's own location if it holds everything,
 * else the first that does, else the order's location, else the only location there is. {@code null}: let the user choose.
 */
export function suggestSource(options: SourceOption[], preferredId: string | null | undefined): string | null {
  const preferred = options.find((o) => o.id === preferredId);
  if (preferred && (preferred.coverage === 'all' || preferred.coverage === 'untracked')) return preferred.id;
  const full = options.find((o) => o.coverage === 'all');
  if (full) return full.id;
  if (preferred) return preferred.id;
  return options.length === 1 ? options[0].id : null;
}

/** The quantity of a line that the location can serve: what is wanted, capped by its stock (untracked: all of it). */
export function servable(want: number, stock: Record<string, number>, lineId: string): number {
  if (!(lineId in stock)) return Math.max(0, want);
  return Math.max(0, Math.min(want, stock[lineId]));
}
