/**
 * Retail till — camera barcode scanner. A floating, non-modal panel over the product grid: the camera of a phone,
 * tablet or laptop reads barcodes through the browser's BarcodeDetector and each code goes to the till's scan queue,
 * exactly like a USB scanner. The panel stays open for item after item; detection pauses while a dialog (variant
 * pick, serial capture, payment…) is open so a code held in front of the camera is not scanned behind it.
 */
import { useEffect, useRef, useState } from 'react';
import { Camera, RefreshCw, X } from 'lucide-react';
import { CameraScanGate, RETAIL_BARCODE_FORMATS, okBeep } from '@/features/pos/retail-scan';
import { tx } from '@/lib/i18n/tx';

type Detector = { detect(source: HTMLVideoElement): Promise<Array<{ rawValue: string }>> };
type DetectorCtor = {
  new (opts?: { formats: string[] }): Detector;
  getSupportedFormats?: () => Promise<string[]>;
};

const FRAME_MS = 120;

function cameraError(e: unknown): string {
  const name = (e as { name?: string })?.name;
  if (name === 'NotAllowedError' || name === 'SecurityError') {
    return tx('Camera access was blocked. Allow the camera for this site in the browser settings.');
  }
  if (name === 'NotFoundError' || name === 'OverconstrainedError') return tx('No camera was found on this device.');
  if (name === 'NotReadableError') return tx('The camera is in use by another app.');
  return tx('The camera is not available');
}

export function CameraScanPanel({ onCode, onClose }: { onCode: (code: string) => void; onClose: () => void }) {
  const video = useRef<HTMLVideoElement>(null);
  const onCodeRef = useRef(onCode);
  onCodeRef.current = onCode;
  const [deviceIdx, setDeviceIdx] = useState(0);
  const [devices, setDevices] = useState<MediaDeviceInfo[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [starting, setStarting] = useState(true);
  const [last, setLast] = useState<string | null>(null);
  const [flash, setFlash] = useState(false);

  useEffect(() => {
    let stopped = false;
    let stream: MediaStream | null = null;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const gate = new CameraScanGate();
    const videoEl = video.current;
    setError(null);
    setStarting(true);

    void (async () => {
      try {
        const deviceId = devices[deviceIdx]?.deviceId;
        stream = await navigator.mediaDevices.getUserMedia({
          audio: false,
          video: deviceId
            ? { deviceId: { exact: deviceId }, width: { ideal: 1280 }, height: { ideal: 720 } }
            : { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } },
        });
        if (stopped) { stream.getTracks().forEach((t) => t.stop()); return; }
        // Labels and ids are only listed once the camera is allowed.
        if (!devices.length) {
          const all = await navigator.mediaDevices.enumerateDevices().catch(() => [] as MediaDeviceInfo[]);
          const cams = all.filter((d) => d.kind === 'videoinput');
          if (!stopped && cams.length > 1) {
            const activeId = stream.getVideoTracks()[0]?.getSettings?.().deviceId;
            const at = cams.findIndex((d) => d.deviceId === activeId);
            setDevices(cams);
            if (at > 0) setDeviceIdx(at);
            // setDeviceIdx to the active camera re-runs this effect with the same device: harmless.
          }
        }
        const el = video.current;
        if (!el || stopped) return;
        el.srcObject = stream;
        await el.play().catch(() => undefined);
        setStarting(false);

        const Ctor = (window as unknown as { BarcodeDetector: DetectorCtor }).BarcodeDetector;
        const supported = await Ctor.getSupportedFormats?.().catch(() => [] as string[]) ?? [];
        const formats = RETAIL_BARCODE_FORMATS.filter((f) => supported.includes(f));
        const detector = formats.length ? new Ctor({ formats }) : new Ctor();

        const tick = async () => {
          if (stopped) return;
          const dialogOpen = !!document.querySelector('[role="dialog"], [role="alertdialog"]');
          if (!dialogOpen && el.readyState >= 2) {
            const found = await detector.detect(el).catch(() => [] as Array<{ rawValue: string }>);
            const now = performance.now();
            const code = gate.see(found[0]?.rawValue ?? null, now);
            if (code && !stopped) {
              okBeep();
              try { navigator.vibrate?.(60); } catch { /* noop */ }
              setLast(code);
              setFlash(true);
              setTimeout(() => setFlash(false), 500);
              onCodeRef.current(code);
            }
          } else if (dialogOpen) {
            gate.reset();
          }
          if (!stopped) timer = setTimeout(() => { void tick(); }, FRAME_MS);
        };
        void tick();
      } catch (e) {
        if (!stopped) { setError(cameraError(e)); setStarting(false); }
      }
    })();

    return () => {
      stopped = true;
      if (timer) clearTimeout(timer);
      stream?.getTracks().forEach((t) => t.stop());
      if (videoEl) videoEl.srcObject = null;
    };
    // devices is only filled once (first start); re-run on a camera switch.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [deviceIdx]);

  // Escape closes the panel (dialogs handle their own Escape first).
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape' || document.querySelector('[role="dialog"], [role="alertdialog"]')) return;
      onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  return (
    <section className="pos-camera-scan" aria-label={tx('Camera scanner')}>
      <header className="pos-camera-scan__head">
        <Camera className="h-4 w-4" />
        <span className="flex-1">{tx('Camera scanner')}</span>
        {devices.length > 1 && (
          <button type="button" className="pos-camera-scan__btn" title={tx('Switch camera')}
            aria-label={tx('Switch camera')} onClick={() => setDeviceIdx((i) => (i + 1) % devices.length)}>
            <RefreshCw className="h-4 w-4" />
          </button>
        )}
        <button type="button" className="pos-camera-scan__btn" title={tx('Close camera')} aria-label={tx('Close camera')}
          onClick={onClose}>
          <X className="h-4 w-4" />
        </button>
      </header>
      <div className={'pos-camera-scan__view' + (flash ? ' is-hit' : '')}>
        <video ref={video} muted playsInline />
        {!error && <div className="pos-camera-scan__aim" aria-hidden />}
        {starting && !error && <div className="pos-camera-scan__msg">{tx('Starting the camera…')}</div>}
        {error && <div className="pos-camera-scan__msg pos-camera-scan__msg--err">{error}</div>}
      </div>
      <footer className="pos-camera-scan__foot">
        {last
          ? <span>{tx('Last scan')}: <strong>{last}</strong></span>
          : <span>{tx('Hold a barcode inside the frame')}</span>}
      </footer>
    </section>
  );
}
