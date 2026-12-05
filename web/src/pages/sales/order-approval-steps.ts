import { tx } from '@/lib/i18n/tx';

export interface TimelineRow { at: string; source: string; entity: string; action: string; actorName: string | null; detail: Record<string, unknown> | null }

/** One approval step from the order's audit trail (submit, withdraw, approve, reject, confirm). */
export function approvalStep(r: TimelineRow): { label: string; note?: string; tone: string } | null {
  if (r.source !== 'audit' || r.entity !== 'SalesOrder') return null;
  const d = r.detail ?? {};
  const text = (v: unknown) => (v == null || v === '' ? undefined : Array.isArray(v) ? v.join(' · ') : String(v));
  if (d.approval === 'submitted') return { label: tx('Submitted for approval'), note: text(d.reasons), tone: 'text-amber-700' };
  if (d.approval === 'withdrawn') return { label: tx('Withdrawn from approval'), note: text(d.reason), tone: 'text-muted-foreground' };
  if (d.approval === 'approved') return { label: tx('Approved (approval engine)'), tone: 'text-emerald-700' };
  if (d.approval === 'refused') return { label: tx('Refused (approval engine)'), note: text(d.reason), tone: 'text-rose-700' };
  if (r.action === 'approve' && d.status === 'confirmed') return { label: tx('Confirmed'), tone: 'text-sky-700' };
  if (r.action === 'approve' && d.step === 'partial') return { label: tx('Approved (one step)'), note: text(d.comment), tone: 'text-emerald-700' };
  if (r.action === 'approve') return { label: tx('Approved'), note: text(d.comment), tone: 'text-emerald-700' };
  if (r.action === 'reject') return { label: tx('Rejected'), note: text(d.reason), tone: 'text-rose-700' };
  return null;
}
