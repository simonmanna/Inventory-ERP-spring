import { describe, expect, it } from 'vitest';
import {
  DEFAULT_SCANNER_SETTINGS, SerialLineSplitter, loadScannerSettings, saveScannerSettings, webSerialSupported,
} from '../hw-scanner';

const bytes = (s: string) => new TextEncoder().encode(s);

describe('serial scanner bytes → codes', () => {
  it('splits on CR, LF, CR+LF, Tab and ETX', () => {
    const s = new SerialLineSplitter();
    expect(s.push(bytes('6001234567890\r\n'))).toEqual(['6001234567890']);
    expect(s.push(bytes('A1\rB2\nC3\tD4\x03'))).toEqual(['A1', 'B2', 'C3', 'D4']);
    expect(s.pending).toBe(false);
  });

  it('joins a code split across chunks', () => {
    const s = new SerialLineSplitter();
    expect(s.push(bytes('600123'))).toEqual([]);
    expect(s.pending).toBe(true);
    expect(s.push(bytes('4567890\r'))).toEqual(['6001234567890']);
  });

  it('drops STX and control bytes, and empty lines', () => {
    const s = new SerialLineSplitter();
    expect(s.push(bytes('\x02SKU-9\x03\r\n\r\n'))).toEqual(['SKU-9']);
  });

  it('a code with no terminator is handed over by flush', () => {
    const s = new SerialLineSplitter();
    expect(s.push(bytes('4006381333931'))).toEqual([]);
    expect(s.flush()).toBe('4006381333931');
    expect(s.flush()).toBeNull();
  });
});

describe('scanner settings (per device)', () => {
  const mem = () => {
    const m = new Map<string, string>();
    return { getItem: (k: string) => m.get(k) ?? null, setItem: (k: string, v: string) => { m.set(k, v); } };
  };

  it('round-trips and falls back to defaults', () => {
    const kv = mem();
    expect(loadScannerSettings(kv)).toEqual(DEFAULT_SCANNER_SETTINGS);
    saveScannerSettings({ keyGapMs: 120, baudRate: 115200 }, kv);
    expect(loadScannerSettings(kv)).toEqual({ keyGapMs: 120, baudRate: 115200 });
  });

  it('rejects out-of-range values', () => {
    const kv = mem();
    kv.setItem('pos-scanner-settings', JSON.stringify({ keyGapMs: 5000, baudRate: 1234 }));
    expect(loadScannerSettings(kv)).toEqual(DEFAULT_SCANNER_SETTINGS);
    kv.setItem('pos-scanner-settings', '{not json');
    expect(loadScannerSettings(kv)).toEqual(DEFAULT_SCANNER_SETTINGS);
  });

  it('web serial needs a secure page and navigator.serial', () => {
    expect(webSerialSupported({ isSecureContext: true, navigator: { serial: {} } })).toBe(true);
    expect(webSerialSupported({ isSecureContext: false, navigator: { serial: {} } })).toBe(false);
    expect(webSerialSupported({ isSecureContext: true, navigator: {} })).toBe(false);
  });
});
