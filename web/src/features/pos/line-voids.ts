/**
 * R-series: record lines taken off a retail cart before billing (`POST /pos/line-voids`, sync op `pos.line_void`).
 * Online it is a plain REST write; with the server unreachable on a registered device it becomes a sync op through
 * the same routing as every POS write. An older server without the route (404) is ignored silently.
 */
import { api } from '@/lib/api';
import { isRecordedOffline } from './pos-ops';
import { routePosWrite } from './pos-sync';
import type { LineVoidBody } from './retail-sale';

export type LineVoidOutcome = 'sent' | 'queued' | 'skipped';

const newKey = () => (typeof crypto !== 'undefined' && 'randomUUID' in crypto
  ? crypto.randomUUID() : Math.random().toString(36).slice(2) + Date.now().toString(36));

async function recordAsOp(body: LineVoidBody, key: string): Promise<LineVoidOutcome | Record<string, unknown>> {
  try {
    return await routePosWrite('/pos/line-voids', body as unknown as Record<string, unknown>, key, false);
  } catch (e) {
    if (isRecordedOffline(e)) return 'queued';
    return 'skipped'; // no offline form on this device (unregistered / refused): nothing more the till can do
  }
}

export async function recordLineVoid(input: LineVoidBody): Promise<LineVoidOutcome> {
  if (!input.lines.length) return 'skipped';
  const body: LineVoidBody = { ...input, occurredAt: input.occurredAt ?? new Date().toISOString() };
  const key = newKey();
  const routed = await recordAsOp(body, key);
  if (typeof routed === 'string') return routed;
  try {
    await api.post('/pos/line-voids', routed, { headers: { 'Idempotency-Key': key } });
    return 'sent';
  } catch (e: any) {
    if (e?.response?.status === 404) return 'skipped'; // older server: no line-void route yet
    if (!e?.response) {
      const again = await recordAsOp(body, key);
      return typeof again === 'string' ? again : 'skipped';
    }
    throw e;
  }
}
