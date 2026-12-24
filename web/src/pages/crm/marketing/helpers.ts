import { Mail, MessageCircle, MessageSquareText, type LucideIcon } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { afterSave } from '@/pages/performance/after-save';
import { useAuthStore } from '@/stores/auth.store';
import { notifyApiError } from '@/lib/api-error';
import { date, dateAs, money } from '@/lib/format';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import type { Campaign, Channel, MessageContent, TemplateValue } from '@/features/crm/marketing-api';

/** What the marketing screens share besides components (ADR-S109). */

export const CHANNEL_ICON: Record<Channel, LucideIcon> = { email: Mail, sms: MessageSquareText, whatsapp: MessageCircle };

/** Waits for a save, says so and goes on. A refusal is shown in the server's words. */
export function act<T>(saving: Promise<T>, said: string | ((r: T) => string) | null, then?: (r: T) => unknown): Promise<void> {
  return afterSave(saving, (r) => {
    if (said) notify.success(typeof said === 'function' ? said(r) : said);
    return then?.(r);
  }, (e) => notifyApiError(e, tx('That did not work. Please try again.')));
}

export function useMarketingRights() {
  const has = useAuthStore((s) => s.hasPermission);
  return { write: has(PERMISSIONS.crm.marketingWrite), send: has(PERMISSIONS.crm.marketingSend), configure: has(PERMISSIONS.crm.configure) };
}

/** Whole numbers with separators in the reader's own way. */
export const count = (n: number | null | undefined) => Number(n ?? 0).toLocaleString();
/** An amount for a tile: exact, but without the cents once it runs into the thousands. */
export const headline = (v: number | null | undefined, currency: string) => (v == null ? '—' : money(v, currency, Math.abs(v) >= 1000 ? 0 : 2));
export const share = (part: number, whole: number) => (whole > 0 ? `${Math.round((part / whole) * 100)}%` : '—');

/** The months of a chart in the reader's language: "Dec", or "Dec 2026" when there are more than twelve of them. */
export const monthNames = (months: string[]) =>
  months.map((m) => dateAs(`${m}-01`, months.length > 12 ? { month: 'short', year: 'numeric' } : { month: 'short' }));

/** From and until when a campaign runs, as far as it is known. */
export const period = (c: Pick<Campaign, 'startDate' | 'endDate'>) =>
  (c.startDate || c.endDate ? `${c.startDate ? date(c.startDate) : '…'} – ${c.endDate ? date(c.endDate) : '…'}` : '—');

export interface ContentDraft {
  channel: Channel;
  subject: string;
  body: string;
  linkUrl: string;
  linkLabel: string;
  templateName: string;
  templateLanguage: string;
  templateParams: TemplateValue[];
}

export const contentOf = (m?: Partial<MessageContent> | null): ContentDraft => ({
  channel: m?.channel ?? 'email', subject: m?.subject ?? '', body: m?.body ?? '', linkUrl: m?.linkUrl ?? '', linkLabel: m?.linkLabel ?? '',
  templateName: m?.templateName ?? '', templateLanguage: m?.templateLanguage ?? '',
  templateParams: (m?.templateParams ?? []).map((p) => ({ name: p.name, value: p.value ?? '' })),
});

/** The content as the server takes it; what a channel does not have is emptied. */
export const contentBody = (d: ContentDraft) => {
  const email = d.channel === 'email';
  const whatsApp = d.channel === 'whatsapp';
  return {
    channel: d.channel, subject: email ? d.subject.trim() || null : null, body: d.body.trim() || null, linkUrl: d.linkUrl.trim() || null,
    linkLabel: email ? d.linkLabel.trim() || null : null, templateName: whatsApp ? d.templateName || null : null,
    templateLanguage: whatsApp ? d.templateLanguage || null : null, templateParams: whatsApp ? d.templateParams : [],
  };
};
