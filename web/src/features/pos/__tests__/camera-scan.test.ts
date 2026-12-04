import { describe, expect, it } from 'vitest';
import { CameraScanGate, cameraScanAvailability } from '../retail-scan';

describe('camera scan gate', () => {
  it('takes a code once while it stays in view', () => {
    const g = new CameraScanGate(1500);
    expect(g.see('6001234567890', 0)).toBe('6001234567890');
    for (let t = 250; t <= 5000; t += 250) expect(g.see('6001234567890', t)).toBeNull();
  });

  it('takes the same code again after it was out of view for the hold time', () => {
    const g = new CameraScanGate(1500);
    expect(g.see('A123', 0)).toBe('A123');
    expect(g.see(null, 500)).toBeNull();
    expect(g.see('A123', 1200)).toBeNull(); // back too soon: still the same glance
    expect(g.see('A123', 2800)).toBe('A123');
  });

  it('a different code is taken at once', () => {
    const g = new CameraScanGate(1500);
    expect(g.see('A123', 0)).toBe('A123');
    expect(g.see('B456', 100)).toBe('B456');
    expect(g.see('A123', 200)).toBe('A123');
  });

  it('ignores empty detections and trims', () => {
    const g = new CameraScanGate();
    expect(g.see('', 0)).toBeNull();
    expect(g.see('   ', 0)).toBeNull();
    expect(g.see(' X9 ', 10)).toBe('X9');
    g.reset();
    expect(g.see('X9', 20)).toBe('X9');
  });
});

describe('camera scan availability', () => {
  const media = { mediaDevices: { getUserMedia: () => undefined } };
  it('needs a secure page', () => {
    expect(cameraScanAvailability({ isSecureContext: false, navigator: media })).toBe('insecure');
  });
  it('needs BarcodeDetector and a camera API', () => {
    expect(cameraScanAvailability({ isSecureContext: true, navigator: media })).toBe('unsupported');
    expect(cameraScanAvailability({ isSecureContext: true, BarcodeDetector: class {}, navigator: {} })).toBe('unsupported');
    expect(cameraScanAvailability({ isSecureContext: true, BarcodeDetector: class {}, navigator: media })).toBe('ok');
  });
});
