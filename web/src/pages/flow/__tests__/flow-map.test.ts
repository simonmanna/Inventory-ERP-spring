import { describe, expect, it } from 'vitest';
import { EDGES, SECTIONS, TILES, edgePath, visibleEdges, visibleTiles } from '../flow-map';

describe('business flow map', () => {
  it('every tile sits in a free cell of its section, and every arrow joins two tiles', () => {
    const cells = new Set<string>();
    for (const t of TILES) {
      const s = SECTIONS.find((x) => x.id === t.section)!;
      expect(t.col).toBeGreaterThanOrEqual(1);
      expect(t.col).toBeLessThanOrEqual(s.cols);
      expect(t.row).toBeLessThanOrEqual(s.rows);
      const cell = `${t.section}:${t.col}:${t.row}`;
      expect(cells.has(cell), cell).toBe(false);
      cells.add(cell);
    }
    const ids = new Set(TILES.map((t) => t.id));
    expect(ids.size).toBe(TILES.length);
    for (const e of EDGES) expect(ids.has(e.from) && ids.has(e.to), `${e.from} → ${e.to}`).toBe(true);
  });

  it('a section the user can open nothing in is left out with its arrows; greyed tiles stay in an open section', () => {
    const tiles = visibleTiles((p) => p === 'sales:quotation:read');
    expect(new Set(tiles.map((t) => t.section))).toEqual(new Set(['customers']));
    expect(tiles.some((t) => t.id === 'invoices')).toBe(true); // shown, greyed, to keep the flow readable
    const edges = visibleEdges(tiles);
    expect(edges.some((e) => e.to === 'bank-cash')).toBe(false);
    expect(edges.some((e) => e.from === 'quotations' && e.to === 'sales-orders')).toBe(true);
  });

  it('a switched-off module hides its section even with the permission', () => {
    const tiles = visibleTiles(() => true, (s) => s !== 'employees');
    expect(tiles.some((t) => t.section === 'employees')).toBe(false);
    expect(tiles.some((t) => t.section === 'vendors')).toBe(true);
  });

  it('draws arrows from edge to edge, turning at right angles', () => {
    const a = { x: 0, y: 0, w: 40, h: 40 };
    expect(edgePath(a, { x: 100, y: 0, w: 40, h: 40 }, 'h')).toBe('M46,20 H94');
    expect(edgePath(a, { x: 0, y: 100, w: 40, h: 40 }, 'v')).toBe('M20,46 V94');
    expect(edgePath(a, { x: 100, y: 100, w: 40, h: 40 }, 'vh')).toBe('M20,46 V120 H94');
    expect(edgePath(a, { x: 100, y: 100, w: 40, h: 40 }, 'hv')).toBe('M46,20 H120 V94');
    expect(edgePath(a, { x: 200, y: 100, w: 40, h: 40 }, 'hvh')).toBe('M46,20 H120 V120 H194');
    // upwards and to the left
    expect(edgePath({ x: 100, y: 100, w: 40, h: 40 }, a, 'v')).toBe('M120,94 V46');
    expect(edgePath({ x: 100, y: 0, w: 40, h: 40 }, a, 'h')).toBe('M94,20 H46');
    // a tile with its name under the icon: side arrows at the icon's middle, down arrows below the name
    const tile = { x: 0, y: 0, w: 40, h: 60, cy: 20 };
    expect(edgePath(tile, { x: 100, y: 0, w: 40, h: 60, cy: 20 }, 'h')).toBe('M46,20 H94');
    expect(edgePath(tile, { x: 0, y: 100, w: 40, h: 60, cy: 120 }, 'v')).toBe('M20,66 V94');
    expect(edgePath(tile, { x: 100, y: 100, w: 40, h: 60, cy: 120 }, 'vh')).toBe('M20,66 V120 H94');
  });
});
