/**
 * Retail till — the "Scanner" button in the top bar: shows that a barcode scanner device is working and sets it up.
 *
 * - Keyboard-mode scanners (USB / Bluetooth HID) need no setup; the cashier only picks the speed (Bluetooth
 *   scanners type slower).
 * - Serial-mode scanners (COM port) are connected here once, through Web Serial (Chrome / Edge on a computer).
 * - While the menu is open, a scan is a TEST: it is shown here and not added to the sale.
 */
import { ScanBarcode, Usb, Unplug } from 'lucide-react';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import {
  BAUD_RATES, type ScanSource, type ScannerSettings,
} from '@/features/pos/hw-scanner';
import type { SerialScannerStatus } from './use-serial-scanner';
import { tx } from '@/lib/i18n/tx';
import { dateAs } from '@/lib/format';

export interface LastScan {
  code: string;
  source: ScanSource;
  test: boolean;
  at: number;
}

const SOURCE_LABEL: Record<ScanSource, () => string> = {
  keyboard: () => tx('Scanner (keyboard mode)'),
  serial: () => tx('Scanner (serial port)'),
  camera: () => tx('Camera'),
  search: () => tx('Search box'),
};

export function ScannerMenu({
  open, onOpenChange, settings, onSettings, serial, lastScan, flash,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  settings: ScannerSettings;
  onSettings: (s: ScannerSettings) => void;
  serial: { status: SerialScannerStatus; label: string | null; error: string | null;
    connect: () => void; disconnect: () => void };
  lastScan: LastScan | null;
  flash: boolean;
}) {
  const serialOn = serial.status === 'connected';
  return (
    <Popover open={open} onOpenChange={onOpenChange}>
      <PopoverTrigger asChild>
        <button
          type="button"
          className={'pos-camera-btn pos-scanner-btn' + (open ? ' is-active' : '') + (flash ? ' is-hit' : '')}
          aria-label={tx('Barcode scanner')}
          title={serialOn ? `${tx('Barcode scanner')} — ${serial.label ?? ''}` : tx('Barcode scanner')}
        >
          <ScanBarcode className="h-4 w-4" />
          {serialOn && <span className="pos-scanner-btn__dot" aria-hidden />}
        </button>
      </PopoverTrigger>
      <PopoverContent align="start" className="w-80 space-y-4 text-sm" data-scanner-menu="">
        <div>
          <div className="font-semibold">{tx('Barcode scanner')}</div>
          <p className="text-xs text-muted-foreground">
            {tx('While this window is open, a scan is a test and is not added to the sale.')}
          </p>
        </div>

        <div className={'rounded-md border p-3 ' + (lastScan?.test ? 'border-green-500 bg-green-50' : 'bg-muted/40')}
          aria-live="polite">
          {lastScan ? (
            <>
              <div className="font-mono text-base font-semibold break-all">{lastScan.code}</div>
              <div className="text-xs text-muted-foreground">
                {SOURCE_LABEL[lastScan.source]()} · {dateAs(lastScan.at, { timeStyle: 'medium' })}
                {lastScan.test ? ` · ${tx('test — not added')}` : ''}
              </div>
            </>
          ) : (
            <div className="text-muted-foreground">{tx('Scan a barcode now to test the scanner.')}</div>
          )}
        </div>

        <section className="space-y-2">
          <div className="font-medium">{tx('USB or Bluetooth scanner (keyboard mode)')}</div>
          <p className="text-xs text-muted-foreground">
            {tx('Plug it in or pair it and scan — no setup. The scanner must send Enter (or Tab) after the code.')}
          </p>
          <div className="flex gap-2" role="radiogroup" aria-label={tx('Scanner speed')}>
            {([[50, tx('USB (fast)')], [120, tx('Bluetooth (slower)')]] as const).map(([gap, label]) => (
              <button key={gap} type="button" role="radio" aria-checked={settings.keyGapMs === gap}
                className={'flex-1 rounded-md border px-2 py-1.5 text-xs '
                  + (settings.keyGapMs === gap ? 'border-primary bg-primary text-primary-foreground' : 'hover:bg-muted')}
                onClick={() => onSettings({ ...settings, keyGapMs: gap })}>
                {label}
              </button>
            ))}
          </div>
        </section>

        <section className="space-y-2">
          <div className="font-medium">{tx('Serial scanner (COM port)')}</div>
          {serial.status === 'unsupported' ? (
            <p className="text-xs text-muted-foreground">
              {tx('Connecting a serial scanner needs Chrome or Edge on a computer, over HTTPS. Keyboard-mode scanners work everywhere.')}
            </p>
          ) : (
            <>
              <div className="flex items-center gap-2 text-xs">
                <span className={'inline-block h-2 w-2 rounded-full ' + (serialOn ? 'bg-green-500'
                  : serial.status === 'error' ? 'bg-red-500' : 'bg-slate-300')} />
                <span className="flex-1">
                  {serialOn ? `${tx('Connected')} — ${serial.label ?? ''}`
                    : serial.status === 'connecting' ? tx('Connecting…') : tx('Not connected')}
                </span>
                <label className="flex items-center gap-1 text-muted-foreground">
                  {tx('Baud')}
                  <select className="rounded border bg-background px-1 py-0.5" value={settings.baudRate}
                    onChange={(e) => onSettings({ ...settings, baudRate: Number(e.target.value) })}>
                    {BAUD_RATES.map((b) => <option key={b} value={b}>{b}</option>)}
                  </select>
                </label>
              </div>
              {serial.error && <p className="text-xs text-red-600">{serial.error}</p>}
              {serialOn ? (
                <button type="button" className="inline-flex w-full items-center justify-center gap-2 rounded-md border px-3 py-1.5 text-xs hover:bg-muted"
                  onClick={() => serial.disconnect()}>
                  <Unplug className="h-3.5 w-3.5" /> {tx('Disconnect scanner')}
                </button>
              ) : (
                <button type="button" className="inline-flex w-full items-center justify-center gap-2 rounded-md bg-primary px-3 py-1.5 text-xs text-primary-foreground hover:opacity-90"
                  onClick={() => serial.connect()}>
                  <Usb className="h-3.5 w-3.5" /> {tx('Connect serial scanner')}
                </button>
              )}
              <p className="text-xs text-muted-foreground">
                {tx('Once connected, the till reconnects it by itself every time the POS opens.')}
              </p>
            </>
          )}
        </section>
      </PopoverContent>
    </Popover>
  );
}
