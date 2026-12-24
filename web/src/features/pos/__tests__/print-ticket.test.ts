import { beforeEach, describe, expect, it, vi } from 'vitest';

const printHtml = vi.hoisted(() => vi.fn(async (_html: string) => true));
const toast = vi.hoisted(() => ({ error: vi.fn(), warning: vi.fn(), info: vi.fn(), success: vi.fn() }));
vi.mock('@/lib/print-html', () => ({ printHtml }));
vi.mock('sonner', () => ({ toast }));

import { asCopy, finishPrint, isAlreadyPrinted, printedByServer } from '../print-ticket';

describe('a receipt reaches paper', () => {
  beforeEach(() => { vi.clearAllMocks(); printHtml.mockResolvedValue(true); });

  it('on the network printer: this computer prints nothing', async () => {
    expect(await finishPrint({ ok: true, backend: 'escpos' }, '<body>x')).toBe('server');
    expect(printHtml).not.toHaveBeenCalled();
  });
  it('on this computer when the server has no printer, with the paper the server sent', async () => {
    expect(await finishPrint({ ok: true, backend: 'console', html: '<body>server' }, '<body>till')).toBe('here');
    expect(printHtml).toHaveBeenCalledWith('<body>server');
    expect(toast.warning).not.toHaveBeenCalled();
  });
  it('on this computer, and says so, when the network printer does not answer', async () => {
    expect(await finishPrint({ ok: false, backend: 'escpos', message: 'printer timeout' }, '<body>till')).toBe('here');
    expect(printHtml).toHaveBeenCalledWith('<body>till');
    expect(toast.warning).toHaveBeenCalledTimes(1);
  });
  it('or the cashier is told that nothing was printed', async () => {
    printHtml.mockResolvedValue(false);
    expect(await finishPrint({ ok: true, backend: 'console' }, '<body>till')).toBeNull();
    expect(await finishPrint(undefined)).toBeNull();
    expect(toast.error).toHaveBeenCalledTimes(2);
  });
  it('a second paper is marked as a copy', () => {
    expect(asCopy('<html><body>RECEIPT</body></html>')).toBe('<html><body>*** REPRINT COPY ***<br>RECEIPT</body></html>');
  });
  it('knows the refusal of a second original from other refusals', () => {
    const e = (status: number, message: string) => ({ response: { status, data: { message } } });
    expect(isAlreadyPrinted(e(403, 'Receipt already printed. Use the reprint endpoint (Admin/Manager only, with a reason).'))).toBe(true);
    expect(isAlreadyPrinted(e(403, 'Missing permission'))).toBe(false);
    expect(isAlreadyPrinted(new Error('network'))).toBe(false);
    expect(printedByServer(null)).toBe(false);
  });
});
