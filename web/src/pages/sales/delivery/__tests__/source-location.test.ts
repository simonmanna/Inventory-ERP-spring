import { describe, expect, it } from 'vitest';
import { coverage, rankSources, servable, stockAt, suggestSource } from '../source-location';
import { distinct, fillTransport, knownVehicles, lastTransport, plateKey } from '../transport-memory';

const LOCS = [
  { id: 'yard', name: 'Main Yard', code: 'YRD', type: 'warehouse', isActive: true },
  { id: 'store', name: 'Town Store', code: 'STR', type: 'store', isActive: true },
  { id: 'empty', name: 'Annex', code: 'ANX', type: 'warehouse', isActive: true },
  { id: 'virt', name: 'Scrap', code: 'SCR', type: 'virtual', isActive: true },
  { id: 'old', name: 'Old yard', code: 'OLD', type: 'warehouse', isActive: false },
];
// Two stock lines (L1, L2); L3 is a service (no ATP entry).
const ATP = [
  { lineId: 'L1', locations: [{ locationId: 'yard', name: 'Main Yard', available: 100 }, { locationId: 'store', name: 'Town Store', available: 10 }] },
  { lineId: 'L2', locations: [{ locationId: 'yard', name: 'Main Yard', available: '5' }, { locationId: 'store', name: 'Town Store', available: 50 }] },
];

describe('source location', () => {
  it('reads stock per line at a location; a tracked line with no row there has 0', () => {
    expect(stockAt(ATP, 'store')).toEqual({ L1: 10, L2: 50 });
    expect(stockAt(ATP, 'empty')).toEqual({ L1: 0, L2: 0 });
    expect(stockAt(undefined, 'yard')).toEqual({});
  });

  it('classifies coverage and ignores lines that do not track stock or carry nothing', () => {
    expect(coverage({ L1: 100, L2: 5 }, { L1: 20, L2: 5, L3: 1 })).toEqual({ coverage: 'all', short: [], tracked: 2 });
    expect(coverage({ L1: 100, L2: 5 }, { L1: 20, L2: 6 })).toMatchObject({ coverage: 'some', short: ['L2'] });
    expect(coverage({ L1: 0, L2: 0 }, { L1: 1, L2: 0 })).toMatchObject({ coverage: 'none', short: ['L1'], tracked: 1 });
    expect(coverage({}, { L3: 4 })).toMatchObject({ coverage: 'untracked', tracked: 0 });
  });

  it('ranks locations holding everything first and leaves out inactive and virtual ones', () => {
    const r = rankSources(LOCS, ATP, { L1: 20, L2: 5 }, 'store');
    expect(r.map((o) => o.id)).toEqual(['yard', 'store', 'empty']);
    expect(r[0].coverage).toBe('all');
    expect(r[1]).toMatchObject({ coverage: 'some', preferred: true, short: ['L1'] });
    expect(r[2].coverage).toBe('none');
  });

  it('keeps an already chosen inactive location and adds ATP-only locations', () => {
    const atp = [...ATP, { lineId: 'L4', locations: [{ locationId: 'hidden', name: 'Hidden depot', available: 3 }] }];
    const ids = rankSources(LOCS, atp, { L1: 1 }, null, ['old']).map((o) => o.id);
    expect(ids).toContain('old');
    expect(ids).toContain('hidden');
    expect(ids).not.toContain('virt');
  });

  it('suggests the order location when it holds everything, else the first that does, else the order location', () => {
    const need = { L1: 20, L2: 5 };
    expect(suggestSource(rankSources(LOCS, ATP, need, 'yard'), 'yard')).toBe('yard');
    expect(suggestSource(rankSources(LOCS, ATP, need, 'store'), 'store')).toBe('yard');
    expect(suggestSource(rankSources(LOCS, ATP, { L1: 500 }, 'store'), 'store')).toBe('store');
    expect(suggestSource(rankSources(LOCS, ATP, { L1: 500 }, null), null)).toBeNull();
    expect(suggestSource(rankSources([LOCS[0]], [], { L3: 1 }, null), null)).toBe('yard');
  });

  it('caps a quantity by the stock there; untracked lines are not capped', () => {
    expect(servable(20, { L1: 10 }, 'L1')).toBe(10);
    expect(servable(5, { L1: 10 }, 'L1')).toBe(5);
    expect(servable(7, { L1: 10 }, 'L3')).toBe(7);
  });
});

describe('transport memory', () => {
  const rows = [
    { vehiclePlate: 'UBH 123D', driverName: 'Old Driver', driverPhone: '0700', vehicleType: 'Tipper', transportCompany: null, createdAt: '2026-11-01T08:00:00Z', stage: 'delivered' },
    { vehiclePlate: 'ubh-123d', driverName: 'New Driver', driverPhone: '0711', vehicleType: 'Tipper', transportCompany: 'Haulers', createdAt: '2026-12-01T08:00:00Z', stage: 'delivered' },
    { vehiclePlate: 'UAX 900A', driverName: 'Cancelled', createdAt: '2026-12-03T08:00:00Z', stage: 'cancelled' },
    { vehiclePlate: '', driverName: 'Walker', createdAt: '2026-12-02T08:00:00Z', stage: 'scheduled' },
  ];

  it('normalises registrations', () => {
    expect(plateKey(' ubh-123 d ')).toBe('UBH123D');
  });

  it('keeps one entry per vehicle with the newest details and skips cancelled trips', () => {
    const v = knownVehicles(rows);
    expect(v).toHaveLength(1);
    expect(v[0]).toMatchObject({ vehiclePlate: 'ubh-123d', driverName: 'New Driver', transportCompany: 'Haulers' });
  });

  it('takes the newest non-cancelled trip naming a vehicle or driver', () => {
    expect(lastTransport(rows)).toMatchObject({ driverName: 'Walker', vehiclePlate: '' });
    expect(lastTransport([])).toBeNull();
  });

  it('fills only empty fields unless told to overwrite', () => {
    const form = { vehiclePlate: 'UBH 123D', driverName: 'Typed', driverPhone: '', vehicleType: '', transportCompany: '' };
    const from = { vehiclePlate: 'UBH 123D', driverName: 'Remembered', driverPhone: '0711', vehicleType: 'Tipper', transportCompany: '' };
    expect(fillTransport(form, from)).toEqual({ driverPhone: '0711', vehicleType: 'Tipper' });
    expect(fillTransport(form, from, true)).toEqual({ driverName: 'Remembered', driverPhone: '0711', vehicleType: 'Tipper' });
  });

  it('lists distinct suggestions case-insensitively', () => {
    const v = [{ vehiclePlate: 'A', driverName: 'Ann', driverPhone: '', vehicleType: 'Van', transportCompany: '' },
      { vehiclePlate: 'B', driverName: 'ann', driverPhone: '', vehicleType: '', transportCompany: '' }];
    expect(distinct(v, 'driverName')).toEqual(['Ann']);
    expect(distinct(v, 'vehicleType')).toEqual(['Van']);
  });
});
