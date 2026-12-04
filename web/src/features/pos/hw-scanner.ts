/**
 * Retail till — hardware barcode scanner devices. Pure helpers (no React), unit-tested.
 *
 * Two kinds of scanner device reach the till:
 * - Keyboard mode (USB HID or Bluetooth HID — the factory default of most scanners): the scanner "types" the code
 *   and Enter. `WedgeBuffer` in retail-scan.ts catches it; `ScannerSettings.keyGapMs` tells it how fast the device
 *   types (Bluetooth scanners are slower than USB ones).
 * - Serial mode (USB-COM / virtual COM port / RS-232): the scanner sends bytes on a serial port. The browser reads
 *   it through Web Serial (Chrome / Edge on a desktop); `SerialLineSplitter` turns the bytes into codes.
 */

/** How the scanner is set up on THIS device (kept in the browser, per till). */
export interface ScannerSettings {
  /** Longest pause between two keys of one scan, keyboard mode. 50 = USB, 120 = slow Bluetooth scanners. */
  keyGapMs: number;
  /** Serial scanner baud rate (most ship at 9600). */
  baudRate: number;
}

export const DEFAULT_SCANNER_SETTINGS: ScannerSettings = { keyGapMs: 50, baudRate: 9600 };
export const KEY_GAP_CHOICES = [50, 120] as const;
export const BAUD_RATES = [9600, 19200, 38400, 57600, 115200] as const;

const STORAGE_KEY = 'pos-scanner-settings';

type KV = Pick<Storage, 'getItem' | 'setItem'>;

function storage(): KV | null {
  try { return (globalThis as { localStorage?: KV }).localStorage ?? null; } catch { return null; }
}

/** The saved settings, each value checked; anything unknown falls back to the default. */
export function loadScannerSettings(kv: KV | null = storage()): ScannerSettings {
  try {
    const raw = JSON.parse(kv?.getItem(STORAGE_KEY) ?? 'null') as Partial<ScannerSettings> | null;
    const gap = Number(raw?.keyGapMs);
    const baud = Number(raw?.baudRate);
    return {
      keyGapMs: gap >= 20 && gap <= 300 ? gap : DEFAULT_SCANNER_SETTINGS.keyGapMs,
      baudRate: (BAUD_RATES as readonly number[]).includes(baud) ? baud : DEFAULT_SCANNER_SETTINGS.baudRate,
    };
  } catch {
    return { ...DEFAULT_SCANNER_SETTINGS };
  }
}

export function saveScannerSettings(s: ScannerSettings, kv: KV | null = storage()): void {
  try { kv?.setItem(STORAGE_KEY, JSON.stringify(s)); } catch { /* private mode */ }
}

/**
 * Bytes from a serial scanner → codes. A code ends at CR, LF, CR+LF, Tab or ETX (0x03); STX (0x02) and other
 * control bytes are dropped. Chunks may split a code anywhere; a code with no terminator stays buffered until
 * `flush()` (the caller flushes after a short idle, for scanners set up with no suffix).
 */
export class SerialLineSplitter {
  private buf = '';
  private readonly decoder = new TextDecoder();

  push(chunk: Uint8Array): string[] {
    const text = this.decoder.decode(chunk, { stream: true });
    const out: string[] = [];
    for (const ch of text) {
      const c = ch.charCodeAt(0);
      if (c === 13 || c === 10 || c === 9 || c === 3) {
        const code = this.buf.trim();
        this.buf = '';
        if (code) out.push(code);
      } else if (c >= 32 && c !== 127) {
        this.buf += ch;
      }
    }
    return out;
  }

  /** Hand over a code that came with no terminator. */
  flush(): string | null {
    const code = this.buf.trim();
    this.buf = '';
    return code || null;
  }

  get pending(): boolean {
    return this.buf.length > 0;
  }
}

export type ScanSource = 'keyboard' | 'serial' | 'camera' | 'search';

export function webSerialSupported(
  w: { isSecureContext?: boolean; navigator?: { serial?: unknown } } | undefined = globalThis as never,
): boolean {
  return !!w && w.isSecureContext !== false && !!w.navigator?.serial;
}
