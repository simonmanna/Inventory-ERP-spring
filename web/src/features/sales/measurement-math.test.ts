import { describe, expect, it } from 'vitest';
import { editRow, guessed, num, totals, warnings, type EditRow } from './measurement-math';

const row = (sideA: string, sideB: string, pieces = '1', more: Partial<EditRow> = {}): EditRow => ({
  key: `${sideA}x${sideB}x${pieces}`, sideA, sideB, pieces, piecesSource: 'stated', runSide: Number(sideB) > Number(sideA) ? null : 'a',
  label: '', originalText: null, acknowledged: false, acknowledgedAt: null, sourceRowId: null, ...more,
});
const semi = [['1.45', '0.37', '4'], ['1.50', '0.37', '2'], ['1.36', '0.37', '2'], ['1.30', '0.37', '2'], ['1.20', '0.37', '4'],
  ['1.94', '0.44', '1'], ['1.88', '0.44', '3'], ['1.90', '0.44', '1']].map(([a, b, p]) => row(a, b, p));

describe('measurement totals', () => {
  it('gives the figures of the server for a real group', () => {
    expect(totals('m', [{ key: 'g', name: 'Semi circle', rows: semi }])).toMatchObject({ rows: 8, pieces: 19, area: 11.1716, run: 28.4, unchosen: 0, toCheck: 0 });
  });
  it('works in centimetres and ignores rows not started', () => {
    expect(totals('cm', [{ key: 'g', name: 'x', rows: [row('187', '44', '5'), row('', '', '')] }])).toMatchObject({ rows: 1, area: 4.114, run: 9.35 });
  });
  it('reads a comma as the decimal point and refuses anything else', () => {
    expect(num('1,87')).toBe(1.87);
    expect(num('.9')).toBe(0.9);
    for (const bad of ['', '1.8.7', '1e3', '-2', 'x']) expect(num(bad)).toBeNull();
  });
});

describe('checks', () => {
  it('questions the landing size left in a skirting list', () => {
    const rows = [row('1.87', '0.15', '5'), row('2.20', '0.15', '4'), row('2.50', '1.70'), row('0.15', '1.93')];
    expect(warnings('m', rows)).toEqual([[], [], ['unusual_width'], []]);
    expect(totals('m', [{ key: 'g', name: 'Skirting', rows }])).toMatchObject({ unchosen: 1, toCheck: 1 });
  });
  it('questions long, narrow and repeated rows', () => {
    expect(warnings('m', [row('2', '0.44'), row('2', '0.44'), row('4', '0.44'), row('2', '0.04', '1', { label: 'edge' })]))
      .toEqual([[], ['repeated'], ['very_long'], ['very_narrow']]);
  });
});

describe('editing a row', () => {
  it('never keeps an answer given for other figures', () => {
    const chosen = row('0.15', '1.93', '1', { runSide: 'b', acknowledged: true, acknowledgedAt: 'x' });
    expect(editRow(chosen, { sideB: '1.95' })).toMatchObject({ sideA: '0.15', runSide: null, acknowledged: false, acknowledgedAt: null });
    expect(editRow(chosen, { runSide: 'a' })).toMatchObject({ runSide: 'a', acknowledged: true });
  });
  it('a typed count answers the question, an emptied one asks again', () => {
    const r = row('2.04', '0.44', '1', { piecesSource: 'inferred', originalText: '2.04 * 0.44' });
    expect(guessed(r)).toBe(true);
    expect(editRow(r, { pieces: '3' }).piecesSource).toBe('confirmed');
    expect(guessed(editRow(r, { pieces: '' }))).toBe(true);
  });
});
