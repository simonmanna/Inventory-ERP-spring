/**
 * IIP E4 — barcode scan input shared by the warehouse tablet and the stock entry forms. A hardware scanner types the
 * code and Enter (keyboard wedge); the camera button uses the browser's BarcodeDetector where it exists.
 */
import { useCallback, useEffect, useRef, useState } from 'react';
import { Camera, ScanLine } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';

export function cameraScanSupported(): boolean {
  return typeof window !== 'undefined' && 'BarcodeDetector' in window;
}

export function ScanBox({ onCode, placeholder, compact = false, autoFocus = true, disabled = false }: {
  onCode: (code: string) => void; placeholder?: string; compact?: boolean; autoFocus?: boolean; disabled?: boolean;
}) {
  const [value, setValue] = useState('');
  const [camera, setCamera] = useState(false);
  const video = useRef<HTMLVideoElement>(null);
  const supported = cameraScanSupported();

  useEffect(() => {
    if (!camera || !video.current) return;
    let stop = false;
    let stream: MediaStream | null = null;
    void (async () => {
      try {
        stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' } });
        if (!video.current) return;
        video.current.srcObject = stream;
        await video.current.play();
        const Detector = (window as unknown as { BarcodeDetector: new () => { detect(v: HTMLVideoElement):
          Promise<Array<{ rawValue: string }>> } }).BarcodeDetector;
        const detector = new Detector();
        while (!stop) {
          const found = await detector.detect(video.current).catch(() => []);
          if (found[0]?.rawValue) {
            onCode(found[0].rawValue);
            await new Promise((r) => setTimeout(r, 1200)); // one item per glance
          } else {
            await new Promise((r) => setTimeout(r, 250));
          }
        }
      } catch {
        toast.error(tx('The camera is not available'));
        setCamera(false);
      }
    })();
    return () => {
      stop = true;
      stream?.getTracks().forEach((t) => t.stop());
    };
  }, [camera, onCode]);

  const height = compact ? 'h-9' : 'h-12 text-lg';
  return (
    <div className="space-y-2">
      <div className="flex gap-2">
        <div className="relative flex-1">
          <ScanLine className="absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
          <Input autoFocus={autoFocus} disabled={disabled} className={`pl-9 ${height}`}
            aria-label={placeholder ?? tx('Scan or type a barcode, SKU, lot or serial')}
            placeholder={placeholder ?? tx('Scan or type a barcode, SKU, lot or serial')}
            value={value} onChange={(e) => setValue(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && value.trim()) {
                e.preventDefault();
                onCode(value.trim());
                setValue('');
              }
            }} />
        </div>
        {supported && (
          <Button type="button" disabled={disabled} variant={camera ? 'default' : 'outline'} className={height}
            aria-label={tx('Scan with the camera')} onClick={() => setCamera((c) => !c)}>
            <Camera className={compact ? 'h-4 w-4' : 'h-5 w-5'} />
          </Button>
        )}
      </div>
      {camera && <video ref={video} className="w-full max-h-64 rounded-md bg-black object-cover" muted playsInline />}
    </div>
  );
}

/** What GET /products/resolve-barcode answers for a product, pack or variant barcode. */
export interface ScannedProduct {
  productId: string;
  variantId?: string | null;
  quantity: number;
  product?: { id?: string; name?: string; code?: string; sku?: string | null } | null;
  variant?: { id: string; name: string; displayName?: string | null } | null;
}

/** Resolve a scanned code on the server; null when nothing matches. */
export async function resolveScannedProduct(code: string): Promise<ScannedProduct | null> {
  const res = await api.get('/products/resolve-barcode', { params: { code } });
  const hit = res.data as ScannedProduct | null;
  return hit?.productId ? hit : null;
}

/** A compact scan box for entry forms: resolves the code and hands the product to {@code onProduct}. */
export function ScanToAdd({ onProduct, disabled = false }: {
  onProduct: (hit: ScannedProduct) => void; disabled?: boolean;
}) {
  const onCode = useCallback(async (code: string) => {
    try {
      const hit = await resolveScannedProduct(code);
      if (!hit) {
        toast.error(`${tx('No product has the code')} ${code}`);
        return;
      }
      onProduct(hit);
    } catch {
      toast.error(tx('The code could not be looked up'));
    }
  }, [onProduct]);
  return (
    <div className="max-w-md">
      <ScanBox compact autoFocus={false} disabled={disabled} onCode={(c) => void onCode(c)}
        placeholder={tx('Scan a barcode to add the item')} />
    </div>
  );
}
