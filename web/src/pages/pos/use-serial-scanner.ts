/**
 * Retail till — a barcode scanner in serial mode (USB-COM / virtual COM port), read through Web Serial.
 *
 * The cashier connects the scanner once (the browser asks which port); after that the till reopens it on its own
 * every time the POS loads and when the cable is plugged back in. "Disconnect" makes the browser forget the port.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import { SerialLineSplitter, webSerialSupported } from '@/features/pos/hw-scanner';
import { tx } from '@/lib/i18n/tx';

/* Minimal Web Serial typings (not in the DOM lib). */
interface SerialPortLike extends EventTarget {
  readable: ReadableStream<Uint8Array> | null;
  open(opts: { baudRate: number }): Promise<void>;
  close(): Promise<void>;
  forget?(): Promise<void>;
  getInfo(): { usbVendorId?: number; usbProductId?: number };
}
interface SerialLike extends EventTarget {
  requestPort(): Promise<SerialPortLike>;
  getPorts(): Promise<SerialPortLike[]>;
}

export type SerialScannerStatus = 'unsupported' | 'idle' | 'connecting' | 'connected' | 'error';

/** No terminator configured on the scanner: a code is complete after this much silence. */
const IDLE_FLUSH_MS = 120;

const serial = (): SerialLike | null =>
  webSerialSupported() ? (navigator as unknown as { serial: SerialLike }).serial : null;

function portLabel(p: SerialPortLike): string {
  const i = p.getInfo?.() ?? {};
  const hex = (n?: number) => (n == null ? '' : n.toString(16).padStart(4, '0'));
  return i.usbVendorId != null ? `USB ${hex(i.usbVendorId)}:${hex(i.usbProductId)}` : tx('Serial port');
}

export function useSerialScanner(onCode: (code: string) => void, baudRate: number, enabled = true) {
  const onCodeRef = useRef(onCode);
  onCodeRef.current = onCode;
  const [status, setStatus] = useState<SerialScannerStatus>(serial() ? 'idle' : 'unsupported');
  const [label, setLabel] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const current = useRef<{ port: SerialPortLike; reader: ReadableStreamDefaultReader<Uint8Array> | null } | null>(null);

  const close = useCallback(async () => {
    const c = current.current;
    current.current = null;
    if (!c) return;
    try { await c.reader?.cancel(); } catch { /* already gone */ }
    try { c.reader?.releaseLock(); } catch { /* noop */ }
    try { await c.port.close(); } catch { /* unplugged */ }
  }, []);

  const open = useCallback(async (port: SerialPortLike) => {
    await close();
    setStatus('connecting');
    setError(null);
    try {
      await port.open({ baudRate });
    } catch (e) {
      // InvalidStateError: the port is already open (another tab, or a hot reload) — read it anyway.
      if ((e as { name?: string })?.name !== 'InvalidStateError') {
        setStatus('error');
        setError(tx('The scanner port could not be opened. Is another program using it?'));
        return;
      }
    }
    const entry: { port: SerialPortLike; reader: ReadableStreamDefaultReader<Uint8Array> | null } = { port, reader: null };
    current.current = entry;
    setLabel(portLabel(port));
    setStatus('connected');

    const splitter = new SerialLineSplitter();
    let idle: ReturnType<typeof setTimeout> | undefined;
    try {
      while (current.current === entry && port.readable) {
        const reader = port.readable.getReader();
        entry.reader = reader;
        try {
          for (;;) {
            const { value, done } = await reader.read();
            if (done) break;
            if (!value) continue;
            if (idle) clearTimeout(idle);
            for (const code of splitter.push(value)) onCodeRef.current(code);
            if (splitter.pending) {
              idle = setTimeout(() => { const c = splitter.flush(); if (c) onCodeRef.current(c); }, IDLE_FLUSH_MS);
            }
          }
        } finally {
          try { reader.releaseLock(); } catch { /* noop */ }
        }
      }
    } catch {
      // A read error: the cable was pulled or the device reset. The 'disconnect' / 'connect' events take over.
    }
    if (idle) clearTimeout(idle);
    if (current.current === entry) {
      current.current = null;
      try { await port.close(); } catch { /* noop */ }
      setStatus('idle');
    }
  }, [baudRate, close]);

  /** Ask the cashier for the scanner's port (must run from a click). */
  const connect = useCallback(async () => {
    const s = serial();
    if (!s) return;
    try {
      const port = await s.requestPort();
      void open(port);
    } catch {
      /* the cashier closed the port picker */
    }
  }, [open]);

  /** Close the port and make the browser forget it, so it is not reopened on the next load. */
  const disconnect = useCallback(async () => {
    const port = current.current?.port;
    await close();
    try { await port?.forget?.(); } catch { /* older browser */ }
    setStatus(serial() ? 'idle' : 'unsupported');
    setLabel(null);
  }, [close]);

  // Reopen a port this browser already allowed: on load, and whenever the scanner is plugged back in.
  useEffect(() => {
    const s = serial();
    if (!s || !enabled) return;
    let cancelled = false;
    void s.getPorts().then((ports) => {
      if (!cancelled && ports[0] && !current.current) void open(ports[0]);
    }).catch(() => undefined);
    const onConnect = (e: Event) => {
      const port = (e.target ?? (e as unknown as { port?: SerialPortLike }).port) as SerialPortLike | null;
      if (port && !current.current && 'open' in port) void open(port);
    };
    const onDisconnect = (e: Event) => {
      if (current.current && e.target === current.current.port) {
        void close();
        setStatus('idle');
      }
    };
    s.addEventListener('connect', onConnect);
    s.addEventListener('disconnect', onDisconnect);
    return () => {
      cancelled = true;
      s.removeEventListener('connect', onConnect);
      s.removeEventListener('disconnect', onDisconnect);
      void close();
    };
  }, [enabled, open, close]);

  return { status, label, error, connect, disconnect };
}
