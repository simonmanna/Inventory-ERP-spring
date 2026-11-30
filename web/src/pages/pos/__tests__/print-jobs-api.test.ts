import { describe, expect, it } from 'vitest';
import { describeKotResult } from '../print-jobs-api';

// ADR-S096: a KOT that did not reach the kitchen printer is never reported as a silent success.
describe('describeKotResult', () => {
  it('printed → nothing to say', () => {
    expect(describeKotResult({ ok: true, printStatus: 'printed', backend: 'escpos' })).toBeNull();
  });

  it('queued (printer down) → warning with the server message', () => {
    expect(describeKotResult({ ok: false, printStatus: 'queued', message: 'Kitchen ticket queued, not printed yet: refused' }))
      .toEqual({ level: 'warning', text: 'Kitchen ticket queued, not printed yet: refused' });
  });

  it('failed → error', () => {
    expect(describeKotResult({ ok: false, printStatus: 'failed' })?.level).toBe('error');
  });

  it('unrouted stays ok for old clients but is flagged here', () => {
    expect(describeKotResult({ ok: true, backend: 'console', printStatus: 'unrouted' })?.level).toBe('warning');
  });

  it('older API without printStatus: ok:false with a message is an error, ok:true is silent', () => {
    expect(describeKotResult({ ok: false, message: 'ECONNREFUSED' })).toEqual({ level: 'error', text: 'ECONNREFUSED' });
    expect(describeKotResult({ ok: true, backend: 'console' })).toBeNull();
  });
});
